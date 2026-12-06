package io.wbdata.kestra.core;

import io.kestra.core.models.Label;
import io.kestra.core.models.executions.Execution;
import io.kestra.core.models.executions.ExecutionTrigger;
import io.kestra.core.models.flows.Flow;
import io.kestra.core.models.flows.State;
import io.kestra.core.models.property.Property;
import io.kestra.core.repositories.ArrayListTotal;
import io.kestra.core.repositories.ExecutionRepositoryInterface;
import io.kestra.core.repositories.FlowRepositoryInterface;
import io.kestra.core.runners.DefaultRunContext;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextProperty;
import io.kestra.plugin.core.trigger.Schedule;
import io.micronaut.context.ApplicationContext;
import io.micronaut.data.model.Pageable;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WaitUpstreamRunTest {

    @Test
    void dailyTaskWaitsForLatestHourlyUpstreamAtOrBeforeOwnPlannedTime() throws Exception {
        ExecutionRepositoryInterface executionRepo = mock(ExecutionRepositoryInterface.class);
        FlowRepositoryInterface flowRepo = mock(FlowRepositoryInterface.class);

        Flow upstreamFlow = scheduledFlow("g2-main", "hourly_src", "HOURLY", "0 1,5,14 * * *", "Asia/Shanghai");
        when(flowRepo.findById(eq("main"), eq("g2-main"), eq("hourly_src"))).thenReturn(Optional.of(upstreamFlow));

        // 仅有 01:00 成功时（目标为 05:00），已过超时边界应抛出 GateTimeoutException
        when(executionRepo.findByFlowId(eq("main"), eq("g2-main"), eq("hourly_src"), any(Pageable.class)))
                .thenReturn(new ArrayListTotal<>(List.of(
                        execution("g2-main", "hourly_src", State.Type.SUCCESS, "2020-10-06T01:00:00+08:00[Asia/Shanghai]")
                ), 1));

        WaitUpstream gate = WaitUpstream.builder()
                .selfGroupId(Property.ofValue("1"))
                .period(Property.ofValue("DAILY"))
                .cron(Property.ofValue("0 6 * * *"))
                .timezone(Property.ofValue("Asia/Shanghai"))
                .plannedTime(Property.ofValue("2020-10-06T06:00:00+08:00[Asia/Shanghai]"))
                .pollInterval(Property.ofValue(Duration.ofMillis(10)))
                .upstreams(List.of(WaitUpstream.Upstream.builder()
                        .groupId(Property.ofValue("2"))
                        .flowId(Property.ofValue("hourly_src"))
                        .build()))
                .build();

        DefaultRunContext rcTimeout = mockRunContext("g1-main", "daily_agg", executionRepo, flowRepo);
        assertThatThrownBy(() -> gate.run(rcTimeout))
                .isInstanceOf(GateTimeoutException.class)
                .hasMessageContaining("g2-main/hourly_src[2020-10-06T05]");

        // 05:00 成功后立即放行
        when(executionRepo.findByFlowId(eq("main"), eq("g2-main"), eq("hourly_src"), any(Pageable.class)))
                .thenReturn(new ArrayListTotal<>(List.of(
                        execution("g2-main", "hourly_src", State.Type.SUCCESS, "2020-10-06T05:00:00+08:00[Asia/Shanghai]"),
                        execution("g2-main", "hourly_src", State.Type.SUCCESS, "2020-10-06T01:00:00+08:00[Asia/Shanghai]")
                ), 2));

        DefaultRunContext rcSuccess = mockRunContext("g1-main", "daily_agg", executionRepo, flowRepo);
        WaitUpstream.WaitOutput output = gate.run(rcSuccess);
        assertThat(output.getScheduleKey()).isEqualTo("2020-10-06");
        assertThat(output.getBypassed()).isFalse();
    }

    @Test
    void crossTimezoneHourlyTaskMatchesUpstreamInUpstreamZoneOnAbsoluteTimeline() throws Exception {
        ExecutionRepositoryInterface executionRepo = mock(ExecutionRepositoryInterface.class);
        FlowRepositoryInterface flowRepo = mock(FlowRepositoryInterface.class);

        Flow upstreamFlow = scheduledFlow("g2-main", "utc_hourly", "HOURLY", "0 * * * *", "UTC");
        when(flowRepo.findById(eq("main"), eq("g2-main"), eq("utc_hourly"))).thenReturn(Optional.of(upstreamFlow));
        when(executionRepo.findByFlowId(eq("main"), eq("g2-main"), eq("utc_hourly"), any(Pageable.class)))
                .thenReturn(new ArrayListTotal<>(List.of(
                        execution("g2-main", "utc_hourly", State.Type.SUCCESS, "2026-10-06T00:00:00Z")
                ), 1));

        WaitUpstream gate = WaitUpstream.builder()
                .selfGroupId(Property.ofValue("1"))
                .period(Property.ofValue("HOURLY"))
                .cron(Property.ofValue("30 * * * *"))
                .timezone(Property.ofValue("Asia/Shanghai"))
                .plannedTime(Property.ofValue("2026-10-06T08:30:00+08:00[Asia/Shanghai]"))
                .pollInterval(Property.ofValue(Duration.ofMillis(10)))
                .upstreams(List.of(WaitUpstream.Upstream.builder()
                        .groupId(Property.ofValue("2"))
                        .flowId(Property.ofValue("utc_hourly"))
                        .build()))
                .build();

        DefaultRunContext rc = mockRunContext("g1-main", "cst_hourly", executionRepo, flowRepo);
        WaitUpstream.WaitOutput output = gate.run(rc);
        assertThat(output.getScheduleKey()).isEqualTo("2026-10-06T08");
        assertThat(output.getBypassed()).isFalse();
    }

    @Test
    void skipsAlreadySatisfiedUpstreamOnSubsequentPolls() throws Exception {
        ExecutionRepositoryInterface executionRepo = mock(ExecutionRepositoryInterface.class);
        FlowRepositoryInterface flowRepo = mock(FlowRepositoryInterface.class);

        Flow fastUpstream = scheduledFlow("g2-main", "fast_src", "HOURLY", "0 * * * *", "UTC");
        Flow slowUpstream = scheduledFlow("g2-main", "slow_src", "HOURLY", "0 * * * *", "UTC");
        when(flowRepo.findById(eq("main"), eq("g2-main"), eq("fast_src"))).thenReturn(Optional.of(fastUpstream));
        when(flowRepo.findById(eq("main"), eq("g2-main"), eq("slow_src"))).thenReturn(Optional.of(slowUpstream));

        when(executionRepo.findByFlowId(eq("main"), eq("g2-main"), eq("fast_src"), any(Pageable.class)))
                .thenReturn(new ArrayListTotal<>(List.of(
                        execution("g2-main", "fast_src", State.Type.SUCCESS, "2099-10-06T00:00:00Z")
                ), 1));
        when(executionRepo.findByFlowId(eq("main"), eq("g2-main"), eq("slow_src"), any(Pageable.class)))
                .thenReturn(new ArrayListTotal<>(List.of(), 0))
                .thenReturn(new ArrayListTotal<>(List.of(), 0))
                .thenReturn(new ArrayListTotal<>(List.of(
                        execution("g2-main", "slow_src", State.Type.SUCCESS, "2099-10-06T00:00:00Z")
                ), 1));

        WaitUpstream gate = WaitUpstream.builder()
                .selfGroupId(Property.ofValue("1"))
                .period(Property.ofValue("HOURLY"))
                .cron(Property.ofValue("30 * * * *"))
                .timezone(Property.ofValue("Asia/Shanghai"))
                .plannedTime(Property.ofValue("2099-10-06T08:30:00+08:00[Asia/Shanghai]"))
                .pollInterval(Property.ofValue(Duration.ofMillis(5)))
                .upstreams(List.of(
                        WaitUpstream.Upstream.builder().groupId(Property.ofValue("2")).flowId(Property.ofValue("fast_src")).build(),
                        WaitUpstream.Upstream.builder().groupId(Property.ofValue("2")).flowId(Property.ofValue("slow_src")).build()
                ))
                .build();

        DefaultRunContext rc = mockRunContext("g1-main", "cst_hourly", executionRepo, flowRepo);
        WaitUpstream.WaitOutput output = gate.run(rc);
        assertThat(output.getBypassed()).isFalse();

        org.mockito.Mockito.verify(executionRepo, org.mockito.Mockito.times(1))
                .findByFlowId(eq("main"), eq("g2-main"), eq("fast_src"), any(Pageable.class));
        org.mockito.Mockito.verify(executionRepo, org.mockito.Mockito.times(3))
                .findByFlowId(eq("main"), eq("g2-main"), eq("slow_src"), any(Pageable.class));
    }

    private Flow scheduledFlow(String namespace, String flowId, String period, String cron, String timezone) {
        return Flow.builder()
                .id(flowId)
                .namespace(namespace)
                .labels(List.of(new Label(WaitUpstream.SCHEDULE_PERIOD_LABEL, period)))
                .triggers(List.of(Schedule.builder()
                        .id("schedule")
                        .cron(cron)
                        .timezone(timezone)
                        .build()))
                .build();
    }

    private Execution execution(String namespace, String flowId, State.Type state, String triggerDate) {
        return Execution.builder()
                .id("exec-" + flowId + "-" + triggerDate)
                .namespace(namespace)
                .flowId(flowId)
                .state(new State(state, List.of()))
                .trigger(ExecutionTrigger.builder()
                        .id("schedule")
                        .type("io.kestra.plugin.core.trigger.Schedule")
                        .variables(Map.of("date", triggerDate))
                        .build())
                .build();
    }

    @SuppressWarnings("unchecked")
    private DefaultRunContext mockRunContext(String namespace,
                                             String flowId,
                                             ExecutionRepositoryInterface executionRepo,
                                             FlowRepositoryInterface flowRepo) throws Exception {
        DefaultRunContext rc = mock(DefaultRunContext.class);
        ApplicationContext appCtx = mock(ApplicationContext.class);
        when(appCtx.getBean(ExecutionRepositoryInterface.class)).thenReturn(executionRepo);
        when(appCtx.getBean(FlowRepositoryInterface.class)).thenReturn(flowRepo);
        when(rc.getApplicationContext()).thenReturn(appCtx);
        when(rc.logger()).thenReturn(LoggerFactory.getLogger(WaitUpstreamRunTest.class));
        when(rc.flowInfo()).thenReturn(new RunContext.FlowInfo("main", namespace, flowId, 1));
        lenient().when(rc.render(nullable(Property.class))).thenAnswer(inv -> {
            Property<Object> prop = inv.getArgument(0);
            RunContextProperty<Object> rcp = mock(RunContextProperty.class);
            lenient().when(rcp.as(any())).thenAnswer(i -> prop == null
                    ? Optional.empty()
                    : Optional.ofNullable(Property.as(prop, rc, i.getArgument(0))));
            return rcp;
        });
        return rc;
    }
}
