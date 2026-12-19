package com.wbdata.plugin.postgresql;

import com.wbdata.plugin.api.AbstractJdbcDataSourcePlugin;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.DataSourceConnectionInfo;
import com.wbdata.plugin.api.DataSourceException;
import com.wbdata.plugin.api.DataSourcePluginDescriptor;
import com.wbdata.plugin.api.DialectMetadata;
import com.wbdata.plugin.api.FunctionMetadata;
import com.wbdata.plugin.api.PageResult;
import com.wbdata.plugin.api.PluginFieldDescriptor;
import com.wbdata.plugin.api.TableSummary;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class PostgreSqlDataSourcePlugin extends AbstractJdbcDataSourcePlugin {

    private static final DialectMetadata DIALECT_METADATA = new DialectMetadata(
            List.of(
                    "SELECT", "FROM", "WHERE", "AND", "OR", "NOT", "IN", "IS", "NULL", "EXISTS",
                    "BETWEEN", "LIKE", "ILIKE", "SIMILAR TO", "DISTINCT", "DISTINCT ON", "AS",
                    "JOIN", "INNER JOIN", "LEFT JOIN", "RIGHT JOIN", "FULL OUTER JOIN", "CROSS JOIN",
                    "LATERAL", "ON", "USING", "GROUP BY", "HAVING", "ORDER BY", "ASC", "DESC",
                    "NULLS FIRST", "NULLS LAST", "LIMIT", "OFFSET", "FETCH FIRST", "FILTER",
                    "UNION", "UNION ALL", "INTERSECT", "EXCEPT", "WITH", "RECURSIVE", "MATERIALIZED",
                    "OVER", "PARTITION BY", "WINDOW", "CASE", "WHEN", "THEN", "ELSE", "END", "CAST",
                    "INSERT INTO", "VALUES", "ON CONFLICT", "DO NOTHING", "DO UPDATE", "RETURNING",
                    "UPDATE", "SET", "DELETE", "TRUNCATE", "CREATE TABLE", "DROP TABLE", "ALTER TABLE",
                    "SCHEMA", "SEQUENCE", "VIEW", "EXPLAIN", "EXPLAIN ANALYZE", "TRUE", "FALSE"
            ),
            List.of(
                    new FunctionMetadata("COUNT", "统计行数", "COUNT(${1:*})"),
                    new FunctionMetadata("SUM", "数值求和", "SUM(${1:expr})"),
                    new FunctionMetadata("AVG", "计算平均值", "AVG(${1:expr})"),
                    new FunctionMetadata("MIN", "获取最小值", "MIN(${1:expr})"),
                    new FunctionMetadata("MAX", "获取最大值", "MAX(${1:expr})"),
                    new FunctionMetadata("STRING_AGG", "分组拼接字符串", "STRING_AGG(${1:expr}, '${2:,}')"),
                    new FunctionMetadata("ARRAY_AGG", "分组聚合为数组", "ARRAY_AGG(${1:expr})"),
                    new FunctionMetadata("JSONB_AGG", "分组聚合为 JSONB 数组", "JSONB_AGG(${1:expr})"),
                    new FunctionMetadata("BOOL_AND", "组内布尔全为真", "BOOL_AND(${1:expr})"),
                    new FunctionMetadata("BOOL_OR", "组内布尔任一为真", "BOOL_OR(${1:expr})"),
                    new FunctionMetadata("PERCENTILE_CONT", "连续百分位数", "PERCENTILE_CONT(${1:0.5}) WITHIN GROUP (ORDER BY ${2:col})"),
                    new FunctionMetadata("ROW_NUMBER", "窗口行号", "ROW_NUMBER() OVER (${1:PARTITION BY col ORDER BY col})"),
                    new FunctionMetadata("RANK", "并列跳跃排名", "RANK() OVER (${1:PARTITION BY col ORDER BY col})"),
                    new FunctionMetadata("DENSE_RANK", "并列连续排名", "DENSE_RANK() OVER (${1:PARTITION BY col ORDER BY col})"),
                    new FunctionMetadata("LAG", "获取前 N 行的值", "LAG(${1:expr}, ${2:1}) OVER (${3:ORDER BY col})"),
                    new FunctionMetadata("LEAD", "获取后 N 行的值", "LEAD(${1:expr}, ${2:1}) OVER (${3:ORDER BY col})"),
                    new FunctionMetadata("FIRST_VALUE", "获取窗口首行值", "FIRST_VALUE(${1:expr}) OVER (${2:ORDER BY col})"),
                    new FunctionMetadata("LAST_VALUE", "获取窗口末行值", "LAST_VALUE(${1:expr}) OVER (${2:ORDER BY col})"),
                    new FunctionMetadata("NTILE", "窗口分桶编号", "NTILE(${1:4}) OVER (${2:ORDER BY col})"),
                    new FunctionMetadata("CONCAT", "拼接多个字符串", "CONCAT(${1:str1}, ${2:str2})"),
                    new FunctionMetadata("CONCAT_WS", "按分隔符拼接字符串", "CONCAT_WS('${1:,}', ${2:str1}, ${3:str2})"),
                    new FunctionMetadata("SUBSTRING", "截取子串", "SUBSTRING(${1:str} FROM ${2:1} FOR ${3:10})"),
                    new FunctionMetadata("SPLIT_PART", "按分隔符提取第 N 段", "SPLIT_PART(${1:str}, '${2:,}', ${3:1})"),
                    new FunctionMetadata("REGEXP_REPLACE", "正则替换字符串", "REGEXP_REPLACE(${1:str}, '${2:pattern}', '${3:replace}', '${4:g}')"),
                    new FunctionMetadata("REGEXP_MATCHES", "正则提取匹配数组", "REGEXP_MATCHES(${1:str}, '${2:pattern}')"),
                    new FunctionMetadata("LENGTH", "返回字符长度", "LENGTH(${1:str})"),
                    new FunctionMetadata("TRIM", "去除首尾空白或指定字符", "TRIM(${1:str})"),
                    new FunctionMetadata("REPLACE", "替换字符串内容", "REPLACE(${1:str}, '${2:from}', '${3:to}')"),
                    new FunctionMetadata("UPPER", "转换为大写", "UPPER(${1:str})"),
                    new FunctionMetadata("LOWER", "转换为小写", "LOWER(${1:str})"),
                    new FunctionMetadata("LEFT", "从左侧截取字符", "LEFT(${1:str}, ${2:len})"),
                    new FunctionMetadata("RIGHT", "从右侧截取字符", "RIGHT(${1:str}, ${2:len})"),
                    new FunctionMetadata("LPAD", "左侧填充字符至指定长度", "LPAD(${1:str}, ${2:len}, '${3:0}')"),
                    new FunctionMetadata("RPAD", "右侧填充字符至指定长度", "RPAD(${1:str}, ${2:len}, '${3:0}')"),
                    new FunctionMetadata("POSITION", "查找子串首次出现位置", "POSITION('${1:substr}' IN ${2:str})"),
                    new FunctionMetadata("NOW", "当前事务时间戳", "NOW()"),
                    new FunctionMetadata("CURRENT_DATE", "当前日期", "CURRENT_DATE"),
                    new FunctionMetadata("CURRENT_TIMESTAMP", "当前时间戳", "CURRENT_TIMESTAMP"),
                    new FunctionMetadata("DATE_TRUNC", "按精度截断时间戳", "DATE_TRUNC('${1:day}', ${2:ts})"),
                    new FunctionMetadata("DATE_PART", "提取日期时间字段", "DATE_PART('${1:day}', ${2:ts})"),
                    new FunctionMetadata("EXTRACT", "提取日期时间字段", "EXTRACT(${1:DAY} FROM ${2:ts})"),
                    new FunctionMetadata("TO_CHAR", "按格式串转字符串", "TO_CHAR(${1:expr}, '${2:YYYY-MM-DD}')"),
                    new FunctionMetadata("TO_DATE", "按格式串解析日期", "TO_DATE(${1:str}, '${2:YYYY-MM-DD}')"),
                    new FunctionMetadata("TO_TIMESTAMP", "按格式串解析时间戳", "TO_TIMESTAMP(${1:str}, '${2:YYYY-MM-DD HH24:MI:SS}')"),
                    new FunctionMetadata("AGE", "计算时间间隔", "AGE(${1:ts1}, ${2:ts2})"),
                    new FunctionMetadata("COALESCE", "返回首个非空表达式", "COALESCE(${1:expr1}, ${2:expr2})"),
                    new FunctionMetadata("NULLIF", "相等时返回 NULL", "NULLIF(${1:expr1}, ${2:expr2})"),
                    new FunctionMetadata("GREATEST", "返回多个参数最大值", "GREATEST(${1:expr1}, ${2:expr2})"),
                    new FunctionMetadata("LEAST", "返回多个参数最小值", "LEAST(${1:expr1}, ${2:expr2})"),
                    new FunctionMetadata("ROUND", "四舍五入保留小数位", "ROUND(${1:num}, ${2:2})"),
                    new FunctionMetadata("FLOOR", "向下取整", "FLOOR(${1:num})"),
                    new FunctionMetadata("CEIL", "向上取整", "CEIL(${1:num})"),
                    new FunctionMetadata("ABS", "取绝对值", "ABS(${1:num})"),
                    new FunctionMetadata("CAST", "显式类型转换", "CAST(${1:expr} AS ${2:TEXT})"),
                    new FunctionMetadata("JSONB_EXTRACT_PATH_TEXT", "按路径提取 JSONB 文本", "JSONB_EXTRACT_PATH_TEXT(${1:doc}, '${2:key}')"),
                    new FunctionMetadata("JSONB_BUILD_OBJECT", "构造 JSONB 对象", "JSONB_BUILD_OBJECT('${1:key}', ${2:val})"),
                    new FunctionMetadata("JSONB_ARRAY_ELEMENTS", "展开 JSONB 数组为多行", "JSONB_ARRAY_ELEMENTS(${1:doc})"),
                    new FunctionMetadata("UNNEST", "展开数组为多行", "UNNEST(${1:arr})"),
                    new FunctionMetadata("ARRAY_LENGTH", "返回数组指定维度长度", "ARRAY_LENGTH(${1:arr}, ${2:1})"),
                    new FunctionMetadata("GENERATE_SERIES", "生成等差序列", "GENERATE_SERIES(${1:1}, ${2:10})")
            ),
            List.of(
                    "SMALLINT", "INTEGER", "BIGINT", "NUMERIC", "DECIMAL", "REAL", "DOUBLE PRECISION",
                    "SMALLSERIAL", "SERIAL", "BIGSERIAL", "BOOLEAN", "CHAR", "VARCHAR", "TEXT",
                    "BYTEA", "DATE", "TIME", "TIMESTAMP", "TIMESTAMPTZ", "INTERVAL", "UUID",
                    "JSON", "JSONB", "INET", "CIDR", "ARRAY"
            )
    );

    private static final String DEFAULT_DATABASE = "postgres";
    private static final String DEFAULT_SCHEMA = "public";
    private static final String PG_DATABASES_SQL =
            "SELECT datname FROM pg_database WHERE datistemplate = false ORDER BY datname";

    private static final Set<String> ALLOWED_JDBC_PARAMS = Set.of(
            "ssl",
            "sslmode",
            "channelbinding",
            "currentschema",
            "connecttimeout",
            "sockettimeout",
            "logintimeout",
            "tcpkeepalive",
            "applicationname",
            "preparethreshold",
            "rewritebatchedinserts",
            "stringtype"
    );

    private static final DataSourcePluginDescriptor DESCRIPTOR = new DataSourcePluginDescriptor(
            "POSTGRESQL",
            "PostgreSQL",
            40,
            "适合事务型 PostgreSQL 实例，默认端口 5432。",
            true,
            List.of(
                    new PluginFieldDescriptor("host", "connection", "主机名 / IP 地址", "127.0.0.1", "text", true, null),
                    new PluginFieldDescriptor("port", "connection", "端口", "5432", "text", true, "5432"),
                    new PluginFieldDescriptor("databaseName", "connection", "默认数据库", "如：postgres", "text", true, null),
                    new PluginFieldDescriptor("jdbcParams", "connectionParams", "JDBC 连接参数", "如：sslmode=require&channelBinding=require", "text", false, null),
                    new PluginFieldDescriptor("username", "authentication", "用户名", "postgres", "text", true, null),
                    new PluginFieldDescriptor("password", "authentication", "密码", "请输入数据库密码", "password", false, null)
            )
    );

    @Override
    public DataSourcePluginDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public DialectMetadata getDialectMetadata() {
        return DIALECT_METADATA;
    }

    @Override
    protected String driverClassName() {
        return "org.postgresql.Driver";
    }

    @Override
    protected boolean requiresAutoCommitDisabledForStreaming() {
        return true;
    }

    @Override
    protected void configureStreamingStatement(Statement statement) throws SQLException {
        statement.setFetchSize(1000);
    }

    @Override
    protected String buildJdbcUrl(DataSourceConnectionInfo connectionInfo) {
        String jdbcParams = validateAndNormalizeJdbcParams(
                connectionParam(connectionInfo.connectionParams(), "jdbcParams"),
                ALLOWED_JDBC_PARAMS
        );
        String suffix = jdbcParams == null ? "" : "?" + jdbcParams;
        return String.format(
                "jdbc:postgresql://%s:%s/%s%s",
                validateHost(connectionInfo.host()),
                validatePort(connectionInfo.port(), "5432"),
                validateDatabaseName(connectionInfo.databaseName(), DEFAULT_DATABASE),
                suffix
        );
    }

    @Override
    public List<String> getDatabases(DataSourceConnectionInfo connectionInfo) {
        List<String> databases = new ArrayList<>();
        try (Connection connection = getConnection(connectionInfo);
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(PG_DATABASES_SQL)) {
            while (rs.next()) {
                databases.add(rs.getString(1));
            }
            return prioritizeConfiguredDatabase(databases, connectionInfo.databaseName());
        } catch (Exception ignored) {
            return super.getDatabases(connectionInfo);
        }
    }

    @Override
    public List<TableSummary> listAllTables(DataSourceConnectionInfo connectionInfo, String databaseName) {
        DataSourceConnectionInfo scopedInfo = withDatabase(connectionInfo, databaseName);
        String targetDb = defaultDatabase(scopedInfo.databaseName(), DEFAULT_DATABASE);
        String defaultSchema = resolveDefaultSchema(scopedInfo);

        List<TableSummary> allTables = new ArrayList<>();
        try (Connection connection = getConnection(scopedInfo)) {
            DatabaseMetaData metaData = connection.getMetaData();
            try (ResultSet rs = metaData.getTables(targetDb, null, "%", new String[]{"TABLE", "VIEW"})) {
                while (rs.next()) {
                    String schema = rs.getString("TABLE_SCHEM");
                    if (isSystemSchema(schema)) {
                        continue;
                    }
                    String rawTable = rs.getString("TABLE_NAME");
                    if (rawTable == null || rawTable.isBlank()) {
                        continue;
                    }
                    String displayName = (schema == null || schema.isBlank() || schema.equalsIgnoreCase(defaultSchema))
                            ? rawTable
                            : schema + "." + rawTable;
                    allTables.add(new TableSummary(displayName, rs.getString("TABLE_TYPE"), rs.getString("REMARKS")));
                }
            }
        } catch (Exception e) {
            throw new DataSourceException("获取表列表失败: " + targetDb, e);
        }

        return allTables;
    }

    @Override
    public PageResult<TableSummary> getTables(DataSourceConnectionInfo connectionInfo,
                                              String databaseName,
                                              String keyword,
                                              int page,
                                              int size) {
        return filterAndPaginateTables(listAllTables(connectionInfo, databaseName), keyword, page, size);
    }

    @Override
    public List<ColumnMetadata> getColumns(DataSourceConnectionInfo connectionInfo,
                                           String databaseName,
                                           String tableName) {
        DataSourceConnectionInfo scopedInfo = withDatabase(connectionInfo, databaseName);
        String targetDb = defaultDatabase(scopedInfo.databaseName(), DEFAULT_DATABASE);
        String defaultSchema = resolveDefaultSchema(scopedInfo);

        int dotIndex = tableName == null ? -1 : tableName.indexOf('.');
        boolean explicitSchema = dotIndex > 0 && dotIndex < tableName.length() - 1;
        String schemaPattern = explicitSchema ? tableName.substring(0, dotIndex) : defaultSchema;
        String bareTableName = explicitSchema ? tableName.substring(dotIndex + 1) : tableName;

        try (Connection connection = getConnection(scopedInfo)) {
            DatabaseMetaData metaData = connection.getMetaData();
            List<ColumnMetadata> columns = readColumns(metaData, targetDb, schemaPattern, bareTableName, false);
            if (columns.isEmpty() && !explicitSchema) {
                columns = readColumns(metaData, targetDb, null, bareTableName, true);
            }
            return columns;
        } catch (Exception e) {
            throw new DataSourceException("获取字段列表失败: " + targetDb + "." + tableName, e);
        }
    }

    @Override
    public String getTableDdl(DataSourceConnectionInfo connectionInfo, String databaseName, String tableName) {
        DataSourceConnectionInfo scopedInfo = withDatabase(connectionInfo, databaseName);
        String targetDb = defaultDatabase(scopedInfo.databaseName(), DEFAULT_DATABASE);
        String defaultSchema = resolveDefaultSchema(scopedInfo);

        int dotIndex = tableName == null ? -1 : tableName.indexOf('.');
        boolean explicitSchema = dotIndex > 0 && dotIndex < tableName.length() - 1;
        String schemaName = explicitSchema ? tableName.substring(0, dotIndex).trim() : defaultSchema;
        String bareTableName = explicitSchema ? tableName.substring(dotIndex + 1).trim() : (tableName == null ? "" : tableName.trim());
        validateIdentifier(schemaName);
        validateIdentifier(bareTableName);
        if (bareTableName.isEmpty()) {
            throw new DataSourceException("表名不能为空");
        }

        String relSql = """
                SELECT c.oid, c.relkind, pg_catalog.obj_description(c.oid, 'pg_class') AS table_comment
                FROM pg_catalog.pg_class c
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = ? AND c.relname = ? AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
                LIMIT 1
                """;
        String colsSql = """
                SELECT a.attname,
                       pg_catalog.format_type(a.atttypid, a.atttypmod) AS data_type,
                       a.attnotnull,
                       pg_catalog.pg_get_expr(d.adbin, d.adrelid) AS default_expr,
                       pg_catalog.col_description(a.attrelid, a.attnum) AS col_comment
                FROM pg_catalog.pg_attribute a
                LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
                WHERE a.attrelid = ? AND a.attnum > 0 AND NOT a.attisdropped
                ORDER BY a.attnum
                """;
        String pkSql = """
                SELECT a.attname
                FROM pg_catalog.pg_constraint con
                JOIN pg_catalog.pg_attribute a ON a.attrelid = con.conrelid AND a.attnum = ANY(con.conkey)
                WHERE con.conrelid = ? AND con.contype = 'p'
                ORDER BY array_position(con.conkey, a.attnum)
                """;

        try (Connection connection = getConnection(scopedInfo);
             PreparedStatement relStmt = connection.prepareStatement(relSql)) {
            relStmt.setString(1, schemaName);
            relStmt.setString(2, bareTableName);
            try (ResultSet relRs = relStmt.executeQuery()) {
                if (!relRs.next()) {
                    return super.getTableDdl(connectionInfo, databaseName, tableName);
                }
                long oid = relRs.getLong("oid");
                String relKind = relRs.getString("relkind");
                String tableComment = relRs.getString("table_comment");
                String qualified = quoteDouble(schemaName) + "." + quoteDouble(bareTableName);

                if ("v".equals(relKind) || "m".equals(relKind)) {
                    try (PreparedStatement viewStmt = connection.prepareStatement("SELECT pg_catalog.pg_get_viewdef(?, true)")) {
                        viewStmt.setLong(1, oid);
                        try (ResultSet viewRs = viewStmt.executeQuery()) {
                            if (viewRs.next()) {
                                String viewDef = emptyIfNull(viewRs.getString(1)).trim();
                                String prefix = "m".equals(relKind) ? "CREATE MATERIALIZED VIEW " : "CREATE VIEW ";
                                return prefix + qualified + " AS\n" + (viewDef.endsWith(";") ? viewDef : viewDef + ";");
                            }
                        }
                    }
                    return super.getTableDdl(connectionInfo, databaseName, tableName);
                }

                List<String> columnDefs = new ArrayList<>();
                List<String> commentStatements = new ArrayList<>();
                if (tableComment != null && !tableComment.isBlank()) {
                    commentStatements.add("COMMENT ON TABLE " + qualified + " IS " + quoteSingleLiteral(tableComment) + ";");
                }
                try (PreparedStatement colStmt = connection.prepareStatement(colsSql)) {
                    colStmt.setLong(1, oid);
                    try (ResultSet colRs = colStmt.executeQuery()) {
                        while (colRs.next()) {
                            String colName = colRs.getString("attname");
                            String dataType = colRs.getString("data_type");
                            boolean notNull = colRs.getBoolean("attnotnull");
                            String defaultExpr = colRs.getString("default_expr");
                            String colComment = colRs.getString("col_comment");

                            StringBuilder colDef = new StringBuilder("  ")
                                    .append(quoteDouble(colName))
                                    .append(' ')
                                    .append(dataType);
                            if (defaultExpr != null && !defaultExpr.isBlank()) {
                                colDef.append(" DEFAULT ").append(defaultExpr);
                            }
                            if (notNull) {
                                colDef.append(" NOT NULL");
                            }
                            columnDefs.add(colDef.toString());
                            if (colComment != null && !colComment.isBlank()) {
                                commentStatements.add("COMMENT ON COLUMN " + qualified + "." + quoteDouble(colName)
                                        + " IS " + quoteSingleLiteral(colComment) + ";");
                            }
                        }
                    }
                }

                if (columnDefs.isEmpty()) {
                    return super.getTableDdl(connectionInfo, databaseName, tableName);
                }

                List<String> pkCols = new ArrayList<>();
                try (PreparedStatement pkStmt = connection.prepareStatement(pkSql)) {
                    pkStmt.setLong(1, oid);
                    try (ResultSet pkRs = pkStmt.executeQuery()) {
                        while (pkRs.next()) {
                            pkCols.add(quoteDouble(pkRs.getString("attname")));
                        }
                    }
                }
                if (!pkCols.isEmpty()) {
                    columnDefs.add("  PRIMARY KEY (" + String.join(", ", pkCols) + ")");
                }

                StringBuilder ddl = new StringBuilder()
                        .append("CREATE TABLE ").append(qualified).append(" (\n")
                        .append(String.join(",\n", columnDefs))
                        .append("\n);");
                if (!commentStatements.isEmpty()) {
                    ddl.append('\n').append(String.join("\n", commentStatements));
                }
                return ddl.toString();
            }
        } catch (DataSourceException e) {
            throw e;
        } catch (Exception e) {
            throw new DataSourceException("获取 PostgreSQL 建表语句失败: " + targetDb + "." + tableName, e);
        }
    }

    private static String quoteDouble(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    private static String quoteSingleLiteral(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    private List<ColumnMetadata> readColumns(DatabaseMetaData metaData,
                                             String catalog,
                                             String schemaPattern,
                                             String tableName,
                                             boolean excludeSystemSchemas) throws Exception {
        Set<String> primaryKeys = new HashSet<>();
        try (ResultSet pkRs = metaData.getPrimaryKeys(catalog, schemaPattern, tableName)) {
            while (pkRs.next()) {
                if (excludeSystemSchemas && isSystemSchema(readColumnQuietly(pkRs, "TABLE_SCHEM"))) {
                    continue;
                }
                primaryKeys.add(pkRs.getString("COLUMN_NAME"));
            }
        } catch (Exception ignored) {
            // 某些驱动或权限场景不支持 getPrimaryKeys，降级为全部非主键
        }

        List<ColumnMetadata> columns = new ArrayList<>();
        String escapedSchema = schemaPattern != null ? escapeMetadataLikePattern(metaData, schemaPattern) : null;
        String escapedTable = escapeMetadataLikePattern(metaData, tableName);
        try (ResultSet colRs = metaData.getColumns(catalog, escapedSchema, escapedTable, "%")) {
            while (colRs.next()) {
                if (excludeSystemSchemas && isSystemSchema(readColumnQuietly(colRs, "TABLE_SCHEM"))) {
                    continue;
                }
                String matchedTableName = readColumnQuietly(colRs, "TABLE_NAME");
                if (matchedTableName != null && tableName != null && !matchedTableName.equalsIgnoreCase(tableName)) {
                    continue;
                }
                String columnName = colRs.getString("COLUMN_NAME");
                columns.add(new ColumnMetadata(
                        columnName,
                        colRs.getString("TYPE_NAME"),
                        colRs.getInt("COLUMN_SIZE"),
                        colRs.getInt("NULLABLE") == DatabaseMetaData.columnNullable,
                        colRs.getString("REMARKS"),
                        primaryKeys.contains(columnName)));
            }
        }
        return columns;
    }

    private static String readColumnQuietly(ResultSet rs, String columnLabel) {
        try {
            return rs.getString(columnLabel);
        } catch (Exception ignored) {
            return null;
        }
    }

    private DataSourceConnectionInfo withDatabase(DataSourceConnectionInfo info, String databaseName) {
        if (databaseName == null || databaseName.isBlank()) {
            return info;
        }
        String trimmed = databaseName.trim();
        if (trimmed.equals(info.databaseName())) {
            return info;
        }
        return new DataSourceConnectionInfo(
                info.dataSourceId(),
                info.type(),
                info.host(),
                info.port(),
                trimmed,
                info.username(),
                info.password(),
                info.connectionParams());
    }

    private static boolean isSystemSchema(String schema) {
        if (schema == null || schema.isBlank()) {
            return false;
        }
        String lower = schema.trim().toLowerCase(Locale.ROOT);
        return "pg_catalog".equals(lower)
                || "information_schema".equals(lower)
                || "pg_toast".equals(lower)
                || lower.startsWith("pg_temp_")
                || lower.startsWith("pg_toast_temp_");
    }

    private String resolveDefaultSchema(DataSourceConnectionInfo info) {
        String rawParams = connectionParam(info.connectionParams(), "jdbcParams");
        if (rawParams == null) {
            return DEFAULT_SCHEMA;
        }
        for (String part : rawParams.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && "currentschema".equalsIgnoreCase(part.substring(0, eq).trim())) {
                String value = part.substring(eq + 1).trim();
                for (String candidate : value.split(",")) {
                    String trimmed = candidate.trim();
                    if (!trimmed.isEmpty()) {
                        return trimmed;
                    }
                }
            }
        }
        return DEFAULT_SCHEMA;
    }
}
