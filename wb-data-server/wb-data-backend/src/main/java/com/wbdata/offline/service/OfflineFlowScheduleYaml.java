package com.wbdata.offline.service;

import com.wbdata.offline.enums.OfflineSchedulePeriod;
import com.wbdata.offline.schedule.dto.OfflineFlowSchedule;
import com.wbdata.offline.yaml.KestraFlowModel;
import com.wbdata.offline.yaml.KestraRetryModel;
import com.wbdata.offline.yaml.KestraTriggerModel;
import com.wbdata.schedule.HourlyCronHours;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.format.DateTimeParseException;

/**
 * 调度 trigger、失败重试配置与周期 label 的强类型 IR 读写。
 * 变更方法只负责把调度写入 {@link KestraFlowModel}；
 * 依赖闸门的统一重生成由入口 {@link OfflineFlowYamlSupport} 收尾，避免闸门逻辑散落多处。
 */
final class OfflineFlowScheduleYaml {

    static final String SCHEDULE_PERIOD_LABEL = "wbdataSchedulePeriod";
    static final int MIN_RETRY_COUNT = 1;
    static final int MAX_RETRY_COUNT = 5;
    static final int MIN_RETRY_INTERVAL_MINUTES = 1;
    static final int MAX_RETRY_INTERVAL_MINUTES = 60;
    private static final String RECOVER_MISSED_SCHEDULES_NONE = "NONE";
    private static final String RETRY_TYPE_CONSTANT = "constant";
    private static final String RETRY_BEHAVIOR_CREATE_NEW_EXECUTION = "CREATE_NEW_EXECUTION";

    private final FlowYamlCodec yaml;

    OfflineFlowScheduleYaml(FlowYamlCodec yaml) {
        this.yaml = yaml;
    }

    OfflineFlowYamlSupport.ScheduleData readSchedule(String source) {
        return readSchedule(yaml.parse(source));
    }

    OfflineFlowYamlSupport.ScheduleData readSchedule(KestraFlowModel flow) {
        KestraTriggerModel trigger = flow.findScheduleTrigger();
        if (trigger == null) {
            return null;
        }
        String cron = trigger.requireCron();
        RetryConfig retry = readRetry(flow);
        return new OfflineFlowYamlSupport.ScheduleData(
                trigger.requireId(),
                cron,
                blankToNull(trigger.getTimezone()),
                !Boolean.TRUE.equals(trigger.getDisabled()),
                readPeriod(flow, cron),
                retry.enabled(),
                retry.count(),
                retry.intervalMinutes()
        );
    }

    String updateSchedule(String source, String cron, String timezone, OfflineSchedulePeriod period) {
        return updateSchedule(source, cron, timezone, period, null, null, null);
    }

    String updateSchedule(String source,
                          String cron,
                          String timezone,
                          OfflineSchedulePeriod period,
                          Boolean retryEnabled,
                          Integer retryCount,
                          Integer retryIntervalMinutes) {
        KestraFlowModel flow = yaml.parse(source);
        updateSchedule(flow, cron, timezone, period, retryEnabled, retryCount, retryIntervalMinutes);
        return yaml.dump(flow);
    }

    void updateSchedule(KestraFlowModel flow,
                        String cron,
                        String timezone,
                        OfflineSchedulePeriod period,
                        Boolean retryEnabled,
                        Integer retryCount,
                        Integer retryIntervalMinutes) {
        boolean effectiveRetryEnabled;
        Integer effectiveRetryCount;
        Integer effectiveRetryIntervalMinutes;
        if (retryEnabled == null) {
            RetryConfig existingRetry = readRetry(flow);
            effectiveRetryEnabled = existingRetry.enabled();
            effectiveRetryCount = existingRetry.count();
            effectiveRetryIntervalMinutes = existingRetry.intervalMinutes();
        } else if (Boolean.TRUE.equals(retryEnabled)) {
            effectiveRetryEnabled = true;
            effectiveRetryCount = retryCount;
            effectiveRetryIntervalMinutes = retryIntervalMinutes;
        } else {
            effectiveRetryEnabled = false;
            effectiveRetryCount = null;
            effectiveRetryIntervalMinutes = null;
        }
        applySchedule(flow, new OfflineFlowSchedule(
                cron,
                timezone,
                true,
                period,
                effectiveRetryEnabled,
                effectiveRetryCount,
                effectiveRetryIntervalMinutes
        ));
    }

    String updateScheduleStatus(String source, boolean enabled) {
        KestraFlowModel flow = yaml.parse(source);
        updateScheduleStatus(flow, enabled);
        return yaml.dump(flow);
    }

    void updateScheduleStatus(KestraFlowModel flow, boolean enabled) {
        KestraTriggerModel trigger = flow.findScheduleTrigger();
        if (trigger == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务尚未配置调度");
        }
        trigger.setDisabled(enabled ? null : true);
    }

    String applySchedule(String source, OfflineFlowSchedule schedule) {
        KestraFlowModel flow = yaml.parse(source);
        applySchedule(flow, schedule);
        return yaml.dump(flow);
    }

    void applySchedule(KestraFlowModel flow, OfflineFlowSchedule schedule) {
        if (schedule.cron() == null || schedule.cron().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cron 表达式不能为空");
        }
        if (schedule.period() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "调度频率不能为空");
        }
        if (schedule.period() == OfflineSchedulePeriod.HOURLY && !HourlyCronHours.isHourlyCron(schedule.cron())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "小时调度 Cron 不合法，需至少包含 2 个有效执行小时");
        }
        if (schedule.retryEnabled()) {
            Integer retryCount = schedule.retryCount();
            if (retryCount == null || retryCount < MIN_RETRY_COUNT || retryCount > MAX_RETRY_COUNT) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "失败重试次数需在 1 到 5 次之间");
            }
            Integer retryIntervalMinutes = schedule.retryIntervalMinutes();
            if (retryIntervalMinutes == null
                    || retryIntervalMinutes < MIN_RETRY_INTERVAL_MINUTES
                    || retryIntervalMinutes > MAX_RETRY_INTERVAL_MINUTES) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "失败重试间隔需在 1 到 60 分钟之间");
            }
        }

        KestraTriggerModel trigger = flow.getOrCreateScheduleTrigger();
        trigger.setCron(schedule.cron());
        trigger.setTimezone(blankToNull(schedule.timezone()));
        trigger.setRecoverMissedSchedules(RECOVER_MISSED_SCHEDULES_NONE);
        trigger.setDisabled(schedule.enabled() ? null : true);

        if (schedule.retryEnabled()) {
            KestraRetryModel retry = new KestraRetryModel();
            retry.setType(RETRY_TYPE_CONSTANT);
            retry.setInterval("PT" + schedule.retryIntervalMinutes() + "M");
            retry.setMaxAttempts(schedule.retryCount() + 1);
            retry.setBehavior(RETRY_BEHAVIOR_CREATE_NEW_EXECUTION);
            flow.setRetry(retry);
        } else {
            flow.setRetry(null);
        }

        flow.setLabel(SCHEDULE_PERIOD_LABEL, schedule.period().name());
    }

    private RetryConfig readRetry(KestraFlowModel flow) {
        KestraRetryModel retry = flow.getRetry();
        if (retry == null) {
            return RetryConfig.DISABLED;
        }
        Integer maxAttempts = retry.readMaxAttemptsPositiveInt();
        Integer intervalMinutes = readIntervalMinutes(blankToNull(retry.getInterval()));
        if (maxAttempts == null || maxAttempts <= 1 || intervalMinutes == null || intervalMinutes <= 0) {
            return RetryConfig.DISABLED;
        }
        return new RetryConfig(true, maxAttempts - 1, intervalMinutes);
    }

    private static Integer readIntervalMinutes(String rawInterval) {
        if (rawInterval == null || rawInterval.isBlank()) {
            return null;
        }
        try {
            Duration duration = Duration.parse(rawInterval.trim());
            if (duration.isZero() || duration.isNegative()) {
                return null;
            }
            if (duration.getNano() != 0 || duration.toSeconds() % 60 != 0) {
                return null;
            }
            long minutes = duration.toMinutes();
            if (minutes < MIN_RETRY_INTERVAL_MINUTES || minutes > Integer.MAX_VALUE) {
                return null;
            }
            return (int) minutes;
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private record RetryConfig(boolean enabled, Integer count, Integer intervalMinutes) {
        private static final RetryConfig DISABLED = new RetryConfig(false, null, null);
    }

    private OfflineSchedulePeriod readPeriod(KestraFlowModel flow, String cron) {
        String label = flow.getLabel(SCHEDULE_PERIOD_LABEL);
        if (label != null && !label.isBlank()) {
            try {
                return OfflineSchedulePeriod.valueOf(label.trim().toUpperCase());
            } catch (IllegalArgumentException ignored) {
                // 未知 label 值按未设置处理，回退到 cron 推断
            }
        }
        return inferPeriodFromCron(cron);
    }

    static OfflineSchedulePeriod inferPeriodFromCron(String cron) {
        if (cron == null) {
            return OfflineSchedulePeriod.CUSTOM;
        }
        String[] parts = cron.trim().split("\\s+");
        if (parts.length != 5) {
            return OfflineSchedulePeriod.CUSTOM;
        }
        if (HourlyCronHours.isHourlyCron(cron)) {
            return OfflineSchedulePeriod.HOURLY;
        }
        if (isFixedNumber(parts[0]) && isFixedNumber(parts[1]) && "*".equals(parts[2])
                && "*".equals(parts[3]) && "*".equals(parts[4])) {
            return OfflineSchedulePeriod.DAILY;
        }
        if (isFixedNumber(parts[0]) && isFixedNumber(parts[1]) && isFixedNumber(parts[2])
                && "*".equals(parts[3]) && "*".equals(parts[4])) {
            return OfflineSchedulePeriod.MONTHLY;
        }
        if (isFixedNumber(parts[0]) && isFixedNumber(parts[1]) && "*".equals(parts[2])
                && "*".equals(parts[3]) && isFixedNumber(parts[4])) {
            return OfflineSchedulePeriod.WEEKLY;
        }
        if (isFixedNumber(parts[0]) && isFixedNumber(parts[1]) && isFixedNumber(parts[2])
                && isFixedNumber(parts[3]) && "*".equals(parts[4])) {
            return OfflineSchedulePeriod.YEARLY;
        }
        return OfflineSchedulePeriod.CUSTOM;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static boolean isFixedNumber(String field) {
        return field.matches("\\d{1,2}");
    }
}
