package com.wbdata.alert.service;

import com.wbdata.alert.entity.WbAlertRule;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.server.ResponseStatusException;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.regex.Pattern;

/**
 * 告警免打扰时段与 HH:mm 时间解析校验器，支持跨日免打扰（如 23:00 - 08:00）。
 */
public final class AlertQuietHours {

    public static final String DEFAULT_TIMEZONE = "Asia/Shanghai";
    private static final Pattern HH_MM_PATTERN = Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d$");
    private static final DateTimeFormatter HH_MM_FORMATTER = DateTimeFormatter.ofPattern("HH:mm");

    private AlertQuietHours() {
    }

    public static String validateAndNormalizeHhMm(@Nullable String raw, String fieldLabel) {
        if (raw == null || raw.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, fieldLabel + "不能为空");
        }
        String trimmed = raw.trim();
        if (!HH_MM_PATTERN.matcher(trimmed).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, fieldLabel + "格式必须为 HH:mm（例如 08:30）");
        }
        return LocalTime.parse(trimmed, HH_MM_FORMATTER).format(HH_MM_FORMATTER);
    }

    public static String validateAndNormalizeTimezone(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_TIMEZONE;
        }
        String trimmed = raw.trim();
        try {
            return ZoneId.of(trimmed).getId();
        } catch (DateTimeException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的时区标识：" + trimmed);
        }
    }

    public static boolean isInQuietHours(WbAlertRule rule, Instant now) {
        if (rule == null || now == null) {
            return false;
        }
        String startRaw = rule.getQuietHoursStart();
        String endRaw = rule.getQuietHoursEnd();
        if (startRaw == null || startRaw.isBlank() || endRaw == null || endRaw.isBlank()) {
            return false;
        }
        if (!HH_MM_PATTERN.matcher(startRaw.trim()).matches() || !HH_MM_PATTERN.matcher(endRaw.trim()).matches()) {
            return false;
        }
        LocalTime start = LocalTime.parse(startRaw.trim(), HH_MM_FORMATTER);
        LocalTime end = LocalTime.parse(endRaw.trim(), HH_MM_FORMATTER);
        if (start.equals(end)) {
            return false;
        }
        ZoneId zone = resolveZoneQuietly(rule.getQuietHoursTimezone());
        LocalTime current = now.atZone(zone).toLocalTime();
        if (start.isBefore(end)) {
            return !current.isBefore(start) && current.isBefore(end);
        }
        // 跨日免打扰（例如 23:00 -> 08:00）
        return !current.isBefore(start) || current.isBefore(end);
    }

    public static ZoneId resolveZoneQuietly(@Nullable String rawZone) {
        if (rawZone == null || rawZone.isBlank()) {
            return ZoneId.of(DEFAULT_TIMEZONE);
        }
        try {
            return ZoneId.of(rawZone.trim());
        } catch (DateTimeException ex) {
            return ZoneId.of(DEFAULT_TIMEZONE);
        }
    }
}
