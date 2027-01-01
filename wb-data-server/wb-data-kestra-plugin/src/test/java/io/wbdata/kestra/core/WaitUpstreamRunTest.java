package io.wbdata.kestra.core;

import io.kestra.core.models.flows.State;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextProperty;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WaitUpstreamRunTest {

    @Test
    void dailyTaskWaitsForLatestHourlyUpstreamAtOrBeforeOwnPlannedTime() throws Exception {
        KestraApiClient apiClient = mock(KestraApiClient.class);

        KestraApiClient.FlowScheduleMetadata upstreamFlow = scheduledFlow(
                "g2-main", "hourly_src", "HOURLY", "0 1,5,14 * * *", "Asia/Shanghai");
        when(apiClient.findFlowSchedule("main", "g2-main", "hourly_src", WaitUpstream.SCHEDULE_PERIOD_LABEL))
                .thenReturn(Optional.of(upstreamFlow));

        // 仅有 01:00 成功时（目标为 05:00），已过超时边界应抛出 GateTimeoutException
        when(apiClient.findExecutionsByFlow(eq("main"), eq("g2-main"), eq("hourly_src"), anyInt()))
                .thenReturn(List.of(
                        execution("hourly_src", State.Type.SUCCESS, "2020-10-06T01:00:00+08:00[Asia/Shanghai]")
                ));

        WaitUpstream gate = newGate(apiClient,
                "1", "DAILY", "0 6 * * *", "Asia/Shanghai",
                "2020-10-06T06:00:00+08:00[Asia/Shanghai]", Duration.ofMillis(10),
                List.of(WaitUpstream.Upstream.builder()
                        .groupId(Property.ofValue("2"))
                        .flowId(Property.ofValue("hourly_src"))
                        .build()));

        RunContext rcTimeout = mockRunContext("g1-main", "daily_agg");
        assertThatThrownBy(() -> gate.run(rcTimeout))
                .isInstanceOf(GateTimeoutException.class)
                .hasMessageContaining("g2-main/hourly_src[2020-10-06T05]");

        // 05:00 成功后立即放行
        when(apiClient.findExecutionsByFlow(eq("main"), eq("g2-main"), eq("hourly_src"), anyInt()))
                .thenReturn(List.of(
                        execution("hourly_src", State.Type.SUCCESS, "2020-10-06T05:00:00+08:00[Asia/Shanghai]"),
                        execution("hourly_src", State.Type.SUCCESS, "2020-10-06T01:00:00+08:00[Asia/Shanghai]")
                ));

        RunContext rcSuccess = mockRunContext("g1-main", "daily_agg");
        WaitUpstream.WaitOutput output = gate.run(rcSuccess);
        assertThat(output.getScheduleKey()).isEqualTo("2020-10-06");
        assertThat(output.getBypassed()).isFalse();
    }

    @Test
    void crossTimezoneHourlyTaskMatchesUpstreamInUpstreamZoneOnAbsoluteTimeline() throws Exception {
        KestraApiClient apiClient = mock(KestraApiClient.class);

        KestraApiClient.FlowScheduleMetadata upstreamFlow = scheduledFlow(
                "g2-main", "utc_hourly", "HOURLY", "0 * * * *", "UTC");
        when(apiClient.findFlowSchedule("main", "g2-main", "utc_hourly", WaitUpstream.SCHEDULE_PERIOD_LABEL))
                .thenReturn(Optional.of(upstreamFlow));
        when(apiClient.findExecutionsByFlow(eq("main"), eq("g2-main"), eq("utc_hourly"), anyInt()))
                .thenReturn(List.of(
                        execution("utc_hourly", State.Type.SUCCESS, "2026-10-06T00:00:00Z")
                ));

        WaitUpstream gate = newGate(apiClient,
                "1", "HOURLY", "30 * * * *", "Asia/Shanghai",
                "2026-10-06T08:30:00+08:00[Asia/Shanghai]", Duration.ofMillis(10),
                List.of(WaitUpstream.Upstream.builder()
                        .groupId(Property.ofValue("2"))
                        .flowId(Property.ofValue("utc_hourly"))
                        .build()));

        RunContext rc = mockRunContext("g1-main", "cst_hourly");
        WaitUpstream.WaitOutput output = gate.run(rc);
        assertThat(output.getScheduleKey()).isEqualTo("2026-10-06T08");
        assertThat(output.getBypassed()).isFalse();
    }

    @Test
    void skipsAlreadySatisfiedUpstreamOnSubsequentPolls() throws Exception {
        KestraApiClient apiClient = mock(KestraApiClient.class);

        when(apiClient.findFlowSchedule("main", "g2-main", "fast_src", WaitUpstream.SCHEDULE_PERIOD_LABEL))
                .thenReturn(Optional.of(scheduledFlow("g2-main", "fast_src", "HOURLY", "0 * * * *", "UTC")));
        when(apiClient.findFlowSchedule("main", "g2-main", "slow_src", WaitUpstream.SCHEDULE_PERIOD_LABEL))
                .thenReturn(Optional.of(scheduledFlow("g2-main", "slow_src", "HOURLY", "0 * * * *", "UTC")));

        when(apiClient.findExecutionsByFlow(eq("main"), eq("g2-main"), eq("fast_src"), anyInt()))
                .thenReturn(List.of(
                        execution("fast_src", State.Type.SUCCESS, "2099-10-06T00:00:00Z")
                ));
        when(apiClient.findExecutionsByFlow(eq("main"), eq("g2-main"), eq("slow_src"), anyInt()))
                .thenReturn(List.of())
                .thenReturn(List.of())
                .thenReturn(List.of(
                        execution("slow_src", State.Type.SUCCESS, "2099-10-06T00:00:00Z")
                ));

        WaitUpstream gate = newGate(apiClient,
                "1", "HOURLY", "30 * * * *", "Asia/Shanghai",
                "2099-10-06T08:30:00+08:00[Asia/Shanghai]", Duration.ofMillis(5),
                List.of(
                        WaitUpstream.Upstream.builder().groupId(Property.ofValue("2")).flowId(Property.ofValue("fast_src")).build(),
                        WaitUpstream.Upstream.builder().groupId(Property.ofValue("2")).flowId(Property.ofValue("slow_src")).build()
                ));

        RunContext rc = mockRunContext("g1-main", "cst_hourly");
        WaitUpstream.WaitOutput output = gate.run(rc);
        assertThat(output.getBypassed()).isFalse();

        verify(apiClient, times(1)).findExecutionsByFlow(eq("main"), eq("g2-main"), eq("fast_src"), anyInt());
        verify(apiClient, times(3)).findExecutionsByFlow(eq("main"), eq("g2-main"), eq("slow_src"), anyInt());
    }

    private WaitUpstream newGate(KestraApiClient apiClient,
                                 String selfGroupId,
                                 String period,
                                 String cron,
                                 String timezone,
                                 String plannedTime,
                                 Duration pollInterval,
                                 List<WaitUpstream.Upstream> upstreams) {
        WaitUpstream gate = spy(WaitUpstream.builder()
                .selfGroupId(Property.ofValue(selfGroupId))
                .period(Property.ofValue(period))
                .cron(Property.ofValue(cron))
                .timezone(Property.ofValue(timezone))
                .plannedTime(Property.ofValue(plannedTime))
                .pollInterval(Property.ofValue(pollInterval))
                .upstreams(upstreams)
                .build());
        doReturn(apiClient).when(gate).kestraApiClient(any());
        return gate;
    }

    private KestraApiClient.FlowScheduleMetadata scheduledFlow(String namespace,
                                                               String flowId,
                                                               String period,
                                                               String cron,
                                                               String timezone) {
        return new KestraApiClient.FlowScheduleMetadata(flowId, namespace, true, cron, timezone, period);
    }

    private KestraApiClient.ExecutionSummary execution(String flowId, State.Type state, String triggerDate) {
        return new KestraApiClient.ExecutionSummary("exec-" + flowId + "-" + triggerDate, state, Map.of(), triggerDate);
    }

    @SuppressWarnings("unchecked")
    private RunContext mockRunContext(String namespace, String flowId) throws Exception {
        RunContext rc = mock(RunContext.class);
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
