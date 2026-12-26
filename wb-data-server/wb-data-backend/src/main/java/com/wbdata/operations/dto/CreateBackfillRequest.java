package com.wbdata.operations.dto;

import java.util.List;

public record CreateBackfillRequest(
        String name,
        String branch,
        String rootFlowId,
        Boolean includeDownstream,
        List<String> selectedFlowIds,
        String startTime,
        String endTime,
        List<BackfillTimeRange> timeRanges,
        BackfillIntradayFilter intradayFilter,
        List<String> excludedPlannedTimes,
        String runOrder,
        Integer maxConcurrency,
        String failurePolicy,
        Boolean bypassExternalGate
) {
}
