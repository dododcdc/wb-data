package com.wbdata.query.dto;

public record QueryCancelResponse(
        String queryId,
        boolean cancelled,
        String status
) {
}
