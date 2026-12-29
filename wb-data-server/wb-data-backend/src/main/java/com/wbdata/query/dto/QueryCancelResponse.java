package com.wbdata.query.dto;

import com.wbdata.query.enums.QueryCancelStatus;

public record QueryCancelResponse(
        String queryId,
        boolean cancelled,
        QueryCancelStatus status
) {
}
