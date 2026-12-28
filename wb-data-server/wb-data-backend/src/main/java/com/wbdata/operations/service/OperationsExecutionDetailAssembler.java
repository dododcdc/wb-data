package com.wbdata.operations.service;

import com.wbdata.offline.execution.dto.ExecutionLogEntry;
import com.wbdata.offline.execution.dto.ExecutionTaskRun;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.kestra.KestraLogEntry;
import com.wbdata.offline.kestra.KestraTaskRunSnapshot;
import com.wbdata.offline.parameter.service.ExecutionParameterSnapshotRegistry;
import com.wbdata.offline.parameter.service.FlowParameterMetadata;
import com.wbdata.offline.service.OfflineFlowInspector;
import com.wbdata.operations.dto.OperationsExecutionDetailResponse;
import com.wbdata.operations.dto.OperationsExecutionNodeSnapshotResponse;
import com.wbdata.operations.dto.OperationsExecutionRerunContextResponse;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Execution detail assembly, cached log retrieval, rerun DAG context planning,
 * and node snapshot loading.
 */
final class OperationsExecutionDetailAssembler {

    private final OperationsExecutionContext ctx;

    OperationsExecutionDetailAssembler(OperationsExecutionContext ctx) {
        this.ctx = ctx;
    }

    OperationsExecutionDetailResponse getExecution(Long groupId, String executionId) {
        OperationsExecutionContext.Scope scope = ctx.loadScope(groupId);
        KestraExecutionSnapshot execution = ctx.requireAccessibleExecution(scope, executionId);
        Set<String> manualRerunIds = execution.id() == null ? Set.of() : ctx.findRerunIds(List.of(execution.id()));
        return toDetail(groupId, execution, scope.branchFor(execution.namespace()),
                OperationsRerunClassifier.classify(execution, manualRerunIds));
    }

    List<ExecutionLogEntry> getLogs(Long groupId, String executionId, String taskId) {
        OperationsExecutionContext.Scope scope = ctx.loadScope(groupId);
        String cacheKey = executionId == null ? "" : executionId.trim();
        String cachedNamespace = cacheKey.isEmpty() ? null : ctx.executionNamespaceCache.getIfPresent(cacheKey);
        if (cachedNamespace != null) {
            if (!scope.namespaceToBranch().containsKey(cachedNamespace)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "执行记录不存在");
            }
        } else {
            KestraExecutionSnapshot execution = ctx.requireAccessibleExecution(scope, executionId);
            if (!cacheKey.isEmpty() && execution != null && execution.namespace() != null) {
                ctx.executionNamespaceCache.put(cacheKey, execution.namespace());
            }
        }
        List<KestraLogEntry> logs = ctx.kestraClient.getLogs(executionId, ctx.blankToNull(taskId));
        if (logs == null) {
            return List.of();
        }
        return logs.stream()
                .filter(log -> log != null)
                .map(this::toLogEntry)
                .toList();
    }

    OperationsExecutionRerunContextResponse getRerunContext(Long groupId, String executionId) {
        OperationsExecutionContext.Scope scope = ctx.loadScope(groupId);
        KestraExecutionSnapshot original = ctx.requireAccessibleExecution(scope, executionId);
        String flowSource = ctx.requireCurrentFlowSourceForRerun(original.namespace(), original.flowId());
        OfflineFlowInspector.InspectedGraph graph = ctx.flowInspector.inspectGraph(flowSource);
        return OperationsRerunGraphPlanner.buildContext(original, graph);
    }

    OperationsExecutionNodeSnapshotResponse getNodeSnapshot(Long groupId, String executionId, String taskId) {
        if (ctx.isBlank(taskId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "节点 ID 不能为空");
        }
        OperationsExecutionContext.Scope scope = ctx.loadScope(groupId);
        KestraExecutionSnapshot execution = ctx.requireAccessibleExecution(scope, executionId);
        String branch = scope.branchFor(execution.namespace());
        OperationsExecutionContext.ParameterDetail parameterDetail = ctx.resolveParameterDetail(groupId, execution);
        Map<String, String> nonSystemInputs = extractNonSystemInputs(execution.inputs());
        return ctx.nodeSnapshotService().loadNodeSnapshot(
                groupId,
                execution,
                branch,
                taskId.trim(),
                parameterDetail.parameters(),
                nonSystemInputs
        );
    }

    private OperationsExecutionDetailResponse toDetail(Long groupId,
                                                       KestraExecutionSnapshot execution,
                                                       @Nullable String branch,
                                                       OperationsRerunClassifier.Classification classification) {
        List<ExecutionTaskRun> taskRuns = execution.taskRuns() == null
                ? List.of()
                : execution.taskRuns().stream()
                .filter(taskRun -> taskRun != null)
                .filter(this::isUserTaskRun)
                .map(this::toTaskRun)
                .toList();
        OperationsExecutionContext.ParameterDetail parameterDetail = ctx.resolveParameterDetail(groupId, execution);
        String effectiveStatus = OperationsForceSuccess.effectiveStatus(execution);
        OperationsNodeSnapshotService.ExecutionGraphResult graphResult =
                ctx.nodeSnapshotService().buildExecutionGraph(execution, taskRuns);
        String flowPath = resolveFlowPath(groupId, branch, execution);
        return new OperationsExecutionDetailResponse(
                execution.id(),
                execution.namespace(),
                execution.flowId(),
                branch,
                effectiveStatus,
                ctx.readPlannedTime(execution),
                execution.createdAt(),
                execution.startDate(),
                execution.endDate(),
                OperationsForceSuccess.actualDurationMs(
                        execution, ctx.durationMs(execution.startDate(), execution.endDate())),
                ctx.rerunnable(effectiveStatus),
                ctx.stoppable(effectiveStatus),
                taskRuns,
                execution.inputs() == null ? Map.of() : execution.inputs(),
                execution.labels() == null ? Map.of() : execution.labels(),
                parameterDetail.status(),
                parameterDetail.parameters(),
                resolveParameterSnapshotChanged(execution),
                classification.rerun(),
                classification.rerunType(),
                classification.retryAttempt(),
                classification.partialRerun(),
                classification.rerunSelectedTaskCount(),
                classification.rerunTotalTaskCount(),
                OperationsForceSuccess.canMarkSuccess(effectiveStatus),
                OperationsForceSuccess.isForceSuccess(execution),
                OperationsForceSuccess.forceSuccessBy(execution),
                OperationsForceSuccess.forceSuccessAt(execution),
                flowPath,
                graphResult.nodes(),
                graphResult.edges()
        );
    }

    @Nullable
    private String resolveFlowPath(Long groupId, @Nullable String branch, KestraExecutionSnapshot execution) {
        String labelFlowPath = ctx.labels(execution).get("wbdataFlowPath");
        if (!ctx.isBlank(labelFlowPath)) {
            return labelFlowPath.trim();
        }
        var indexService = ctx.getOfflineFlowIndexService();
        if (indexService == null || ctx.isBlank(execution.flowId())) {
            return null;
        }
        try {
            return indexService.findFlowPath(groupId, branch, execution.flowId());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private Map<String, String> extractNonSystemInputs(@Nullable Map<String, String> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        inputs.forEach((key, value) -> {
            if (!ctx.isBlank(key) && !OperationsExecutionContext.SYSTEM_INPUT_KEYS.contains(key) && value != null) {
                result.put(key, value);
            }
        });
        return result;
    }

    @Nullable
    private Boolean resolveParameterSnapshotChanged(KestraExecutionSnapshot execution) {
        String originalSnapshotId = ctx.labels(execution).get(ExecutionParameterSnapshotRegistry.LABEL_KEY);
        String currentSnapshotId;
        try {
            currentSnapshotId = FlowParameterMetadata.readSnapshotId(
                    ctx.kestraClient.getFlowSource(execution.namespace(), execution.flowId()));
        } catch (RuntimeException ex) {
            return null;
        }
        boolean originalHas = originalSnapshotId != null && !originalSnapshotId.isBlank();
        boolean currentHas = currentSnapshotId != null && !currentSnapshotId.isBlank();
        if (originalHas != currentHas) {
            return Boolean.TRUE;
        }
        return originalHas && !originalSnapshotId.equals(currentSnapshotId);
    }

    private ExecutionTaskRun toTaskRun(KestraTaskRunSnapshot taskRun) {
        return ExecutionTaskRun.of(
                taskRun.taskId(),
                taskRun.status(),
                taskRun.startDate(),
                taskRun.endDate(),
                taskRun.exitCode(),
                null
        );
    }

    private boolean isUserTaskRun(KestraTaskRunSnapshot taskRun) {
        String taskId = taskRun.taskId();
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        String normalized = taskId.trim();
        return !"flow_dag".equals(normalized) && !normalized.startsWith("parallel_");
    }

    private ExecutionLogEntry toLogEntry(KestraLogEntry log) {
        return new ExecutionLogEntry(
                log.timestamp(),
                log.taskId(),
                log.level(),
                log.message()
        );
    }
}
