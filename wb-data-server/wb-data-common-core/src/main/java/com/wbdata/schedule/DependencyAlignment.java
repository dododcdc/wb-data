package com.wbdata.schedule;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;

/**
 * 上下游任务依赖对齐计算（纯 JDK 实现，供后端与 Kestra 插件共同调用）。
 * <ul>
 *   <li>{@link Mode#SAME_PERIOD}：同周期、同时区（且小时调度下上游覆盖下游全部小时）保持既有按业务期键 1:1 对齐；</li>
 *   <li>{@link Mode#LATEST_BEFORE}：跨频率、跨时区或小时部分覆盖时，按绝对时间轴取不晚于下游计划点火时刻的最近一次上游计划点火实例。</li>
 * </ul>
 */
public final class DependencyAlignment {

    private DependencyAlignment() {
    }

    public enum Mode {
        SAME_PERIOD,
        LATEST_BEFORE
    }

    public record Target(
            Mode mode,
            String upstreamScheduleKey,
            ZonedDateTime expectedUpstreamFire
    ) {
    }

    public interface CronFireLookup {
        Optional<ZonedDateTime> latestFireAtOrBefore(String cron, ZonedDateTime cutoffInZone);

        Optional<ZonedDateTime> plannedFireInPeriod(String cron, ZonedDateTime periodStart, ZonedDateTime periodEnd);
    }

    public static ZoneId normalizeZone(ZoneId zone) {
        return (zone == null ? ZoneOffset.UTC : zone).normalized();
    }

    public static Mode resolveMode(StandardSchedulePeriod downstreamPeriod,
                                   String downstreamCron,
                                   ZoneId downstreamZone,
                                   StandardSchedulePeriod upstreamPeriod,
                                   String upstreamCron,
                                   ZoneId upstreamZone) {
        Objects.requireNonNull(downstreamPeriod, "下游调度频率不能为空");
        Objects.requireNonNull(upstreamPeriod, "上游调度频率不能为空");
        if (downstreamPeriod != upstreamPeriod) {
            return Mode.LATEST_BEFORE;
        }
        if (!normalizeZone(downstreamZone).equals(normalizeZone(upstreamZone))) {
            return Mode.LATEST_BEFORE;
        }
        if (downstreamPeriod == StandardSchedulePeriod.HOURLY) {
            Optional<java.util.List<Integer>> missing = HourlyCronHours.missingHours(downstreamCron, upstreamCron);
            if (missing.isEmpty() || !missing.get().isEmpty()) {
                return Mode.LATEST_BEFORE;
            }
        }
        return Mode.SAME_PERIOD;
    }

    public static Optional<Target> resolve(StandardSchedulePeriod downstreamPeriod,
                                           String downstreamCron,
                                           ZoneId downstreamZone,
                                           ZonedDateTime downstreamPlannedFire,
                                           StandardSchedulePeriod upstreamPeriod,
                                           String upstreamCron,
                                           ZoneId upstreamZone,
                                           CronFireLookup lookup) {
        Objects.requireNonNull(downstreamPlannedFire, "下游计划执行时间不能为空");
        Objects.requireNonNull(lookup, "Cron 查询器不能为空");
        ZoneId ownZone = normalizeZone(downstreamZone);
        ZoneId upZone = normalizeZone(upstreamZone);
        Mode mode = resolveMode(downstreamPeriod, downstreamCron, ownZone, upstreamPeriod, upstreamCron, upZone);
        if (mode == Mode.SAME_PERIOD) {
            ZonedDateTime ownPlanned = downstreamPlannedFire.withZoneSameInstant(ownZone);
            String key = SchedulePeriodKeys.key(downstreamPeriod, ownPlanned);
            ZonedDateTime periodStart = SchedulePeriodKeys.periodStart(upstreamPeriod, key, upZone);
            ZonedDateTime periodEnd = SchedulePeriodKeys.periodEnd(upstreamPeriod, periodStart);
            ZonedDateTime expectedFire = lookup.plannedFireInPeriod(upstreamCron, periodStart, periodEnd).orElse(null);
            return Optional.of(new Target(Mode.SAME_PERIOD, key, expectedFire));
        }

        ZonedDateTime cutoff = downstreamPlannedFire.withZoneSameInstant(upZone).truncatedTo(ChronoUnit.SECONDS);
        Optional<ZonedDateTime> latestFire = lookup.latestFireAtOrBefore(upstreamCron, cutoff);
        if (latestFire.isEmpty()) {
            return Optional.empty();
        }
        ZonedDateTime targetFire = latestFire.get().withZoneSameInstant(upZone);
        String key = SchedulePeriodKeys.key(upstreamPeriod, targetFire);
        return Optional.of(new Target(Mode.LATEST_BEFORE, key, targetFire));
    }
}
