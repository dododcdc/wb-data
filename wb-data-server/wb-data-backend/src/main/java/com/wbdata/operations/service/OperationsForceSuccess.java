package com.wbdata.operations.service;

import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.kestra.KestraTaskRunSnapshot;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 人工置成功状态判定与 Kestra 执行标签辅助工具。
 */
public final class OperationsForceSuccess {

    public static final String STATUS_FORCE_SUCCESS = "FORCE_SUCCESS";
    public static final String LABEL_FORCE_SUCCESS = "wbdataForceSuccess";
    public static final String LABEL_FORCE_SUCCESS_BY = "wbdataForceSuccessBy";
    public static final String LABEL_FORCE_SUCCESS_AT = "wbdataForceSuccessAt";

    private OperationsForceSuccess() {
    }

    public static boolean isForceSuccess(KestraExecutionSnapshot execution) {
        if (execution == null || execution.status() == null) {
            return false;
        }
        if (!"SUCCESS".equalsIgnoreCase(execution.status())) {
            return false;
        }
        Map<String, String> labels = execution.labels();
        return labels != null && "true".equalsIgnoreCase(labels.get(LABEL_FORCE_SUCCESS));
    }

    public static String effectiveStatus(KestraExecutionSnapshot execution) {
        if (execution == null) {
            return null;
        }
        return isForceSuccess(execution) ? STATUS_FORCE_SUCCESS : execution.status();
    }

    public static boolean canMarkSuccess(String status) {
        if (status == null) {
            return false;
        }
        String normalized = status.toUpperCase(Locale.ROOT);
        return "FAILED".equals(normalized)
                || "KILLED".equals(normalized)
                || "CANCELLED".equals(normalized);
    }

    public static String forceSuccessBy(KestraExecutionSnapshot execution) {
        if (!isForceSuccess(execution) || execution.labels() == null) {
            return null;
        }
        String operator = execution.labels().get(LABEL_FORCE_SUCCESS_BY);
        return operator == null || operator.isBlank() ? null : operator.trim();
    }

    public static Instant forceSuccessAt(KestraExecutionSnapshot execution) {
        if (!isForceSuccess(execution) || execution.labels() == null) {
            return null;
        }
        String raw = execution.labels().get(LABEL_FORCE_SUCCESS_AT);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return Instant.ofEpochMilli(Long.parseLong(trimmed));
        } catch (NumberFormatException ignored) {
            try {
                return Instant.parse(trimmed);
            } catch (RuntimeException ex) {
                return null;
            }
        }
    }

    /**
     * 计算实际执行耗时（毫秒）：
     * 人工置成功后 Kestra 会把 execution.endDate 改写为置成功操作时刻，混入人工等待间隔；
     * 此时优先使用 taskRuns 最晚 endDate − execution.startDate，若无有效节点结束时间则返回 null 避免失真。
     */
    public static Long actualDurationMs(KestraExecutionSnapshot execution, Long fallbackDurationMs) {
        if (execution == null || !isForceSuccess(execution)) {
            return fallbackDurationMs;
        }
        Instant start = execution.startDate();
        if (start == null) {
            return null;
        }
        Instant latestTaskEnd = null;
        if (execution.taskRuns() != null) {
            for (KestraTaskRunSnapshot taskRun : execution.taskRuns()) {
                if (taskRun != null && taskRun.endDate() != null) {
                    if (latestTaskEnd == null || taskRun.endDate().isAfter(latestTaskEnd)) {
                        latestTaskEnd = taskRun.endDate();
                    }
                }
            }
        }
        if (latestTaskEnd != null && !latestTaskEnd.isBefore(start)) {
            return Duration.between(start, latestTaskEnd).toMillis();
        }
        Instant markedAt = forceSuccessAt(execution);
        Instant end = execution.endDate();
        if (end != null && !end.isBefore(start)
                && (markedAt == null || Math.abs(Duration.between(end, markedAt).toSeconds()) > 10)) {
            return Duration.between(start, end).toMillis();
        }
        return null;
    }

    public static Map<String, String> buildMergedLabels(Map<String, String> existingLabels,
                                                        String operatorName,
                                                        Instant markedAt) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (existingLabels != null) {
            existingLabels.forEach((key, value) -> {
                if (key != null && !key.isBlank() && !key.startsWith("system.")
                        && value != null && !value.isBlank()) {
                    merged.put(key, value);
                }
            });
        }
        merged.put(LABEL_FORCE_SUCCESS, "true");
        if (operatorName != null && !operatorName.isBlank()) {
            merged.put(LABEL_FORCE_SUCCESS_BY, operatorName.trim());
        }
        Instant timestamp = markedAt == null ? Instant.now() : markedAt;
        merged.put(LABEL_FORCE_SUCCESS_AT, String.valueOf(timestamp.toEpochMilli()));
        return Map.copyOf(merged);
    }
}
