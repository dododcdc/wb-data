package com.wbdata.operations.dto;

import java.util.List;

public record BackfillPreviewResponse(
        String branch,
        String namespace,
        String rootFlowId,
        String rootFlowPath,
        List<String> rootFlowIds,
        String schedulePeriod,
        String scheduleCron,
        String timezone,
        boolean fallbackManualDaily,
        boolean supportsIntradayFilter,
        List<String> dailyTimeSlots,
        int maxPeriods,
        int maxTotalInstances,
        List<FlowNode> flows,
        List<FlowEdge> edges,
        List<TimePoint> timePoints,
        List<PlannedInstance> instances,
        int totalInstances,
        List<String> warnings
) {
    public record FlowNode(
            String flowId,
            String flowPath,
            int topoOrder,
            int depth,
            boolean root,
            boolean selected,
            String schedulePeriod,
            String scheduleCron,
            String timezone,
            int instanceCount,
            List<String> upstreamFlowIds
    ) {
    }

    public record FlowEdge(
            String source,
            String target
    ) {
    }

    public record TimePoint(
            int periodIndex,
            String scheduleKey,
            String plannedTime
    ) {
    }

    public record PlannedInstance(
            String itemKey,
            String flowId,
            int periodIndex,
            int topoOrder,
            String scheduleKey,
            String plannedTime,
            List<String> upstreamItemKeys
    ) {
    }
}
