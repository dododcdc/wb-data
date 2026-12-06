package com.wbdata.parameter.dto;

import java.time.LocalDateTime;
import java.util.List;

public record ParameterGroupResponse(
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
        List<Long> sharedGroupIds,
        Long ownerUserId,
        String ownerName,
        String ownerUsername,
        String ownerStatus,
        Long createdBy,
        Long updatedBy,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        List<ParameterDefinitionResponse> definitions
) {
}
