package com.wbdata.catalog.dto;

public record CatalogFlowRef(
        String flowId,
        String flowPath,
        String taskId,
        String nodeKind,
        String relation,
        boolean hasSchedule,
        boolean scheduleEnabled,
        String schedulePeriod,
        String ownerName
) {
}
