package com.wbdata.offline.dto;

import jakarta.validation.constraints.NotBlank;

public record SaveOfflineFlowRequest(
        Long groupId,
        String path,
        @NotBlank String content,
        @NotBlank String contentHash,
        long fileUpdatedAt
) {
}
