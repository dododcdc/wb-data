package com.wbdata.quality.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.plugin.api.QueryResult;
import com.wbdata.quality.dto.QualityNodeConfig;
import com.wbdata.quality.dto.QualityOperator;
import com.wbdata.quality.dto.QualityRuleConfig;
import com.wbdata.quality.dto.QualityRuleType;
import com.wbdata.sql.QuerySqlInspector;
import com.wbdata.sql.SqlParameterTemplate;
import com.wbdata.sql.SqlStringLiteral;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 数据质量校验 SQL 安全构造与断言评估器：
 * <ul>
 *     <li>库名、表名、列名严格白名单校验并按方言安全转义；</li>
 *     <li>WHERE 条件与自定义 SQL 在参数渲染后统一经过 {@link QuerySqlInspector} 强制只读单语句校验；</li>
 *     <li>严格校验单行单列数值返回，拒绝多行、多列、NULL 或非数值结果。</li>
 * </ul>
 */
public final class QualitySqlBuilder {

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,127}$");
    private static final Pattern LEGACY_PARAM_PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_.-]*)}");
    private static final Pattern FORBIDDEN_WHERE_KEYWORDS = Pattern.compile(
            "\\b(UNION|EXCEPT|INTERSECT|INTO|OUTFILE|DUMPFILE)\\b", Pattern.CASE_INSENSITIVE);
    private static final ObjectMapper STRICT_JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private QualitySqlBuilder() {
    }

    public static QualityNodeConfig parseStrictConfig(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "数据质量校验配置不能为空");
        }
        try {
            QualityNodeConfig cfg = STRICT_JSON.readValue(rawJson, QualityNodeConfig.class);
            if (cfg == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "数据质量校验配置 JSON 无效");
            }
            return cfg;
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "数据质量校验配置 JSON 格式不合法: " + ex.getMessage());
        }
    }

    /**
     * 保存时静态安全校验：解析严格 JSON 并对过滤条件及所有自定义 SQL 断言执行只读单语句检查。
     */
    public static void validateStaticConfig(String rawJson, @Nullable String dataSourceType) {
        QualityNodeConfig cfg = parseStrictConfig(rawJson);
        String effectiveDsType = (dataSourceType == null || dataSourceType.isBlank()) ? "MYSQL" : dataSourceType;
        if (cfg.whereClause() != null && !cfg.whereClause().isBlank()) {
            String dummyWhere = replacePlaceholdersWithSafeLiteral(cfg.whereClause());
            validateWherePredicate(dummyWhere, effectiveDsType);
        }
        if (cfg.rules() != null) {
            for (QualityRuleConfig rule : cfg.rules()) {
                if (rule == null) {
                    continue;
                }
                QualityRuleType type = QualityRuleType.parse(rule.type());
                if (type == QualityRuleType.CUSTOM_SQL && rule.customSql() != null && !rule.customSql().isBlank()) {
                    String dummySql = replacePlaceholdersWithSafeLiteral(rule.customSql());
                    validateReadOnlyCustomSql(dummySql, effectiveDsType);
                }
            }
        }
    }

    private static String replacePlaceholdersWithSafeLiteral(String raw) {
        try {
            String unifiedReplaced = SqlParameterTemplate.render(raw, key -> "1");
            return LEGACY_PARAM_PLACEHOLDER.matcher(unifiedReplaced).replaceAll("1");
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
    }

    public record BuiltRule(
            String sql,
            String expectedText,
            QualityRuleType ruleType,
            QualityOperator operator
    ) {
    }

    public static String renderParameters(@Nullable String text, @Nullable Map<String, String> parameters) {
        return renderParameters(text, parameters, "MYSQL");
    }

    public static String renderParameters(@Nullable String text,
                                          @Nullable Map<String, String> parameters,
                                          @Nullable String dataSourceType) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String effectiveDsType = (dataSourceType == null || dataSourceType.isBlank()) ? "MYSQL" : dataSourceType;
        // Render unified ^[key] using SQL quote/comment-aware SqlParameterTemplate
        String afterUnified;
        try {
            afterUnified = SqlParameterTemplate.render(text, key -> {
                String val = parameters == null ? null : parameters.get(key);
                if (val == null) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "缺少参数「" + key + "」的值，请先在参数配置或调试参数中提供");
                }
                return SqlStringLiteral.render(effectiveDsType, val);
            });
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
        // Preserve backward compatibility for legacy ${key}
        Matcher matcher = LEGACY_PARAM_PLACEHOLDER.matcher(afterUnified);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1);
            String val = parameters == null ? null : parameters.get(key);
            if (val == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "缺少参数「" + key + "」的值，请先在参数配置或调试参数中提供");
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(val));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    public static List<String> extractParameterKeys(@Nullable QualityNodeConfig config) {
        if (config == null) {
            return List.of();
        }
        List<String> keys = new ArrayList<>();
        collectKeys(config.whereClause(), keys);
        if (config.rules() != null) {
            for (QualityRuleConfig rule : config.rules()) {
                if (rule != null && rule.isEnabled()) {
                    collectKeys(rule.customSql(), keys);
                }
            }
        }
        return keys.stream().distinct().toList();
    }

    private static void collectKeys(@Nullable String text, List<String> target) {
        if (text == null || text.isBlank()) {
            return;
        }
        try {
            target.addAll(SqlParameterTemplate.compile(text).parameterNames());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
        Matcher m = LEGACY_PARAM_PLACEHOLDER.matcher(text);
        while (m.find()) {
            target.add(m.group(1));
        }
    }

    public static BuiltRule buildRuleSql(QualityNodeConfig config,
                                         QualityRuleConfig rule,
                                         String dataSourceType,
                                         @Nullable Map<String, String> parameters) {
        QualityRuleType type = QualityRuleType.parse(rule.type());
        if (type == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的质量校验规则类型: " + rule.type());
        }

        if (type == QualityRuleType.CUSTOM_SQL) {
            String rawSql = rule.customSql();
            if (rawSql == null || rawSql.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "自定义 SQL 断言不能为空");
            }
            String renderedSql = renderParameters(rawSql, parameters, dataSourceType).trim();
            String executableSql = validateReadOnlyCustomSql(renderedSql, dataSourceType);
            QualityOperator op = requireOperator(rule.operator(), QualityOperator.EQ);
            validateThreshold(op, rule.expectedValue(), rule.expectedMin(), rule.expectedMax());
            return new BuiltRule(executableSql, formatExpected(type, op, rule), type, op);
        }

        String tableRef = buildTableRef(config.database(), config.table(), dataSourceType);
        String renderedWhere = renderParameters(config.whereClause(), parameters, dataSourceType).trim();
        String whereSuffix = "";
        if (!renderedWhere.isEmpty()) {
            validateWherePredicate(renderedWhere, dataSourceType);
            whereSuffix = " WHERE (" + renderedWhere + ")";
        }

        return switch (type) {
            case ROW_COUNT -> {
                QualityOperator op = requireOperator(rule.operator(), QualityOperator.GT);
                validateThreshold(op, rule.expectedValue(), rule.expectedMin(), rule.expectedMax());
                String sql = "SELECT COUNT(*) AS metric_val FROM " + tableRef + whereSuffix;
                yield new BuiltRule(sql, formatExpected(type, op, rule), type, op);
            }
            case UNIQUE_CHECK -> {
                List<String> cols = requireColumns(rule.columns(), "唯一性检查至少需要指定 1 个列");
                String quotedCols = cols.stream().map(c -> quoteIdentifier(c, dataSourceType)).reduce((a, b) -> a + ", " + b).orElseThrow();
                QualityOperator op = requireOperator(rule.operator(), QualityOperator.EQ);
                BigDecimal expected = rule.expectedValue() == null ? BigDecimal.ZERO : rule.expectedValue();
                QualityRuleConfig normalized = withDefaultExpected(rule, expected);
                validateThreshold(op, normalized.expectedValue(), normalized.expectedMin(), normalized.expectedMax());
                String sql = "SELECT COALESCE(SUM(cnt - 1), 0) AS metric_val FROM (SELECT COUNT(*) AS cnt FROM "
                        + tableRef + whereSuffix + " GROUP BY " + quotedCols + " HAVING COUNT(*) > 1) wb_dq_dup";
                yield new BuiltRule(sql, formatExpected(type, op, normalized), type, op);
            }
            case NULL_COUNT -> {
                String col = requireSingleColumn(rule.columns(), "空值行数检查需要指定 1 个目标列");
                String qCol = quoteIdentifier(col, dataSourceType);
                QualityOperator op = requireOperator(rule.operator(), QualityOperator.EQ);
                BigDecimal expected = rule.expectedValue() == null ? BigDecimal.ZERO : rule.expectedValue();
                QualityRuleConfig normalized = withDefaultExpected(rule, expected);
                validateThreshold(op, normalized.expectedValue(), normalized.expectedMin(), normalized.expectedMax());
                String sql = "SELECT COALESCE(SUM(CASE WHEN " + qCol + " IS NULL THEN 1 ELSE 0 END), 0) AS metric_val FROM "
                        + tableRef + whereSuffix;
                yield new BuiltRule(sql, formatExpected(type, op, normalized), type, op);
            }
            case NULL_RATE -> {
                String col = requireSingleColumn(rule.columns(), "空值率检查需要指定 1 个目标列");
                String qCol = quoteIdentifier(col, dataSourceType);
                QualityOperator op = requireOperator(rule.operator(), QualityOperator.LTE);
                validateThreshold(op, rule.expectedValue(), rule.expectedMin(), rule.expectedMax());
                String sql = "SELECT CASE WHEN COUNT(*) = 0 THEN 0 ELSE SUM(CASE WHEN " + qCol
                        + " IS NULL THEN 1 ELSE 0 END) * 100.0 / COUNT(*) END AS metric_val FROM "
                        + tableRef + whereSuffix;
                yield new BuiltRule(sql, formatExpected(type, op, rule), type, op);
            }
            case VALUE_RANGE -> {
                String col = requireSingleColumn(rule.columns(), "数值范围检查需要指定 1 个目标列");
                if (rule.expectedMin() == null && rule.expectedMax() == null) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "数值范围检查至少需要填写最小值或最大值");
                }
                if (rule.expectedMin() != null && rule.expectedMax() != null
                        && rule.expectedMin().compareTo(rule.expectedMax()) > 0) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "数值范围最小值不能大于最大值");
                }
                String qCol = quoteIdentifier(col, dataSourceType);
                List<String> outConds = new ArrayList<>();
                if (rule.expectedMin() != null) {
                    outConds.add(qCol + " < " + rule.expectedMin().toPlainString());
                }
                if (rule.expectedMax() != null) {
                    outConds.add(qCol + " > " + rule.expectedMax().toPlainString());
                }
                String outPredicate = String.join(" OR ", outConds);
                String sql = "SELECT COALESCE(SUM(CASE WHEN " + outPredicate + " THEN 1 ELSE 0 END), 0) AS metric_val FROM "
                        + tableRef + whereSuffix;
                yield new BuiltRule(sql, formatExpected(type, QualityOperator.EQ, rule), type, QualityOperator.EQ);
            }
            case CUSTOM_SQL -> throw new IllegalStateException("unreachable");
        };
    }

    public static BigDecimal extractScalarMetric(QueryResult result) {
        if (result == null || result.columns() == null || result.columns().isEmpty()) {
            throw new IllegalArgumentException("校验查询未返回任何列");
        }
        if (result.columns().size() != 1) {
            throw new IllegalArgumentException("校验 SQL 必须仅返回 1 列数值，当前返回 " + result.columns().size() + " 列");
        }
        List<Map<String, Object>> rows = result.rows();
        if (rows == null || rows.isEmpty()) {
            throw new IllegalArgumentException("校验查询未返回任何结果行");
        }
        if (rows.size() > 1) {
            throw new IllegalArgumentException("校验 SQL 必须仅返回 1 行数值，当前返回超过 1 行");
        }
        String colName = result.columns().get(0).name();
        Map<String, Object> row = rows.get(0);
        Object rawVal = row.containsKey(colName) ? row.get(colName) : (row.isEmpty() ? null : row.values().iterator().next());
        if (rawVal == null) {
            throw new IllegalArgumentException("校验查询返回 NULL，请使用 COALESCE(..., 0) 显式处理空值");
        }
        if (rawVal instanceof BigDecimal bd) {
            return bd.stripTrailingZeros();
        }
        if (rawVal instanceof Double d) {
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new IllegalArgumentException("校验查询返回非有限数值（NaN/Infinity）");
            }
            return BigDecimal.valueOf(d).stripTrailingZeros();
        }
        if (rawVal instanceof Float f) {
            if (Float.isNaN(f) || Float.isInfinite(f)) {
                throw new IllegalArgumentException("校验查询返回非有限数值（NaN/Infinity）");
            }
            return BigDecimal.valueOf(f).stripTrailingZeros();
        }
        if (rawVal instanceof Number num) {
            try {
                return new BigDecimal(num.toString()).stripTrailingZeros();
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("校验查询返回值不是有效数字: " + num);
            }
        }
        String text = rawVal.toString().trim();
        try {
            return new BigDecimal(text).stripTrailingZeros();
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("校验查询返回值不是有效数字: " + text);
        }
    }

    public static boolean evaluateCondition(BigDecimal actual,
                                            QualityRuleType type,
                                            QualityOperator operator,
                                            QualityRuleConfig rule) {
        if (type == QualityRuleType.VALUE_RANGE) {
            return actual.compareTo(BigDecimal.ZERO) == 0;
        }
        BigDecimal expected = rule.expectedValue();
        if (expected == null && (type == QualityRuleType.UNIQUE_CHECK || type == QualityRuleType.NULL_COUNT)) {
            expected = BigDecimal.ZERO;
        }
        return switch (operator) {
            case EQ -> expected != null && actual.compareTo(expected) == 0;
            case NE -> expected != null && actual.compareTo(expected) != 0;
            case GT -> expected != null && actual.compareTo(expected) > 0;
            case GTE -> expected != null && actual.compareTo(expected) >= 0;
            case LT -> expected != null && actual.compareTo(expected) < 0;
            case LTE -> expected != null && actual.compareTo(expected) <= 0;
            case BETWEEN -> rule.expectedMin() != null && rule.expectedMax() != null
                    && actual.compareTo(rule.expectedMin()) >= 0
                    && actual.compareTo(rule.expectedMax()) <= 0;
        };
    }

    public static BigDecimal normalizeDisplayNumber(BigDecimal value, QualityRuleType type) {
        if (value == null) {
            return null;
        }
        if (type == QualityRuleType.NULL_RATE) {
            return value.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
        }
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0, RoundingMode.UNNECESSARY) : stripped;
    }

    static String buildTableRef(@Nullable String database, @Nullable String table, String dataSourceType) {
        if (table == null || table.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择目标校验表");
        }
        String trimmedTable = table.trim();
        if (trimmedTable.contains(".")) {
            String[] parts = trimmedTable.split("\\.", -1);
            if (parts.length != 2) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "目标表名格式不合法: " + trimmedTable);
            }
            return quoteIdentifier(parts[0], dataSourceType) + "." + quoteIdentifier(parts[1], dataSourceType);
        }
        String qTable = quoteIdentifier(trimmedTable, dataSourceType);
        // PostgreSQL connections are already scoped to the selected database; qualifying as "db"."table"
        // would be interpreted as schema "db", so only qualify when database is used for non-PG dialects.
        if (!"POSTGRESQL".equalsIgnoreCase(dataSourceType) && database != null && !database.isBlank()) {
            return quoteIdentifier(database.trim(), dataSourceType) + "." + qTable;
        }
        return qTable;
    }

    static String validateReadOnlyCustomSql(String sql, String dataSourceType) {
        QuerySqlInspector.Inspection inspection = QuerySqlInspector.inspect(sql, dataSourceType);
        if (!inspection.singleStatement()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "自定义 SQL 断言仅允许单条只读 SELECT 语句，禁止拼接多语句");
        }
        String lead = inspection.leadingKeyword() == null ? "" : inspection.leadingKeyword().toUpperCase(Locale.ROOT);
        if (!inspection.readOnlyQuery() || (!"SELECT".equals(lead) && !"WITH".equals(lead))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "自定义 SQL 断言仅允许纯只读 SELECT / WITH 查询，已拦截高危或写操作语句");
        }
        return inspection.executableSql();
    }

    static void validateWherePredicate(String predicate, String dataSourceType) {
        String strippedLiterals = stripSqlStringLiteralsAndCheckCommentsAndParens(predicate);
        if (FORBIDDEN_WHERE_KEYWORDS.matcher(strippedLiterals).find()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "过滤条件（WHERE）禁止包含 UNION / 子查询集合或导出语法");
        }
        String probeSql = "SELECT 1 FROM wb_dq_probe WHERE (" + predicate + ")";
        QuerySqlInspector.Inspection whereInspection = QuerySqlInspector.inspect(probeSql, dataSourceType);
        if (!whereInspection.singleStatement() || !whereInspection.readOnlyQuery()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "过滤条件（WHERE）包含非法或非只读语法，已拦截");
        }
    }

    private static String stripSqlStringLiteralsAndCheckCommentsAndParens(String input) {
        StringBuilder out = new StringBuilder(input.length());
        int depth = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            char next = i + 1 < input.length() ? input.charAt(i + 1) : '\0';
            if (inSingle) {
                if (c == '\\' && next != '\0') {
                    i++;
                } else if (c == '\'' && next == '\'') {
                    i++;
                } else if (c == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                if (c == '"' && next == '"') {
                    i++;
                } else if (c == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
                out.append(' ');
                continue;
            }
            if (c == '"') {
                inDouble = true;
                out.append(' ');
                continue;
            }
            if ((c == '-' && next == '-') || (c == '/' && next == '*') || (c == '*' && next == '/') || c == '#' || c == ';') {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "过滤条件（WHERE）禁止包含注释或分号");
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth < 0) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "过滤条件（WHERE）括号不匹配");
                }
            }
            out.append(c);
        }
        if (inSingle || inDouble || depth != 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "过滤条件（WHERE）引号或括号未闭合");
        }
        return out.toString();
    }

    static String quoteIdentifier(String raw, String dataSourceType) {
        if (raw == null || raw.isBlank() || !SAFE_IDENTIFIER.matcher(raw.trim()).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "标识符不合法（仅允许字母、数字、下划线且不能以数字开头）: " + raw);
        }
        String clean = raw.trim();
        if ("POSTGRESQL".equalsIgnoreCase(dataSourceType)) {
            return "\"" + clean + "\"";
        }
        return "`" + clean + "`";
    }

    private static QualityOperator requireOperator(@Nullable String raw, QualityOperator fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        QualityOperator op = QualityOperator.parse(raw);
        if (op == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的比较运算符: " + raw);
        }
        return op;
    }

    private static void validateThreshold(QualityOperator op,
                                          @Nullable BigDecimal expected,
                                          @Nullable BigDecimal min,
                                          @Nullable BigDecimal max) {
        if (op == QualityOperator.BETWEEN) {
            if (min == null || max == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "区间比较需要同时填写最小值和最大值");
            }
            if (min.compareTo(max) > 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "期望区间最小值不能大于最大值");
            }
        } else if (expected == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写期望阈值");
        }
    }

    private static List<String> requireColumns(@Nullable List<String> cols, String message) {
        if (cols == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
        }
        List<String> valid = cols.stream()
                .filter(c -> c != null && !c.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        if (valid.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
        }
        return valid;
    }

    private static String requireSingleColumn(@Nullable List<String> cols, String message) {
        return requireColumns(cols, message).get(0);
    }

    private static QualityRuleConfig withDefaultExpected(QualityRuleConfig rule, BigDecimal fallback) {
        if (rule.expectedValue() != null) {
            return rule;
        }
        return new QualityRuleConfig(
                rule.id(), rule.name(), rule.type(), rule.columns(), rule.customSql(),
                rule.operator(), fallback, rule.expectedMin(), rule.expectedMax(),
                rule.severity(), rule.enabled()
        );
    }

    private static String formatExpected(QualityRuleType type, QualityOperator op, QualityRuleConfig rule) {
        if (type == QualityRuleType.VALUE_RANGE) {
            String range;
            if (rule.expectedMin() != null && rule.expectedMax() != null) {
                range = "[" + rule.expectedMin().toPlainString() + ", " + rule.expectedMax().toPlainString() + "]";
            } else if (rule.expectedMin() != null) {
                range = ">= " + rule.expectedMin().toPlainString();
            } else {
                range = "<= " + rule.expectedMax().toPlainString();
            }
            return "越界行数 = 0（允许区间 " + range + "）";
        }
        String unit = type == QualityRuleType.NULL_RATE ? "%" : "";
        if (op == QualityOperator.BETWEEN) {
            return "[" + rule.expectedMin().toPlainString() + unit + ", " + rule.expectedMax().toPlainString() + unit + "]";
        }
        String num = rule.expectedValue() == null ? "0" : rule.expectedValue().toPlainString();
        return op.symbol() + " " + num + unit;
    }
}
