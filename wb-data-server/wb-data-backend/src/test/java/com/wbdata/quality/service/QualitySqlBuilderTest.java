package com.wbdata.quality.service;

import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.QueryResult;
import com.wbdata.quality.dto.QualityNodeConfig;
import com.wbdata.quality.dto.QualityOperator;
import com.wbdata.quality.dto.QualityRuleConfig;
import com.wbdata.quality.dto.QualityRuleType;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QualitySqlBuilderTest {

    private static QualityNodeConfig baseConfig(String whereClause) {
        return new QualityNodeConfig(1, "dwd_db", "dwd_orders", whereClause, 60, List.of(), List.of());
    }

    @Test
    void buildsSafeSqlForBuiltInRulesAcrossDialects() {
        QualityRuleConfig rowCount = new QualityRuleConfig(
                "r1", "行数非空", "ROW_COUNT", List.of(), null, "GT", BigDecimal.ZERO, null, null, "BLOCK", true);
        QualitySqlBuilder.BuiltRule mysqlBuilt = QualitySqlBuilder.buildRuleSql(
                baseConfig("dt = '${bizdate}'"), rowCount, "MYSQL", Map.of("bizdate", "2026-12-26"));
        assertThat(mysqlBuilt.sql()).isEqualTo("SELECT COUNT(*) AS metric_val FROM `dwd_db`.`dwd_orders` WHERE (dt = '2026-12-26')");

        QualityRuleConfig uniqueRule = new QualityRuleConfig(
                "r2", "主键唯一", "UNIQUE_CHECK", List.of("order_id", "dt"), null, "EQ", BigDecimal.ZERO, null, null, "BLOCK", true);
        QualitySqlBuilder.BuiltRule pgBuilt = QualitySqlBuilder.buildRuleSql(
                baseConfig(null), uniqueRule, "POSTGRESQL", Map.of());
        // PostgreSQL connections are already scoped to database; unqualified table should NOT prefix "db".
        assertThat(pgBuilt.sql()).contains("FROM \"dwd_orders\" GROUP BY \"order_id\", \"dt\" HAVING COUNT(*) > 1");
        // Explicit schema.table in PostgreSQL quotes both parts
        QualityNodeConfig pgSchemaCfg = new QualityNodeConfig(1, "dwd_db", "analytics.dwd_orders", null, 60, List.of(), List.of());
        QualitySqlBuilder.BuiltRule pgSchemaBuilt = QualitySqlBuilder.buildRuleSql(pgSchemaCfg, uniqueRule, "POSTGRESQL", Map.of());
        assertThat(pgSchemaBuilt.sql()).contains("FROM \"analytics\".\"dwd_orders\"");

        QualityRuleConfig rangeRule = new QualityRuleConfig(
                "r3", "金额范围", "VALUE_RANGE", List.of("amount"), null, null, null, BigDecimal.ZERO, new BigDecimal("10000"), "WARN", true);
        QualitySqlBuilder.BuiltRule rangeBuilt = QualitySqlBuilder.buildRuleSql(
                baseConfig(null), rangeRule, "MYSQL", Map.of());
        assertThat(rangeBuilt.sql()).contains("`amount` < 0 OR `amount` > 10000");
        assertThat(QualitySqlBuilder.evaluateCondition(BigDecimal.ZERO, QualityRuleType.VALUE_RANGE, QualityOperator.EQ, rangeRule)).isTrue();
        assertThat(QualitySqlBuilder.evaluateCondition(BigDecimal.ONE, QualityRuleType.VALUE_RANGE, QualityOperator.EQ, rangeRule)).isFalse();
    }

    @Test
    void rejectsDangerousCustomSqlMultiStatementAndWhereInjection() {
        QualityRuleConfig dropSql = new QualityRuleConfig(
                "r1", "恶意删表", "CUSTOM_SQL", List.of(), "DROP TABLE dwd_orders", "EQ", BigDecimal.ZERO, null, null, "BLOCK", true);
        assertThatThrownBy(() -> QualitySqlBuilder.buildRuleSql(baseConfig(null), dropSql, "MYSQL", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("只读 SELECT");

        QualityRuleConfig multiStmt = new QualityRuleConfig(
                "r2", "多语句注入", "CUSTOM_SQL", List.of(), "SELECT 1; DELETE FROM dwd_orders", "EQ", BigDecimal.ONE, null, null, "BLOCK", true);
        assertThatThrownBy(() -> QualitySqlBuilder.buildRuleSql(baseConfig(null), multiStmt, "MYSQL", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("单条");

        QualityRuleConfig paramInjection = new QualityRuleConfig(
                "r3", "参数注入", "CUSTOM_SQL", List.of(), "SELECT COUNT(*) FROM dwd_orders WHERE dt = '${bizdate}'", "GT", BigDecimal.ZERO, null, null, "BLOCK", true);
        assertThatThrownBy(() -> QualitySqlBuilder.buildRuleSql(
                baseConfig(null), paramInjection, "MYSQL", Map.of("bizdate", "2026-12-26'; DROP TABLE dwd_orders; --")))
                .isInstanceOf(ResponseStatusException.class);

        QualityRuleConfig rowCount = new QualityRuleConfig(
                "r4", "where注入", "ROW_COUNT", List.of(), null, "GT", BigDecimal.ZERO, null, null, "BLOCK", true);
        assertThatThrownBy(() -> QualitySqlBuilder.buildRuleSql(
                baseConfig("1=1); DELETE FROM dwd_orders; --"), rowCount, "MYSQL", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("过滤条件");

        // Reject UNION breakout and comment injection inside WHERE clause
        assertThatThrownBy(() -> QualitySqlBuilder.buildRuleSql(
                baseConfig("1=1 UNION SELECT 0"), rowCount, "MYSQL", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("UNION");
        assertThatThrownBy(() -> QualitySqlBuilder.buildRuleSql(
                baseConfig("1=1 -- trailing comment"), rowCount, "MYSQL", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("注释");

        // Save-time static validation rejects dangerous CUSTOM_SQL and malformed JSON immediately
        assertThatThrownBy(() -> QualitySqlBuilder.validateStaticConfig(
                "{\"rules\":[{\"type\":\"CUSTOM_SQL\",\"customSql\":\"TRUNCATE TABLE dwd_orders\"}]}", "MYSQL"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("只读 SELECT");
        assertThatThrownBy(() -> QualitySqlBuilder.validateStaticConfig("{not json", "MYSQL"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("JSON");
    }

    @Test
    void enforcesSingleRowSingleNumericScalarResult() {
        ColumnMetadata cMetric = new ColumnMetadata("metric_val", "BIGINT", 20, false, "", false);
        ColumnMetadata cA = new ColumnMetadata("a", "BIGINT", 20, false, "", false);
        ColumnMetadata cB = new ColumnMetadata("b", "BIGINT", 20, false, "", false);

        QueryResult valid = new QueryResult(List.of(cMetric), List.of(Map.of("metric_val", 42)), 5L, "", false, 2);
        assertThat(QualitySqlBuilder.extractScalarMetric(valid)).isEqualByComparingTo("42");

        QueryResult multiRow = new QueryResult(List.of(cA), List.of(Map.of("a", 1), Map.of("a", 2)), 5L, "", false, 2);
        assertThatThrownBy(() -> QualitySqlBuilder.extractScalarMetric(multiRow))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("超过 1 行");

        QueryResult multiCol = new QueryResult(List.of(cA, cB), List.of(Map.of("a", 1, "b", 2)), 5L, "", false, 2);
        assertThatThrownBy(() -> QualitySqlBuilder.extractScalarMetric(multiCol))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("仅返回 1 列");

        QueryResult nonNumeric = new QueryResult(List.of(cA), List.of(Map.of("a", "hello")), 5L, "", false, 2);
        assertThatThrownBy(() -> QualitySqlBuilder.extractScalarMetric(nonNumeric))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不是有效数字");

        QueryResult nanVal = new QueryResult(List.of(cA), List.of(Map.of("a", Double.NaN)), 5L, "", false, 2);
        assertThatThrownBy(() -> QualitySqlBuilder.extractScalarMetric(nanVal))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("NaN");
    }

    @Test
    void supportsUnifiedCaretBracketPlaceholdersWithSafeQuotingAndLegacyCompatibility() {
        QualityRuleConfig rowCount = new QualityRuleConfig(
                "r1", "行数非空", "ROW_COUNT", List.of(), null, "GT", BigDecimal.ZERO, null, null, "BLOCK", true);
        QualitySqlBuilder.BuiltRule mysqlUnified = QualitySqlBuilder.buildRuleSql(
                baseConfig("dt = ^[biz_date]"), rowCount, "MYSQL", Map.of("biz_date", "2026-12-31"));
        assertThat(mysqlUnified.sql())
                .isEqualTo("SELECT COUNT(*) AS metric_val FROM `dwd_db`.`dwd_orders` WHERE (dt = '2026-12-31')");

        QualitySqlBuilder.BuiltRule ckUnified = QualitySqlBuilder.buildRuleSql(
                baseConfig("dt = ^[biz_date]"), rowCount, "CLICKHOUSE", Map.of("biz_date", "2026-12-31"));
        assertThat(ckUnified.sql())
                .isEqualTo("SELECT COUNT(*) AS metric_val FROM `dwd_db`.`dwd_orders` WHERE (dt = '2026-12-31')");

        // Injection payload in ^[biz_date] is safely encoded as a single literal expression (never breaks out of WHERE)
        QualitySqlBuilder.BuiltRule safeInjected = QualitySqlBuilder.buildRuleSql(
                baseConfig("dt = ^[biz_date]"), rowCount, "MYSQL", Map.of("biz_date", "2026-12-31'; DROP TABLE x; --"));
        assertThat(safeInjected.sql())
                .contains("CONVERT(X'")
                .doesNotContain("DROP TABLE");

        // Custom SQL supports ^[param] as well as legacy ${param}
        QualityRuleConfig customUnified = new QualityRuleConfig(
                "r2", "负值检查", "CUSTOM_SQL", List.of(),
                "SELECT COUNT(*) FROM dwd_orders WHERE dt = ^[biz_date] AND region = '${region}'",
                "EQ", BigDecimal.ZERO, null, null, "BLOCK", true);
        QualitySqlBuilder.BuiltRule customBuilt = QualitySqlBuilder.buildRuleSql(
                baseConfig(null), customUnified, "POSTGRESQL", Map.of("biz_date", "2026-12-31", "region", "CN"));
        assertThat(customBuilt.sql())
                .isEqualTo("SELECT COUNT(*) FROM dwd_orders WHERE dt = '2026-12-31' AND region = 'CN'");

        // extractParameterKeys collects both ^[...] and ${...} deduplicated
        QualityNodeConfig mixedCfg = new QualityNodeConfig(
                1, "dwd_db", "dwd_orders", "dt = ^[biz_date] AND tenant = '${tenant}'", 60,
                List.of(), List.of(customUnified));
        assertThat(QualitySqlBuilder.extractParameterKeys(mixedCfg))
                .containsExactly("biz_date", "tenant", "region");

        // Quote-aware rendering rejects ^[biz_date] accidentally wrapped in single quotes with 400
        assertThatThrownBy(() -> QualitySqlBuilder.buildRuleSql(
                baseConfig("dt = '^[biz_date]'"), rowCount, "MYSQL", Map.of("biz_date", "2026-12-31")))
                .isInstanceOf(ResponseStatusException.class);
        // Comment-aware rendering ignores ^[ignored] inside SQL block comments in custom SQL
        QualityRuleConfig commentedCustom = new QualityRuleConfig(
                "r3", "注释参数忽略", "CUSTOM_SQL", List.of(),
                "SELECT COUNT(*) FROM dwd_orders /* ^[ignored] */ WHERE dt = ^[biz_date]",
                "EQ", BigDecimal.ZERO, null, null, "BLOCK", true);
        QualitySqlBuilder.BuiltRule commentedBuilt = QualitySqlBuilder.buildRuleSql(
                baseConfig(null), commentedCustom, "MYSQL", Map.of("biz_date", "2026-12-31"));
        assertThat(commentedBuilt.sql())
                .isEqualTo("SELECT COUNT(*) FROM dwd_orders /* ^[ignored] */ WHERE dt = '2026-12-31'");

        // Save-time static validation accepts ^[param] syntax
        QualitySqlBuilder.validateStaticConfig(
                "{\"whereClause\":\"dt = ^[biz_date]\",\"rules\":[{\"type\":\"CUSTOM_SQL\",\"customSql\":\"SELECT COUNT(*) FROM dwd_orders WHERE dt = ^[biz_date]\"}]}",
                "MYSQL");
    }
}
