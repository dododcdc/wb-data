package com.wbdata.workspace.service;

import com.wbdata.workspace.dto.WorkspaceDashboardResponse.ScheduleDistribution;
import com.wbdata.workspace.service.ScheduleDistributionAggregator.FlowScheduleInput;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ScheduleDistributionAggregatorTest {

    @Test
    void aggregatesPeriodsAndTwentyFourHourCronPeak() {
        List<FlowScheduleInput> inputs = List.of(
                new FlowScheduleInput(true, true, true, "DAILY", "0 2 * * *"),
                new FlowScheduleInput(true, true, true, "DAILY", "15 02 * * *"),
                new FlowScheduleInput(true, true, true, "HOURLY", "0 1,2,14 * * *"),
                new FlowScheduleInput(true, true, true, "WEEKLY", "30 4 * * 1"),
                new FlowScheduleInput(true, true, true, "MONTHLY", "0 5 1 * *"),
                new FlowScheduleInput(true, true, false, "DAILY", "0 2 * * *"),
                new FlowScheduleInput(true, false, false, null, null),
                new FlowScheduleInput(false, true, true, "DAILY", "invalid cron")
        );

        ScheduleDistribution dist = ScheduleDistributionAggregator.aggregate(inputs);

        assertThat(dist.totalFlowCount()).isEqualTo(8);
        assertThat(dist.scheduledFlowCount()).isEqualTo(5);
        assertThat(dist.periods().daily()).isEqualTo(2);
        assertThat(dist.periods().hourly()).isEqualTo(1);
        assertThat(dist.periods().weekly()).isEqualTo(1);
        assertThat(dist.periods().other()).isEqualTo(1);
        assertThat(dist.periods().manual()).isEqualTo(3);

        assertThat(dist.hourlyCounts()).hasSize(24);
        assertThat(dist.hourlyCounts().get(1)).isEqualTo(1);
        assertThat(dist.hourlyCounts().get(2)).isEqualTo(3);
        assertThat(dist.hourlyCounts().get(4)).isEqualTo(1);
        assertThat(dist.hourlyCounts().get(5)).isEqualTo(1);
        assertThat(dist.hourlyCounts().get(14)).isEqualTo(1);
        assertThat(dist.peakHour()).isEqualTo(2);
        assertThat(dist.peakCount()).isEqualTo(3);
    }

    @Test
    void handlesInvalidCronAndEmptyListGracefully() {
        ScheduleDistribution empty = ScheduleDistributionAggregator.aggregate(List.of());
        assertThat(empty.totalFlowCount()).isZero();
        assertThat(empty.peakHour()).isNull();
        assertThat(empty.hourlyCounts()).hasSize(24).containsOnly(0);

        ScheduleDistribution badCron = ScheduleDistributionAggregator.aggregate(List.of(
                new FlowScheduleInput(true, true, true, "CUSTOM", "not-a-cron")
        ));
        assertThat(badCron.scheduledFlowCount()).isEqualTo(1);
        assertThat(badCron.periods().other()).isEqualTo(1);
        assertThat(badCron.peakHour()).isNull();
        assertThat(badCron.peakCount()).isZero();
    }
}
