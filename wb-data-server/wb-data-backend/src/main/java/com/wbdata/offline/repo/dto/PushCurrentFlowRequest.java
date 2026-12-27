package com.wbdata.offline.repo.dto;

import jakarta.validation.constraints.NotBlank;
import org.springframework.lang.Nullable;

public record PushCurrentFlowRequest(
        Long groupId,
        @NotBlank String flowPath,
        @Nullable String commitSha,
        @Nullable Boolean includePendingDeletions
) {
    public PushCurrentFlowRequest(Long groupId, String flowPath) {
        this(groupId, flowPath, null, null);
    }
}
