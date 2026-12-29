package com.wbdata.plugin.api;

public record QueryRequest(
    DataSourceConnectionInfo connectionInfo,
    String sql,
    Integer rowLimit,
    Integer timeoutSeconds,
    boolean readOnly,
    QueryExecutionListener executionListener
) {
    public QueryRequest(
            DataSourceConnectionInfo connectionInfo,
            String sql,
            Integer rowLimit,
            Integer timeoutSeconds) {
        this(connectionInfo, sql, rowLimit, timeoutSeconds, false, null);
    }

    public QueryRequest(
            DataSourceConnectionInfo connectionInfo,
            String sql,
            Integer rowLimit,
            Integer timeoutSeconds,
            boolean readOnly) {
        this(connectionInfo, sql, rowLimit, timeoutSeconds, readOnly, null);
    }
}
