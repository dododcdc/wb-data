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
import com.wbdata.git.dto.GitSyncConfigResponse;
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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongFunction;

@Slf4j
@Service
@RequiredArgsConstructor
public class AlertEvaluationService {

    private static final String SYSTEM_NAMESPACE = "system";
    private static final Set<String> GIT_SYNC_FAILED_STATES = Set.of("FAILED", "KILLED", "CANCELLED", "FAILED_TO_TRIGGER");
    private static final Duration GIT_SYNC_FRESHNESS_WINDOW = Duration.ofHours(24);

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

    private record DispatchRequest(
            Long groupId,
            String groupName,
            String branch,
            String namespace,
            WbAlertRule rule,
            Map<Long, WbAlertChannel> channelMap,
            FlowMetadata meta,
            @Nullable String executionId,
            AlertEventType eventType,
            String reason,
            @Nullable Long elapsedMinutes,
            @Nullable String detailUrl,
            Instant eventTime,
            Instant now,
            LongFunction<String> dedupKeyFactory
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
                FlowMetadata meta = resolveFlowMeta(execution.flowId(), ctx.flowByFlowId(), ctx.ownerNameByUserId());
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
                        dispatched += dispatchForRule(new DispatchRequest(
                                ctx.groupId(), ctx.groupName(), ctx.branch(), ctx.namespace(),
                                rule, ctx.channelMap(), meta, execution.id(),
                                AlertEventType.TIMEOUT, reason, elapsedMinutes,
                                buildExecutionDetailUrl(execution.id()),
                                ctx.now(), ctx.now(),
                                channelId -> buildDedupKey(rule.getId(), execution.id(), AlertEventType.TIMEOUT, channelId)
                        ));
                    }
                }
            }
        }

        if (terminalExecutions != null && !terminalExecutions.isEmpty()) {
            List<KestraExecutionSnapshot> orderedTerminal = terminalExecutions.stream()
                    .filter(exec -> !isInvalidOrNonOps(exec))
                    .sorted(Comparator.comparing(exec -> resolveEventInstant(exec, ctx.now())))
                    .toList();

            for (KestraExecutionSnapshot execution : orderedTerminal) {
                String status = execution.status() == null ? "" : execution.status().trim().toUpperCase();
                FlowMetadata meta = resolveFlowMeta(execution.flowId(), ctx.flowByFlowId(), ctx.ownerNameByUserId());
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
                        dispatched += dispatchForRule(new DispatchRequest(
                                ctx.groupId(), ctx.groupName(), ctx.branch(), ctx.namespace(),
                                rule, ctx.channelMap(), meta, execution.id(),
                                eventType, reason, resolveDurationMinutes(execution),
                                buildExecutionDetailUrl(execution.id()),
                                eventTime, ctx.now(),
                                channelId -> buildDedupKey(rule.getId(), execution.id(), eventType, channelId)
                        ));
                    } else if ("KILLED".equals(status) || "CANCELLED".equals(status)) {
                        if (!Boolean.TRUE.equals(rule.getOnKilled())) {
                            continue;
                        }
                        String reason = "KILLED".equals(status) ? "任务执行已被停止" : "任务执行已被取消";
                        dispatched += dispatchForRule(new DispatchRequest(
                                ctx.groupId(), ctx.groupName(), ctx.branch(), ctx.namespace(),
                                rule, ctx.channelMap(), meta, execution.id(),
                                AlertEventType.KILLED, reason, resolveDurationMinutes(execution),
                                buildExecutionDetailUrl(execution.id()),
                                eventTime, ctx.now(),
                                channelId -> buildDedupKey(rule.getId(), execution.id(), AlertEventType.KILLED, channelId)
                        ));
                    } else if ("SUCCESS".equals(status)) {
                        if (!Boolean.TRUE.equals(rule.getOnRecovery())) {
                            continue;
                        }
                        if (shouldTriggerRecovery(ctx.groupId(), rule.getId(), ctx.branch(), execution, eventTime)) {
                            String reason = "该任务此前曾触发异常告警，本次运维执行已成功恢复";
                            dispatched += dispatchForRule(new DispatchRequest(
                                    ctx.groupId(), ctx.groupName(), ctx.branch(), ctx.namespace(),
                                    rule, ctx.channelMap(), meta, execution.id(),
                                    AlertEventType.RECOVERY, reason, resolveDurationMinutes(execution),
                                    buildExecutionDetailUrl(execution.id()),
                                    eventTime, ctx.now(),
                                    channelId -> buildDedupKey(rule.getId(), execution.id(), AlertEventType.RECOVERY, channelId)
                            ));
                        }
                    }
                }
            }
        }
        return dispatched;
    }

    /**
     * 精准收集当前分支下命中启用 SLA 规则且已过当日截止时间的任务 flowId 集合，避免无关任务触发 Kestra 查询。
     */
    public Set<String> collectDueSlaFlowIds(List<WbAlertRule> branchRules,
                                            String branch,
                                            Map<String, WbOfflineFlowIndex> flowByFlowId,
                                            Instant now) {
        if (branchRules == null || branchRules.isEmpty() || flowByFlowId == null || flowByFlowId.isEmpty()) {
            return Set.of();
        }
        Set<String> dueFlowIds = new LinkedHashSet<>();
        for (WbAlertRule rule : branchRules) {
            if (!Boolean.TRUE.equals(rule.getEnabled())
                    || !Boolean.TRUE.equals(rule.getOnSlaBreach())
                    || rule.getSlaDeadlineTime() == null
                    || rule.getSlaDeadlineTime().isBlank()) {
                continue;
            }
            for (WbOfflineFlowIndex flow : flowByFlowId.values()) {
                if (flow == null || flow.getFlowId() == null || flow.getFlowId().isBlank()) {
                    continue;
                }
                FlowMetadata meta = resolveFlowMeta(flow.getFlowId(), flowByFlowId, Map.of());
                if (!matchesRule(rule, branch, meta)) {
                    continue;
                }
                if (AlertSlaHelper.evaluateDueWindow(flow, rule.getSlaDeadlineTime(), now).isPresent()) {
                    dueFlowIds.add(flow.getFlowId());
                }
            }
        }
        return dueFlowIds;
    }

    /**
     * 评估 SLA 截止时间未完成告警：
     * - 严格按任务自身运行时区判定当日是否已过截止时间且今日确有计划调度；
     * - 判定当日是否已有成功执行时，优先按 plannedAt（其次 startDate / createdAt）归属业务日，
     *   避免昨日跨零点完成的旧批次误判为今日已达标。
     */
    public int evaluateSlaBreaches(NamespaceEvalContext ctx,
                                   Map<String, List<KestraExecutionSnapshot>> recentSuccessByFlowId) {
        if (isNonOperationsNamespace(ctx.namespace()) || ctx.rules() == null || ctx.rules().isEmpty()
                || ctx.flowByFlowId() == null || ctx.flowByFlowId().isEmpty()) {
            return 0;
        }
        int dispatched = 0;
        for (WbAlertRule rule : ctx.rules()) {
            if (!Boolean.TRUE.equals(rule.getEnabled())
                    || !Boolean.TRUE.equals(rule.getOnSlaBreach())
                    || rule.getSlaDeadlineTime() == null
                    || rule.getSlaDeadlineTime().isBlank()) {
                continue;
            }
            for (WbOfflineFlowIndex flow : ctx.flowByFlowId().values()) {
                if (flow == null || flow.getFlowId() == null || flow.getFlowId().isBlank()) {
                    continue;
                }
                FlowMetadata meta = resolveFlowMeta(flow.getFlowId(), ctx.flowByFlowId(), ctx.ownerNameByUserId());
                if (!matchesRule(rule, ctx.branch(), meta)) {
                    continue;
                }
                Optional<AlertSlaHelper.SlaWindow> dueWindow =
                        AlertSlaHelper.evaluateDueWindow(flow, rule.getSlaDeadlineTime(), ctx.now());
                if (dueWindow.isEmpty()) {
                    continue;
                }
                AlertSlaHelper.SlaWindow window = dueWindow.get();
                List<KestraExecutionSnapshot> successes = recentSuccessByFlowId == null
                        ? List.of()
                        : recentSuccessByFlowId.getOrDefault(flow.getFlowId(), List.of());
                boolean succeededForToday = successes.stream()
                        .filter(exec -> exec != null && "SUCCESS".equalsIgnoreCase(exec.status()))
                        .anyMatch(exec -> !resolveBusinessInstant(exec, ctx.now()).isBefore(window.startOfDay()));
                if (succeededForToday) {
                    continue;
                }

                String reason = "任务在每日截止时间 " + rule.getSlaDeadlineTime()
                        + "（" + window.timezone() + "，业务日 " + window.businessDate() + "）前尚未产出成功执行";
                dispatched += dispatchForRule(new DispatchRequest(
                        ctx.groupId(), ctx.groupName(), ctx.branch(), ctx.namespace(),
                        rule, ctx.channelMap(), meta, null,
                        AlertEventType.SLA_BREACH, reason, null,
                        buildOperationsFlowUrl(ctx.branch(), meta.flowId()),
                        ctx.now(), ctx.now(),
                        channelId -> buildSlaDedupKey(rule.getId(), ctx.branch(), meta.flowId(), window.businessDate(), channelId)
                ));
            }
        }
        return dispatched;
    }

    /**
     * 评估项目组级 Git 同步 Kestra 失败告警（直接复用 wb_git_sync_config 对账结果）：
     * - 覆盖 FAILED / KILLED / CANCELLED / FAILED_TO_TRIGGER；
     * - 校验同步时间新鲜度（不早于规则创建时间且在 24 小时内），防止新建规则或历史日志清理后误报陈年旧失败；
     * - 对过长或含空白的 lastSyncMessage 做摘要哈希，确保 dedup_key 永不超出长度上限。
     */
    public int evaluateGitSyncFailures(Long groupId,
                                       String groupName,
                                       List<WbAlertRule> groupRules,
                                       Map<Long, WbAlertChannel> channelMap,
                                       List<GitSyncConfigResponse> syncConfigs,
                                       Instant now) {
        if (groupRules == null || groupRules.isEmpty() || syncConfigs == null || syncConfigs.isEmpty()) {
            return 0;
        }
        List<WbAlertRule> syncRules = groupRules.stream()
                .filter(rule -> Boolean.TRUE.equals(rule.getEnabled()) && Boolean.TRUE.equals(rule.getOnGitSyncFailed()))
                .toList();
        if (syncRules.isEmpty()) {
            return 0;
        }

        Instant freshnessCutoff = now.minus(GIT_SYNC_FRESHNESS_WINDOW);
        int dispatched = 0;
        for (GitSyncConfigResponse syncConfig : syncConfigs) {
            if (syncConfig == null || !Boolean.TRUE.equals(syncConfig.enabled())) {
                continue;
            }
            String status = syncConfig.lastSyncStatus() == null ? "" : syncConfig.lastSyncStatus().trim().toUpperCase();
            if (!GIT_SYNC_FAILED_STATES.contains(status)) {
                continue;
            }
            String syncMessage = syncConfig.lastSyncMessage();
            if (syncMessage == null || syncMessage.isBlank()) {
                continue;
            }
            Instant syncInstant = syncConfig.lastSyncAt() != null
                    ? clampEventInstant(syncConfig.lastSyncAt().atZone(ZoneId.systemDefault()).toInstant(), now)
                    : now;
            if (syncConfig.lastSyncAt() != null && syncInstant.isBefore(freshnessCutoff)) {
                continue;
            }

            String branch = syncConfig.branch();
            String syncFlowId = syncConfig.syncFlowId() != null && !syncConfig.syncFlowId().isBlank()
                    ? syncConfig.syncFlowId()
                    : ("sync-" + branch);
            String dedupToken = buildCompactSyncToken(status, syncMessage, syncInstant);

            FlowMetadata meta = new FlowMetadata(
                    syncFlowId,
                    null,
                    "分支 " + branch + " 调度同步",
                    null
            );
            String reason = "FAILED_TO_TRIGGER".equals(status)
                    ? "分支「" + branch + "」触发调度同步失败（" + truncateInline(syncMessage, 160) + "），请检查调度引擎连通性与配置"
                    : "分支「" + branch + "」最近一次同步到调度引擎失败（同步执行 ID：" + truncateInline(syncMessage, 80)
                    + "），请检查远程仓库凭据、网络连通性或任务配置";

            for (WbAlertRule rule : syncRules) {
                if (rule.getBranch() != null && !rule.getBranch().isBlank() && !rule.getBranch().trim().equals(branch)) {
                    continue;
                }
                if (rule.getCreatedAt() != null && syncConfig.lastSyncAt() != null
                        && syncConfig.lastSyncAt().isBefore(rule.getCreatedAt())) {
                    continue;
                }
                dispatched += dispatchForRule(new DispatchRequest(
                        groupId, groupName, branch, SYSTEM_NAMESPACE,
                        rule, channelMap, meta, null,
                        AlertEventType.GIT_SYNC_FAILED, reason, null,
                        buildGroupKestraSettingsUrl(),
                        syncInstant, now,
                        channelId -> buildGitSyncDedupKey(rule.getId(), branch, dedupToken, channelId)
                ));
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
        if (latest.getExecutionId() != null && Objects.equals(latest.getExecutionId(), execution.id())) {
            return latestType == AlertEventType.TIMEOUT;
        }
        if (latest.getTriggeredAt() != null) {
            Instant latestInstant = latest.getTriggeredAt().atZone(ZoneId.systemDefault()).toInstant();
            return !eventTime.isBefore(latestInstant);
        }
        return true;
    }

    private int dispatchForRule(DispatchRequest req) {
        if (AlertQuietHours.isInQuietHours(req.rule(), req.now())) {
            log.debug("告警命中免打扰时段，已静默: ruleId={}, eventType={}, flowId={}",
                    req.rule().getId(), req.eventType(), req.meta().flowId());
            return 0;
        }

        List<Long> channelIds = jsonCodec.readLongList(req.rule().getChannelIdsJson());
        int count = 0;
        for (Long channelId : channelIds) {
            WbAlertChannel channelEntity = req.channelMap().get(channelId);
            if (channelEntity == null || !Boolean.TRUE.equals(channelEntity.getEnabled())) {
                continue;
            }
            if (isSuppressedByCooldown(
                    req.groupId(), req.rule(), channelId, req.eventType(),
                    req.branch(), req.meta().flowId(), req.eventTime())) {
                log.debug("告警命中冷却静默期，已跳过: ruleId={}, channelId={}, eventType={}, flowId={}",
                        req.rule().getId(), channelId, req.eventType(), req.meta().flowId());
                continue;
            }

            AlertChannelService.DecryptedChannel decrypted;
            try {
                decrypted = channelService.decryptChannel(channelEntity);
            } catch (RuntimeException ex) {
                log.error("解密通知渠道凭据失败 channelId={}: {}", channelId, ex.getMessage());
                continue;
            }

            String dedupKey = req.dedupKeyFactory().apply(channelId);
            AlertMessage message = new AlertMessage(
                    req.eventType(),
                    buildTitle(req.eventType(), req.meta().flowName()),
                    req.reason(),
                    req.groupName(),
                    req.branch(),
                    req.meta().flowName(),
                    req.meta().flowPath(),
                    req.meta().flowId(),
                    req.executionId(),
                    req.meta().ownerName(),
                    Boolean.TRUE.equals(req.rule().getMentionOwner()),
                    req.detailUrl(),
                    req.reason(),
                    req.elapsedMinutes(),
                    req.eventTime()
            );
            AlertPayloadFormatter.PreparedRequest prepared = webhookSender.prepare(
                    decrypted.channelType(),
                    decrypted.endpointUrl(),
                    decrypted.secret(),
                    message
            );

            LocalDateTime triggeredAt = LocalDateTime.ofInstant(req.eventTime(), ZoneId.systemDefault());
            LocalDateTime createdAt = LocalDateTime.ofInstant(req.now(), ZoneId.systemDefault());
            WbAlertDeliveryLog logEntry = new WbAlertDeliveryLog();
            logEntry.setGroupId(req.groupId());
            logEntry.setRuleId(req.rule().getId());
            logEntry.setRuleNameSnapshot(req.rule().getName());
            logEntry.setChannelId(decrypted.id());
            logEntry.setChannelNameSnapshot(decrypted.name());
            logEntry.setChannelType(decrypted.channelType().name());
            logEntry.setEventType(req.eventType().name());
            logEntry.setDedupKey(dedupKey);
            logEntry.setBranch(req.branch());
            logEntry.setKestraNamespace(req.namespace());
            logEntry.setFlowId(req.meta().flowId());
            logEntry.setFlowPath(req.meta().flowPath());
            logEntry.setFlowName(req.meta().flowName());
            logEntry.setExecutionId(req.executionId());
            logEntry.setOwnerName(req.meta().ownerName());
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

    private boolean isSuppressedByCooldown(Long groupId,
                                           WbAlertRule rule,
                                           Long channelId,
                                           AlertEventType eventType,
                                           String branch,
                                           String flowId,
                                           Instant eventTime) {
        if (!eventType.supportsCooldown()) {
            return false;
        }
        Integer cooldownMinutes = rule.getCooldownMinutes();
        if (cooldownMinutes == null || cooldownMinutes < 1) {
            return false;
        }
        LocalDateTime since = LocalDateTime.ofInstant(
                eventTime.minus(Duration.ofMinutes(cooldownMinutes)),
                ZoneId.systemDefault()
        );
        return deliveryLogMapper.countRecentDeliveriesForCooldown(
                groupId, rule.getId(), channelId, eventType.name(), branch, flowId, since) > 0;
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

    static Instant resolveBusinessInstant(KestraExecutionSnapshot execution, Instant fallback) {
        if (execution.plannedAt() != null) {
            return execution.plannedAt();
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

    static String buildSlaDedupKey(Long ruleId, String branch, String flowId, String businessDate, Long channelId) {
        return "rule:" + ruleId + ":sla:" + branch + ":" + flowId + ":" + businessDate + ":ch:" + channelId;
    }

    static String buildGitSyncDedupKey(Long ruleId, String branch, String dedupToken, Long channelId) {
        return "rule:" + ruleId + ":gitsync:" + branch + ":" + dedupToken + ":ch:" + channelId;
    }

    static String buildCompactSyncToken(String status, String syncMessage, Instant syncInstant) {
        String trimmed = syncMessage.trim();
        if (!"FAILED_TO_TRIGGER".equals(status) && trimmed.length() <= 64 && !containsWhitespace(trimmed)) {
            return trimmed;
        }
        return "h-" + syncInstant.getEpochSecond() + "-" + shortSha256(status + ":" + trimmed);
    }

    private static boolean containsWhitespace(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isWhitespace(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static String shortSha256(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException ex) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private static String truncateInline(String raw, int maxLen) {
        String cleaned = raw.replace('\r', ' ').replace('\n', ' ').trim();
        return cleaned.length() > maxLen ? cleaned.substring(0, maxLen) + "..." : cleaned;
    }

    private static String buildTitle(AlertEventType eventType, String flowName) {
        String prefix = switch (eventType) {
            case FAILED -> "【WB Data 告警】任务执行失败";
            case GATE_FAILED -> "【WB Data 告警】执行上游门禁阻断";
            case TIMEOUT -> "【WB Data 告警】任务运行超时";
            case SLA_BREACH -> "【WB Data 告警】SLA 截止时间未完成";
            case QUALITY_WARN -> "【WB Data 告警】数据质量校验未通过";
            case GIT_SYNC_FAILED -> "【WB Data 告警】Git 同步调度失败";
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
    private String buildExecutionDetailUrl(@Nullable String executionId) {
        String base = normalizedPublicBaseUrl();
        if (base == null || executionId == null || executionId.isBlank()) {
            return null;
        }
        return base + "/operations/executions/" + URLEncoder.encode(executionId, StandardCharsets.UTF_8);
    }

    @Nullable
    private String buildOperationsFlowUrl(String branch, String flowId) {
        String base = normalizedPublicBaseUrl();
        if (base == null) {
            return null;
        }
        return base + "/operations?branch=" + URLEncoder.encode(branch, StandardCharsets.UTF_8)
                + "&flowId=" + URLEncoder.encode(flowId, StandardCharsets.UTF_8);
    }

    @Nullable
    private String buildGroupKestraSettingsUrl() {
        String base = normalizedPublicBaseUrl();
        if (base == null) {
            return null;
        }
        return base + "/group-settings?tab=kestra";
    }

    @Nullable
    private String normalizedPublicBaseUrl() {
        String base = alertProperties.getPublicBaseUrl();
        if (base == null || base.isBlank()) {
            return null;
        }
        return base.trim().replaceAll("/+$", "");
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

    private static FlowMetadata resolveFlowMeta(String flowId,
                                                Map<String, WbOfflineFlowIndex> flowByFlowId,
                                                Map<Long, String> ownerNameByUserId) {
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
