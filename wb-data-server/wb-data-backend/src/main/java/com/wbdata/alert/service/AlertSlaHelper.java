package com.wbdata.alert.service;

import com.cronutils.model.CronType;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.model.time.ExecutionTime;
import com.cronutils.parser.CronParser;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import org.springframework.lang.Nullable;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

/**
 * SLA 截止时间判定助手：
 * - 严格按任务自身运行时区（WbOfflineFlowIndex.scheduleTimezone）解释每日截止时间；
 * - 仅对已启用定时调度且今日在截止时间前确有计划点火点的任务生效，避免周/月任务在非调度日误报。
 */
public final class AlertSlaHelper {

    private static final CronParser UNIX_CRON_PARSER =
            new CronParser(CronDefinitionBuilder.instanceDefinitionFor(CronType.UNIX));
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    private AlertSlaHelper() {
    }

    public record SlaWindow(
            String businessDate,
            Instant startOfDay,
            Instant deadline,
            String timezone
    ) {
    }

    public static Optional<SlaWindow> evaluateDueWindow(@Nullable WbOfflineFlowIndex flow,
                                                        @Nullable String slaDeadlineTime,
                                                        Instant now) {
        if (flow == null || now == null || slaDeadlineTime == null || slaDeadlineTime.isBlank()) {
            return Optional.empty();
        }
        if (!Boolean.TRUE.equals(flow.getHasSchedule()) || !Boolean.TRUE.equals(flow.getScheduleEnabled())) {
            return Optional.empty();
        }
        String cron = flow.getScheduleCron();
        if (cron == null || cron.isBlank()) {
            return Optional.empty();
        }
        LocalTime deadlineLocal;
        try {
            deadlineLocal = LocalTime.parse(slaDeadlineTime.trim(), HH_MM);
        } catch (RuntimeException ex) {
            return Optional.empty();
        }

        ZoneId zone = AlertQuietHours.resolveZoneQuietly(flow.getScheduleTimezone());
        ZonedDateTime nowInZone = now.atZone(zone);
        LocalDate today = nowInZone.toLocalDate();
        ZonedDateTime startOfToday = today.atStartOfDay(zone);
        ZonedDateTime deadlineAt = today.atTime(deadlineLocal).atZone(zone);
        if (nowInZone.isBefore(deadlineAt)) {
            return Optional.empty();
        }

        ExecutionTime executionTime;
        try {
            executionTime = ExecutionTime.forCron(UNIX_CRON_PARSER.parse(cron.trim()));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }

        Optional<ZonedDateTime> firstFireToday = executionTime.nextExecution(startOfToday.minusSeconds(1));
        if (firstFireToday.isEmpty() || firstFireToday.get().isAfter(deadlineAt)) {
            return Optional.empty();
        }

        return Optional.of(new SlaWindow(
                today.toString(),
                startOfToday.toInstant(),
                deadlineAt.toInstant(),
                zone.getId()
        ));
    }
}
