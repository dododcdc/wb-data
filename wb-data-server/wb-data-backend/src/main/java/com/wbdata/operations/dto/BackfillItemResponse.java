package com.wbdata.operations.dto;

import java.time.LocalDateTime;
import java.util.List;

public record BackfillItemResponse(
        Long id,
        int periodIndex,
        String scheduleKey,
        String plannedTime,
        int topoOrder,
        String flowId,
        String flowPath,
        String namespace,
        List<String> upstreamFlowIds,
        String status,
        String executionId,
        String errorMessage,
        LocalDateTime startedAt,
        LocalDateTime finishedAt
) {
}
