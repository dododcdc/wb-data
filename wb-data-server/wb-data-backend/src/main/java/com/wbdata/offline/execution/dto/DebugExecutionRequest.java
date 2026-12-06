package com.wbdata.offline.execution.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public record DebugExecutionRequest(
        Long groupId,
        @NotBlank String flowPath,
        @NotBlank String content,
        @NotNull List<String> selectedTaskIds,
        @NotBlank String mode,
        Map<String, String> parameterOverrides,
        LocalDateTime plannedTime,
        String envCode
) {
}
