package com.wbdata.operations.dto;

import java.time.Instant;

public record OperationsExecutionListItem(
        String id,
        String namespace,
        String flowId,
        String branch,
        String status,
        Instant plannedAt,
        Instant createdAt,
        Instant startDate,
        Instant endDate,
        Long durationMs,
        boolean rerunnable,
        boolean stoppable,
        boolean rerun,
        String rerunType,
        Integer retryAttempt,
        boolean partialRerun,
        Integer rerunSelectedTaskCount,
        Integer rerunTotalTaskCount,
        boolean markableSuccess,
        Long ownerUserId,
        String ownerName,
        String ownerUsername,
        String ownerStatus,
        String businessPeriod
) {
}
