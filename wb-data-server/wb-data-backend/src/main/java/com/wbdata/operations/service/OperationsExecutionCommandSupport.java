package com.wbdata.operations.service;

import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.parameter.dto.FlowParameterSnapshot;
import com.wbdata.offline.parameter.service.ExecutionTimeContext;
import com.wbdata.offline.parameter.service.FlowParameterMetadata;
import com.wbdata.offline.service.OfflineFlowInspector;
import com.wbdata.operations.dto.OperationsExecutionRerunContextResponse;
import com.wbdata.operations.dto.OperationsExecutionRerunResponse;
import com.wbdata.operations.entity.WbOperationExecutionAction;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Execution mutating commands (rerun, partial rerun, stop, mark-success)
 * with audit action persistence and compensating stop on rerun audit failure.
 */
@Slf4j
final class OperationsExecutionCommandSupport {

    private final OperationsExecutionContext ctx;

    OperationsExecutionCommandSupport(OperationsExecutionContext ctx) {
        this.ctx = ctx;
    }

    OperationsExecutionRerunResponse rerunExecution(Long groupId,
                                                    Long requestedBy,
                                                    String executionId,
                                                    boolean reuseManualOverrides) {
        return rerunExecution(groupId, requestedBy, executionId, reuseManualOverrides, null);
    }

    OperationsExecutionRerunResponse rerunExecution(Long groupId,
                                                    Long requestedBy,
                                                    String executionId,
                                                    boolean reuseManualOverrides,
                                                    List<String> selectedTaskIds) {
        OperationsExecutionContext.Scope scope = ctx.loadScope(groupId);
        KestraExecutionSnapshot original = ctx.requireAccessibleExecution(scope, executionId);
        if (!ctx.rerunnable(OperationsForceSuccess.effectiveStatus(original))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前状态不支持重跑");
        }

        String currentFlowSource = selectedTaskIds != null
                ? ctx.requireCurrentFlowSourceForRerun(original.namespace(), original.flowId())
                : ctx.kestraClient.getFlowSource(original.namespace(), original.flowId());
        OperationsRerunGraphPlanner.SelectionResolution selection;
        if (selectedTaskIds != null) {
            OfflineFlowInspector.InspectedGraph graph = ctx.flowInspector.inspectGraph(currentFlowSource);
            OperationsExecutionRerunContextResponse context = OperationsRerunGraphPlanner.buildContext(original, graph);
            selection = OperationsRerunGraphPlanner.resolveSelection(context, selectedTaskIds);
        } else {
            selection = new OperationsRerunGraphPlanner.SelectionResolution(false, List.of(), 0);
        }

        Map<String, String> rerunInputs = resolveRerunInputs(
                groupId, original, currentFlowSource, reuseManualOverrides);
        Set<String> originalOverrideKeys =
                ctx.splitLabelValues(ctx.labels(original).get(OperationsExecutionContext.PARAMETER_OVERRIDE_KEYS_LABEL));
        String rerunOverrideKeys = reuseManualOverrides && !originalOverrideKeys.isEmpty()
                ? String.join("---", originalOverrideKeys)
                : OperationsExecutionContext.NO_PARAMETER_OVERRIDES_LABEL_VALUE;
        Map<String, String> executionLabels = new LinkedHashMap<>();
        executionLabels.put(OperationsExecutionContext.PARAMETER_OVERRIDE_KEYS_LABEL, rerunOverrideKeys);
        Instant originalPlannedTime = ctx.readPlannedTime(original);
        if (originalPlannedTime != null) {
            executionLabels.put(OperationsExecutionContext.PLANNED_TIME_LABEL, originalPlannedTime.toString());
        }
        String backfillKey = ctx.blankToNull(ctx.labels(original).get(BackfillService.LABEL_BACKFILL_KEY));
        if (backfillKey != null) {
            executionLabels.put(BackfillService.LABEL_BACKFILL_KEY, backfillKey);
        }
        if (selection.partial()) {
            rerunInputs.put(OfflineFlowInspector.RERUN_TASKS_INPUT,
                    String.join(",", selection.orderedSelectedTaskIds()));
            executionLabels.put(OperationsRerunClassifier.RERUN_SELECTED_COUNT_LABEL,
                    String.valueOf(selection.orderedSelectedTaskIds().size()));
            executionLabels.put(OperationsRerunClassifier.RERUN_TOTAL_COUNT_LABEL,
                    String.valueOf(selection.totalNodeCount()));
        }

        KestraExecutionSnapshot rerun = ctx.kestraClient.createExecution(
                original.namespace(),
                original.flowId(),
                Map.copyOf(rerunInputs),
                Map.copyOf(executionLabels));

        WbOperationExecutionAction action = buildAuditAction(
                groupId, "RERUN", original.id(), rerun.id(), original.namespace(), original.flowId(), requestedBy);
        insertAuditOrStopExecution(action, rerun.id());

        return new OperationsExecutionRerunResponse(
                original.id(),
                rerun.id(),
                rerun.namespace(),
                rerun.flowId(),
                rerun.status(),
                rerun.createdAt()
        );
    }

    void stopExecution(Long groupId, Long requestedBy, String executionId) {
        OperationsExecutionContext.Scope scope = ctx.loadScope(groupId);
        KestraExecutionSnapshot execution = ctx.requireAccessibleExecution(scope, executionId);
        if (!ctx.stoppable(execution.status())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前状态不支持停止");
        }
        ctx.kestraClient.killExecution(execution.id());

        WbOperationExecutionAction action = buildAuditAction(
                groupId, "STOP", execution.id(), null, execution.namespace(), execution.flowId(), requestedBy);
        try {
            ctx.actionMapper.insert(action);
        } catch (RuntimeException ex) {
            log.warn("停止执行 {} 成功，但写入操作审计记录失败", execution.id(), ex);
        }
    }

    void markExecutionSuccess(Long groupId, Long requestedBy, String operatorName, String executionId) {
        OperationsExecutionContext.Scope scope = ctx.loadScope(groupId);
        KestraExecutionSnapshot execution = ctx.requireAccessibleExecution(scope, executionId);
        String effectiveStatus = OperationsForceSuccess.effectiveStatus(execution);
        if (!OperationsForceSuccess.canMarkSuccess(effectiveStatus)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前状态不支持置成功");
        }
        Map<String, String> mergedLabels = OperationsForceSuccess.buildMergedLabels(
                execution.labels(),
                ctx.blankToNull(operatorName),
                Instant.now()
        );
        ctx.kestraClient.setExecutionLabels(execution.id(), mergedLabels);
        ctx.kestraClient.changeExecutionStatus(execution.id(), "SUCCESS");

        WbOperationExecutionAction action = buildAuditAction(
                groupId, "MARK_SUCCESS", execution.id(), null, execution.namespace(), execution.flowId(), requestedBy);
        try {
            ctx.actionMapper.insert(action);
        } catch (RuntimeException ex) {
            log.warn("置成功执行 {} 成功，但写入操作审计记录失败", execution.id(), ex);
        }
    }

    private WbOperationExecutionAction buildAuditAction(Long groupId,
                                                        String actionType,
                                                        String originalExecutionId,
                                                        String newExecutionId,
                                                        String namespace,
                                                        String flowId,
                                                        Long requestedBy) {
        WbOperationExecutionAction action = new WbOperationExecutionAction();
        action.setGroupId(groupId);
        action.setActionType(actionType);
        action.setOriginalExecutionId(originalExecutionId);
        action.setNewExecutionId(newExecutionId);
        action.setNamespace(namespace);
        action.setFlowId(flowId);
        action.setRequestedBy(requestedBy);
        action.setRequestedAt(LocalDateTime.now());
        return action;
    }

    private Map<String, String> resolveRerunInputs(Long groupId,
                                                   KestraExecutionSnapshot original,
                                                   String currentFlowSource,
                                                   boolean reuseManualOverrides) {
        Map<String, String> rerunInputs = new LinkedHashMap<>();
        Map<String, String> originalInputs = original.inputs() == null ? Map.of() : original.inputs();
        Set<String> originalOverrideKeys =
                ctx.splitLabelValues(ctx.labels(original).get(OperationsExecutionContext.PARAMETER_OVERRIDE_KEYS_LABEL));
        String currentSnapshotId = FlowParameterMetadata.readSnapshotId(currentFlowSource);
        FlowParameterSnapshot currentSnapshot =
                currentSnapshotId == null || currentSnapshotId.isBlank()
                        ? null
                        : ctx.parameterSnapshotRegistry.find(groupId, currentSnapshotId)
                        .orElseThrow(() -> new ResponseStatusException(
                                HttpStatus.BAD_REQUEST, "当前任务 的参数快照已不可用，无法重跑"));
        if (reuseManualOverrides && !originalOverrideKeys.isEmpty()) {
            if (currentSnapshot == null) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "当前任务 没有参数定义，无法沿用原执行的手动覆盖值");
            }
            for (String overrideKey : originalOverrideKeys) {
                String value = originalInputs.get(overrideKey);
                if (value == null) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "原执行的手动参数值不完整，无法重跑");
                }
                if (!definesParameter(currentSnapshot, overrideKey)) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "参数 " + overrideKey + " 在当前任务 参数中已不存在，无法沿用覆盖值重跑");
                }
                rerunInputs.put(overrideKey, value);
            }
        }
        // 计划时间转发给所有声明了该 input 的 flow：参数体系（计划时间参数）与依赖闸门都会声明它；
        // 重跑该期靠它让闸门与参数拿到原业务期，而不是重跑时刻
        boolean forwardsPlannedTime = (currentSnapshot != null && hasPlannedTimeParameter(currentSnapshot))
                || FlowParameterMetadata.declaresInput(currentFlowSource, ExecutionTimeContext.PLANNED_TIME_INPUT);
        if (forwardsPlannedTime) {
            Instant plannedTime = ctx.readPlannedTime(original);
            if (plannedTime == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "原执行缺少计划时间，无法重跑");
            }
            rerunInputs.put(ExecutionTimeContext.PLANNED_TIME_INPUT, plannedTime.toString());
        }
        return rerunInputs;
    }

    private boolean definesParameter(FlowParameterSnapshot snapshot, String key) {
        return snapshot.definitions().stream().anyMatch(definition -> key.equals(definition.key()));
    }

    private boolean hasPlannedTimeParameter(FlowParameterSnapshot snapshot) {
        return snapshot.definitions().stream()
                .anyMatch(definition -> "SYSTEM_TIME".equals(definition.valueSource())
                        && "PLANNED_TIME".equals(
                        definition.timeBasis() == null ? "PLANNED_TIME" : definition.timeBasis()));
    }

    private void insertAuditOrStopExecution(WbOperationExecutionAction action, String createdExecutionId) {
        try {
            int affectedRows = ctx.actionMapper.insert(action);
            if (affectedRows != 1) {
                throw new IllegalStateException("审计记录未写入");
            }
        } catch (RuntimeException ex) {
            stopCreatedExecutionAfterAuditFailure(createdExecutionId, ex);
        }
    }

    private void stopCreatedExecutionAfterAuditFailure(String createdExecutionId, RuntimeException ex) {
        try {
            ctx.kestraClient.killExecution(createdExecutionId);
        } catch (RuntimeException killException) {
            ex.addSuppressed(killException);
        }
        throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "重跑审计记录写入失败，已尝试停止新执行", ex);
    }
}
