package com.wbdata.alert.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.alert.config.AlertProperties;
import com.wbdata.alert.entity.WbAlertChannel;
import com.wbdata.alert.entity.WbAlertDeliveryLog;
import com.wbdata.alert.entity.WbAlertRule;
import com.wbdata.alert.enums.AlertChannelType;
import com.wbdata.alert.enums.AlertEventType;
import com.wbdata.alert.mapper.WbAlertDeliveryLogMapper;
import com.wbdata.alert.sender.AlertPayloadFormatter;
import com.wbdata.alert.sender.AlertWebhookSender;
import com.wbdata.git.dto.GitSyncConfigResponse;
import com.wbdata.offline.config.OfflineKestraProperties;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.kestra.KestraTaskRunSnapshot;
import com.wbdata.offline.yaml.KestraTaskModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AlertEvaluationServiceTest {

    @Mock
    private WbAlertDeliveryLogMapper deliveryLogMapper;
    @Mock
    private AlertChannelService channelService;
    @Mock
    private AlertDeliveryService deliveryService;
    @Mock
    private AlertWebhookSender webhookSender;

    private AlertEvaluationService evaluationService;
    private WbAlertChannel enabledChannel;
    private WbOfflineFlowIndex ordersFlow;

    @BeforeEach
    void setUp() {
        AlertProperties alertProperties = new AlertProperties();
        alertProperties.setPublicBaseUrl("https://data.example.com");
        OfflineKestraProperties kestraProperties = new OfflineKestraProperties();
        kestraProperties.setDebugNamespacePrefix("wb-debug-g");

        evaluationService = new AlertEvaluationService(
                deliveryLogMapper,
                channelService,
                deliveryService,
                webhookSender,
                new AlertJsonCodec(new ObjectMapper()),
                alertProperties,
                kestraProperties
        );

        enabledChannel = new WbAlertChannel();
        enabledChannel.setId(10L);
        enabledChannel.setGroupId(1L);
        enabledChannel.setName("数仓告警群");
        enabledChannel.setChannelType("FEISHU");
        enabledChannel.setEnabled(true);

        ordersFlow = new WbOfflineFlowIndex();
        ordersFlow.setGroupId(1L);
        ordersFlow.setBranch("main");
        ordersFlow.setFlowId("ods-orders");
        ordersFlow.setFlowPath("_flows/ods/ods_orders/flow.yaml");
        ordersFlow.setOwnerUserId(7L);
    }

    private void stubChannelAndSender() {
        when(channelService.decryptChannel(enabledChannel)).thenReturn(
                new AlertChannelService.DecryptedChannel(10L, "数仓告警群", AlertChannelType.FEISHU, "https://example.com/hook", null, true)
        );
        when(webhookSender.prepare(any(), any(), any(), any())).thenReturn(
                new AlertPayloadFormatter.PreparedRequest("https://example.com/hook", "{}", Map.of(), "summary")
        );
    }

    private AlertEvaluationService.NamespaceEvalContext evalCtx(String namespace, List<WbAlertRule> rules, Instant now) {
        return new AlertEvaluationService.NamespaceEvalContext(
                1L, "数仓", "main", namespace, rules,
                Map.of(10L, enabledChannel),
                Map.of("ods-orders", ordersFlow),
                Map.of(7L, "张三"),
                now
        );
    }

    @Test
    void ignoresDebugNamespaceCompletely() {
        WbAlertRule rule = baseRule("ALL_FLOWS", "[]");
        KestraExecutionSnapshot debugExec = execution("exec-debug", "wb-debug-g1-u2", "ods-orders", "FAILED",
                Instant.parse("2026-12-24T10:00:00Z"), Instant.parse("2026-12-24T10:05:00Z"), List.of());

        int count = evaluationService.evaluateNamespace(
                evalCtx("wb-debug-g1-u2", List.of(rule), Instant.parse("2026-12-24T10:06:00Z")),
                List.of(debugExec), List.of()
        );
        assertThat(count).isZero();
        verify(deliveryLogMapper, never()).insert(any());
    }

    @Test
    void distinguishesGateFailureAndRespectsExcludeGateFailedFlag() {
        stubChannelAndSender();
        WbAlertRule includeGateRule = baseRule("SELECTED_FLOWS", "[\"_flows/ods/ods_orders/flow.yaml\"]");
        includeGateRule.setId(1L);
        includeGateRule.setExcludeGateFailed(false);

        WbAlertRule excludeGateRule = baseRule("SELECTED_FLOWS", "[\"_flows/ods/ods_orders/flow.yaml\"]");
        excludeGateRule.setId(2L);
        excludeGateRule.setExcludeGateFailed(true);

        KestraExecutionSnapshot gateFailedExec = execution(
                "exec-gate-1", "g1-main", "ods-orders", "FAILED",
                Instant.parse("2026-12-24T01:00:00Z"), Instant.parse("2026-12-24T02:00:00Z"),
                List.of(new KestraTaskRunSnapshot(KestraTaskModel.GATE_TASK_ID, "FAILED",
                        Instant.parse("2026-12-24T01:00:00Z"), Instant.parse("2026-12-24T02:00:00Z")))
        );

        int count = evaluationService.evaluateNamespace(
                evalCtx("g1-main", List.of(includeGateRule, excludeGateRule), Instant.parse("2026-12-24T02:01:00Z")),
                List.of(gateFailedExec), List.of()
        );

        assertThat(count).isEqualTo(1);
        ArgumentCaptor<WbAlertDeliveryLog> captor = ArgumentCaptor.forClass(WbAlertDeliveryLog.class);
        verify(deliveryLogMapper, times(1)).insert(captor.capture());
        assertThat(captor.getValue().getRuleId()).isEqualTo(1L);
        assertThat(captor.getValue().getEventType()).isEqualTo(AlertEventType.GATE_FAILED.name());
    }

    @Test
    void triggersTimeoutWhenElapsedReachesThresholdAndSkipsDuplicate() {
        stubChannelAndSender();
        WbAlertRule rule = baseRule("ALL_FLOWS", "[]");
        rule.setId(3L);
        rule.setOnFailed(false);
        rule.setOnTimeout(true);
        rule.setTimeoutMinutes(30);

        Instant now = Instant.parse("2026-12-24T10:35:00Z");
        KestraExecutionSnapshot runningTooLong = execution("exec-long", "g1-main", "ods-orders", "RUNNING",
                Instant.parse("2026-12-24T10:00:00Z"), null, List.of());
        KestraExecutionSnapshot runningShort = execution("exec-short", "g1-main", "ods-orders", "RUNNING",
                Instant.parse("2026-12-24T10:20:00Z"), null, List.of());

        when(deliveryLogMapper.insert(any(WbAlertDeliveryLog.class)))
                .thenReturn(1)
                .thenThrow(new DuplicateKeyException("duplicate dedup_key"));

        int first = evaluationService.evaluateNamespace(
                evalCtx("g1-main", List.of(rule), now),
                List.of(), List.of(runningTooLong, runningShort)
        );
        int second = evaluationService.evaluateNamespace(
                evalCtx("g1-main", List.of(rule), now.plusSeconds(30)),
                List.of(), List.of(runningTooLong, runningShort)
        );

        assertThat(first).isEqualTo(1);
        assertThat(second).isZero();
        verify(deliveryService, times(1)).dispatchAsync(any(), any(), any());
    }

    @Test
    void evaluatesBatchChronologicallySoFastRerunTriggersRecovery() {
        stubChannelAndSender();
        WbAlertRule rule = baseRule("ALL_FLOWS", "[]");
        rule.setId(4L);
        rule.setOnRecovery(true);

        List<WbAlertDeliveryLog> persisted = new ArrayList<>();
        doAnswer(inv -> {
            WbAlertDeliveryLog item = inv.getArgument(0);
            persisted.add(item);
            return 1;
        }).when(deliveryLogMapper).insert(any(WbAlertDeliveryLog.class));

        when(deliveryLogMapper.findLatestStateEventForRuleFlow(1L, 4L, "main", "ods-orders"))
                .thenAnswer(inv -> persisted.isEmpty() ? null : persisted.getLast());

        // Kestra 默认按倒序返回：更新的 SUCCESS 在前，旧的 FAILED 在后
        KestraExecutionSnapshot rerunSuccess = execution("exec-ok-2", "g1-main", "ods-orders", "SUCCESS",
                Instant.parse("2026-12-24T08:00:10Z"), Instant.parse("2026-12-24T08:00:20Z"), List.of());
        KestraExecutionSnapshot earlierFail = execution("exec-fail-1", "g1-main", "ods-orders", "FAILED",
                Instant.parse("2026-12-24T08:00:00Z"), Instant.parse("2026-12-24T08:00:05Z"), List.of());

        int count = evaluationService.evaluateNamespace(
                evalCtx("g1-main", List.of(rule), Instant.parse("2026-12-24T08:00:30Z")),
                List.of(rerunSuccess, earlierFail), List.of()
        );

        assertThat(count).isEqualTo(2);
        assertThat(persisted).extracting(WbAlertDeliveryLog::getEventType)
                .containsExactly(AlertEventType.FAILED.name(), AlertEventType.RECOVERY.name());
        assertThat(persisted.get(0).getTriggeredAt())
                .isEqualTo(LocalDateTime.ofInstant(Instant.parse("2026-12-24T08:00:05Z"), ZoneId.systemDefault()));
        assertThat(persisted.get(1).getTriggeredAt())
                .isEqualTo(LocalDateTime.ofInstant(Instant.parse("2026-12-24T08:00:20Z"), ZoneId.systemDefault()));
    }

    @Test
    void suppressesDuringQuietHoursAndCooldown() {
        WbAlertRule quietRule = baseRule("ALL_FLOWS", "[]");
        quietRule.setId(5L);
        quietRule.setQuietHoursStart("23:00");
        quietRule.setQuietHoursEnd("08:00");
        quietRule.setQuietHoursTimezone("Asia/Shanghai");

        Instant midnight = ZonedDateTime.parse("2026-12-26T02:00:00+08:00").toInstant();
        KestraExecutionSnapshot failAtNight = execution("exec-night", "g1-main", "ods-orders", "FAILED",
                midnight.minusSeconds(60), midnight.minusSeconds(10), List.of());

        int suppressedByQuiet = evaluationService.evaluateNamespace(
                evalCtx("g1-main", List.of(quietRule), midnight),
                List.of(failAtNight), List.of()
        );
        assertThat(suppressedByQuiet).isZero();
        verify(deliveryLogMapper, never()).insert(any());

        WbAlertRule cooldownRule = baseRule("ALL_FLOWS", "[]");
        cooldownRule.setId(6L);
        cooldownRule.setCooldownMinutes(30);
        when(deliveryLogMapper.countRecentDeliveriesForCooldown(
                any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);

        Instant morning = ZonedDateTime.parse("2026-12-26T09:00:00+08:00").toInstant();
        KestraExecutionSnapshot failInCooldown = execution("exec-cd", "g1-main", "ods-orders", "FAILED",
                morning.minusSeconds(60), morning.minusSeconds(10), List.of());

        int suppressedByCooldown = evaluationService.evaluateNamespace(
                evalCtx("g1-main", List.of(cooldownRule), morning),
                List.of(failInCooldown), List.of()
        );
        assertThat(suppressedByCooldown).isZero();
        verify(deliveryLogMapper, never()).insert(any());
    }

    @Test
    void triggersSlaBreachWhenNotSucceededTodayAndSkipsWhenSucceeded() {
        stubChannelAndSender();
        ordersFlow.setHasSchedule(true);
        ordersFlow.setScheduleEnabled(true);
        ordersFlow.setScheduleCron("0 2 * * *");
        ordersFlow.setScheduleTimezone("Asia/Shanghai");

        WbAlertRule slaRule = baseRule("ALL_FLOWS", "[]");
        slaRule.setId(7L);
        slaRule.setOnFailed(false);
        slaRule.setOnSlaBreach(true);
        slaRule.setSlaDeadlineTime("08:30");

        Instant now = ZonedDateTime.parse("2026-12-26T08:40:00+08:00").toInstant();

        // 昨日 23:50 批次跨零点于今日 00:05 结束 -> 不算今日达标，仍触发 SLA_BREACH
        KestraExecutionSnapshot yesterdayCarryover = execution("exec-carryover", "g1-main", "ods-orders", "SUCCESS",
                ZonedDateTime.parse("2026-12-25T23:50:00+08:00").toInstant(),
                ZonedDateTime.parse("2026-12-26T00:05:00+08:00").toInstant(),
                List.of());
        int breached = evaluationService.evaluateSlaBreaches(
                evalCtx("g1-main", List.of(slaRule), now),
                Map.of("ods-orders", List.of(yesterdayCarryover))
        );
        assertThat(breached).isEqualTo(1);
        ArgumentCaptor<WbAlertDeliveryLog> captor = ArgumentCaptor.forClass(WbAlertDeliveryLog.class);
        verify(deliveryLogMapper, times(1)).insert(captor.capture());
        assertThat(captor.getValue().getEventType()).isEqualTo(AlertEventType.SLA_BREACH.name());

        // 当日已有 SUCCESS -> 不触发
        KestraExecutionSnapshot okToday = execution("exec-ok-today", "g1-main", "ods-orders", "SUCCESS",
                ZonedDateTime.parse("2026-12-26T02:00:00+08:00").toInstant(),
                ZonedDateTime.parse("2026-12-26T02:15:00+08:00").toInstant(),
                List.of());
        int okResult = evaluationService.evaluateSlaBreaches(
                evalCtx("g1-main", List.of(slaRule), now),
                Map.of("ods-orders", List.of(okToday))
        );
        assertThat(okResult).isZero();
    }

    @Test
    void triggersGitSyncFailureAndFailedToTriggerWhileSkippingStaleFailures() {
        stubChannelAndSender();
        Instant now = ZonedDateTime.parse("2026-12-26T09:00:00+08:00").toInstant();
        LocalDateTime localNow = LocalDateTime.ofInstant(now, ZoneId.systemDefault());

        WbAlertRule syncRule = baseRule("ALL_FLOWS", "[]");
        syncRule.setId(8L);
        syncRule.setOnFailed(false);
        syncRule.setOnGitSyncFailed(true);
        syncRule.setCreatedAt(localNow.minusHours(2));

        // 超过规则创建时间的陈年失败 -> 必须跳过
        GitSyncConfigResponse staleSync = new GitSyncConfigResponse(
                9L, 1L, "main", "prod", "生产", "g1-main", "sync-flows-g1-main",
                true, localNow.minusDays(3), "FAILED", "sync-exec-old",
                null, null, "UNKNOWN"
        );
        assertThat(evaluationService.evaluateGitSyncFailures(
                1L, "数仓", List.of(syncRule), Map.of(10L, enabledChannel), List.of(staleSync), now
        )).isZero();

        // FAILED_TO_TRIGGER 且带超长错误文本 -> 正常告警且 dedup_key 压缩在安全长度内
        GitSyncConfigResponse triggerFailed = new GitSyncConfigResponse(
                10L, 1L, "main", "prod", "生产", "g1-main", "sync-flows-g1-main",
                true, localNow.minusMinutes(5), "FAILED_TO_TRIGGER",
                "Kestra unreachable: " + "x".repeat(300),
                null, null, "UNKNOWN"
        );
        int count = evaluationService.evaluateGitSyncFailures(
                1L, "数仓", List.of(syncRule), Map.of(10L, enabledChannel), List.of(triggerFailed), now
        );
        assertThat(count).isEqualTo(1);
        ArgumentCaptor<WbAlertDeliveryLog> captor = ArgumentCaptor.forClass(WbAlertDeliveryLog.class);
        verify(deliveryLogMapper).insert(captor.capture());
        assertThat(captor.getValue().getEventType()).isEqualTo(AlertEventType.GIT_SYNC_FAILED.name());
        assertThat(captor.getValue().getDedupKey().length()).isLessThanOrEqualTo(255);
    }

    private WbAlertRule baseRule(String scopeType, String flowPathsJson) {
        WbAlertRule rule = new WbAlertRule();
        rule.setId(1L);
        rule.setGroupId(1L);
        rule.setName("核心规则");
        rule.setEnabled(true);
        rule.setScopeType(scopeType);
        rule.setBranch("main");
        rule.setFlowPathsJson(flowPathsJson);
        rule.setOnFailed(true);
        rule.setExcludeGateFailed(false);
        rule.setOnTimeout(false);
        rule.setOnRecovery(false);
        rule.setOnKilled(false);
        rule.setChannelIdsJson("[10]");
        rule.setMentionOwner(true);
        return rule;
    }

    private KestraExecutionSnapshot execution(String id,
                                              String namespace,
                                              String flowId,
                                              String status,
                                              Instant start,
                                              Instant end,
                                              List<KestraTaskRunSnapshot> taskRuns) {
        return new KestraExecutionSnapshot(
                id, namespace, flowId, status, start, start, start, end,
                taskRuns, Map.of(), Map.of(), Map.of(), null, 1, 1
        );
    }
}
