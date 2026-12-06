package com.wbdata.offline.execution.dto;

import com.wbdata.offline.dto.NodePosition;
import com.wbdata.offline.dto.SaveOfflineFlowEdgeRequest;
import com.wbdata.offline.dto.SaveOfflineFlowStageRequest;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public record DebugDocumentExecutionRequest(
        Long groupId,
        @NotBlank String flowPath,
        String documentHash,
        long documentUpdatedAt,
        @NotEmpty List<@Valid SaveOfflineFlowStageRequest> stages,
        @NotNull List<@Valid SaveOfflineFlowEdgeRequest> edges,
        Map<String, NodePosition> layout,
        @NotNull List<String> selectedTaskIds,
        @NotBlank String mode,
        Map<String, String> parameterOverrides,
        LocalDateTime plannedTime,
        String envCode
) {
}
