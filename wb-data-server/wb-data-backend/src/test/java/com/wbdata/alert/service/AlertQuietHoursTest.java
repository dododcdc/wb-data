package com.wbdata.alert.service;

import com.wbdata.alert.entity.WbAlertRule;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.ZonedDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AlertQuietHoursTest {

    @Test
    void supportsOvernightAndSameDayQuietWindows() {
        WbAlertRule overnight = new WbAlertRule();
        overnight.setQuietHoursStart("23:00");
        overnight.setQuietHoursEnd("08:00");
        overnight.setQuietHoursTimezone("Asia/Shanghai");

        assertThat(AlertQuietHours.isInQuietHours(overnight, instant("2026-12-25T23:00:00+08:00"))).isTrue();
        assertThat(AlertQuietHours.isInQuietHours(overnight, instant("2026-12-26T02:30:00+08:00"))).isTrue();
        assertThat(AlertQuietHours.isInQuietHours(overnight, instant("2026-12-26T07:59:59+08:00"))).isTrue();
        assertThat(AlertQuietHours.isInQuietHours(overnight, instant("2026-12-26T08:00:00+08:00"))).isFalse();
        assertThat(AlertQuietHours.isInQuietHours(overnight, instant("2026-12-26T15:00:00+08:00"))).isFalse();

        WbAlertRule sameDay = new WbAlertRule();
        sameDay.setQuietHoursStart("12:00");
        sameDay.setQuietHoursEnd("14:00");
        sameDay.setQuietHoursTimezone("Asia/Shanghai");

        assertThat(AlertQuietHours.isInQuietHours(sameDay, instant("2026-12-26T12:30:00+08:00"))).isTrue();
        assertThat(AlertQuietHours.isInQuietHours(sameDay, instant("2026-12-26T14:00:00+08:00"))).isFalse();
    }

    @Test
    void validatesHhMmAndTimezone() {
        assertThat(AlertQuietHours.validateAndNormalizeHhMm("08:30", "SLA")).isEqualTo("08:30");
        assertThatThrownBy(() -> AlertQuietHours.validateAndNormalizeHhMm("25:00", "SLA"))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> AlertQuietHours.validateAndNormalizeTimezone("Mars/Olympus"))
                .isInstanceOf(ResponseStatusException.class);
    }

    private static Instant instant(String iso) {
        return ZonedDateTime.parse(iso).toInstant();
    }
}
