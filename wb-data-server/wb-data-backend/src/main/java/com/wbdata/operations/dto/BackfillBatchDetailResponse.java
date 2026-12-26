package com.wbdata.operations.dto;

import java.util.List;

public record BackfillBatchDetailResponse(
        BackfillBatchSummaryResponse batch,
        List<BackfillItemResponse> items
) {
}
