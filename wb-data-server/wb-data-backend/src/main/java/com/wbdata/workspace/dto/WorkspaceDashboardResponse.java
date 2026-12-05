package com.wbdata.workspace.dto;

import java.util.List;

public record WorkspaceDashboardResponse(
        Long groupId,
        String groupName,
        String range,
        String selectedBranch,
        String workingTreeBranch,
        List<String> availableBranches,
        boolean branchSynced,
        boolean operationsAvailable,
        String operationsErrorMessage,
        KpiSummary kpi,
        List<DailyExecutionPoint> dailyTrend,
        ScheduleDistribution scheduleDistribution,
        List<TaskDurationRankItem> durationRanking,
        DataSourceUsageSummary datasourceUsage
) {
    public record KpiSummary(
            Double successRate,
            Double successRateDelta,
            int failedCount,
            int totalExecutions,
            double avgDailyExecutions,
            int activeCount,
            Long p95DurationMs,
            Long avgDurationMs,
            Long p95DurationDeltaMs,
            int enabledDataSourceCount,
            int scheduledFlowCount,
            List<Double> rateSparkline,
            List<Integer> execSparkline,
            List<Long> p95Sparkline
    ) {
    }

    public record DailyExecutionPoint(
            String date,
            String label,
            int total,
            int success,
            int failed,
            int stopped,
            Double successRate
    ) {
    }

    public record ScheduleDistribution(
            int totalFlowCount,
            int scheduledFlowCount,
            Integer peakHour,
            int peakCount,
            List<Integer> hourlyCounts,
            SchedulePeriodBreakdown periods
    ) {
    }

    public record SchedulePeriodBreakdown(
            int daily,
            int hourly,
            int weekly,
            int other,
            int manual
    ) {
    }

    public record TaskDurationRankItem(
            String flowId,
            long p50DurationMs,
            long p95DurationMs,
            Double deltaPercent,
            boolean degraded,
            int runCount
    ) {
    }

    public record DataSourceUsageSummary(
            int totalCount,
            int enabledCount,
            List<WorkspaceSummaryResponse.DataSourceTypeCount> byType,
            List<DataSourceUsageItem> topItems
    ) {
    }

    public record DataSourceUsageItem(
            Long id,
            String name,
            String type,
            int offlineRefCount,
            int queryCount,
            int totalUsage
    ) {
    }
}
