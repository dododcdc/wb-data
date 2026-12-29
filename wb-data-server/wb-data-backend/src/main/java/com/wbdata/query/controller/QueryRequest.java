package com.wbdata.query.controller;

import jakarta.validation.constraints.NotBlank;

public record QueryRequest(
        @NotBlank(message = "SQL 不能为空")
        String sql,
        String database,
        Integer page,
        Integer pageSize,
        Boolean confirmHighRisk,
        String queryId
) {
    public QueryRequest(String sql, String database, Integer page, Integer pageSize) {
        this(sql, database, page, pageSize, false, null);
    }

    public QueryRequest(String sql, String database, Integer page, Integer pageSize, Boolean confirmHighRisk) {
        this(sql, database, page, pageSize, confirmHighRisk, null);
    }
}
