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
    public ParameterGroupResponse(
            Long id,
            String code,
            String name,
            String description,
            Integer version,
            Integer revision,
            String status,
            Long ownerUserId,
            String ownerName,
            String ownerUsername,
            String ownerStatus,
            Long createdBy,
            Long updatedBy,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            List<ParameterDefinitionResponse> definitions) {
        this(id, "GROUP", null, null, code, name, description, version, revision, status,
                "PRIVATE", 0, List.of(),
                ownerUserId, ownerName, ownerUsername, ownerStatus, createdBy, updatedBy, createdAt, updatedAt, definitions);
    }

    public ParameterGroupResponse(
            Long id,
            String code,
            String name,
            String description,
            Integer version,
            Integer revision,
            String status,
            Long createdBy,
            Long updatedBy,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            List<ParameterDefinitionResponse> definitions) {
        this(id, "GROUP", null, null, code, name, description, version, revision, status,
                "PRIVATE", 0, List.of(),
                null, null, null, null, createdBy, updatedBy, createdAt, updatedAt, definitions);
    }
}
