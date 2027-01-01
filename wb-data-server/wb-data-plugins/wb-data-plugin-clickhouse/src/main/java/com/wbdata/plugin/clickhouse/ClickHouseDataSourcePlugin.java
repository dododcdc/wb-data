package com.wbdata.plugin.clickhouse;

import com.wbdata.plugin.api.AbstractJdbcDataSourcePlugin;
import com.wbdata.plugin.api.DataSourceConnectionInfo;
import com.wbdata.plugin.api.DataSourceException;
import com.wbdata.plugin.api.DataSourcePluginDescriptor;
import com.wbdata.plugin.api.DialectMetadata;
import com.wbdata.plugin.api.FunctionMetadata;
import com.wbdata.plugin.api.PluginFieldDescriptor;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class ClickHouseDataSourcePlugin extends AbstractJdbcDataSourcePlugin {

    private static final Logger LOG = Logger.getLogger(ClickHouseDataSourcePlugin.class.getName());

    private static final DialectMetadata DIALECT_METADATA = new DialectMetadata(
            List.of(
                    "SELECT", "FROM", "PREWHERE", "WHERE", "AND", "OR", "NOT", "IN", "GLOBAL IN",
                    "IS", "NULL", "EXISTS", "BETWEEN", "LIKE", "ILIKE", "DISTINCT", "AS", "FINAL",
                    "SAMPLE", "JOIN", "INNER JOIN", "LEFT JOIN", "RIGHT JOIN", "FULL OUTER JOIN",
                    "CROSS JOIN", "GLOBAL JOIN", "ANY LEFT JOIN", "ALL INNER JOIN", "ASOF JOIN",
                    "ANTI JOIN", "SEMI JOIN", "ARRAY JOIN", "LEFT ARRAY JOIN", "ON", "USING",
                    "GROUP BY", "WITH TOTALS", "HAVING", "QUALIFY", "ORDER BY", "ASC", "DESC",
                    "WITH FILL", "LIMIT", "LIMIT BY", "OFFSET", "UNION", "UNION ALL", "WITH",
                    "OVER", "PARTITION BY", "WINDOW", "FORMAT", "SETTINGS", "ENGINE", "MergeTree",
                    "ReplacingMergeTree", "SummingMergeTree", "AggregatingMergeTree",
                    "CollapsingMergeTree", "ReplicatedMergeTree", "Distributed", "PRIMARY KEY",
                    "TTL", "MATERIALIZED VIEW", "OPTIMIZE TABLE", "CREATE TABLE", "DROP TABLE",
                    "ALTER TABLE", "SHOW TABLES", "SHOW CREATE TABLE", "DESCRIBE TABLE", "EXPLAIN",
                    "CASE", "WHEN", "THEN", "ELSE", "END", "CAST", "TRUE", "FALSE"
            ),
            List.of(
                    new FunctionMetadata("count", "统计行数", "count(${1:*})"),
                    new FunctionMetadata("countIf", "按条件统计行数", "countIf(${1:cond})"),
                    new FunctionMetadata("uniq", "近似去重计数", "uniq(${1:expr})"),
                    new FunctionMetadata("uniqExact", "精确去重计数", "uniqExact(${1:expr})"),
                    new FunctionMetadata("uniqCombined", "HyperLogLog 组合去重计数", "uniqCombined(${1:expr})"),
                    new FunctionMetadata("sum", "数值求和", "sum(${1:expr})"),
                    new FunctionMetadata("sumIf", "按条件求和", "sumIf(${1:expr}, ${2:cond})"),
                    new FunctionMetadata("avg", "计算平均值", "avg(${1:expr})"),
                    new FunctionMetadata("min", "获取最小值", "min(${1:expr})"),
                    new FunctionMetadata("max", "获取最大值", "max(${1:expr})"),
                    new FunctionMetadata("argMin", "返回最小值对应的 arg", "argMin(${1:arg}, ${2:val})"),
                    new FunctionMetadata("argMax", "返回最大值对应的 arg", "argMax(${1:arg}, ${2:val})"),
                    new FunctionMetadata("groupArray", "分组聚合为数组", "groupArray(${1:expr})"),
                    new FunctionMetadata("groupUniqArray", "分组去重聚合为数组", "groupUniqArray(${1:expr})"),
                    new FunctionMetadata("quantile", "近似分位数", "quantile(${1:0.5})(${2:expr})"),
                    new FunctionMetadata("quantileExact", "精确分位数", "quantileExact(${1:0.5})(${2:expr})"),
                    new FunctionMetadata("topK", "近似 Top-K 频次数组", "topK(${1:10})(${2:expr})"),
                    new FunctionMetadata("any", "返回首个遇到的值", "any(${1:expr})"),
                    new FunctionMetadata("anyLast", "返回最后遇到的值", "anyLast(${1:expr})"),
                    new FunctionMetadata("row_number", "窗口行号", "row_number() OVER (${1:PARTITION BY col ORDER BY col})"),
                    new FunctionMetadata("rank", "并列跳跃排名", "rank() OVER (${1:PARTITION BY col ORDER BY col})"),
                    new FunctionMetadata("dense_rank", "并列连续排名", "dense_rank() OVER (${1:PARTITION BY col ORDER BY col})"),
                    new FunctionMetadata("lagInFrame", "窗口前 N 行的值", "lagInFrame(${1:expr}, ${2:1}) OVER (${3:ORDER BY col})"),
                    new FunctionMetadata("leadInFrame", "窗口后 N 行的值", "leadInFrame(${1:expr}, ${2:1}) OVER (${3:ORDER BY col})"),
                    new FunctionMetadata("now", "当前日期时间", "now()"),
                    new FunctionMetadata("today", "当前日期", "today()"),
                    new FunctionMetadata("yesterday", "昨天日期", "yesterday()"),
                    new FunctionMetadata("toDate", "转换为 Date 类型", "toDate(${1:expr})"),
                    new FunctionMetadata("toDateTime", "转换为 DateTime 类型", "toDateTime(${1:expr})"),
                    new FunctionMetadata("toYYYYMM", "转换为 YYYYMM 整数", "toYYYYMM(${1:date})"),
                    new FunctionMetadata("toYYYYMMDD", "转换为 YYYYMMDD 整数", "toYYYYMMDD(${1:date})"),
                    new FunctionMetadata("toStartOfDay", "截断到当天零点", "toStartOfDay(${1:dt})"),
                    new FunctionMetadata("toStartOfHour", "截断到整点小时", "toStartOfHour(${1:dt})"),
                    new FunctionMetadata("toStartOfMinute", "截断到整点分钟", "toStartOfMinute(${1:dt})"),
                    new FunctionMetadata("toStartOfWeek", "截断到所在周起始日", "toStartOfWeek(${1:date})"),
                    new FunctionMetadata("toStartOfMonth", "截断到所在月第一天", "toStartOfMonth(${1:date})"),
                    new FunctionMetadata("formatDateTime", "格式化日期时间", "formatDateTime(${1:dt}, '${2:%Y-%m-%d %H:%M:%S}')"),
                    new FunctionMetadata("parseDateTimeBestEffort", "智能解析日期时间字符串", "parseDateTimeBestEffort(${1:str})"),
                    new FunctionMetadata("dateDiff", "计算两个时间差值", "dateDiff('${1:day}', ${2:start}, ${3:end})"),
                    new FunctionMetadata("dateAdd", "日期时间加法", "dateAdd(${1:DAY}, ${2:1}, ${3:dt})"),
                    new FunctionMetadata("dateSub", "日期时间减法", "dateSub(${1:DAY}, ${2:1}, ${3:dt})"),
                    new FunctionMetadata("toUnixTimestamp", "转为 Unix 时间戳", "toUnixTimestamp(${1:dt})"),
                    new FunctionMetadata("fromUnixTimestamp", "Unix 时间戳转为 DateTime", "fromUnixTimestamp(${1:ts})"),
                    new FunctionMetadata("concat", "拼接多个字符串", "concat(${1:str1}, ${2:str2})"),
                    new FunctionMetadata("substring", "截取子串", "substring(${1:str}, ${2:1}, ${3:10})"),
                    new FunctionMetadata("splitByChar", "按单字符分割字符串", "splitByChar('${1:,}', ${2:str})"),
                    new FunctionMetadata("splitByString", "按子串分割字符串", "splitByString('${1:,}', ${2:str})"),
                    new FunctionMetadata("replaceAll", "替换所有匹配子串", "replaceAll(${1:str}, '${2:pattern}', '${3:replace}')"),
                    new FunctionMetadata("replaceRegexpAll", "正则替换所有匹配内容", "replaceRegexpAll(${1:str}, '${2:pattern}', '${3:replace}')"),
                    new FunctionMetadata("extract", "正则提取首个匹配分组", "extract(${1:str}, '${2:pattern}')"),
                    new FunctionMetadata("match", "判断字符串是否匹配正则", "match(${1:str}, '${2:pattern}')"),
                    new FunctionMetadata("like", "区分大小写模糊匹配", "like(${1:str}, '${2:%pattern%}')"),
                    new FunctionMetadata("ilike", "忽略大小写模糊匹配", "ilike(${1:str}, '${2:%pattern%}')"),
                    new FunctionMetadata("position", "查找子串字节位置", "position(${1:str}, '${2:substr}')"),
                    new FunctionMetadata("lengthUTF8", "返回 UTF-8 字符长度", "lengthUTF8(${1:str})"),
                    new FunctionMetadata("lowerUTF8", "UTF-8 转小写", "lowerUTF8(${1:str})"),
                    new FunctionMetadata("upperUTF8", "UTF-8 转大写", "upperUTF8(${1:str})"),
                    new FunctionMetadata("trimBoth", "去除首尾空格", "trimBoth(${1:str})"),
                    new FunctionMetadata("startsWith", "判断是否以指定前缀开头", "startsWith(${1:str}, '${2:prefix}')"),
                    new FunctionMetadata("endsWith", "判断是否以指定后缀结尾", "endsWith(${1:str}, '${2:suffix}')"),
                    new FunctionMetadata("if", "条件分支判断", "if(${1:cond}, ${2:then_val}, ${3:else_val})"),
                    new FunctionMetadata("multiIf", "多分支条件判断", "multiIf(${1:cond1}, ${2:val1}, ${3:else_val})"),
                    new FunctionMetadata("coalesce", "返回首个非空表达式", "coalesce(${1:expr1}, ${2:expr2})"),
                    new FunctionMetadata("ifNull", "空值替换默认值", "ifNull(${1:expr}, ${2:fallback})"),
                    new FunctionMetadata("nullIf", "相等时返回 NULL", "nullIf(${1:expr1}, ${2:expr2})"),
                    new FunctionMetadata("isNull", "判断是否为空", "isNull(${1:expr})"),
                    new FunctionMetadata("isNotNull", "判断是否非空", "isNotNull(${1:expr})"),
                    new FunctionMetadata("arrayJoin", "展开数组为多行", "arrayJoin(${1:arr})"),
                    new FunctionMetadata("arrayMap", "对数组元素做 Lambda 映射", "arrayMap(x -> ${1:x}, ${2:arr})"),
                    new FunctionMetadata("arrayFilter", "按 Lambda 过滤数组", "arrayFilter(x -> ${1:x > 0}, ${2:arr})"),
                    new FunctionMetadata("arrayExists", "判断数组是否存在满足条件元素", "arrayExists(x -> ${1:x > 0}, ${2:arr})"),
                    new FunctionMetadata("has", "判断数组是否包含指定元素", "has(${1:arr}, ${2:elem})"),
                    new FunctionMetadata("length", "返回数组或字符串长度", "length(${1:expr})"),
                    new FunctionMetadata("JSONExtractString", "提取 JSON 字符串字段", "JSONExtractString(${1:json}, '${2:key}')"),
                    new FunctionMetadata("JSONExtractInt", "提取 JSON 整数字段", "JSONExtractInt(${1:json}, '${2:key}')"),
                    new FunctionMetadata("JSONExtractFloat", "提取 JSON 浮点字段", "JSONExtractFloat(${1:json}, '${2:key}')"),
                    new FunctionMetadata("JSONExtractRaw", "提取 JSON 原始片段", "JSONExtractRaw(${1:json}, '${2:key}')"),
                    new FunctionMetadata("toInt64", "转换为 Int64", "toInt64(${1:expr})"),
                    new FunctionMetadata("toFloat64", "转换为 Float64", "toFloat64(${1:expr})"),
                    new FunctionMetadata("toString", "转换为 String", "toString(${1:expr})"),
                    new FunctionMetadata("CAST", "显式类型转换", "CAST(${1:expr} AS ${2:String})"),
                    new FunctionMetadata("dictGet", "从字典查询属性值", "dictGet('${1:dict_name}', '${2:attr}', ${3:id})")
            ),
            List.of(
                    "Int8", "Int16", "Int32", "Int64", "Int128", "UInt8", "UInt16", "UInt32",
                    "UInt64", "Float32", "Float64", "Decimal", "String", "FixedString", "UUID",
                    "Date", "Date32", "DateTime", "DateTime64", "Bool", "Enum8", "Enum16",
                    "Array", "Tuple", "Map", "Nullable", "LowCardinality", "JSON", "IPv4", "IPv6"
            )
    );

    private static final Set<String> ALLOWED_JDBC_PARAMS = Set.of(
            "ssl",
            "sslmode",
            "connect_timeout",
            "socket_timeout",
            "compress",
            "decompress",
            "client_name",
            "use_server_time_zone",
            "use_time_zone",
            "max_execution_time",
            "max_result_rows"
    );

    private static final DataSourcePluginDescriptor DESCRIPTOR = new DataSourcePluginDescriptor(
            "CLICKHOUSE",
            "ClickHouse",
            30,
            "通过 ClickHouse HTTP 接口接入，默认端口 8123。",
            true,
            List.of(
                    new PluginFieldDescriptor("host", "connection", "主机名 / IP 地址", "127.0.0.1", "text", true, null),
                    new PluginFieldDescriptor("port", "connection", "端口", "8123", "text", true, "8123"),
                    new PluginFieldDescriptor("databaseName", "connection", "默认数据库", "如：default", "text", true, null),
                    new PluginFieldDescriptor("username", "authentication", "用户名", "default", "text", true, null),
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
        return "com.clickhouse.jdbc.ClickHouseDriver";
    }

    @Override
    protected String buildJdbcUrl(DataSourceConnectionInfo connectionInfo) {
        String jdbcParams = validateAndNormalizeJdbcParams(
                connectionParam(connectionInfo.connectionParams(), "jdbcParams"),
                ALLOWED_JDBC_PARAMS
        );
        String suffix = jdbcParams == null ? "" : "?" + jdbcParams;
        return String.format(
                "jdbc:clickhouse://%s:%s/%s%s",
                validateHost(connectionInfo.host()),
                validatePort(connectionInfo.port(), "8123"),
                validateDatabaseName(connectionInfo.databaseName(), "default"),
                suffix
        );
    }

    private static final String CLICKHOUSE_DATABASES_SQL =
            "SELECT name FROM system.databases ORDER BY name";

    @Override
    public List<String> getDatabases(DataSourceConnectionInfo connectionInfo) {
        List<String> databases = new ArrayList<>();
        try (Connection connection = getConnection(connectionInfo)) {
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(CLICKHOUSE_DATABASES_SQL)) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (name != null && !name.isBlank()) {
                        databases.add(name);
                    }
                }
                return prioritizeConfiguredDatabase(databases, connectionInfo.databaseName());
            } catch (SQLException ex) {
                LOG.log(Level.WARNING, "ClickHouse system.databases query failed, falling back to JDBC metadata: {0}", ex.getMessage());
                return super.getDatabases(connectionInfo);
            }
        } catch (DataSourceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DataSourceException("获取 ClickHouse 数据库列表失败: " + ex.getMessage(), ex);
        }
    }

    @Override
    public String getTableDdl(DataSourceConnectionInfo connectionInfo, String databaseName, String tableName) {
        String resolvedDb = defaultDatabase(
                databaseName == null || databaseName.isBlank() ? connectionInfo.databaseName() : databaseName,
                "default"
        );
        String sql = "SHOW CREATE TABLE " + quoteBacktick(resolvedDb) + "." + quoteBacktick(tableName);
        return executeShowCreateTableDdl(
                connectionInfo, sql, 1, false, "获取 ClickHouse 建表语句失败: " + resolvedDb + "." + tableName);
    }
}
