package com.wbdata.offline.repo.dto;

import java.util.List;

public record OfflineRepoTreeResponse(
        Long groupId,
        OfflineRepoTreeNodeResponse root,
        List<OfflineRepoTreeNodeResponse> recentFlowNodes
) {
    public OfflineRepoTreeResponse {
        recentFlowNodes = recentFlowNodes == null ? List.of() : List.copyOf(recentFlowNodes);
    }
}
