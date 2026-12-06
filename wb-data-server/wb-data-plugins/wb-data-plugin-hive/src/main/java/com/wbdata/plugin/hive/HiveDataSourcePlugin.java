package com.wbdata.plugin.hive;

import com.wbdata.plugin.api.AbstractJdbcDataSourcePlugin;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.DataSourceException;
import com.wbdata.plugin.api.DataSourceConnectionInfo;
import com.wbdata.plugin.api.DataSourcePluginDescriptor;
import com.wbdata.plugin.api.DialectMetadata;
import com.wbdata.plugin.api.FunctionMetadata;
import com.wbdata.plugin.api.PageResult;
import com.wbdata.plugin.api.PartitionColumnMetadata;
import com.wbdata.plugin.api.PluginFieldDescriptor;
import com.wbdata.plugin.api.TableDetail;
import com.wbdata.plugin.api.TableSummary;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class HiveDataSourcePlugin extends AbstractJdbcDataSourcePlugin {

    private static final DialectMetadata DIALECT_METADATA = new DialectMetadata(
            List.of(
                    "SELECT", "FROM", "WHERE", "AND", "OR", "NOT", "IN", "IS", "NULL", "EXISTS",
                    "BETWEEN", "LIKE", "RLIKE", "REGEXP", "DISTINCT", "AS", "JOIN", "INNER JOIN",
                    "LEFT JOIN", "RIGHT JOIN", "FULL OUTER JOIN", "CROSS JOIN", "LEFT SEMI JOIN",
                    "LEFT ANTI JOIN", "ON", "GROUP BY", "HAVING", "ORDER BY", "SORT BY",
                    "DISTRIBUTE BY", "CLUSTER BY", "ASC", "DESC", "LIMIT", "UNION", "UNION ALL",
                    "WITH", "OVER", "PARTITION BY", "WINDOW", "CASE", "WHEN", "THEN", "ELSE",
                    "END", "CAST", "INSERT OVERWRITE TABLE", "INSERT INTO TABLE", "OVERWRITE",
                    "PARTITION", "PARTITIONED BY", "CLUSTERED BY", "SORTED BY", "STORED AS",
                    "PARQUET", "ORC", "TEXTFILE", "AVRO", "ROW FORMAT DELIMITED",
                    "FIELDS TERMINATED BY", "LOCATION", "EXTERNAL", "LATERAL VIEW", "EXPLODE",
                    "POSEXPLODE", "TABLESAMPLE", "MSCK REPAIR TABLE", "SHOW PARTITIONS",
                    "SHOW CREATE TABLE", "DESCRIBE FORMATTED", "LOAD DATA", "CREATE TABLE",
                    "DROP TABLE", "ALTER TABLE", "SET", "USE", "TRUE", "FALSE"
            ),
            List.of(
                    new FunctionMetadata("COUNT", "统计行数", "COUNT(${1:*})"),
                    new FunctionMetadata("SUM", "数值求和", "SUM(${1:expr})"),
                    new FunctionMetadata("AVG", "计算平均值", "AVG(${1:expr})"),
                    new FunctionMetadata("MIN", "获取最小值", "MIN(${1:expr})"),
                    new FunctionMetadata("MAX", "获取最大值", "MAX(${1:expr})"),
                    new FunctionMetadata("COLLECT_SET", "分组去重收集为数组", "COLLECT_SET(${1:col})"),
                    new FunctionMetadata("COLLECT_LIST", "分组收集为数组", "COLLECT_LIST(${1:col})"),
                    new FunctionMetadata("PERCENTILE", "精确百分位数（整数列）", "PERCENTILE(${1:col}, ${2:0.5})"),
                    new FunctionMetadata("PERCENTILE_APPROX", "近似百分位数（数值列）", "PERCENTILE_APPROX(${1:col}, ${2:0.5})"),
                    new FunctionMetadata("ROW_NUMBER", "窗口行号", "ROW_NUMBER() OVER (${1:PARTITION BY col ORDER BY col})"),
                    new FunctionMetadata("RANK", "并列跳跃排名", "RANK() OVER (${1:PARTITION BY col ORDER BY col})"),
                    new FunctionMetadata("DENSE_RANK", "并列连续排名", "DENSE_RANK() OVER (${1:PARTITION BY col ORDER BY col})"),
                    new FunctionMetadata("LAG", "获取前 N 行的值", "LAG(${1:expr}, ${2:1}) OVER (${3:ORDER BY col})"),
                    new FunctionMetadata("LEAD", "获取后 N 行的值", "LEAD(${1:expr}, ${2:1}) OVER (${3:ORDER BY col})"),
                    new FunctionMetadata("FIRST_VALUE", "获取窗口首行值", "FIRST_VALUE(${1:expr}) OVER (${2:ORDER BY col})"),
                    new FunctionMetadata("LAST_VALUE", "获取窗口末行值", "LAST_VALUE(${1:expr}) OVER (${2:ORDER BY col})"),
                    new FunctionMetadata("NTILE", "窗口分桶编号", "NTILE(${1:4}) OVER (${2:ORDER BY col})"),
                    new FunctionMetadata("CONCAT", "拼接多个字符串", "CONCAT(${1:str1}, ${2:str2})"),
                    new FunctionMetadata("CONCAT_WS", "按分隔符拼接字符串或数组", "CONCAT_WS('${1:,}', ${2:str1}, ${3:str2})"),
                    new FunctionMetadata("SUBSTR", "截取子串", "SUBSTR(${1:str}, ${2:1}, ${3:10})"),
                    new FunctionMetadata("SUBSTRING", "截取子串", "SUBSTRING(${1:str}, ${2:1}, ${3:10})"),
                    new FunctionMetadata("SPLIT", "按正则分割字符串为数组", "SPLIT(${1:str}, '${2:,}')"),
                    new FunctionMetadata("REGEXP_EXTRACT", "正则提取指定分组", "REGEXP_EXTRACT(${1:str}, '${2:pattern}', ${3:1})"),
                    new FunctionMetadata("REGEXP_REPLACE", "正则替换字符串", "REGEXP_REPLACE(${1:str}, '${2:pattern}', '${3:replace}')"),
                    new FunctionMetadata("LENGTH", "返回字符串长度", "LENGTH(${1:str})"),
                    new FunctionMetadata("TRIM", "去除首尾空格", "TRIM(${1:str})"),
                    new FunctionMetadata("UPPER", "转换为大写", "UPPER(${1:str})"),
                    new FunctionMetadata("LOWER", "转换为小写", "LOWER(${1:str})"),
                    new FunctionMetadata("LPAD", "左侧填充字符至指定长度", "LPAD(${1:str}, ${2:len}, '${3:0}')"),
                    new FunctionMetadata("RPAD", "右侧填充字符至指定长度", "RPAD(${1:str}, ${2:len}, '${3:0}')"),
                    new FunctionMetadata("INSTR", "查找子串首次出现位置", "INSTR(${1:str}, '${2:substr}')"),
                    new FunctionMetadata("REVERSE", "反转字符串", "REVERSE(${1:str})"),
                    new FunctionMetadata("PARSE_URL", "解析 URL 指定部分", "PARSE_URL(${1:url}, '${2:HOST}')"),
                    new FunctionMetadata("GET_JSON_OBJECT", "按 JSONPath 提取字段", "GET_JSON_OBJECT(${1:json_str}, '${2:$.key}')"),
                    new FunctionMetadata("JSON_TUPLE", "一次提取多个 JSON 字段", "JSON_TUPLE(${1:json_str}, '${2:k1}', '${3:k2}')"),
                    new FunctionMetadata("CURRENT_DATE", "当前日期", "CURRENT_DATE()"),
                    new FunctionMetadata("CURRENT_TIMESTAMP", "当前时间戳", "CURRENT_TIMESTAMP()"),
                    new FunctionMetadata("FROM_UNIXTIME", "Unix 时间戳转为日期字符串", "FROM_UNIXTIME(${1:ts}, '${2:yyyy-MM-dd HH:mm:ss}')"),
                    new FunctionMetadata("UNIX_TIMESTAMP", "日期字符串转为 Unix 时间戳", "UNIX_TIMESTAMP(${1:date}, '${2:yyyy-MM-dd}')"),
                    new FunctionMetadata("TO_DATE", "提取日期部分", "TO_DATE(${1:ts})"),
                    new FunctionMetadata("DATE_FORMAT", "按格式串格式化日期", "DATE_FORMAT(${1:date}, '${2:yyyy-MM-dd}')"),
                    new FunctionMetadata("DATE_ADD", "日期加指定天数", "DATE_ADD(${1:date}, ${2:1})"),
                    new FunctionMetadata("DATE_SUB", "日期减指定天数", "DATE_SUB(${1:date}, ${2:1})"),
                    new FunctionMetadata("DATEDIFF", "计算两个日期相差天数", "DATEDIFF(${1:enddate}, ${2:startdate})"),
                    new FunctionMetadata("ADD_MONTHS", "日期加减月数", "ADD_MONTHS(${1:date}, ${2:1})"),
                    new FunctionMetadata("TRUNC", "按月或年截断日期", "TRUNC(${1:date}, '${2:MM}')"),
                    new FunctionMetadata("YEAR", "提取年份", "YEAR(${1:date})"),
                    new FunctionMetadata("MONTH", "提取月份", "MONTH(${1:date})"),
                    new FunctionMetadata("DAY", "提取当月天数", "DAY(${1:date})"),
                    new FunctionMetadata("HOUR", "提取小时", "HOUR(${1:ts})"),
                    new FunctionMetadata("WEEKOFYEAR", "提取年中第几周", "WEEKOFYEAR(${1:date})"),
                    new FunctionMetadata("IF", "条件分支判断", "IF(${1:cond}, ${2:true_val}, ${3:false_val})"),
                    new FunctionMetadata("NVL", "空值替换默认值", "NVL(${1:expr}, ${2:fallback})"),
                    new FunctionMetadata("COALESCE", "返回首个非空表达式", "COALESCE(${1:expr1}, ${2:expr2})"),
                    new FunctionMetadata("NULLIF", "相等时返回 NULL", "NULLIF(${1:expr1}, ${2:expr2})"),
                    new FunctionMetadata("SIZE", "返回数组或 Map 元素个数", "SIZE(${1:collection})"),
                    new FunctionMetadata("ARRAY_CONTAINS", "判断数组是否包含某元素", "ARRAY_CONTAINS(${1:arr}, ${2:val})"),
                    new FunctionMetadata("SORT_ARRAY", "对数组升序排序", "SORT_ARRAY(${1:arr})"),
                    new FunctionMetadata("MAP_KEYS", "返回 Map 的所有键数组", "MAP_KEYS(${1:map})"),
                    new FunctionMetadata("MAP_VALUES", "返回 Map 的所有值数组", "MAP_VALUES(${1:map})"),
                    new FunctionMetadata("NAMED_STRUCT", "构造命名结构体", "NAMED_STRUCT('${1:field}', ${2:val})"),
                    new FunctionMetadata("EXPLODE", "将数组或 Map 炸裂为多行", "EXPLODE(${1:collection})"),
                    new FunctionMetadata("POSEXPLODE", "炸裂数组并输出下标与值", "POSEXPLODE(${1:arr})"),
                    new FunctionMetadata("ROUND", "四舍五入保留小数位", "ROUND(${1:num}, ${2:2})"),
                    new FunctionMetadata("FLOOR", "向下取整", "FLOOR(${1:num})"),
                    new FunctionMetadata("CEIL", "向上取整", "CEIL(${1:num})"),
                    new FunctionMetadata("ABS", "取绝对值", "ABS(${1:num})"),
                    new FunctionMetadata("CAST", "显式类型转换", "CAST(${1:expr} AS ${2:STRING})")
            ),
            List.of(
                    "TINYINT", "SMALLINT", "INT", "BIGINT", "FLOAT", "DOUBLE", "DECIMAL",
                    "BOOLEAN", "STRING", "VARCHAR", "CHAR", "BINARY", "DATE", "TIMESTAMP",
                    "ARRAY", "MAP", "STRUCT", "UNIONTYPE"
            )
    );

    private static final DataSourcePluginDescriptor DESCRIPTOR = new DataSourcePluginDescriptor(
            "HIVE",
            "Hive",
            20,
            "当前版本通过 HiveServer2 Binary 直连，默认端口 10000。",
            true,
            List.of(
                    new PluginFieldDescriptor("host", "connection", "HiveServer2 地址", "hive-server.example.com", "text", true, null),
                    new PluginFieldDescriptor("port", "connection", "端口", "10000", "text", true, "10000"),
                    new PluginFieldDescriptor("databaseName", "connection", "默认数据库", "如：default", "text", true, "default"),
                    new PluginFieldDescriptor("metastoreUri", "connectionParams", "Hive Metastore URI", "thrift://host.docker.internal:9083", "text", false, null),
                    new PluginFieldDescriptor("username", "authentication", "用户名", "hive_user", "text", true, null),
                    new PluginFieldDescriptor("password", "authentication", "密码", "未配置密码可留空", "password", false, null)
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
        return "org.apache.hive.jdbc.HiveDriver";
    }

    @Override
    protected String prepareQuerySql(String sql) {
        if (sql == null) {
            return null;
        }
        String trimmed = sql.trim();
        while (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        return trimmed;
    }

    @Override
    protected String buildJdbcUrl(DataSourceConnectionInfo connectionInfo) {
        return String.format(
                "jdbc:hive2://%s:%s/%s",
                validateHost(connectionInfo.host()),
                validatePort(connectionInfo.port(), "10000"),
                validateDatabaseName(connectionInfo.databaseName(), "default")
        );
    }

    @Override
    public List<String> getDatabases(DataSourceConnectionInfo connectionInfo) {
        List<String> databases = new ArrayList<>();
        try (Connection connection = getConnection(connectionInfo);
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SHOW DATABASES")) {
            while (resultSet.next()) {
                databases.add(resultSet.getString(1));
            }
        } catch (Exception e) {
            throw new DataSourceException("获取 Hive 数据库列表失败", e);
        }
        return prioritizeConfiguredDatabase(databases, connectionInfo.databaseName());
    }

    @Override
    public PageResult<TableSummary> getTables(DataSourceConnectionInfo connectionInfo, String databaseName, String keyword, int page, int size) {
        validateIdentifier(databaseName);
        String resolvedDatabase = resolveDatabaseName(connectionInfo, databaseName);
        validateIdentifier(resolvedDatabase);
        List<TableSummary> allTables = new ArrayList<>();
        String normalizedKeyword = keyword == null ? null : keyword.trim().toLowerCase(Locale.ROOT);
        boolean hasKeyword = normalizedKeyword != null && !normalizedKeyword.isEmpty();

        try (Connection connection = getConnection(connectionInfo);
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SHOW TABLES IN " + quoteIdentifier(resolvedDatabase))) {
            while (resultSet.next()) {
                String tableName = resultSet.getString(1);
                if (tableName == null || tableName.isBlank()) {
                    continue;
                }
                if (hasKeyword && !tableName.toLowerCase(Locale.ROOT).contains(normalizedKeyword)) {
                    continue;
                }
                allTables.add(new TableSummary(tableName, "TABLE", ""));
            }
        } catch (Exception e) {
            throw new DataSourceException("获取 Hive 表列表失败: " + resolvedDatabase, e);
        }

        return paginate(allTables, page, size);
    }

    @Override
    public List<ColumnMetadata> getColumns(DataSourceConnectionInfo connectionInfo, String databaseName, String tableName) {
        validateIdentifier(databaseName);
        validateIdentifier(tableName);
        String resolvedDatabase = resolveDatabaseName(connectionInfo, databaseName);
        validateIdentifier(resolvedDatabase);
        List<ColumnMetadata> columns = new ArrayList<>();
        String sql = "DESCRIBE " + quoteIdentifier(resolvedDatabase) + "." + quoteIdentifier(tableName);

        try (Connection connection = getConnection(connectionInfo);
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                String columnName = trimToNull(resultSet.getString(1));
                if (columnName == null || columnName.startsWith("#")) {
                    break;
                }

                String columnType = trimToNull(resultSet.getString(2));
                String remarks = trimToNull(resultSet.getString(3));
                columns.add(new ColumnMetadata(columnName, columnType == null ? "" : columnType, 0, true, remarks == null ? "" : remarks, false));
            }
        } catch (Exception e) {
            throw new DataSourceException("获取 Hive 字段列表失败: " + resolvedDatabase + "." + tableName, e);
        }

        return columns;
    }

    @Override
    public TableDetail getTableDetail(DataSourceConnectionInfo connectionInfo, String databaseName, String tableName) {
        validateIdentifier(databaseName);
        validateIdentifier(tableName);
        String resolvedDatabase = resolveDatabaseName(connectionInfo, databaseName);
        validateIdentifier(resolvedDatabase);
        String sql = "DESCRIBE FORMATTED " + quoteIdentifier(resolvedDatabase) + "." + quoteIdentifier(tableName);
        List<List<String>> rows = new ArrayList<>();

        try (Connection connection = getConnection(connectionInfo);
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                rows.add(List.of(
                        valueOrEmpty(resultSet.getString(1)),
                        valueOrEmpty(resultSet.getString(2)),
                        valueOrEmpty(resultSet.getString(3))));
            }
        } catch (Exception e) {
            throw new DataSourceException("获取 Hive 表元数据失败: " + resolvedDatabase + "." + tableName, e);
        }

        return parseTableDetail(rows);
    }

    @Override
    public String getTableDdl(DataSourceConnectionInfo connectionInfo, String databaseName, String tableName) {
        String resolvedDatabase = resolveDatabaseName(connectionInfo, databaseName);
        String sql = "SHOW CREATE TABLE " + quoteBacktick(resolvedDatabase) + "." + quoteBacktick(tableName);
        List<String> lines = new ArrayList<>();

        try (Connection connection = getConnection(connectionInfo);
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                String line = resultSet.getString(1);
                if (line != null) {
                    lines.add(line);
                }
            }
            return String.join("\n", lines);
        } catch (DataSourceException e) {
            throw e;
        } catch (Exception e) {
            throw new DataSourceException("获取 Hive 建表语句失败: " + resolvedDatabase + "." + tableName, e);
        }
    }

    static TableDetail parseTableDetail(List<List<String>> rows) {
        List<ColumnMetadata> columns = new ArrayList<>();
        List<PartitionColumnMetadata> partitionColumns = new ArrayList<>();
        boolean inPartitionSection = false;
        boolean partitioned = false;

        for (List<String> row : rows) {
            String name = trimToNull(rowValue(row, 0));
            if (name == null) {
                continue;
            }
            if ("# Partition Information".equalsIgnoreCase(name)) {
                inPartitionSection = true;
                partitioned = true;
                continue;
            }
            if (name.startsWith("#")) {
                if (name.toLowerCase(Locale.ROOT).contains("detailed table information")) {
                    break;
                }
                continue;
            }

            String type = valueOrEmpty(trimToNull(rowValue(row, 1)));
            String remarks = valueOrEmpty(trimToNull(rowValue(row, 2)));
            if (inPartitionSection) {
                partitionColumns.add(new PartitionColumnMetadata(name, type, remarks));
            } else {
                columns.add(new ColumnMetadata(name, type, 0, true, remarks, false));
            }
        }

        return new TableDetail(columns, partitionColumns, partitioned);
    }

    private String resolveDatabaseName(DataSourceConnectionInfo connectionInfo, String databaseName) {
        return defaultDatabase(
                databaseName == null || databaseName.isBlank() ? connectionInfo.databaseName() : databaseName,
                "default"
        );
    }

    private String quoteIdentifier(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String rowValue(List<String> row, int index) {
        return row.size() > index ? row.get(index) : null;
    }

    private static String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }
}
