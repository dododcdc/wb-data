package com.wbdata.schedule;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class DependencyAlignmentTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final ZoneId UTC = ZoneId.of("UTC");

    @Test
    void resolveMode_distinguishesSamePeriodAndLatestBefore() {
        assertThat(DependencyAlignment.resolveMode(
                StandardSchedulePeriod.DAILY, "0 2 * * *", SHANGHAI,
                StandardSchedulePeriod.DAILY, "0 3 * * *", SHANGHAI))
                .isEqualTo(DependencyAlignment.Mode.SAME_PERIOD);

        assertThat(DependencyAlignment.resolveMode(
                StandardSchedulePeriod.DAILY, "0 2 * * *", ZoneId.of("Etc/UTC"),
                StandardSchedulePeriod.DAILY, "0 3 * * *", null))
                .isEqualTo(DependencyAlignment.Mode.SAME_PERIOD);

        assertThat(DependencyAlignment.resolveMode(
                StandardSchedulePeriod.HOURLY, "15 1,5,14 * * *", SHANGHAI,
                StandardSchedulePeriod.HOURLY, "0 * * * *", SHANGHAI))
                .isEqualTo(DependencyAlignment.Mode.SAME_PERIOD);

        assertThat(DependencyAlignment.resolveMode(
                StandardSchedulePeriod.HOURLY, "15 6,16 * * *", SHANGHAI,
                StandardSchedulePeriod.HOURLY, "0 1,5,14 * * *", SHANGHAI))
                .isEqualTo(DependencyAlignment.Mode.LATEST_BEFORE);

        assertThat(DependencyAlignment.resolveMode(
                StandardSchedulePeriod.DAILY, "0 6 * * *", SHANGHAI,
                StandardSchedulePeriod.HOURLY, "0 1,5,14 * * *", SHANGHAI))
                .isEqualTo(DependencyAlignment.Mode.LATEST_BEFORE);

        assertThat(DependencyAlignment.resolveMode(
                StandardSchedulePeriod.DAILY, "0 6 * * *", SHANGHAI,
                StandardSchedulePeriod.DAILY, "0 1 * * *", UTC))
                .isEqualTo(DependencyAlignment.Mode.LATEST_BEFORE);
    }

    @Test
    void resolve_samePeriodKeepsSameDayEvenWhenUpstreamIsLater() {
        ZonedDateTime downstreamPlanned = ZonedDateTime.parse("2026-10-06T02:00:00+08:00[Asia/Shanghai]");
        ZonedDateTime upstreamFire = ZonedDateTime.parse("2026-10-06T03:00:00+08:00[Asia/Shanghai]");
        DependencyAlignment.CronFireLookup lookup = new DependencyAlignment.CronFireLookup() {
            @Override
            public Optional<ZonedDateTime> latestFireAtOrBefore(String cron, ZonedDateTime cutoffInZone) {
                throw new AssertionError("SAME_PERIOD should not invoke latestFireAtOrBefore");
            }

            @Override
            public Optional<ZonedDateTime> plannedFireInPeriod(String cron, ZonedDateTime start, ZonedDateTime end) {
                return Optional.of(upstreamFire);
            }
        };

        DependencyAlignment.Target target = DependencyAlignment.resolve(
                StandardSchedulePeriod.DAILY, "0 2 * * *", SHANGHAI, downstreamPlanned,
                StandardSchedulePeriod.DAILY, "0 3 * * *", SHANGHAI, lookup).orElseThrow();

        assertThat(target.mode()).isEqualTo(DependencyAlignment.Mode.SAME_PERIOD);
        assertThat(target.upstreamScheduleKey()).isEqualTo("2026-10-06");
        assertThat(target.expectedUpstreamFire()).isEqualTo(upstreamFire);
    }

    @Test
    void resolve_dailyDependingOnDiscreteHourlyUsesLatestFireAtOrBefore() {
        ZonedDateTime[] expectedCutoff = new ZonedDateTime[1];
        ZonedDateTime expectedUpstream = ZonedDateTime.parse("2026-10-06T05:00:00+08:00[Asia/Shanghai]");
        DependencyAlignment.CronFireLookup lookup = new DependencyAlignment.CronFireLookup() {
            @Override
            public Optional<ZonedDateTime> latestFireAtOrBefore(String cron, ZonedDateTime cutoffInZone) {
                expectedCutoff[0] = cutoffInZone;
                return Optional.of(expectedUpstream);
            }

            @Override
            public Optional<ZonedDateTime> plannedFireInPeriod(String cron, ZonedDateTime start, ZonedDateTime end) {
                return Optional.empty();
            }
        };

        ZonedDateTime down06 = ZonedDateTime.parse("2026-10-06T06:00:00.500+08:00[Asia/Shanghai]");
        DependencyAlignment.Target target = DependencyAlignment.resolve(
                StandardSchedulePeriod.DAILY, "0 6 * * *", SHANGHAI, down06,
                StandardSchedulePeriod.HOURLY, "0 1,5,14 * * *", SHANGHAI, lookup).orElseThrow();

        assertThat(expectedCutoff[0]).isEqualTo(ZonedDateTime.parse("2026-10-06T06:00:00+08:00[Asia/Shanghai]"));
        assertThat(target.mode()).isEqualTo(DependencyAlignment.Mode.LATEST_BEFORE);
        assertThat(target.upstreamScheduleKey()).isEqualTo("2026-10-06T05");
        assertThat(target.expectedUpstreamFire()).isEqualTo(expectedUpstream);
    }

    @Test
    void resolve_crossTimezoneConvertsCutoffToUpstreamZoneBeforeFormattingKey() {
        ZonedDateTime shanghai18 = ZonedDateTime.parse("2026-10-06T18:00:00+08:00[Asia/Shanghai]");
        ZonedDateTime ny01 = ZonedDateTime.parse("2026-10-06T01:00:00-04:00[America/New_York]");
        ZonedDateTime[] capturedCutoff = new ZonedDateTime[1];
        DependencyAlignment.CronFireLookup lookup = new DependencyAlignment.CronFireLookup() {
            @Override
            public Optional<ZonedDateTime> latestFireAtOrBefore(String cron, ZonedDateTime cutoffInZone) {
                capturedCutoff[0] = cutoffInZone;
                return Optional.of(ny01);
            }

            @Override
            public Optional<ZonedDateTime> plannedFireInPeriod(String cron, ZonedDateTime start, ZonedDateTime end) {
                return Optional.empty();
            }
        };

        DependencyAlignment.Target target = DependencyAlignment.resolve(
                StandardSchedulePeriod.DAILY, "0 18 * * *", SHANGHAI, shanghai18,
                StandardSchedulePeriod.DAILY, "0 1 * * *", NEW_YORK, lookup).orElseThrow();

        assertThat(capturedCutoff[0].getZone()).isEqualTo(NEW_YORK);
        assertThat(capturedCutoff[0].toLocalDateTime().toString()).isEqualTo("2026-10-06T06:00");
        assertThat(target.mode()).isEqualTo(DependencyAlignment.Mode.LATEST_BEFORE);
        assertThat(target.upstreamScheduleKey()).isEqualTo("2026-10-06");
        assertThat(target.expectedUpstreamFire()).isEqualTo(ny01);
    }

    @Test
    void resolve_returnsEmptyWhenLatestFireLookupFails() {
        DependencyAlignment.CronFireLookup emptyLookup = new DependencyAlignment.CronFireLookup() {
            @Override
            public Optional<ZonedDateTime> latestFireAtOrBefore(String cron, ZonedDateTime cutoffInZone) {
                return Optional.empty();
            }

            @Override
            public Optional<ZonedDateTime> plannedFireInPeriod(String cron, ZonedDateTime start, ZonedDateTime end) {
                return Optional.empty();
            }
        };

        assertThat(DependencyAlignment.resolve(
                StandardSchedulePeriod.HOURLY, "0 * * * *", SHANGHAI,
                ZonedDateTime.parse("2026-10-06T08:00:00+08:00[Asia/Shanghai]"),
                StandardSchedulePeriod.DAILY, "invalid", SHANGHAI, emptyLookup)).isEmpty();
    }
}
