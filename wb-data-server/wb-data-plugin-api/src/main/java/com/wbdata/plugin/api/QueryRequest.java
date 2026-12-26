package com.wbdata.plugin.api;

public record QueryRequest(
    DataSourceConnectionInfo connectionInfo,
    String sql,
    Integer rowLimit,
    Integer timeoutSeconds,
    boolean readOnly
) {
    public QueryRequest(
            DataSourceConnectionInfo connectionInfo,
            String sql,
            Integer rowLimit,
            Integer timeoutSeconds) {
        this(connectionInfo, sql, rowLimit, timeoutSeconds, false);
    }
}
