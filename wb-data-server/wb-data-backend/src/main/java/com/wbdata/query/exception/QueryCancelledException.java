package com.wbdata.query.exception;

public class QueryCancelledException extends RuntimeException {

    public static final String ERROR_CODE = "QUERY_CANCELLED";

    private final String queryId;

    public QueryCancelledException(String queryId) {
        super("查询已被用户取消");
        this.queryId = queryId;
    }

    public String getQueryId() {
        return queryId;
    }
}
