package com.wbdata.offline.repo.dto;

import java.util.List;

public record OfflineRepoTreeNodeResponse(
        String id,
        String kind,
        String name,
        String path,
        List<OfflineRepoTreeNodeResponse> children,
        String scheduleState,
        String schedulePeriod,
        int dependencyCount,
        Long ownerUserId,
        String ownerName,
        String ownerUsername,
        String ownerStatus,
        boolean hasChildren
) {
    public OfflineRepoTreeNodeResponse(
            String id,
            String kind,
            String name,
            String path,
            List<OfflineRepoTreeNodeResponse> children,
            String scheduleState,
            String schedulePeriod,
            int dependencyCount,
            Long ownerUserId,
            String ownerName,
            String ownerUsername,
            String ownerStatus
    ) {
        this(id, kind, name, path, children, scheduleState, schedulePeriod, dependencyCount,
                ownerUserId, ownerName, ownerUsername, ownerStatus, children != null && !children.isEmpty());
    }

    public OfflineRepoTreeNodeResponse(
            String id,
            String kind,
            String name,
            String path,
            List<OfflineRepoTreeNodeResponse> children,
            String scheduleState,
            String schedulePeriod,
            int dependencyCount
    ) {
        this(id, kind, name, path, children, scheduleState, schedulePeriod, dependencyCount,
                null, null, null, null, children != null && !children.isEmpty());
    }

    public static OfflineRepoTreeNodeResponse directory(String id, String kind, String name, String path,
                                                        List<OfflineRepoTreeNodeResponse> children) {
        return new OfflineRepoTreeNodeResponse(id, kind, name, path, children, "NONE", null, 0);
    }

    public static OfflineRepoTreeNodeResponse directory(String id, String kind, String name, String path,
                                                        List<OfflineRepoTreeNodeResponse> children,
                                                        boolean hasChildren) {
        return new OfflineRepoTreeNodeResponse(
                id, kind, name, path, children, "NONE", null, 0,
                null, null, null, null, hasChildren);
    }
}
