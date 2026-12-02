package com.wbdata.plugin.mysql;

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
import java.util.List;
import java.util.Set;

/**
 * MySQL 数据源插件
 */
public final class MySqlDataSourcePlugin extends AbstractJdbcDataSourcePlugin {

    private static final DialectMetadata DIALECT_METADATA = new DialectMetadata(
            List.of(
                    "SELECT", "FROM", "WHERE", "AND", "OR", "NOT", "IN", "IS", "NULL", "EXISTS",
                    "BETWEEN", "LIKE", "REGEXP", "RLIKE", "DISTINCT", "AS", "JOIN", "INNER JOIN",
                    "LEFT JOIN", "RIGHT JOIN", "CROSS JOIN", "STRAIGHT_JOIN", "ON", "USING",
                    "GROUP BY", "HAVING", "ORDER BY", "ASC", "DESC", "LIMIT", "OFFSET", "UNION",
                    "UNION ALL", "WITH", "RECURSIVE", "OVER", "PARTITION BY", "WINDOW", "ROWS",
                    "RANGE", "CASE", "WHEN", "THEN", "ELSE", "END", "CAST", "CONVERT", "INSERT INTO",
                    "VALUES", "REPLACE INTO", "ON DUPLICATE KEY UPDATE", "UPDATE", "SET", "DELETE",
                    "TRUNCATE", "CREATE TABLE", "DROP TABLE", "ALTER TABLE", "VIEW", "INDEX",
                    "PRIMARY KEY", "FOREIGN KEY", "UNIQUE", "AUTO_INCREMENT", "ENGINE", "CHARSET",
                    "COLLATE", "UNSIGNED", "COMMENT", "SHOW", "DESCRIBE", "EXPLAIN", "USE",
                    "IGNORE", "FORCE INDEX", "USE INDEX", "TRUE", "FALSE"
            ),
            List.of(
                    new FunctionMetadata("COUNT", "统计行数", "COUNT(${1:*})"),
                    new FunctionMetadata("SUM", "数值求和", "SUM(${1:expr})"),
                    new FunctionMetadata("AVG", "计算平均值", "AVG(${1:expr})"),
                    new FunctionMetadata("MIN", "获取最小值", "MIN(${1:expr})"),
                    new FunctionMetadata("MAX", "获取最大值", "MAX(${1:expr})"),
                    new FunctionMetadata("GROUP_CONCAT", "分组拼接字符串", "GROUP_CONCAT(${1:expr} SEPARATOR '${2:,}')"),
                    new FunctionMetadata("JSON_ARRAYAGG", "分组聚合为 JSON 数组", "JSON_ARRAYAGG(${1:expr})"),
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
                    new FunctionMetadata("SUBSTRING", "截取子串", "SUBSTRING(${1:str}, ${2:1}, ${3:10})"),
                    new FunctionMetadata("SUBSTRING_INDEX", "按第 N 个分隔符截取子串", "SUBSTRING_INDEX(${1:str}, '${2:,}', ${3:1})"),
                    new FunctionMetadata("LEFT", "从左侧截取字符", "LEFT(${1:str}, ${2:len})"),
                    new FunctionMetadata("RIGHT", "从右侧截取字符", "RIGHT(${1:str}, ${2:len})"),
                    new FunctionMetadata("LENGTH", "返回字节长度", "LENGTH(${1:str})"),
                    new FunctionMetadata("CHAR_LENGTH", "返回字符长度", "CHAR_LENGTH(${1:str})"),
                    new FunctionMetadata("TRIM", "去除首尾空白或指定字符", "TRIM(${1:str})"),
                    new FunctionMetadata("REPLACE", "替换字符串内容", "REPLACE(${1:str}, '${2:from}', '${3:to}')"),
                    new FunctionMetadata("UPPER", "转换为大写", "UPPER(${1:str})"),
                    new FunctionMetadata("LOWER", "转换为小写", "LOWER(${1:str})"),
                    new FunctionMetadata("LOCATE", "查找子串首次出现位置", "LOCATE('${1:substr}', ${2:str})"),
                    new FunctionMetadata("LPAD", "左侧填充字符至指定长度", "LPAD(${1:str}, ${2:len}, '${3:0}')"),
                    new FunctionMetadata("RPAD", "右侧填充字符至指定长度", "RPAD(${1:str}, ${2:len}, '${3:0}')"),
                    new FunctionMetadata("REGEXP_REPLACE", "正则替换字符串", "REGEXP_REPLACE(${1:str}, '${2:pattern}', '${3:replace}')"),
                    new FunctionMetadata("NOW", "当前日期和时间", "NOW()"),
                    new FunctionMetadata("CURDATE", "当前日期", "CURDATE()"),
                    new FunctionMetadata("CURRENT_TIMESTAMP", "当前时间戳", "CURRENT_TIMESTAMP()"),
                    new FunctionMetadata("DATE_FORMAT", "按格式串格式化日期", "DATE_FORMAT(${1:date}, '${2:%Y-%m-%d}')"),
                    new FunctionMetadata("STR_TO_DATE", "按格式串解析为日期", "STR_TO_DATE(${1:str}, '${2:%Y-%m-%d}')"),
                    new FunctionMetadata("DATE_ADD", "日期增加指定间隔", "DATE_ADD(${1:date}, INTERVAL ${2:1} ${3:DAY})"),
                    new FunctionMetadata("DATE_SUB", "日期减少指定间隔", "DATE_SUB(${1:date}, INTERVAL ${2:1} ${3:DAY})"),
                    new FunctionMetadata("DATEDIFF", "计算两个日期相差天数", "DATEDIFF(${1:expr1}, ${2:expr2})"),
                    new FunctionMetadata("TIMESTAMPDIFF", "按指定单位计算时间差", "TIMESTAMPDIFF(${1:DAY}, ${2:start}, ${3:end})"),
                    new FunctionMetadata("UNIX_TIMESTAMP", "转为 Unix 秒级时间戳", "UNIX_TIMESTAMP(${1:date})"),
                    new FunctionMetadata("FROM_UNIXTIME", "Unix 时间戳转为日期时间", "FROM_UNIXTIME(${1:ts}, '${2:%Y-%m-%d %H:%i:%s}')"),
                    new FunctionMetadata("YEAR", "提取年份", "YEAR(${1:date})"),
                    new FunctionMetadata("MONTH", "提取月份", "MONTH(${1:date})"),
                    new FunctionMetadata("DAY", "提取当月天数", "DAY(${1:date})"),
                    new FunctionMetadata("DATE", "提取日期部分", "DATE(${1:expr})"),
                    new FunctionMetadata("IF", "条件分支判断", "IF(${1:cond}, ${2:true_val}, ${3:false_val})"),
                    new FunctionMetadata("IFNULL", "空值替换默认值", "IFNULL(${1:expr}, ${2:fallback})"),
                    new FunctionMetadata("COALESCE", "返回首个非空表达式", "COALESCE(${1:expr1}, ${2:expr2})"),
                    new FunctionMetadata("NULLIF", "相等时返回 NULL", "NULLIF(${1:expr1}, ${2:expr2})"),
                    new FunctionMetadata("ROUND", "四舍五入保留小数位", "ROUND(${1:num}, ${2:2})"),
                    new FunctionMetadata("FLOOR", "向下取整", "FLOOR(${1:num})"),
                    new FunctionMetadata("CEIL", "向上取整", "CEIL(${1:num})"),
                    new FunctionMetadata("ABS", "取绝对值", "ABS(${1:num})"),
                    new FunctionMetadata("CAST", "显式类型转换", "CAST(${1:expr} AS ${2:CHAR})"),
                    new FunctionMetadata("CONVERT", "转换数据类型或字符集", "CONVERT(${1:expr}, ${2:CHAR})"),
                    new FunctionMetadata("JSON_EXTRACT", "按路径提取 JSON 字段", "JSON_EXTRACT(${1:json_doc}, '${2:$.path}')"),
                    new FunctionMetadata("JSON_UNQUOTE", "去除 JSON 字符串引号", "JSON_UNQUOTE(${1:json_val})"),
                    new FunctionMetadata("JSON_CONTAINS", "判断 JSON 是否包含目标值", "JSON_CONTAINS(${1:target}, '${2:candidate}')"),
                    new FunctionMetadata("JSON_OBJECT", "构造 JSON 对象", "JSON_OBJECT('${1:key}', ${2:val})"),
                    new FunctionMetadata("JSON_ARRAY", "构造 JSON 数组", "JSON_ARRAY(${1:val1}, ${2:val2})")
            ),
            List.of(
                    "TINYINT", "SMALLINT", "MEDIUMINT", "INT", "BIGINT", "DECIMAL", "FLOAT", "DOUBLE",
                    "BIT", "CHAR", "VARCHAR", "TINYTEXT", "TEXT", "MEDIUMTEXT", "LONGTEXT", "BINARY",
                    "VARBINARY", "BLOB", "DATE", "DATETIME", "TIMESTAMP", "TIME", "YEAR", "JSON",
                    "ENUM", "SET", "BOOLEAN"
            )
    );

    private static final Set<String> ALLOWED_JDBC_PARAMS = Set.of(
            "usessl",
            "sslmode",
            "allowpublickeyretrieval",
            "servertimezone",
            "characterencoding",
            "useunicode",
            "connecttimeout",
            "sockettimeout",
            "zerodatetimebehavior",
            "tinyint1isbit",
            "useinformationschema",
            "rewritebatchedstatements"
    );

    private static final DataSourcePluginDescriptor DESCRIPTOR = new DataSourcePluginDescriptor(
            "MYSQL",
            "MySQL",
            10,
            "通过 MySQL JDBC 直连，适合 OLTP 数据库和常规业务库接入。",
            true,
            List.of(
                    new PluginFieldDescriptor("host", "connection", "主机名 / IP 地址", "127.0.0.1", "text", true, null),
                    new PluginFieldDescriptor("port", "connection", "端口", "3306", "text", true, "3306"),
                    new PluginFieldDescriptor("databaseName", "connection", "默认数据库", "如：wb_data", "text", true, null),
                    new PluginFieldDescriptor("username", "authentication", "用户名", "root", "text", true, null),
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
        return "com.mysql.cj.jdbc.Driver";
    }

    @Override
    protected String buildJdbcUrl(DataSourceConnectionInfo connectionInfo) {
        String jdbcParams = validateAndNormalizeJdbcParams(
                connectionParam(connectionInfo.connectionParams(), "jdbcParams"),
                ALLOWED_JDBC_PARAMS
        );
        String suffix = jdbcParams == null ? "useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC" : jdbcParams;
        return String.format(
                "jdbc:mysql://%s:%s/%s?%s",
                validateHost(connectionInfo.host()),
                validatePort(connectionInfo.port(), "3306"),
                validateDatabaseName(connectionInfo.databaseName(), "mysql"),
                suffix
        );
    }

    @Override
    protected void configureStreamingStatement(Statement statement) throws SQLException {
        statement.setFetchSize(Integer.MIN_VALUE);
    }

    @Override
    public String getTableDdl(DataSourceConnectionInfo connectionInfo, String databaseName, String tableName) {
        String resolvedDb = defaultDatabase(
                databaseName == null || databaseName.isBlank() ? connectionInfo.databaseName() : databaseName,
                "mysql"
        );
        String sql = "SHOW CREATE TABLE " + quoteBacktick(resolvedDb) + "." + quoteBacktick(tableName);
        try (Connection connection = getConnection(connectionInfo);
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            if (rs.next()) {
                return emptyIfNull(rs.getString(2));
            }
            return "";
        } catch (DataSourceException e) {
            throw e;
        } catch (Exception e) {
            throw new DataSourceException("获取 MySQL 建表语句失败: " + resolvedDb + "." + tableName, e);
        }
    }
}
