package com.wbdata.operations.dto;

public record BackfillCandidateFlowResponse(
        String flowId,
        String flowPath,
        String branch,
        String namespace,
        boolean hasSchedule,
        boolean scheduleEnabled,
        String schedulePeriod,
        String scheduleCron,
        String scheduleTimezone,
        int downstreamCount
) {
}
