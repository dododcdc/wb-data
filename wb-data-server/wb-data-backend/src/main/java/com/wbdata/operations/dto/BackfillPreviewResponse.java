package com.wbdata.operations.dto;

import java.util.List;

public record BackfillPreviewResponse(
        String branch,
        String namespace,
        String rootFlowId,
        String rootFlowPath,
        String schedulePeriod,
        String scheduleCron,
        String timezone,
        boolean fallbackManualDaily,
        boolean supportsIntradayFilter,
        List<String> dailyTimeSlots,
        int maxPeriods,
        int maxTotalInstances,
        List<FlowNode> flows,
        List<TimePoint> timePoints,
        int totalInstances,
        List<String> warnings
) {
    public record FlowNode(
            String flowId,
            String flowPath,
            int topoOrder,
            boolean root,
            boolean selected,
            List<String> upstreamFlowIds
    ) {
    }

    public record TimePoint(
            int periodIndex,
            String scheduleKey,
            String plannedTime
    ) {
    }
}
