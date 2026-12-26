package com.wbdata.operations.dto;

import java.util.List;

public record BackfillPreviewRequest(
        String branch,
        String rootFlowId,
        Boolean includeDownstream,
        List<String> selectedFlowIds,
        String startTime,
        String endTime,
        List<BackfillTimeRange> timeRanges,
        BackfillIntradayFilter intradayFilter,
        String runOrder
) {
}
