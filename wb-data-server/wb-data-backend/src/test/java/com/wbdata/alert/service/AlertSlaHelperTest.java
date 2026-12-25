package com.wbdata.alert.service;

import com.wbdata.offline.entity.WbOfflineFlowIndex;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class AlertSlaHelperTest {

    @Test
    void evaluatesDailyFlowInItsOwnRuntimeTimezone() {
        WbOfflineFlowIndex flow = new WbOfflineFlowIndex();
        flow.setFlowId("ods-orders");
        flow.setHasSchedule(true);
        flow.setScheduleEnabled(true);
        flow.setScheduleCron("0 2 * * *");
        flow.setScheduleTimezone("Asia/Shanghai");

        // 08:25 尚未到 08:30 截止时间
        assertThat(AlertSlaHelper.evaluateDueWindow(flow, "08:30", instant("2026-12-26T08:25:00+08:00")))
                .isEmpty();

        // 08:35 已过 08:30 截止时间，且 02:00 确有计划点火
        Optional<AlertSlaHelper.SlaWindow> due =
                AlertSlaHelper.evaluateDueWindow(flow, "08:30", instant("2026-12-26T08:35:00+08:00"));
        assertThat(due).isPresent();
        assertThat(due.get().businessDate()).isEqualTo("2026-12-26");
        assertThat(due.get().timezone()).isEqualTo("Asia/Shanghai");
    }

    @Test
    void skipsNonScheduledDayForWeeklyFlowAndDisabledSchedules() {
        WbOfflineFlowIndex mondayOnly = new WbOfflineFlowIndex();
        mondayOnly.setFlowId("weekly-report");
        mondayOnly.setHasSchedule(true);
        mondayOnly.setScheduleEnabled(true);
        mondayOnly.setScheduleCron("0 3 * * 1"); // 仅周一 03:00
        mondayOnly.setScheduleTimezone("Asia/Shanghai");

        // 2026-12-26 是周六，不触发 SLA
        assertThat(AlertSlaHelper.evaluateDueWindow(mondayOnly, "08:30", instant("2026-12-26T09:00:00+08:00")))
                .isEmpty();

        // 2026-12-28 是周一，09:00 已过 08:30 截止时间 -> 触发
        assertThat(AlertSlaHelper.evaluateDueWindow(mondayOnly, "08:30", instant("2026-12-28T09:00:00+08:00")))
                .isPresent();

        // 调度停用时不触发
        mondayOnly.setScheduleEnabled(false);
        assertThat(AlertSlaHelper.evaluateDueWindow(mondayOnly, "08:30", instant("2026-12-28T09:00:00+08:00")))
                .isEmpty();
    }

    @Test
    void skipsWhenPlannedFireIsAfterSlaDeadline() {
        WbOfflineFlowIndex lateFlow = new WbOfflineFlowIndex();
        lateFlow.setFlowId("late-morning");
        lateFlow.setHasSchedule(true);
        lateFlow.setScheduleEnabled(true);
        lateFlow.setScheduleCron("0 10 * * *"); // 10:00 才触发
        lateFlow.setScheduleTimezone("Asia/Shanghai");

        assertThat(AlertSlaHelper.evaluateDueWindow(lateFlow, "08:30", instant("2026-12-26T09:00:00+08:00")))
                .isEmpty();
    }

    private static Instant instant(String iso) {
        return ZonedDateTime.parse(iso).toInstant();
    }
}
