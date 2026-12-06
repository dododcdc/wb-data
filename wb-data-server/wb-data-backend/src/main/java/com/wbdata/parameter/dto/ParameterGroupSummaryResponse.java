package com.wbdata.parameter.dto;

import java.time.LocalDateTime;

public record ParameterGroupSummaryResponse(
        Long id,
        String scope,
        Long sourceGroupId,
        String sourceGroupName,
        String code,
        String name,
        String description,
        Integer version,
        Integer revision,
        String status,
        String visibility,
        int sharedGroupCount,
        long parameterCount,
        Long ownerUserId,
        String ownerName,
        String ownerUsername,
        String ownerStatus,
        Long createdBy,
        Long updatedBy,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
