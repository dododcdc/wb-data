package com.wbdata.alert.service;

import com.wbdata.alert.config.AlertProperties;
import com.wbdata.alert.entity.WbAlertChannel;
import com.wbdata.alert.entity.WbAlertDeliveryLog;
import com.wbdata.alert.entity.WbAlertRule;
import com.wbdata.alert.enums.AlertDeliveryStatus;
import com.wbdata.alert.enums.AlertEventType;
import com.wbdata.alert.enums.AlertScopeType;
import com.wbdata.alert.mapper.WbAlertDeliveryLogMapper;
import com.wbdata.alert.sender.AlertMessage;
import com.wbdata.alert.sender.AlertPayloadFormatter;
import com.wbdata.alert.sender.AlertWebhookSender;
import com.wbdata.offline.config.OfflineKestraProperties;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.kestra.KestraTaskRunSnapshot;
import com.wbdata.offline.yaml.KestraTaskModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Slf4j
@Service
@RequiredArgsConstructor
public class AlertEvaluationService {

    private static final String SYSTEM_NAMESPACE = "system";

    private final WbAlertDeliveryLogMapper deliveryLogMapper;
    private final AlertChannelService channelService;
    private final AlertDeliveryService deliveryService;
    private final AlertWebhookSender webhookSender;
    private final AlertJsonCodec jsonCodec;
    private final AlertProperties alertProperties;
    private final OfflineKestraProperties kestraProperties;

    public record NamespaceEvalContext(
            Long groupId,
            String groupName,
            String branch,
            String namespace,
            List<WbAlertRule> rules,
            Map<Long, WbAlertChannel> channelMap,
            Map<String, WbOfflineFlowIndex> flowByFlowId,
            Map<Long, String> ownerNameByUserId,
            Instant now
    ) {
    }

    public int evaluateNamespace(NamespaceEvalContext ctx,
                                 List<KestraExecutionSnapshot> terminalExecutions,
                                 List<KestraExecutionSnapshot> activeExecutions) {
        if (isNonOperationsNamespace(ctx.namespace()) || ctx.rules() == null || ctx.rules().isEmpty()) {
            return 0;
        }
        int dispatched = 0;

        if (activeExecutions != null) {
            for (KestraExecutionSnapshot execution : activeExecutions) {
                if (isInvalidOrNonOps(execution)) {
                    continue;
                }
                FlowMetadata meta = resolveFlowMeta(execution, ctx.flowByFlowId(), ctx.ownerNameByUserId());
                Instant startedAt = execution.startDate() != null ? execution.startDate() : execution.createdAt();
                if (startedAt == null) {
                    continue;
                }
                long elapsedMinutes = Math.max(0L, Duration.between(startedAt, ctx.now()).toMinutes());
                for (WbAlertRule rule : ctx.rules()) {
                    if (!Boolean.TRUE.equals(rule.getOnTimeout()) || rule.getTimeoutMinutes() == null || rule.getTimeoutMinutes() < 1) {
                        continue;
                    }
                    if (!matchesRule(rule, ctx.branch(), meta)) {
                        continue;
                    }
                    if (elapsedMinutes >= rule.getTimeoutMinutes()) {
                        String reason = "任务已运行 " + elapsedMinutes + " 分钟，超过告警阈值 " + rule.getTimeoutMinutes() + " 分钟";
                        dispatched += triggerRuleChannels(
                                ctx, rule, execution, meta, AlertEventType.TIMEOUT, reason, elapsedMinutes, ctx.now()
                        );
                    }
                }
            }
        }

        if (terminalExecutions != null && !terminalExecutions.isEmpty()) {
            // 按事件完成时间正序评估，确保同一批中的「失败 -> 快速重跑成功」先记失败再触发恢复通知
            List<KestraExecutionSnapshot> orderedTerminal = terminalExecutions.stream()
                    .filter(exec -> !isInvalidOrNonOps(exec))
                    .sorted(Comparator.comparing(exec -> resolveEventInstant(exec, ctx.now())))
                    .toList();

            for (KestraExecutionSnapshot execution : orderedTerminal) {
                String status = execution.status() == null ? "" : execution.status().trim().toUpperCase();
                FlowMetadata meta = resolveFlowMeta(execution, ctx.flowByFlowId(), ctx.ownerNameByUserId());
                Instant eventTime = clampEventInstant(resolveEventInstant(execution, ctx.now()), ctx.now());

                for (WbAlertRule rule : ctx.rules()) {
                    if (!matchesRule(rule, ctx.branch(), meta)) {
                        continue;
                    }
                    if ("FAILED".equals(status)) {
                        if (!Boolean.TRUE.equals(rule.getOnFailed())) {
                            continue;
                        }
                        boolean gateFailed = isGateFailed(execution);
                        if (gateFailed && Boolean.TRUE.equals(rule.getExcludeGateFailed())) {
                            continue;
                        }
                        AlertEventType eventType = gateFailed ? AlertEventType.GATE_FAILED : AlertEventType.FAILED;
                        String reason = gateFailed
                                ? "执行在上游门禁节点阻断失败（等待上游超时或上一期失败暂停）"
                                : buildFailedNodesReason(execution);
                        dispatched += triggerRuleChannels(
                                ctx, rule, execution, meta, eventType, reason, resolveDurationMinutes(execution), eventTime
                        );
                    } else if ("KILLED".equals(status) || "CANCELLED".equals(status)) {
                        if (!Boolean.TRUE.equals(rule.getOnKilled())) {
                            continue;
                        }
                        String reason = "KILLED".equals(status) ? "任务执行已被停止" : "任务执行已被取消";
                        dispatched += triggerRuleChannels(
                                ctx, rule, execution, meta, AlertEventType.KILLED, reason, resolveDurationMinutes(execution), eventTime
                        );
                    } else if ("SUCCESS".equals(status)) {
                        if (!Boolean.TRUE.equals(rule.getOnRecovery())) {
                            continue;
                        }
                        if (shouldTriggerRecovery(ctx.groupId(), rule.getId(), ctx.branch(), execution, eventTime)) {
                            String reason = "该任务此前曾触发异常告警，本次运维执行已成功恢复";
                            dispatched += triggerRuleChannels(
                                    ctx, rule, execution, meta, AlertEventType.RECOVERY, reason, resolveDurationMinutes(execution), eventTime
                            );
                        }
                    }
                }
            }
        }
        return dispatched;
    }

    private boolean isInvalidOrNonOps(@Nullable KestraExecutionSnapshot execution) {
        return execution == null
                || execution.id() == null
                || execution.flowId() == null
                || isNonOperationsNamespace(execution.namespace());
    }

    boolean isNonOperationsNamespace(@Nullable String namespace) {
        if (namespace == null || namespace.isBlank()) {
            return true;
        }
        if (SYSTEM_NAMESPACE.equals(namespace)) {
            return true;
        }
        String debugPrefix = kestraProperties.getDebugNamespacePrefix();
        return debugPrefix != null && !debugPrefix.isBlank() && namespace.startsWith(debugPrefix);
    }

    boolean matchesRule(WbAlertRule rule, String branch, FlowMetadata meta) {
        if (!Boolean.TRUE.equals(rule.getEnabled())) {
            return false;
        }
        if (rule.getBranch() != null && !rule.getBranch().isBlank() && !rule.getBranch().trim().equals(branch)) {
            return false;
        }
        AlertScopeType scopeType = AlertScopeType.parse(rule.getScopeType());
        if (scopeType == AlertScopeType.ALL_FLOWS) {
            return true;
        }
        if (scopeType == AlertScopeType.SELECTED_FLOWS) {
            List<String> paths = jsonCodec.readStringList(rule.getFlowPathsJson());
            if (paths.isEmpty()) {
                return false;
            }
            if (meta.flowPath() != null && paths.contains(meta.flowPath())) {
                return true;
            }
            return meta.flowId() != null && paths.contains(meta.flowId());
        }
        return false;
    }

    static boolean isGateFailed(KestraExecutionSnapshot execution) {
        if (execution.taskRuns() == null) {
            return false;
        }
        return execution.taskRuns().stream()
                .anyMatch(run -> run != null
                        && KestraTaskModel.GATE_TASK_ID.equals(run.taskId())
                        && "FAILED".equalsIgnoreCase(run.status()));
    }

    private boolean shouldTriggerRecovery(Long groupId,
                                          Long ruleId,
                                          String branch,
                                          KestraExecutionSnapshot execution,
                                          Instant eventTime) {
        WbAlertDeliveryLog latest = deliveryLogMapper.findLatestStateEventForRuleFlow(
                groupId, ruleId, branch, execution.flowId());
        if (latest == null) {
            return false;
        }
        AlertEventType latestType = AlertEventType.parse(latest.getEventType());
        if (latestType == null || !latestType.isProblemEvent()) {
            return false;
        }
        if (Objects.equals(latest.getExecutionId(), execution.id())) {
            // 同一执行实例仅当曾报过超时且最终跑成功时允许恢复
            return latestType == AlertEventType.TIMEOUT;
        }
        if (latest.getTriggeredAt() != null) {
            Instant latestInstant = latest.getTriggeredAt().atZone(ZoneId.systemDefault()).toInstant();
            return !eventTime.isBefore(latestInstant);
        }
        return true;
    }

    private int triggerRuleChannels(NamespaceEvalContext ctx,
                                    WbAlertRule rule,
                                    KestraExecutionSnapshot execution,
                                    FlowMetadata meta,
                                    AlertEventType eventType,
                                    String reason,
                                    @Nullable Long elapsedMinutes,
                                    Instant eventTime) {
        List<Long> channelIds = jsonCodec.readLongList(rule.getChannelIdsJson());
        int count = 0;
        for (Long channelId : channelIds) {
            WbAlertChannel channelEntity = ctx.channelMap().get(channelId);
            if (channelEntity == null || !Boolean.TRUE.equals(channelEntity.getEnabled())) {
                continue;
            }
            AlertChannelService.DecryptedChannel decrypted;
            try {
                decrypted = channelService.decryptChannel(channelEntity);
            } catch (RuntimeException ex) {
                log.error("解密通知渠道凭据失败 channelId={}: {}", channelId, ex.getMessage());
                continue;
            }

            String dedupKey = buildDedupKey(rule.getId(), execution.id(), eventType, channelId);
            AlertMessage message = new AlertMessage(
                    eventType,
                    buildTitle(eventType, meta.flowName()),
                    reason,
                    ctx.groupName(),
                    ctx.branch(),
                    meta.flowName(),
                    meta.flowPath(),
                    meta.flowId(),
                    execution.id(),
                    meta.ownerName(),
                    Boolean.TRUE.equals(rule.getMentionOwner()),
                    buildDetailUrl(execution.id()),
                    reason,
                    elapsedMinutes,
                    eventTime
            );
            AlertPayloadFormatter.PreparedRequest prepared = webhookSender.prepare(
                    decrypted.channelType(),
                    decrypted.endpointUrl(),
                    decrypted.secret(),
                    message
            );

            LocalDateTime triggeredAt = LocalDateTime.ofInstant(eventTime, ZoneId.systemDefault());
            LocalDateTime createdAt = LocalDateTime.ofInstant(ctx.now(), ZoneId.systemDefault());
            WbAlertDeliveryLog logEntry = new WbAlertDeliveryLog();
            logEntry.setGroupId(ctx.groupId());
            logEntry.setRuleId(rule.getId());
            logEntry.setRuleNameSnapshot(rule.getName());
            logEntry.setChannelId(decrypted.id());
            logEntry.setChannelNameSnapshot(decrypted.name());
            logEntry.setChannelType(decrypted.channelType().name());
            logEntry.setEventType(eventType.name());
            logEntry.setDedupKey(dedupKey);
            logEntry.setBranch(ctx.branch());
            logEntry.setKestraNamespace(ctx.namespace());
            logEntry.setFlowId(meta.flowId());
            logEntry.setFlowPath(meta.flowPath());
            logEntry.setFlowName(meta.flowName());
            logEntry.setExecutionId(execution.id());
            logEntry.setOwnerName(meta.ownerName());
            logEntry.setStatus(AlertDeliveryStatus.PENDING.name());
            logEntry.setRetryCount(0);
            logEntry.setPayloadSummary(prepared.payloadSummary());
            logEntry.setTriggeredAt(triggeredAt);
            logEntry.setCreatedAt(createdAt);

            try {
                deliveryLogMapper.insert(logEntry);
            } catch (DuplicateKeyException ignored) {
                continue;
            }

            deliveryService.dispatchAsync(logEntry, decrypted, prepared);
            count++;
        }
        return count;
    }

    static Instant resolveEventInstant(KestraExecutionSnapshot execution, Instant fallback) {
        if (execution.endDate() != null) {
            return execution.endDate();
        }
        if (execution.startDate() != null) {
            return execution.startDate();
        }
        if (execution.createdAt() != null) {
            return execution.createdAt();
        }
        return fallback;
    }

    private static Instant clampEventInstant(Instant eventInstant, Instant now) {
        return eventInstant.isAfter(now) ? now : eventInstant;
    }

    static String buildDedupKey(Long ruleId, String executionId, AlertEventType eventType, Long channelId) {
        return "rule:" + ruleId + ":exec:" + executionId + ":event:" + eventType.name() + ":ch:" + channelId;
    }

    private static String buildTitle(AlertEventType eventType, String flowName) {
        String prefix = switch (eventType) {
            case FAILED -> "【WB Data 告警】任务执行失败";
            case GATE_FAILED -> "【WB Data 告警】执行上游门禁阻断";
            case TIMEOUT -> "【WB Data 告警】任务运行超时";
            case RECOVERY -> "【WB Data 恢复】任务恢复成功";
            case KILLED -> "【WB Data 告警】执行被中止";
            case TEST -> "【WB Data 测试通知】";
        };
        return flowName == null || flowName.isBlank() ? prefix : prefix + " · " + flowName;
    }

    private static String buildFailedNodesReason(KestraExecutionSnapshot execution) {
        if (execution.taskRuns() == null || execution.taskRuns().isEmpty()) {
            return "任务执行失败，请进入运维中心查看运行日志";
        }
        List<String> failedNodes = execution.taskRuns().stream()
                .filter(run -> run != null && "FAILED".equalsIgnoreCase(run.status()) && run.taskId() != null)
                .map(KestraTaskRunSnapshot::taskId)
                .distinct()
                .limit(5)
                .toList();
        if (failedNodes.isEmpty()) {
            return "任务执行失败，请进入运维中心查看运行日志";
        }
        return "失败节点：" + String.join("、", failedNodes);
    }

    @Nullable
    private String buildDetailUrl(String executionId) {
        String base = alertProperties.getPublicBaseUrl();
        if (base == null || base.isBlank()) {
            return null;
        }
        String normalized = base.trim().replaceAll("/+$", "");
        return normalized + "/operations/executions/" + executionId;
    }

    @Nullable
    private static Long resolveDurationMinutes(KestraExecutionSnapshot execution) {
        Instant start = execution.startDate() != null ? execution.startDate() : execution.createdAt();
        Instant end = execution.endDate();
        if (start == null || end == null || end.isBefore(start)) {
            return null;
        }
        return Duration.between(start, end).toMinutes();
    }

    private static FlowMetadata resolveFlowMeta(KestraExecutionSnapshot execution,
                                                Map<String, WbOfflineFlowIndex> flowByFlowId,
                                                Map<Long, String> ownerNameByUserId) {
        String flowId = execution.flowId();
        WbOfflineFlowIndex indexed = flowByFlowId == null ? null : flowByFlowId.get(flowId);
        String flowPath = indexed == null ? null : indexed.getFlowPath();
        String flowName = deriveFlowName(flowPath, flowId);
        String ownerName = indexed == null || indexed.getOwnerUserId() == null
                ? null
                : ownerNameByUserId.get(indexed.getOwnerUserId());
        return new FlowMetadata(flowId, flowPath, flowName, ownerName);
    }

    static String deriveFlowName(@Nullable String flowPath, @Nullable String flowId) {
        if (flowPath != null && !flowPath.isBlank()) {
            String trimmed = flowPath.trim();
            if (trimmed.endsWith("/flow.yaml")) {
                trimmed = trimmed.substring(0, trimmed.length() - "/flow.yaml".length());
            }
            int slash = trimmed.lastIndexOf('/');
            if (slash >= 0 && slash < trimmed.length() - 1) {
                return trimmed.substring(slash + 1);
            }
            if (!trimmed.isBlank()) {
                return trimmed;
            }
        }
        return flowId == null ? "未知任务" : flowId;
    }

    record FlowMetadata(
            String flowId,
            @Nullable String flowPath,
            String flowName,
            @Nullable String ownerName
    ) {
    }
}
