package com.wbdata.operations.dto;

import java.time.LocalDateTime;
import java.util.List;

public record BackfillBatchSummaryResponse(
        Long id,
        String name,
        String branch,
        String namespace,
        String rootFlowId,
        String rootFlowPath,
        List<String> rootFlowIds,
        boolean includeDownstream,
        List<String> selectedFlowIds,
        String schedulePeriod,
        String timezone,
        String startTime,
        String endTime,
        int periodCount,
        String runOrder,
        int maxConcurrency,
        String failurePolicy,
        boolean bypassExternalGate,
        String status,
        int totalItems,
        int pendingItems,
        int runningItems,
        int successItems,
        int failedItems,
        int skippedItems,
        int cancelledItems,
        Long createdBy,
        String createdByName,
        LocalDateTime createdAt,
        LocalDateTime startedAt,
        LocalDateTime finishedAt
) {
}
