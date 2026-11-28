package com.wbdata.git.dto;

import java.time.LocalDateTime;

public record GitSyncConfigResponse(
        Long id,
        Long groupId,
        String branch,
        String envCode,
        String envName,
        String namespace,
        String syncFlowId,
        boolean enabled,
        LocalDateTime lastSyncAt,
        String lastSyncStatus,
        String lastSyncMessage,
        String lastDeployedSha,
        LocalDateTime lastDeployedAt,
        String deploymentEvidence
) {
    public GitSyncConfigResponse(
            Long id,
            Long groupId,
            String branch,
            String namespace,
            String syncFlowId,
            boolean enabled,
            LocalDateTime lastSyncAt,
            String lastSyncStatus,
            String lastSyncMessage,
            String lastDeployedSha,
            LocalDateTime lastDeployedAt,
            String deploymentEvidence) {
        this(id, groupId, branch, "main".equals(branch) ? "prod" : "dev",
                "main".equals(branch) ? "生产环境" : "测试环境",
                namespace, syncFlowId, enabled, lastSyncAt, lastSyncStatus, lastSyncMessage,
                lastDeployedSha, lastDeployedAt, deploymentEvidence);
    }
}
