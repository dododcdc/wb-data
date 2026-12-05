package com.wbdata.workspace.service;

import com.wbdata.operations.service.OperationsExecutionService.ExecutionSample;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse.DailyExecutionPoint;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse.KpiSummary;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse.TaskDurationRankItem;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 将 Kestra 窗口执行样本聚合成 Dashboard 所需的 KPI、每日趋势与 P95 耗时排行。
 */
public final class ExecutionAnalyticsAggregator {

    private static final DateTimeFormatter ISO_DATE = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final DateTimeFormatter LABEL_DATE = DateTimeFormatter.ofPattern("MM-dd");
    private static final int MAX_DURATION_RANK = 6;
    private static final double DEGRADED_THRESHOLD_PERCENT = 15.0d;

    private ExecutionAnalyticsAggregator() {
    }

    public record Result(
            KpiSummary kpi,
            List<DailyExecutionPoint> dailyTrend,
            List<TaskDurationRankItem> durationRanking
    ) {
    }

    public static Result aggregate(int rangeDays,
                                   ZoneId zone,
                                   Instant now,
                                   int activeCount,
                                   int enabledDataSourceCount,
                                   int scheduledFlowCount,
                                   List<ExecutionSample> samples) {
        int safeRangeDays = Math.max(1, rangeDays);
        ZoneId safeZone = zone == null ? ZoneId.systemDefault() : zone;
        Instant effectiveNow = now == null ? Instant.now() : now;

        LocalDate today = effectiveNow.atZone(safeZone).toLocalDate();
        LocalDate currentStart = today.minusDays(safeRangeDays - 1L);
        LocalDate prevEnd = currentStart.minusDays(1L);
        LocalDate prevStart = prevEnd.minusDays(safeRangeDays - 1L);

        Map<LocalDate, DayBucket> dayBuckets = new LinkedHashMap<>(safeRangeDays);
        for (int i = 0; i < safeRangeDays; i++) {
            dayBuckets.put(currentStart.plusDays(i), new DayBucket());
        }

        int curSuccess = 0;
        int curFailed = 0;
        int curStopped = 0;
        int prevSuccess = 0;
        int prevFailed = 0;
        int prevStopped = 0;

        List<Long> curDurations = new ArrayList<>();
        List<Long> prevDurations = new ArrayList<>();
        Map<String, List<Long>> curFlowDurations = new LinkedHashMap<>();
        Map<String, List<Long>> prevFlowDurations = new LinkedHashMap<>();

        if (samples != null) {
            for (ExecutionSample sample : samples) {
                if (sample == null || sample.startDate() == null) {
                    continue;
                }
                StatusBucket bucketType = classifyStatus(sample.status());
                if (bucketType == null) {
                    continue;
                }
                LocalDate date = sample.startDate().atZone(safeZone).toLocalDate();
                if (!date.isBefore(currentStart) && !date.isAfter(today)) {
                    DayBucket day = dayBuckets.get(date);
                    if (day != null) {
                        day.record(bucketType, sample.durationMs());
                    }
                    switch (bucketType) {
                        case SUCCESS -> curSuccess++;
                        case FAILED -> curFailed++;
                        case STOPPED -> curStopped++;
                    }
                    if (sample.durationMs() != null && sample.durationMs() > 0) {
                        curDurations.add(sample.durationMs());
                        if (sample.flowId() != null && !sample.flowId().isBlank()) {
                            curFlowDurations.computeIfAbsent(sample.flowId(), ignored -> new ArrayList<>())
                                    .add(sample.durationMs());
                        }
                    }
                } else if (!date.isBefore(prevStart) && !date.isAfter(prevEnd)) {
                    switch (bucketType) {
                        case SUCCESS -> prevSuccess++;
                        case FAILED -> prevFailed++;
                        case STOPPED -> prevStopped++;
                    }
                    if (sample.durationMs() != null && sample.durationMs() > 0) {
                        prevDurations.add(sample.durationMs());
                        if (sample.flowId() != null && !sample.flowId().isBlank()) {
                            prevFlowDurations.computeIfAbsent(sample.flowId(), ignored -> new ArrayList<>())
                                    .add(sample.durationMs());
                        }
                    }
                }
            }
        }

        List<DailyExecutionPoint> dailyTrend = new ArrayList<>(safeRangeDays);
        List<Double> rateSpark = new ArrayList<>(safeRangeDays);
        List<Integer> execSpark = new ArrayList<>(safeRangeDays);
        List<Long> p95Spark = new ArrayList<>(safeRangeDays);

        for (Map.Entry<LocalDate, DayBucket> entry : dayBuckets.entrySet()) {
            LocalDate date = entry.getKey();
            DayBucket bucket = entry.getValue();
            int dayTotal = bucket.total();
            Double dayRate = dayTotal == 0 ? null : round1(bucket.success * 100.0d / dayTotal);
            dailyTrend.add(new DailyExecutionPoint(
                    ISO_DATE.format(date),
                    LABEL_DATE.format(date),
                    dayTotal,
                    bucket.success,
                    bucket.failed,
                    bucket.stopped,
                    dayRate
            ));
            rateSpark.add(dayRate);
            execSpark.add(dayTotal);
            p95Spark.add(percentile(bucket.durations, 0.95d));
        }

        int curTotal = curSuccess + curFailed + curStopped;
        int prevTotal = prevSuccess + prevFailed + prevStopped;
        Double successRate = curTotal == 0 ? null : round1(curSuccess * 100.0d / curTotal);
        Double prevRate = prevTotal == 0 ? null : round1(prevSuccess * 100.0d / prevTotal);
        Double successRateDelta = (successRate != null && prevRate != null)
                ? round1(successRate - prevRate)
                : null;

        Long p95DurationMs = percentile(curDurations, 0.95d);
        Long avgDurationMs = average(curDurations);
        Long prevP95DurationMs = percentile(prevDurations, 0.95d);
        Long p95DurationDeltaMs = (p95DurationMs != null && prevP95DurationMs != null)
                ? (p95DurationMs - prevP95DurationMs)
                : null;

        double avgDailyExecutions = round1((double) curTotal / safeRangeDays);

        KpiSummary kpi = new KpiSummary(
                successRate,
                successRateDelta,
                curFailed,
                curTotal,
                avgDailyExecutions,
                Math.max(0, activeCount),
                p95DurationMs,
                avgDurationMs,
                p95DurationDeltaMs,
                Math.max(0, enabledDataSourceCount),
                Math.max(0, scheduledFlowCount),
                downsampleNullableDoubles(rateSpark, 10),
                downsampleIntegers(execSpark, 10),
                downsampleNullableLongs(p95Spark, 10)
        );

        List<TaskDurationRankItem> ranking = buildDurationRanking(curFlowDurations, prevFlowDurations);
        return new Result(kpi, List.copyOf(dailyTrend), ranking);
    }

    private static List<TaskDurationRankItem> buildDurationRanking(Map<String, List<Long>> curFlowDurations,
                                                                     Map<String, List<Long>> prevFlowDurations) {
        if (curFlowDurations.isEmpty()) {
            return List.of();
        }
        List<TaskDurationRankItem> items = new ArrayList<>(curFlowDurations.size());
        for (Map.Entry<String, List<Long>> entry : curFlowDurations.entrySet()) {
            String flowId = entry.getKey();
            List<Long> durations = entry.getValue();
            if (durations == null || durations.isEmpty()) {
                continue;
            }
            Long p50 = percentile(durations, 0.50d);
            Long p95 = percentile(durations, 0.95d);
            if (p50 == null || p95 == null) {
                continue;
            }
            Long prevP95 = percentile(prevFlowDurations.get(flowId), 0.95d);
            Double deltaPercent = null;
            boolean degraded = false;
            if (prevP95 != null && prevP95 > 0L) {
                deltaPercent = round1((p95 - prevP95) * 100.0d / prevP95);
                degraded = deltaPercent > DEGRADED_THRESHOLD_PERCENT;
            }
            items.add(new TaskDurationRankItem(
                    flowId,
                    p50,
                    p95,
                    deltaPercent,
                    degraded,
                    durations.size()
            ));
        }

        return items.stream()
                .sorted(Comparator
                        .comparingLong(TaskDurationRankItem::p95DurationMs).reversed()
                        .thenComparing(Comparator.comparingInt(TaskDurationRankItem::runCount).reversed())
                        .thenComparing(TaskDurationRankItem::flowId, String.CASE_INSENSITIVE_ORDER))
                .limit(MAX_DURATION_RANK)
                .toList();
    }

    private static StatusBucket classifyStatus(String rawStatus) {
        if (rawStatus == null || rawStatus.isBlank()) {
            return null;
        }
        String normalized = rawStatus.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "SUCCESS" -> StatusBucket.SUCCESS;
            case "FAILED" -> StatusBucket.FAILED;
            case "KILLED", "CANCELLED" -> StatusBucket.STOPPED;
            default -> null;
        };
    }

    private static Long percentile(List<Long> values, double q) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int index = (int) Math.ceil(q * sorted.size()) - 1;
        int bounded = Math.max(0, Math.min(index, sorted.size() - 1));
        return sorted.get(bounded);
    }

    private static Long average(List<Long> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        long sum = 0L;
        for (Long v : values) {
            if (v != null) {
                sum += v;
            }
        }
        return Math.round((double) sum / values.size());
    }

    private static List<Double> downsampleNullableDoubles(List<Double> values, int maxPoints) {
        if (values.size() <= maxPoints) {
            return Collections.unmodifiableList(new ArrayList<>(values));
        }
        int step = (int) Math.ceil((double) values.size() / maxPoints);
        List<Double> result = new ArrayList<>(maxPoints);
        for (int i = 0; i < values.size(); i += step) {
            double sum = 0d;
            int cnt = 0;
            for (int j = i; j < Math.min(values.size(), i + step); j++) {
                Double val = values.get(j);
                if (val != null) {
                    sum += val;
                    cnt++;
                }
            }
            result.add(cnt == 0 ? null : round1(sum / cnt));
        }
        return Collections.unmodifiableList(result);
    }

    private static List<Integer> downsampleIntegers(List<Integer> values, int maxPoints) {
        if (values.size() <= maxPoints) {
            return List.copyOf(values);
        }
        int step = (int) Math.ceil((double) values.size() / maxPoints);
        List<Integer> result = new ArrayList<>(maxPoints);
        for (int i = 0; i < values.size(); i += step) {
            int sum = 0;
            for (int j = i; j < Math.min(values.size(), i + step); j++) {
                sum += values.get(j);
            }
            result.add(sum);
        }
        return List.copyOf(result);
    }

    private static List<Long> downsampleNullableLongs(List<Long> values, int maxPoints) {
        if (values.size() <= maxPoints) {
            return Collections.unmodifiableList(new ArrayList<>(values));
        }
        int step = (int) Math.ceil((double) values.size() / maxPoints);
        List<Long> result = new ArrayList<>(maxPoints);
        for (int i = 0; i < values.size(); i += step) {
            long max = -1L;
            for (int j = i; j < Math.min(values.size(), i + step); j++) {
                Long val = values.get(j);
                if (val != null && val > max) {
                    max = val;
                }
            }
            result.add(max < 0L ? null : max);
        }
        return Collections.unmodifiableList(result);
    }

    private static double round1(double value) {
        return Math.round(value * 10.0d) / 10.0d;
    }

    private enum StatusBucket {
        SUCCESS,
        FAILED,
        STOPPED
    }

    private static final class DayBucket {
        private int success = 0;
        private int failed = 0;
        private int stopped = 0;
        private final List<Long> durations = new ArrayList<>();

        private void record(StatusBucket bucket, Long durationMs) {
            switch (bucket) {
                case SUCCESS -> success++;
                case FAILED -> failed++;
                case STOPPED -> stopped++;
            }
            if (durationMs != null && durationMs > 0) {
                durations.add(durationMs);
            }
        }

        private int total() {
            return success + failed + stopped;
        }
    }
}
