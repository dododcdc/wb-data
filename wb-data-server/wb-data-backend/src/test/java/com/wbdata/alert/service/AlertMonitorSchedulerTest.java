package com.wbdata.alert.service;

import com.wbdata.alert.config.AlertProperties;
import com.wbdata.alert.entity.WbAlertChannel;
import com.wbdata.alert.entity.WbAlertRule;
import com.wbdata.alert.mapper.WbAlertRuleMapper;
import com.wbdata.git.dto.GitSyncConfigResponse;
import com.wbdata.git.service.GitSyncConfigService;
import com.wbdata.group.entity.WbProjectGroup;
import com.wbdata.group.mapper.WbProjectGroupMapper;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionPage;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AlertMonitorSchedulerTest {

    @Mock
    private WbAlertRuleMapper ruleMapper;
    @Mock
    private AlertChannelService channelService;
    @Mock
    private GitSyncConfigService gitSyncConfigService;
    @Mock
    private KestraClient kestraClient;
    @Mock
    private WbProjectGroupMapper projectGroupMapper;
    @Mock
    private WbOfflineFlowIndexMapper flowIndexMapper;
    @Mock
    private GroupOwnerService groupOwnerService;
    @Mock
    private AlertEvaluationService evaluationService;

    private AlertMonitorScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new AlertMonitorScheduler(
                new AlertProperties(),
                ruleMapper,
                channelService,
                gitSyncConfigService,
                kestraClient,
                projectGroupMapper,
                flowIndexMapper,
                groupOwnerService,
                evaluationService
        );
    }

    @Test
    void doesNotQueryKestraWhenNoEnabledRulesExist() {
        when(ruleMapper.selectList(any())).thenReturn(List.of());

        scheduler.scanOnce(Instant.parse("2026-12-24T12:00:00Z"));

        verify(kestraClient, never()).searchExecutionsPage(any(), anyInt(), anyInt(), any());
    }

    @Test
    void tracksLongRunningActiveExecutionsAndCatchesTerminalCompletionBeyondStartWindow() {
        WbAlertRule rule = new WbAlertRule();
        rule.setId(1L);
        rule.setGroupId(2L);
        rule.setName("长任务失败规则");
        rule.setEnabled(true);
        rule.setBranch("main");
        rule.setOnFailed(true);
        rule.setOnTimeout(false);
        rule.setOnRecovery(false);
        rule.setOnKilled(false);

        when(ruleMapper.selectList(any())).thenReturn(List.of(rule));
        when(gitSyncConfigService.listEnabledSyncConfigs(2L)).thenReturn(List.of(
                new GitSyncConfigResponse(10L, 2L, "main", "prod", "生产", "g2-main", "sync-flows-g2-main",
                        true, null, null, null, null, null, "CONFIRMED")
        ));
        WbAlertChannel channel = new WbAlertChannel();
        channel.setId(5L);
        channel.setEnabled(true);
        when(channelService.findChannelMapByGroup(2L)).thenReturn(Map.of(5L, channel));
        WbProjectGroup group = new WbProjectGroup();
        group.setId(2L);
        group.setName("数仓组");
        when(projectGroupMapper.selectById(2L)).thenReturn(group);
        when(evaluationService.isNonOperationsNamespace("g2-main")).thenReturn(false);
        when(flowIndexMapper.findByGroupAndBranch(2L, "main")).thenReturn(List.of());

        // 第一轮（12:00）：exec-long 已从 10:00 运行至今，处于 RUNNING
        KestraExecutionSnapshot runningLong = new KestraExecutionSnapshot(
                "exec-long", "g2-main", "dwd-heavy", "RUNNING",
                Instant.parse("2026-12-24T10:00:00Z"),
                Instant.parse("2026-12-24T10:00:00Z"),
                Instant.parse("2026-12-24T10:00:00Z"),
                null,
                List.of(), Map.of(), Map.of(), Map.of(), null, 1, 1
        );
        // 第二轮（12:00:30）：exec-long 已结束，不再出现在 ACTIVE，也不在 11:59~12:00:30 的 startDate 窗口内
        KestraExecutionSnapshot failedLong = new KestraExecutionSnapshot(
                "exec-long", "g2-main", "dwd-heavy", "FAILED",
                Instant.parse("2026-12-24T10:00:00Z"),
                Instant.parse("2026-12-24T10:00:00Z"),
                Instant.parse("2026-12-24T10:00:00Z"),
                Instant.parse("2026-12-24T12:00:20Z"),
                List.of(), Map.of(), Map.of(), Map.of(), null, 1, 1
        );

        when(kestraClient.searchExecutionsPage(any(), eq(1), eq(200), any()))
                .thenReturn(new KestraExecutionPage(List.of(runningLong), 1)) // Scan 1 ACTIVE
                .thenReturn(new KestraExecutionPage(List.of(), 0))            // Scan 1 TERMINAL
                .thenReturn(new KestraExecutionPage(List.of(), 0))            // Scan 2 ACTIVE (exec-long gone!)
                .thenReturn(new KestraExecutionPage(List.of(), 0));           // Scan 2 TERMINAL (startDate window misses 10:00)

        when(kestraClient.getExecution("exec-long")).thenReturn(failedLong);

        scheduler.scanOnce(Instant.parse("2026-12-24T12:00:00Z"));
        scheduler.scanOnce(Instant.parse("2026-12-24T12:00:30Z"));

        verify(kestraClient).getExecution("exec-long");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KestraExecutionSnapshot>> terminalCaptor = ArgumentCaptor.forClass(List.class);
        verify(evaluationService).evaluateNamespace(any(), terminalCaptor.capture(), eq(List.of()));
        assertThat(terminalCaptor.getValue()).extracting(KestraExecutionSnapshot::id).containsExactly("exec-long");
    }

    @Test
    void scansGitSyncFailuresAndDueSlaFlowsWithoutWastingQueries() {
        WbAlertRule rule = new WbAlertRule();
        rule.setId(2L);
        rule.setGroupId(2L);
        rule.setName("SLA与同步守护");
        rule.setEnabled(true);
        rule.setBranch("main");
        rule.setOnFailed(false);
        rule.setOnTimeout(false);
        rule.setOnKilled(false);
        rule.setOnRecovery(false);
        rule.setOnSlaBreach(true);
        rule.setSlaDeadlineTime("08:30");
        rule.setOnGitSyncFailed(true);

        GitSyncConfigResponse syncCfg = new GitSyncConfigResponse(
                10L, 2L, "main", "prod", "生产", "g2-main", "sync-flows-g2-main",
                true, null, "FAILED", "sync-exec-1", null, null, "UNKNOWN"
        );
        WbAlertChannel channel = new WbAlertChannel();
        channel.setId(5L);
        channel.setEnabled(true);
        WbProjectGroup group = new WbProjectGroup();
        group.setId(2L);
        group.setName("数仓组");

        WbOfflineFlowIndex dailyFlow = new WbOfflineFlowIndex();
        dailyFlow.setFlowId("ods-orders");
        dailyFlow.setFlowPath("_flows/ods/orders/flow.yaml");
        dailyFlow.setHasSchedule(true);
        dailyFlow.setScheduleEnabled(true);
        dailyFlow.setScheduleCron("0 2 * * *");
        dailyFlow.setScheduleTimezone("Asia/Shanghai");

        when(ruleMapper.selectList(any())).thenReturn(List.of(rule));
        when(gitSyncConfigService.listEnabledSyncConfigs(2L)).thenReturn(List.of(syncCfg));
        when(channelService.findChannelMapByGroup(2L)).thenReturn(Map.of(5L, channel));
        when(projectGroupMapper.selectById(2L)).thenReturn(group);
        when(evaluationService.isNonOperationsNamespace("g2-main")).thenReturn(false);
        when(flowIndexMapper.findByGroupAndBranch(2L, "main")).thenReturn(List.of(dailyFlow));
        when(evaluationService.collectDueSlaFlowIds(eq(List.of(rule)), eq("main"), any(), any()))
                .thenReturn(java.util.Set.of("ods-orders"));
        when(kestraClient.searchExecutionsPage(any(), eq(1), eq(200), any()))
                .thenReturn(new KestraExecutionPage(List.of(), 0));

        Instant now = java.time.ZonedDateTime.parse("2026-12-26T08:40:00+08:00").toInstant();
        scheduler.scanOnce(now);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> filterCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kestraClient).searchExecutionsPage(filterCaptor.capture(), eq(1), eq(200), any());
        assertThat(filterCaptor.getValue()).containsEntry("filters[flowId][EQUALS]", "ods-orders");
        verify(evaluationService).evaluateGitSyncFailures(
                eq(2L), eq("数仓组"), eq(List.of(rule)), eq(Map.of(5L, channel)), eq(List.of(syncCfg)), eq(now));
        verify(evaluationService).evaluateSlaBreaches(any(), eq(Map.of()));
    }
}
