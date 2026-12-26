package com.wbdata.operations.dto;

import java.time.Instant;
import java.util.List;

public record OperationsTopologyResponse(
        String branch,
        List<String> syncedBranches,
        String namespace,
        String date,
        String timezone,
        StatusSummary summary,
        List<TopologyFlowNode> flows,
        List<TopologyEdge> edges
) {
    public record StatusSummary(
            int totalFlows,
            int success,
            int failed,
            int running,
            int stopped,
            int notRun
    ) {
    }

    public record TopologyFlowNode(
            String flowId,
            String flowPath,
            boolean hasSchedule,
            String schedulePeriod,
            String scheduleCron,
            boolean scheduleEnabled,
            Long ownerUserId,
            String ownerName,
            String ownerUsername,
            int upstreamCount,
            int externalUpstreamCount,
            int downstreamCount,
            String latestStatus,
            String latestExecutionId,
            Instant latestStartDate,
            Instant latestEndDate,
            Long latestDurationMs,
            int runCountOnDate,
            int failedCountOnDate
    ) {
    }

    public record TopologyEdge(
            String source,
            String target
    ) {
    }
}
