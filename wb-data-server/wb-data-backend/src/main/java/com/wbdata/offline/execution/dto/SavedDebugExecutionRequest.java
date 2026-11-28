package com.wbdata.offline.execution.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public record SavedDebugExecutionRequest(
        Long groupId,
        @NotBlank String flowPath,
        @NotNull List<String> selectedTaskIds,
        @NotBlank String mode,
        Map<String, String> parameterOverrides,
        LocalDateTime plannedTime,
        String envCode
) {
    public SavedDebugExecutionRequest(Long groupId,
                                      String flowPath,
                                      List<String> selectedTaskIds,
                                      String mode) {
        this(groupId, flowPath, selectedTaskIds, mode, Map.of(), null, null);
    }

    public SavedDebugExecutionRequest(Long groupId,
                                      String flowPath,
                                      List<String> selectedTaskIds,
                                      String mode,
                                      Map<String, String> parameterOverrides) {
        this(groupId, flowPath, selectedTaskIds, mode, parameterOverrides, null, null);
    }

    public SavedDebugExecutionRequest(Long groupId,
                                      String flowPath,
                                      List<String> selectedTaskIds,
                                      String mode,
                                      Map<String, String> parameterOverrides,
                                      LocalDateTime plannedTime) {
        this(groupId, flowPath, selectedTaskIds, mode, parameterOverrides, plannedTime, null);
    }
}
