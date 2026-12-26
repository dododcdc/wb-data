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
        String runOrder,
        Integer maxConcurrency,
        String failurePolicy,
        Boolean bypassExternalGate
) {
}
