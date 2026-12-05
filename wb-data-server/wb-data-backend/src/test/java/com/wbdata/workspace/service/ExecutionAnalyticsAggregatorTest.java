package com.wbdata.workspace.service;

import com.wbdata.operations.service.OperationsExecutionService.ExecutionSample;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse.DailyExecutionPoint;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse.TaskDurationRankItem;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ExecutionAnalyticsAggregatorTest {

    @Test
    void fillsMissingDaysAndComputesKpiDeltasAndDegradedDurationRanking() {
        Instant now = Instant.parse("2026-12-05T10:00:00Z");
        List<ExecutionSample> samples = List.of(
                // Current 7d window (2026-11-29 .. 2026-12-05)
                new ExecutionSample("flow_slow", "SUCCESS", Instant.parse("2026-12-05T02:00:00Z"), 400_000L),
                new ExecutionSample("flow_slow", "SUCCESS", Instant.parse("2026-12-04T02:00:00Z"), 300_000L),
                new ExecutionSample("flow_fast", "FAILED", Instant.parse("2026-12-05T03:00:00Z"), 50_000L),
                new ExecutionSample("flow_fast", "KILLED", Instant.parse("2026-12-03T03:00:00Z"), 20_000L),
                new ExecutionSample("flow_running", "RUNNING", Instant.parse("2026-12-05T09:50:00Z"), null),
                // Previous 7d window (2026-11-22 .. 2026-11-28)
                new ExecutionSample("flow_slow", "SUCCESS", Instant.parse("2026-11-27T02:00:00Z"), 200_000L),
                new ExecutionSample("flow_fast", "SUCCESS", Instant.parse("2026-11-26T02:00:00Z"), 100_000L)
        );

        ExecutionAnalyticsAggregator.Result result = ExecutionAnalyticsAggregator.aggregate(
                7,
                ZoneOffset.UTC,
                now,
                1,
                12,
                846,
                samples
        );

        assertThat(result.dailyTrend()).hasSize(7);
        DailyExecutionPoint dec05 = result.dailyTrend().getLast();
        assertThat(dec05.date()).isEqualTo("2026-12-05");
        assertThat(dec05.total()).isEqualTo(2);
        assertThat(dec05.success()).isEqualTo(1);
        assertThat(dec05.failed()).isEqualTo(1);
        assertThat(dec05.successRate()).isEqualTo(50.0d);

        DailyExecutionPoint nov29 = result.dailyTrend().getFirst();
        assertThat(nov29.date()).isEqualTo("2026-11-29");
        assertThat(nov29.total()).isZero();
        assertThat(nov29.successRate()).isNull();

        assertThat(result.kpi().totalExecutions()).isEqualTo(4);
        assertThat(result.kpi().failedCount()).isEqualTo(1);
        assertThat(result.kpi().activeCount()).isEqualTo(1);
        assertThat(result.kpi().successRate()).isEqualTo(50.0d);
        assertThat(result.kpi().successRateDelta()).isEqualTo(-50.0d);
        assertThat(result.kpi().p95DurationMs()).isEqualTo(400_000L);
        assertThat(result.kpi().p95DurationDeltaMs()).isEqualTo(200_000L);

        assertThat(result.durationRanking()).hasSize(2);
        TaskDurationRankItem top = result.durationRanking().getFirst();
        assertThat(top.flowId()).isEqualTo("flow_slow");
        assertThat(top.p95DurationMs()).isEqualTo(400_000L);
        assertThat(top.p50DurationMs()).isEqualTo(300_000L);
        assertThat(top.deltaPercent()).isEqualTo(100.0d);
        assertThat(top.degraded()).isTrue();
    }

    @Test
    void handlesEmptyWindowWithoutNullPointer() {
        Instant now = Instant.parse("2026-12-05T10:00:00Z");
        ExecutionAnalyticsAggregator.Result result = ExecutionAnalyticsAggregator.aggregate(
                14,
                ZoneOffset.UTC,
                now,
                0,
                5,
                20,
                List.of()
        );

        assertThat(result.dailyTrend()).hasSize(14);
        assertThat(result.kpi().successRate()).isNull();
        assertThat(result.kpi().p95DurationMs()).isNull();
        assertThat(result.kpi().totalExecutions()).isZero();
        assertThat(result.durationRanking()).isEmpty();
    }
}
