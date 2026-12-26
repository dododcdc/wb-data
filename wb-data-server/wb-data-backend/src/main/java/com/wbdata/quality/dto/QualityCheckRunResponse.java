package com.wbdata.quality.dto;

import java.time.LocalDateTime;
import java.util.List;

public record QualityCheckRunResponse(
        Long id,
        String executionId,
        String flowId,
        String taskId,
        Long dataSourceId,
        String dataSourceName,
        String database,
        String table,
        String whereClause,
        String overallStatus,
        int totalRules,
        int passedRules,
        int warnedRules,
        int blockedRules,
        boolean alertSent,
        long durationMs,
        LocalDateTime createdAt,
        List<QualityRuleResult> results
) {
}
