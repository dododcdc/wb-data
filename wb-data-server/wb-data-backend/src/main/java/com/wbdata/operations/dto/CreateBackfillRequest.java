package com.wbdata.operations.dto;

import java.util.List;

public record CreateBackfillRequest(
        String name,
        String branch,
        String rootFlowId,
        List<String> rootFlowIds,
        Boolean includeDownstream,
        Integer maxDownstreamDepth,
        List<String> selectedFlowIds,
        String startTime,
        String endTime,
        List<BackfillTimeRange> timeRanges,
        BackfillIntradayFilter intradayFilter,
        List<String> excludedPlannedTimes,
        List<String> excludedItemKeys,
        String runOrder,
        Integer maxConcurrency,
        String failurePolicy,
        Boolean bypassExternalGate
) {
}
