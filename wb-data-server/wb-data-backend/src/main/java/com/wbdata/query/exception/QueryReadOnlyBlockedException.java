package com.wbdata.query.exception;

/**
 * 数据源已开启自助查询只读保护，请求试图执行非只读 SQL 时抛出。
 */
public class QueryReadOnlyBlockedException extends RuntimeException {

    public static final String ERROR_CODE = "QUERY_READ_ONLY_BLOCKED";

    private final String dataSourceName;

    public QueryReadOnlyBlockedException(String dataSourceName) {
        super("数据源「" + dataSourceName + "」已开启自助查询只读保护，仅允许执行只读查询（SELECT / WITH / SHOW / DESCRIBE / EXPLAIN）；离线开发任务写入不受影响");
        this.dataSourceName = dataSourceName;
    }

    public String getDataSourceName() {
        return dataSourceName;
    }
}
