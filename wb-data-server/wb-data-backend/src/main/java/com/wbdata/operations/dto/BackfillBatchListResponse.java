package com.wbdata.operations.dto;

import java.util.List;

public record BackfillBatchListResponse(
        List<BackfillBatchSummaryResponse> records,
        long total,
        int page,
        int pageSize
) {
}
