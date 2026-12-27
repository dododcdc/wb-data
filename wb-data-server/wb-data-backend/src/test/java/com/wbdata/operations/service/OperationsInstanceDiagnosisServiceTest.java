package com.wbdata.operations.service;

import com.wbdata.auth.dto.ProjectGroupContextItem;
import com.wbdata.auth.enums.Permission;
import com.wbdata.auth.service.PermissionService;
import com.wbdata.git.dto.GitSyncConfigResponse;
import com.wbdata.git.service.GitSyncConfigService;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.kestra.KestraTaskRunSnapshot;
import com.wbdata.offline.parameter.service.ExecutionTimeContext;
import com.wbdata.operations.dto.OperationsInstanceDiagnosisResponse;
import com.wbdata.operations.entity.WbOperationExecutionAction;
import com.wbdata.operations.mapper.WbOperationExecutionActionMapper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.when;

class OperationsInstanceDiagnosisServiceTest {

    private static final Instant NOW = Instant.parse("2026-10-06T10:00:00Z");

    @Test
    void noSchedule_returnsNoScheduleState() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow("""
                id: task_a
                namespace: g4-main
                tasks: []
                """);

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", null, fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_NO_SCHEDULE);
        assertThat(response.reason()).contains("未配置调度");
        assertThat(response.executions()).isEmpty();
        assertThat(response.upstreams()).isEmpty();
    }

    @Test
    void customPeriod_rejected() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow("""
                id: task_a
                namespace: g4-main
                labels:
                  wbdataSchedulePeriod: CUSTOM
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "*/5 * * * *"
                tasks: []
                """);

        assertThatThrownBy(() -> fixture.service.diagnose(4L, "main", "task_a", null, fixture.accessibleGroups()))
                .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                        assertThat(exception.getReason()).contains("自定义 Cron"));
    }

    @Test
    void notDue_whenPlannedFireInFuture() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow(dailyFlowYaml(null, null, false));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-07", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_NOT_DUE);
        assertThat(response.scheduleKey()).isEqualTo("2026-10-07");
        assertThat(response.plannedFireAt()).isEqualTo(Instant.parse("2026-10-07T02:00:00Z"));
        assertThat(response.prevScheduleKey()).isEqualTo("2026-10-06");
        assertThat(response.nextScheduleKey()).isEqualTo("2026-10-08");
        assertThat(response.executions()).isEmpty();
    }

    @Test
    void pendingFire_withinGraceWindow() {
        Fixture fixture = new Fixture(Instant.parse("2026-10-06T02:05:00Z"));
        fixture.stubOwnFlow(dailyFlowYaml(null, null, false));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_PENDING_FIRE);
    }

    @Test
    void missed_afterGraceWindowWithoutExecution() {
        Fixture fixture = new Fixture(Instant.parse("2026-10-06T02:11:00Z"));
        fixture.stubOwnFlow(dailyFlowYaml(null, null, false));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_MISSED);
        assertThat(response.reason()).contains("疑似漏触发");
    }

    @Test
    void scheduleDisabled_whenTriggerDisabledAndNoExecution() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow(dailyFlowYaml(null, null, true));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_SCHEDULE_DISABLED);
        assertThat(response.scheduleEnabled()).isFalse();
    }

    @Test
    void waitingUpstream_whenGateActiveAndUpstreamNotSatisfied() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow(dailyFlowYaml("2:task_b", null, false));
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-a", "g4-main", "task_a", "RUNNING", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(taskRun("wb_upstream_gate", "RUNNING")), Map.of())));
        fixture.stubUpstreamFlow("g2-main", "task_b");
        fixture.stubExecutions("g2-main", "task_b", List.of());

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_WAITING_UPSTREAM);
        assertThat(response.reason()).contains("task_b");
        assertThat(response.upstreams()).hasSize(1);
        assertThat(response.upstreams().getFirst().state())
                .isEqualTo(OperationsInstanceDiagnosisService.STATE_NOT_FIRED);
        assertThat(response.upstreams().getFirst().satisfied()).isFalse();
        assertThat(response.upstreams().getFirst().accessible()).isTrue();
        assertThat(response.upstreams().getFirst().groupName()).isEqualTo("组二");
        assertThat(response.upstreams().getFirst().plannedAt()).isEqualTo(Instant.parse("2026-10-06T01:00:00Z"));
        assertThat(response.upstreams().getFirst().startDate()).isNull();
        assertThat(response.upstreams().getFirst().endDate()).isNull();
        assertThat(response.upstreams().getFirst().durationMs()).isNull();
    }

    @Test
    void runningPassthrough_whenGateAlreadyPassed() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow(dailyFlowYaml("2:task_b", null, false));
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-a", "g4-main", "task_a", "RUNNING", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(
                                taskRun("wb_upstream_gate", "SUCCESS"),
                                taskRun("load", "RUNNING")), Map.of())));
        fixture.stubUpstreamFlow("g2-main", "task_b");
        fixture.stubExecutions("g2-main", "task_b", List.of(
                new KestraExecutionSnapshot(
                        "exec-b",
                        "g2-main",
                        "task_b",
                        "SUCCESS",
                        Instant.parse("2026-10-06T01:00:00Z"),
                        Instant.parse("2026-10-06T01:00:05Z"),
                        Instant.parse("2026-10-06T01:00:06Z"),
                        Instant.parse("2026-10-06T01:02:16Z"),
                        List.of(),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        null,
                        null,
                        null
                )));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo("RUNNING");
        assertThat(response.upstreams().getFirst().satisfied()).isTrue();
        assertThat(response.upstreams().getFirst().executionId()).isEqualTo("exec-b");
        assertThat(response.upstreams().getFirst().plannedAt()).isEqualTo(Instant.parse("2026-10-06T01:00:00Z"));
        assertThat(response.upstreams().getFirst().startDate()).isEqualTo(Instant.parse("2026-10-06T01:00:06Z"));
        assertThat(response.upstreams().getFirst().endDate()).isEqualTo(Instant.parse("2026-10-06T01:02:16Z"));
        assertThat(response.upstreams().getFirst().durationMs()).isEqualTo(130_000L);
    }

    @Test
    void gateTimeout_whenGateFailedWithoutPausePolicy() {
        Fixture fixture = new Fixture(Instant.parse("2026-10-07T03:00:00Z"));
        fixture.stubOwnFlow(dailyFlowYaml("2:task_b", null, false));
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-a", "g4-main", "task_a", "FAILED", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(taskRun("wb_upstream_gate", "FAILED")), Map.of())));
        fixture.stubUpstreamFlow("g2-main", "task_b");
        fixture.stubExecutions("g2-main", "task_b", List.of());

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_GATE_TIMEOUT);
        assertThat(response.reason()).contains("超过一个调度周期");
    }

    @Test
    void pausedByPolicy_whenPreviousPeriodAllTerminalWithoutSuccess() {
        Fixture fixture = new Fixture(Instant.parse("2026-10-07T03:00:00Z"));
        fixture.stubOwnFlow(dailyFlowYaml(null, "PAUSE", false));
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-a-cur", "g4-main", "task_a", "FAILED", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(taskRun("wb_upstream_gate", "FAILED")), Map.of()),
                execution("exec-a-prev", "g4-main", "task_a", "FAILED", "2026-10-05T02:00:00Z",
                        "2026-10-05T02:00:05Z", List.of(), Map.of())));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_PAUSED_BY_POLICY);
        assertThat(response.reason()).contains("2026-10-05").contains("PAUSE");
    }

    @Test
    void pausedByPolicy_discreteHourlyFollowsActualPreviousCronFire() {
        Fixture fixture = new Fixture(Instant.parse("2026-10-06T03:00:00Z"));
        fixture.stubOwnFlow("""
                id: task_a
                namespace: g4-main
                labels:
                  wbdataSchedulePeriod: HOURLY
                  wbdataFailurePolicy: PAUSE
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "0 1,3,14 * * *"
                tasks: []
                """);
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-cur", "g4-main", "task_a", "FAILED", "2026-10-06T01:00:00Z",
                        "2026-10-06T01:00:05Z", List.of(taskRun("wb_upstream_gate", "FAILED")), Map.of()),
                execution("exec-prev", "g4-main", "task_a", "FAILED", "2026-10-05T14:00:00Z",
                        "2026-10-05T14:00:05Z", List.of(), Map.of())));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06T01", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_PAUSED_BY_POLICY);
        assertThat(response.reason()).contains("2026-10-05T14").contains("PAUSE");
        assertThat(response.prevScheduleKey()).isEqualTo("2026-10-05T14");
        assertThat(response.nextScheduleKey()).isEqualTo("2026-10-06T03");
    }

    @Test
    void executionsMarkedRerun_andSortedByCreatedAtDesc() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow(dailyFlowYaml(null, null, false));
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-original", "g4-main", "task_a", "FAILED", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(), Map.of()),
                execution("exec-rerun", "g4-main", "task_a", "SUCCESS", null,
                        "2026-10-06T05:00:00Z", List.of(),
                        Map.of(ExecutionTimeContext.PLANNED_TIME_INPUT, "2026-10-06T02:00:00Z"))));
        WbOperationExecutionAction action = new WbOperationExecutionAction();
        action.setActionType("RERUN");
        action.setNewExecutionId("exec-rerun");
        when(fixture.actionMapper.selectList(Mockito.any())).thenReturn(List.of(action));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo("SUCCESS");
        assertThat(response.executions()).extracting("id").containsExactly("exec-rerun", "exec-original");
        assertThat(response.executions().getFirst().rerun()).isTrue();
        assertThat(response.executions().getFirst().plannedAt()).isEqualTo(Instant.parse("2026-10-06T02:00:00Z"));
        assertThat(response.executions().get(1).rerun()).isFalse();
    }

    @Test
    void upstreamUnsynced_whenFlowMissingInKestra() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow(dailyFlowYaml("2:task_b", null, false));
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-a", "g4-main", "task_a", "SUCCESS", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(), Map.of())));
        when(fixture.kestraClient.getFlowSource("g2-main", "task_b"))
                .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "not found"));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo("SUCCESS");
        assertThat(response.upstreams().getFirst().state())
                .isEqualTo(OperationsInstanceDiagnosisService.STATE_UNSYNCED);
        assertThat(response.upstreams().getFirst().satisfied()).isFalse();
    }

    @Test
    void upstreamAccessibleFlag_followsGroupPermission() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow(dailyFlowYaml("2:task_b", null, false));
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-a", "g4-main", "task_a", "SUCCESS", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(), Map.of())));
        fixture.stubUpstreamFlow("g2-main", "task_b");
        fixture.stubExecutions("g2-main", "task_b", List.of());

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06",
                List.of(new ProjectGroupContextItem(4L, "组四", null, "GROUP_ADMIN")));

        assertThat(response.upstreams().getFirst().accessible()).isFalse();
        assertThat(response.upstreams().getFirst().groupName()).isNull();
    }

    @Test
    void branchNotSynced_rejected() {
        Fixture fixture = new Fixture();
        when(fixture.gitSyncConfigService.listEnabledSyncConfigs(4L)).thenReturn(List.of());

        assertThatThrownBy(() -> fixture.service.diagnose(4L, "main", "task_a", null, fixture.accessibleGroups()))
                .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                        assertThat(exception.getReason()).contains("分支未配置同步"));
    }

    @Test
    void scheduleKeyWithoutFireInPeriod_rejected() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow("""
                id: task_a
                namespace: g4-main
                labels:
                  wbdataSchedulePeriod: DAILY
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "0 2 1 * *"
                tasks: []
                """);

        assertThatThrownBy(() -> fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups()))
                .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                        assertThat(exception.getReason()).contains("没有计划点火时间"));
    }

    @Test
    void diagnoseByExecution_locatesScheduleKeyFromPlannedTime() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow(dailyFlowYaml(null, null, false));
        when(fixture.kestraClient.getExecution("exec-1")).thenReturn(
                execution("exec-1", "g4-main", "task_a", "SUCCESS", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(), Map.of()));
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-1", "g4-main", "task_a", "SUCCESS", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(), Map.of())));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnoseByExecution(
                4L, "exec-1", fixture.accessibleGroups());

        assertThat(response.branch()).isEqualTo("main");
        assertThat(response.flowId()).isEqualTo("task_a");
        assertThat(response.scheduleKey()).isEqualTo("2026-10-06");
        assertThat(response.state()).isEqualTo("SUCCESS");
    }

    @Test
    void diagnoseByExecution_resolvesBackfillBusinessPeriodWithoutPlannedTime() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow(dailyFlowYaml(null, null, false));
        KestraExecutionSnapshot backfill = new KestraExecutionSnapshot(
                "exec-bf", "g4-main", "task_a", "FAILED",
                null, Instant.parse("2026-12-27T14:21:43Z"), Instant.parse("2026-12-27T14:21:43Z"), null,
                List.of(), Map.of(), Map.of("wbdataBackfillKey", "2026-12-24"), Map.of(), null, null, null);
        when(fixture.kestraClient.getExecution("exec-bf")).thenReturn(backfill);
        fixture.stubExecutions("g4-main", "task_a", List.of());

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnoseByExecution(
                4L, "exec-bf", fixture.accessibleGroups());

        assertThat(response.scheduleKey()).isEqualTo("2026-12-24");
        assertThat(response.executions()).extracting("id").contains("exec-bf");
    }

    @Test
    void diagnoseByPeriod_doesNotMergeBackfillResultsOrChangeScheduleState() {
        Fixture fixture = new Fixture(Instant.parse("2026-10-10T00:00:00Z"));
        fixture.stubOwnFlow(dailyFlowYaml(null, null, false));
        KestraExecutionSnapshot scheduled = execution("exec-sched", "g4-main", "task_a", "SUCCESS",
                "2026-10-06T02:00:00Z", "2026-10-06T02:00:01Z", List.of(), Map.of());
        KestraExecutionSnapshot backfill = new KestraExecutionSnapshot(
                "exec-bf", "g4-main", "task_a", "FAILED",
                null, Instant.parse("2026-10-08T14:21:43Z"), Instant.parse("2026-10-08T14:21:43Z"), null,
                List.of(), Map.of(), Map.of("wbdataBackfillKey", "2026-10-06"), Map.of(), null, null, null);
        when(fixture.kestraClient.searchExecutions(Mockito.any())).thenAnswer(invocation -> {
            Map<String, String> filters = invocation.getArgument(0);
            if (filters.containsKey("filters[labels][EQUALS][wbdataBackfillKey]")) {
                return List.of(backfill);
            }
            return List.of(scheduled);
        });

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo("SUCCESS");
        assertThat(response.executions()).extracting("id").containsExactly("exec-sched");
        Mockito.verify(fixture.kestraClient, Mockito.never()).searchExecutions(argThat(
                filters -> filters != null && filters.containsKey("filters[labels][EQUALS][wbdataBackfillKey]")));
    }

    @Test
    void diagnoseByPeriod_withTargetExecutionId_keepsTargetInListWithoutChangingPeriodState() {
        Fixture fixture = new Fixture(Instant.parse("2026-10-10T00:00:00Z"));
        fixture.stubOwnFlow(dailyFlowYaml(null, null, false));
        KestraExecutionSnapshot scheduled = execution("exec-sched", "g4-main", "task_a", "SUCCESS",
                "2026-10-06T02:00:00Z", "2026-10-06T02:00:01Z", List.of(), Map.of());
        KestraExecutionSnapshot backfill = new KestraExecutionSnapshot(
                "exec-bf", "g4-main", "task_a", "FAILED",
                null, Instant.parse("2026-10-08T14:21:43Z"), Instant.parse("2026-10-08T14:21:43Z"), null,
                List.of(), Map.of(), Map.of("wbdataBackfillKey", "2026-10-06"), Map.of(), null, null, null);
        when(fixture.kestraClient.getExecution("exec-bf")).thenReturn(backfill);
        when(fixture.kestraClient.searchExecutions(Mockito.any())).thenReturn(List.of(scheduled));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups(), "exec-bf");

        assertThat(response.state()).isEqualTo("SUCCESS");
        assertThat(response.executions()).extracting("id").contains("exec-bf", "exec-sched");
        assertThat(response.executions().stream().filter(e -> e.id().equals("exec-bf")).findFirst().orElseThrow().status())
                .isEqualTo("FAILED");
    }

    @Test
    void diagnoseByExecution_resolvesIntradayAndWeeklyBackfillKeys() {
        Fixture hourlyFixture = new Fixture(Instant.parse("2026-10-10T00:00:00Z"));
        hourlyFixture.stubOwnFlow("""
                id: task_a
                namespace: g4-main
                labels:
                  wbdataSchedulePeriod: HOURLY
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "15 * * * *"
                tasks: []
                """);
        KestraExecutionSnapshot intradayBackfill = new KestraExecutionSnapshot(
                "exec-bf-hour", "g4-main", "task_a", "FAILED",
                null, Instant.parse("2026-10-08T14:21:43Z"), Instant.parse("2026-10-08T14:21:43Z"), null,
                List.of(), Map.of(), Map.of("wbdataBackfillKey", "2026-10-06_14-15"), Map.of(), null, null, null);
        when(hourlyFixture.kestraClient.getExecution("exec-bf-hour")).thenReturn(intradayBackfill);
        hourlyFixture.stubExecutions("g4-main", "task_a", List.of());

        OperationsInstanceDiagnosisResponse hourly = hourlyFixture.service.diagnoseByExecution(
                4L, "exec-bf-hour", hourlyFixture.accessibleGroups());

        assertThat(hourly.period()).isEqualTo("HOURLY");
        assertThat(hourly.scheduleKey()).isEqualTo("2026-10-06T14");
        assertThat(hourly.plannedFireAt()).isEqualTo(Instant.parse("2026-10-06T14:15:00Z"));
        assertThat(hourly.executions()).extracting("id").contains("exec-bf-hour");

        Fixture weeklyFixture = new Fixture(Instant.parse("2026-10-10T00:00:00Z"));
        weeklyFixture.stubOwnFlow("""
                id: task_a
                namespace: g4-main
                labels:
                  wbdataSchedulePeriod: WEEKLY
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "0 2 * * 2"
                tasks: []
                """);
        KestraExecutionSnapshot weeklyBackfill = new KestraExecutionSnapshot(
                "exec-bf-week", "g4-main", "task_a", "FAILED",
                null, Instant.parse("2026-10-09T09:00:00Z"), Instant.parse("2026-10-09T09:00:00Z"), null,
                List.of(), Map.of(), Map.of("wbdataBackfillKey", "2026-10-06"), Map.of(), null, null, null);
        when(weeklyFixture.kestraClient.getExecution("exec-bf-week")).thenReturn(weeklyBackfill);
        weeklyFixture.stubExecutions("g4-main", "task_a", List.of());

        OperationsInstanceDiagnosisResponse weekly = weeklyFixture.service.diagnoseByExecution(
                4L, "exec-bf-week", weeklyFixture.accessibleGroups());

        assertThat(weekly.period()).isEqualTo("WEEKLY");
        assertThat(weekly.scheduleKey()).isEqualTo("2026-W41");
        assertThat(weekly.plannedFireAt()).isEqualTo(Instant.parse("2026-10-06T02:00:00Z"));
        assertThat(weekly.executions()).extracting("id").contains("exec-bf-week");
    }

    @Test
    void executionItemPlannedAt_usesPlannedTimeLabelConsistentWithScheduleKey() {
        Fixture fixture = new Fixture(Instant.parse("2026-10-10T00:00:00Z"));
        fixture.stubOwnFlow(dailyFlowYaml(null, null, false));
        KestraExecutionSnapshot rerun = new KestraExecutionSnapshot(
                "exec-rerun", "g4-main", "task_a", "FAILED",
                null, Instant.parse("2026-10-06T05:00:00Z"), Instant.parse("2026-10-06T05:00:00Z"), null,
                List.of(), Map.of(), Map.of("wbdataPlannedTime", "2026-10-06T02:00:00Z"), Map.of(), null, null, null);
        when(fixture.kestraClient.getExecution("exec-rerun")).thenReturn(rerun);
        fixture.stubExecutions("g4-main", "task_a", List.of());

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnoseByExecution(
                4L, "exec-rerun", fixture.accessibleGroups());

        assertThat(response.scheduleKey()).isEqualTo("2026-10-06");
        assertThat(response.executions().getFirst().plannedAt()).isEqualTo(Instant.parse("2026-10-06T02:00:00Z"));
    }

    @Test
    void diagnoseByExecution_supportsNoScheduleAndCustomFlowsForTargetExecution() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow("""
                id: task_a
                namespace: g4-main
                tasks: []
                """);
        KestraExecutionSnapshot manual = execution("exec-manual", "g4-main", "task_a", "FAILED",
                null, "2026-10-06T05:00:00Z", List.of(), Map.of());
        when(fixture.kestraClient.getExecution("exec-manual")).thenReturn(manual);

        OperationsInstanceDiagnosisResponse noSchedule = fixture.service.diagnoseByExecution(
                4L, "exec-manual", fixture.accessibleGroups());

        assertThat(noSchedule.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_NO_SCHEDULE);
        assertThat(noSchedule.scheduleKey()).isNull();
        assertThat(noSchedule.executions()).extracting("id").containsExactly("exec-manual");

        fixture.stubOwnFlow("""
                id: task_a
                namespace: g4-main
                labels:
                  wbdataSchedulePeriod: CUSTOM
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "*/7 * * * *"
                tasks: []
                """);

        OperationsInstanceDiagnosisResponse custom = fixture.service.diagnoseByExecution(
                4L, "exec-manual", fixture.accessibleGroups());

        assertThat(custom.period()).isEqualTo("CUSTOM");
        assertThat(custom.scheduleKey()).isNull();
        assertThat(custom.executions()).extracting("id").containsExactly("exec-manual");
    }

    @Test
    void diagnoseByExecution_rejectsExecutionOutsideGroupScope() {
        Fixture fixture = new Fixture();
        when(fixture.kestraClient.getExecution("exec-x")).thenReturn(
                execution("exec-x", "g9-main", "other", "SUCCESS", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(), Map.of()));

        assertThatThrownBy(() -> fixture.service.diagnoseByExecution(4L, "exec-x", fixture.accessibleGroups()))
                .isInstanceOfSatisfying(ResponseStatusException.class, exception -> {
                    assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(exception.getReason()).isEqualTo("执行记录不存在");
                });
    }

    @Test
    void retriedRepresentative_returnsRetriedStateWithWaitMessage() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow(dailyFlowYaml(null, null, false));
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-1", "g4-main", "task_a", "RETRIED", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(), Map.of())));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo("RETRIED");
        assertThat(response.reason()).contains("自动重试");
    }

    @Test
    void pausePolicy_doesNotBlockWhilePreviousPeriodLatestIsRetried_andBlocksOnceRetriesExhausted() {
        Fixture fixture = new Fixture(Instant.parse("2026-10-07T03:00:00Z"));
        fixture.stubOwnFlow(dailyFlowYaml(null, "PAUSE", false));
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-a-cur", "g4-main", "task_a", "FAILED", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(taskRun("wb_upstream_gate", "FAILED")), Map.of()),
                execution("exec-a-prev-1", "g4-main", "task_a", "RETRIED", "2026-10-05T02:00:00Z",
                        "2026-10-05T02:00:05Z", List.of(), Map.of())));

        OperationsInstanceDiagnosisResponse waitingGap = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());
        assertThat(waitingGap.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_GATE_TIMEOUT);

        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-a-cur", "g4-main", "task_a", "FAILED", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(taskRun("wb_upstream_gate", "FAILED")), Map.of()),
                execution("exec-a-prev-1", "g4-main", "task_a", "RETRIED", "2026-10-05T02:00:00Z",
                        "2026-10-05T02:00:05Z", List.of(), Map.of()),
                new KestraExecutionSnapshot(
                        "exec-a-prev-2",
                        "g4-main",
                        "task_a",
                        "FAILED",
                        Instant.parse("2026-10-05T02:00:00Z"),
                        Instant.parse("2026-10-05T02:05:05Z"),
                        Instant.parse("2026-10-05T02:05:05Z"),
                        null,
                        List.of(),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        "exec-a-prev-1",
                        2,
                        null
                )));

        OperationsInstanceDiagnosisResponse exhausted = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());
        assertThat(exhausted.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_PAUSED_BY_POLICY);
    }

    @Test
    void executions_distinguishAutoRetryAndManualRerun() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow(dailyFlowYaml(null, null, false));
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-1", "g4-main", "task_a", "RETRIED", "2026-10-06T02:00:00Z",
                        "2026-10-06T02:00:05Z", List.of(), Map.of()),
                new KestraExecutionSnapshot(
                        "exec-2",
                        "g4-main",
                        "task_a",
                        "FAILED",
                        Instant.parse("2026-10-06T02:00:00Z"),
                        Instant.parse("2026-10-06T02:05:05Z"),
                        Instant.parse("2026-10-06T02:05:05Z"),
                        null,
                        List.of(),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        "exec-1",
                        2,
                        null
                ),
                execution("exec-3", "g4-main", "task_a", "SUCCESS", null,
                        "2026-10-06T05:00:00Z", List.of(),
                        Map.of(ExecutionTimeContext.PLANNED_TIME_INPUT, "2026-10-06T02:00:00Z"))));
        WbOperationExecutionAction action = new WbOperationExecutionAction();
        action.setActionType("RERUN");
        action.setNewExecutionId("exec-3");
        when(fixture.actionMapper.selectList(Mockito.any())).thenReturn(List.of(action));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(response.executions()).extracting("id").containsExactly("exec-3", "exec-2", "exec-1");
        assertThat(response.executions().get(0).rerunType()).isEqualTo("MANUAL");
        assertThat(response.executions().get(0).retryAttempt()).isNull();
        assertThat(response.executions().get(1).rerun()).isTrue();
        assertThat(response.executions().get(1).rerunType()).isEqualTo("AUTO");
        assertThat(response.executions().get(1).retryAttempt()).isEqualTo(1);
        assertThat(response.executions().get(2).rerun()).isFalse();
        assertThat(response.executions().get(2).rerunType()).isEqualTo("NONE");
    }

    @Test
    void diagnose_exposesPartialRerunCountsOnInstanceExecutionItems() {
        Fixture fixture = new Fixture();
        fixture.stubOwnFlow(dailyFlowYaml(null, null, false));
        KestraExecutionSnapshot partialManual = new KestraExecutionSnapshot(
                "exec-partial",
                "g4-main",
                "task_a",
                "SUCCESS",
                Instant.parse("2026-10-07T02:00:00Z"),
                Instant.parse("2026-10-07T02:05:00Z"),
                Instant.parse("2026-10-07T02:05:01Z"),
                Instant.parse("2026-10-07T02:05:20Z"),
                List.of(),
                Map.of("wbdata_rerun_tasks", "transform,load"),
                Map.of("wbdataRerunSelectedCount", "2", "wbdataRerunTotalCount", "4"),
                Map.of(),
                "exec-partial",
                1,
                null
        );
        fixture.stubExecutions("g4-main", "task_a", List.of(partialManual));
        WbOperationExecutionAction manualAction = new WbOperationExecutionAction();
        manualAction.setActionType("RERUN");
        manualAction.setNewExecutionId("exec-partial");
        when(fixture.actionMapper.selectList(Mockito.any())).thenReturn(List.of(manualAction));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-07", fixture.accessibleGroups());

        assertThat(response.executions()).hasSize(1);
        var item = response.executions().getFirst();
        assertThat(item.rerun()).isTrue();
        assertThat(item.rerunType()).isEqualTo("MANUAL");
        assertThat(item.partialRerun()).isTrue();
        assertThat(item.rerunSelectedTaskCount()).isEqualTo(2);
        assertThat(item.rerunTotalTaskCount()).isEqualTo(4);
    }

    @Test
    void forceSuccess_setsInstanceStateSatisfiesUpstreamAndUnblocksPausePolicy() {
        Fixture fixture = new Fixture(Instant.parse("2026-10-07T03:00:00Z"));
        fixture.stubOwnFlow(dailyFlowYaml("2:task_b", "PAUSE", false));
        KestraExecutionSnapshot curExec = new KestraExecutionSnapshot(
                "exec-a-cur",
                "g4-main",
                "task_a",
                "SUCCESS",
                Instant.parse("2026-10-06T02:00:00Z"),
                Instant.parse("2026-10-06T02:00:05Z"),
                Instant.parse("2026-10-06T02:00:06Z"),
                Instant.parse("2026-10-06T02:00:20Z"),
                List.of(taskRun("wb_upstream_gate", "SUCCESS"), taskRun("load", "FAILED")),
                Map.of(),
                Map.of(OperationsForceSuccess.LABEL_FORCE_SUCCESS, "true"),
                Map.of(),
                null,
                null,
                null
        );
        KestraExecutionSnapshot prevForced = new KestraExecutionSnapshot(
                "exec-a-prev",
                "g4-main",
                "task_a",
                "SUCCESS",
                Instant.parse("2026-10-05T02:00:00Z"),
                Instant.parse("2026-10-05T02:00:05Z"),
                Instant.parse("2026-10-05T02:00:06Z"),
                Instant.parse("2026-10-05T02:00:20Z"),
                List.of(),
                Map.of(),
                Map.of(OperationsForceSuccess.LABEL_FORCE_SUCCESS, "true"),
                Map.of(),
                null,
                null,
                null
        );
        fixture.stubExecutions("g4-main", "task_a", List.of(curExec, prevForced));
        fixture.stubUpstreamFlow("g2-main", "task_b");
        fixture.stubExecutions("g2-main", "task_b", List.of(
                new KestraExecutionSnapshot(
                        "exec-b-forced",
                        "g2-main",
                        "task_b",
                        "SUCCESS",
                        Instant.parse("2026-10-06T01:00:00Z"),
                        Instant.parse("2026-10-06T01:00:05Z"),
                        Instant.parse("2026-10-06T01:00:06Z"),
                        Instant.parse("2026-10-06T01:00:20Z"),
                        List.of(),
                        Map.of(),
                        Map.of(OperationsForceSuccess.LABEL_FORCE_SUCCESS, "true"),
                        Map.of(),
                        null,
                        null,
                        null
                )
        ));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(response.state()).isEqualTo("FORCE_SUCCESS");
        assertThat(response.executions().getFirst().status()).isEqualTo("FORCE_SUCCESS");
        assertThat(response.upstreams().getFirst().satisfied()).isTrue();
        assertThat(response.upstreams().getFirst().state()).isEqualTo("FORCE_SUCCESS");

        // When current execution failed at gate after previous period was force-succeeded, PAUSE policy does not block
        KestraExecutionSnapshot failedGate = execution("exec-a-cur-2", "g4-main", "task_a", "FAILED",
                "2026-10-06T02:00:00Z", "2026-10-06T02:00:05Z",
                List.of(taskRun("wb_upstream_gate", "FAILED")), Map.of());
        fixture.stubExecutions("g4-main", "task_a", List.of(failedGate, prevForced));
        // If another execution for upstream achieved organic SUCCESS, upstream state prefers SUCCESS
        fixture.stubExecutions("g2-main", "task_b", List.of(
                execution("exec-b-organic", "g2-main", "task_b", "SUCCESS",
                        "2026-10-06T01:00:00Z", "2026-10-06T01:05:00Z", List.of(), Map.of()),
                new KestraExecutionSnapshot(
                        "exec-b-forced",
                        "g2-main",
                        "task_b",
                        "SUCCESS",
                        Instant.parse("2026-10-06T01:00:00Z"),
                        Instant.parse("2026-10-06T01:00:05Z"),
                        Instant.parse("2026-10-06T01:00:06Z"),
                        Instant.parse("2026-10-06T01:00:20Z"),
                        List.of(),
                        Map.of(),
                        Map.of(OperationsForceSuccess.LABEL_FORCE_SUCCESS, "true"),
                        Map.of(),
                        null,
                        null,
                        null
                )
        ));

        OperationsInstanceDiagnosisResponse unblocked = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(unblocked.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_GATE_TIMEOUT);
        assertThat(unblocked.upstreams().getFirst().state()).isEqualTo("SUCCESS");
    }

    @Test
    void crossPeriodDailyDependingOnDiscreteHourlyMatchesLatestBeforeAndDrillsToUpstreamKey() {
        Fixture fixture = new Fixture(Instant.parse("2026-10-06T00:00:00Z"));
        fixture.stubOwnFlow("""
                id: task_a
                namespace: g4-main
                labels:
                  wbdataSchedulePeriod: DAILY
                  wbdataDependencies: "2:hourly_src"
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "0 6 * * *"
                    timezone: Asia/Shanghai
                tasks: []
                """);
        when(fixture.kestraClient.getFlowSource("g2-main", "hourly_src")).thenReturn("""
                id: hourly_src
                namespace: g2-main
                labels:
                  wbdataSchedulePeriod: HOURLY
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "0 1,5,14 * * *"
                    timezone: Asia/Shanghai
                tasks: []
                """);
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-a", "g4-main", "task_a", "RUNNING", "2026-10-05T22:00:00Z",
                        "2026-10-05T22:00:05Z", List.of(taskRun("wb_upstream_gate", "RUNNING")), Map.of())));
        // 只有 01:00 成功时，目标 05:00 仍未满足
        fixture.stubExecutions("g2-main", "hourly_src", List.of(
                execution("exec-h1", "g2-main", "hourly_src", "SUCCESS", "2026-10-05T17:00:00Z",
                        "2026-10-05T17:00:05Z", List.of(), Map.of())));

        OperationsInstanceDiagnosisResponse waiting = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(waiting.state()).isEqualTo(OperationsInstanceDiagnosisService.STATE_WAITING_UPSTREAM);
        assertThat(waiting.upstreams()).hasSize(1);
        assertThat(waiting.upstreams().getFirst().scheduleKey()).isEqualTo("2026-10-06T05");
        assertThat(waiting.upstreams().getFirst().plannedAt()).isEqualTo(Instant.parse("2026-10-05T21:00:00Z"));
        assertThat(waiting.upstreams().getFirst().satisfied()).isFalse();

        // 05:00 成功后满足闸门
        fixture.stubExecutions("g2-main", "hourly_src", List.of(
                execution("exec-h5", "g2-main", "hourly_src", "SUCCESS", "2026-10-05T21:00:00Z",
                        "2026-10-05T21:00:05Z", List.of(), Map.of()),
                execution("exec-h1", "g2-main", "hourly_src", "SUCCESS", "2026-10-05T17:00:00Z",
                        "2026-10-05T17:00:05Z", List.of(), Map.of())));

        OperationsInstanceDiagnosisResponse satisfied = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06", fixture.accessibleGroups());

        assertThat(satisfied.upstreams().getFirst().scheduleKey()).isEqualTo("2026-10-06T05");
        assertThat(satisfied.upstreams().getFirst().satisfied()).isTrue();
        assertThat(satisfied.upstreams().getFirst().executionId()).isEqualTo("exec-h5");
    }

    @Test
    void crossTimezoneHourlyMatchesUtcUpstreamOnAbsoluteTimeline() {
        Fixture fixture = new Fixture(Instant.parse("2026-10-06T01:00:00Z"));
        fixture.stubOwnFlow("""
                id: task_a
                namespace: g4-main
                labels:
                  wbdataSchedulePeriod: HOURLY
                  wbdataDependencies: "2:utc_hourly"
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "30 * * * *"
                    timezone: Asia/Shanghai
                tasks: []
                """);
        when(fixture.kestraClient.getFlowSource("g2-main", "utc_hourly")).thenReturn("""
                id: utc_hourly
                namespace: g2-main
                labels:
                  wbdataSchedulePeriod: HOURLY
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "0 * * * *"
                    timezone: UTC
                tasks: []
                """);
        fixture.stubExecutions("g4-main", "task_a", List.of(
                execution("exec-a", "g4-main", "task_a", "SUCCESS", "2026-10-06T00:30:00Z",
                        "2026-10-06T00:30:05Z", List.of(taskRun("wb_upstream_gate", "SUCCESS")), Map.of())));
        fixture.stubExecutions("g2-main", "utc_hourly", List.of(
                execution("exec-utc-00", "g2-main", "utc_hourly", "SUCCESS", "2026-10-06T00:00:00Z",
                        "2026-10-06T00:00:05Z", List.of(), Map.of())));

        OperationsInstanceDiagnosisResponse response = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06T08", fixture.accessibleGroups());

        assertThat(response.upstreams()).hasSize(1);
        assertThat(response.upstreams().getFirst().scheduleKey()).isEqualTo("2026-10-06T00");
        assertThat(response.upstreams().getFirst().satisfied()).isTrue();
    }

    @Test
    void hourlyDependingOnDailyAlignsPreviousAndSameDayAcrossDayBoundary() {
        Fixture fixture = new Fixture(Instant.parse("2026-10-06T12:00:00Z"));
        fixture.stubOwnFlow("""
                id: task_a
                namespace: g4-main
                labels:
                  wbdataSchedulePeriod: HOURLY
                  wbdataDependencies: "2:daily_dim"
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "0 * * * *"
                    timezone: Asia/Shanghai
                tasks: []
                """);
        when(fixture.kestraClient.getFlowSource("g2-main", "daily_dim")).thenReturn("""
                id: daily_dim
                namespace: g2-main
                labels:
                  wbdataSchedulePeriod: DAILY
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "0 1 * * *"
                    timezone: Asia/Shanghai
                tasks: []
                """);
        fixture.stubExecutions("g4-main", "task_a", List.of());
        fixture.stubExecutions("g2-main", "daily_dim", List.of(
                execution("exec-d5", "g2-main", "daily_dim", "SUCCESS", "2026-10-04T17:00:00Z",
                        "2026-10-04T17:00:05Z", List.of(), Map.of()),
                execution("exec-d6", "g2-main", "daily_dim", "SUCCESS", "2026-10-05T17:00:00Z",
                        "2026-10-05T17:00:05Z", List.of(), Map.of())));

        OperationsInstanceDiagnosisResponse midnight = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06T00", fixture.accessibleGroups());
        assertThat(midnight.upstreams().getFirst().scheduleKey()).isEqualTo("2026-10-05");
        assertThat(midnight.upstreams().getFirst().satisfied()).isTrue();

        OperationsInstanceDiagnosisResponse eightAm = fixture.service.diagnose(
                4L, "main", "task_a", "2026-10-06T08", fixture.accessibleGroups());
        assertThat(eightAm.upstreams().getFirst().scheduleKey()).isEqualTo("2026-10-06");
        assertThat(eightAm.upstreams().getFirst().satisfied()).isTrue();
    }

    private static String dailyFlowYaml(String dependencies, String failurePolicy, boolean disabled) {
        StringBuilder labels = new StringBuilder("labels:\n  wbdataSchedulePeriod: DAILY\n");
        if (dependencies != null) {
            labels.append("  wbdataDependencies: \"").append(dependencies).append("\"\n");
        }
        if (failurePolicy != null) {
            labels.append("  wbdataFailurePolicy: ").append(failurePolicy).append("\n");
        }
        return """
                id: task_a
                namespace: g4-main
                %striggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "0 2 * * *"
                %s
                tasks: []
                """.formatted(labels.toString(), disabled ? "    disabled: true" : "");
    }

    private static KestraExecutionSnapshot execution(String id,
                                                     String namespace,
                                                     String flowId,
                                                     String status,
                                                     String plannedAt,
                                                     String createdAt,
                                                     List<KestraTaskRunSnapshot> taskRuns,
                                                     Map<String, String> inputs) {
        return new KestraExecutionSnapshot(
                id,
                namespace,
                flowId,
                status,
                plannedAt == null ? null : Instant.parse(plannedAt),
                createdAt == null ? null : Instant.parse(createdAt),
                createdAt == null ? null : Instant.parse(createdAt),
                null,
                taskRuns,
                inputs,
                Map.of(),
                Map.of(),
                null,
                null,
                null
        );
    }

    private static KestraTaskRunSnapshot taskRun(String taskId, String status) {
        return new KestraTaskRunSnapshot(taskId, status, null, null);
    }

    private static final class Fixture {
        private final GitSyncConfigService gitSyncConfigService = Mockito.mock(GitSyncConfigService.class);
        private final KestraClient kestraClient = Mockito.mock(KestraClient.class);
        private final WbOperationExecutionActionMapper actionMapper = Mockito.mock(WbOperationExecutionActionMapper.class);
        private final PermissionService permissionService = Mockito.mock(PermissionService.class);
        private final OperationsInstanceDiagnosisService service;

        private Fixture() {
            this(NOW);
        }

        private Fixture(Instant now) {
            service = new OperationsInstanceDiagnosisService(
                    gitSyncConfigService, kestraClient, actionMapper, permissionService);
            service.useClock(Clock.fixed(now, ZoneOffset.UTC));
            when(gitSyncConfigService.listEnabledSyncConfigs(4L)).thenReturn(List.of(syncConfig("main", "g4-main")));
            when(permissionService.resolveProjectPermissions(Mockito.any(), Mockito.anyBoolean()))
                    .thenReturn(List.of(Permission.OFFLINE_READ.code()));
        }

        private List<ProjectGroupContextItem> accessibleGroups() {
            return List.of(
                    new ProjectGroupContextItem(4L, "组四", null, "GROUP_ADMIN"),
                    new ProjectGroupContextItem(2L, "组二", null, "GROUP_ADMIN")
            );
        }

        private void stubOwnFlow(String yaml) {
            when(kestraClient.getFlowSource("g4-main", "task_a")).thenReturn(yaml);
        }

        private void stubUpstreamFlow(String namespace, String flowId) {
            when(kestraClient.getFlowSource(namespace, flowId)).thenReturn("""
                    id: %s
                    namespace: %s
                    labels:
                      wbdataSchedulePeriod: DAILY
                    triggers:
                      - id: schedule
                        type: io.kestra.plugin.core.trigger.Schedule
                        cron: "0 1 * * *"
                    tasks: []
                    """.formatted(flowId, namespace));
        }

        private void stubExecutions(String namespace, String flowId, List<KestraExecutionSnapshot> executions) {
            when(kestraClient.searchExecutions(argThat(filters ->
                    filters != null
                            && namespace.equals(filters.get("filters[namespace][EQUALS]"))
                            && flowId.equals(filters.get("filters[flowId][EQUALS]")))))
                    .thenReturn(executions);
        }

        private static GitSyncConfigResponse syncConfig(String branch, String namespace) {
            return new GitSyncConfigResponse(
                    1L,
                    4L,
                    branch,
                    "main".equals(branch) ? "prod" : "dev",
                    "main".equals(branch) ? "生产环境" : "测试环境",
                    namespace,
                    "sync-flows-" + namespace,
                    true,
                    LocalDateTime.parse("2026-06-07T00:00:00"),
                    null,
                    null,
                    null,
                    null,
                    null
            );
        }
    }
}
