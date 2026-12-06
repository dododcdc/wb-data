package com.wbdata.workspace.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wbdata.auth.context.GroupAccessContext;
import com.wbdata.auth.enums.Permission;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.mapper.DataSourceMapper;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.repo.dto.OfflineRepoStatusResponse;
import com.wbdata.offline.repo.service.OfflineRepoStatusService;
import com.wbdata.offline.service.OfflineBranchSummaryService;
import com.wbdata.offline.service.OfflineBranchSummaryService.BranchAnalyticsSnapshot;
import com.wbdata.offline.service.OfflineBranchSummaryService.FlowScheduleEntry;
import com.wbdata.offline.service.OfflineFlowIndexService;
import com.wbdata.operations.service.OperationsExecutionService;
import com.wbdata.operations.service.OperationsExecutionService.DashboardExecutionWindow;
import com.wbdata.query.mapper.WbDatasourceQueryDailyMapper;
import com.wbdata.query.mapper.WbDatasourceQueryDailyMapper.DataSourceQueryCountRow;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse.DailyExecutionPoint;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse.DataSourceUsageItem;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse.DataSourceUsageSummary;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse.KpiSummary;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse.ScheduleDistribution;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse.TaskDurationRankItem;
import com.wbdata.workspace.dto.WorkspaceSummaryResponse.DataSourceTypeCount;
import com.wbdata.workspace.service.ScheduleDistributionAggregator.FlowScheduleInput;
import com.wbdata.workspace.service.ScheduleDistributionAggregator.WeightedFlowScheduleInput;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Slf4j
@Service
public class WorkspaceDashboardService {

    public static final String DEFAULT_BRANCH = WorkspaceSummaryService.DEFAULT_BRANCH;
    public static final String DEFAULT_RANGE = "14d";

    private static final int MAX_EXECUTION_RECORDS = 2000;
    private static final int MAX_TOP_DATASOURCES = 6;

    private final DataSourceMapper dataSourceMapper;
    private final OfflineRepoStatusService offlineRepoStatusService;
    private final OfflineBranchSummaryService offlineBranchSummaryService;
    private final OperationsExecutionService operationsExecutionService;
    @Nullable
    private final OfflineFlowIndexService offlineFlowIndexService;
    @Nullable
    private final WbDatasourceQueryDailyMapper queryDailyMapper;
    private final Clock clock;

    @Autowired
    public WorkspaceDashboardService(DataSourceMapper dataSourceMapper,
                                   OfflineRepoStatusService offlineRepoStatusService,
                                   OfflineBranchSummaryService offlineBranchSummaryService,
                                   OperationsExecutionService operationsExecutionService,
                                   @Nullable OfflineFlowIndexService offlineFlowIndexService,
                                   @Nullable WbDatasourceQueryDailyMapper queryDailyMapper) {
        this(
                dataSourceMapper,
                offlineRepoStatusService,
                offlineBranchSummaryService,
                operationsExecutionService,
                offlineFlowIndexService,
                queryDailyMapper,
                Clock.systemDefaultZone()
        );
    }

    WorkspaceDashboardService(DataSourceMapper dataSourceMapper,
                              OfflineRepoStatusService offlineRepoStatusService,
                              OfflineBranchSummaryService offlineBranchSummaryService,
                              OperationsExecutionService operationsExecutionService,
                              @Nullable OfflineFlowIndexService offlineFlowIndexService,
                              @Nullable WbDatasourceQueryDailyMapper queryDailyMapper,
                              Clock clock) {
        this.dataSourceMapper = dataSourceMapper;
        this.offlineRepoStatusService = offlineRepoStatusService;
        this.offlineBranchSummaryService = offlineBranchSummaryService;
        this.operationsExecutionService = operationsExecutionService;
        this.offlineFlowIndexService = offlineFlowIndexService;
        this.queryDailyMapper = queryDailyMapper;
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
    }

    public WorkspaceDashboardResponse getDashboard(GroupAccessContext access,
                                                   @Nullable String requestedBranch,
                                                   @Nullable String requestedRange) {
        String normalizedRange = normalizeRange(requestedRange);
        int rangeDays = parseRangeDays(normalizedRange);
        Long groupId = access.groupId();
        String normalizedBranchRequest = blankToNull(requestedBranch);

        Instant now = clock.instant();
        ZoneId zone = clock.getZone();
        LocalDate today = now.atZone(zone).toLocalDate();

        String workingTreeBranch = null;
        String selectedBranch = normalizedBranchRequest;
        List<String> availableBranches = List.of();
        boolean branchSynced = false;
        boolean operationsAvailable = false;
        String operationsErrorMessage = null;
        ScheduleDistribution scheduleDistribution = ScheduleDistributionAggregator.empty();
        Map<Long, Integer> offlineRefCounts = Map.of();
        List<OperationsExecutionService.ExecutionSample> executionSamples = List.of();
        int activeCount = 0;

        if (access.hasPermission(Permission.OFFLINE_READ)) {
            workingTreeBranch = blankToNull(offlineRepoStatusService.getCurrentBranch(groupId));
            if (workingTreeBranch == null) {
                OfflineRepoStatusResponse status = offlineRepoStatusService.getRepoStatus(groupId);
                workingTreeBranch = blankToNull(status != null ? status.branch() : null);
            }
            List<String> gitBranches = normalizeBranches(offlineBranchSummaryService.listAvailableBranches(groupId));
            String initialBranch = resolveSelectedBranch(normalizedBranchRequest, workingTreeBranch, gitBranches);

            Instant windowFrom = today.minusDays(rangeDays * 2L - 1L).atStartOfDay(zone).toInstant();
            List<String> syncedBranches = List.of();
            try {
                boolean allowFallback = normalizedBranchRequest == null && !gitBranches.contains(initialBranch);
                DashboardExecutionWindow window = operationsExecutionService.listExecutionWindowForDashboard(
                        groupId,
                        initialBranch,
                        windowFrom,
                        now,
                        MAX_EXECUTION_RECORDS
                );
                syncedBranches = normalizeBranches(window.syncedBranches());
                String effectiveBranch = initialBranch;
                if (allowFallback && !window.branchSynced() && !syncedBranches.isEmpty()) {
                    effectiveBranch = syncedBranches.contains(DEFAULT_BRANCH)
                            ? DEFAULT_BRANCH
                            : syncedBranches.getFirst();
                    window = operationsExecutionService.listExecutionWindowForDashboard(
                            groupId,
                            effectiveBranch,
                            windowFrom,
                            now,
                            MAX_EXECUTION_RECORDS
                    );
                }
                selectedBranch = effectiveBranch;
                branchSynced = window.branchSynced();
                operationsAvailable = true;
                activeCount = window.activeCount();
                executionSamples = window.samples() != null ? window.samples() : List.of();
            } catch (RuntimeException ex) {
                log.warn("加载项目组 {} Dashboard 运行统计失败，已降级返回: {}", groupId, ex.getMessage());
                selectedBranch = initialBranch;
                operationsAvailable = false;
                operationsErrorMessage = "无法获取 Kestra 执行统计，请检查调度服务连接后重试";
            }

            availableBranches = mergeAvailableBranches(selectedBranch, workingTreeBranch, gitBranches, syncedBranches);
            OfflineAnalyticsResult offlineAnalytics = loadOfflineAnalytics(groupId, selectedBranch, workingTreeBranch);
            scheduleDistribution = offlineAnalytics.scheduleDistribution();
            offlineRefCounts = offlineAnalytics.dataSourceRefCounts();
        }

        DataSourceUsageSummary datasourceUsage = access.hasPermission(Permission.DATASOURCE_READ)
                ? buildDataSourceUsage(groupId, today.minusDays(rangeDays - 1L), today, offlineRefCounts)
                : null;
        int enabledDataSourceCount = datasourceUsage != null ? datasourceUsage.enabledCount() : 0;

        ExecutionAnalyticsAggregator.Result execAnalytics;
        if (operationsAvailable && branchSynced) {
            execAnalytics = ExecutionAnalyticsAggregator.aggregate(
                    rangeDays,
                    zone,
                    now,
                    activeCount,
                    enabledDataSourceCount,
                    scheduleDistribution.scheduledFlowCount(),
                    executionSamples
            );
        } else {
            execAnalytics = emptyExecutionAnalytics(enabledDataSourceCount, scheduleDistribution.scheduledFlowCount());
        }

        return new WorkspaceDashboardResponse(
                groupId,
                access.groupName(),
                normalizedRange,
                selectedBranch,
                workingTreeBranch,
                availableBranches,
                branchSynced,
                operationsAvailable,
                operationsErrorMessage,
                execAnalytics.kpi(),
                execAnalytics.dailyTrend(),
                scheduleDistribution,
                execAnalytics.durationRanking(),
                datasourceUsage
        );
    }

    private OfflineAnalyticsResult loadOfflineAnalytics(Long groupId,
                                                        @Nullable String selectedBranch,
                                                        @Nullable String workingTreeBranch) {
        boolean viewingWorkingTree = selectedBranch != null && selectedBranch.equals(workingTreeBranch);
        if (viewingWorkingTree && offlineFlowIndexService != null && offlineFlowIndexService.isEnabled()) {
            var rows = offlineFlowIndexService.summarizeScheduleDistribution(groupId);
            Map<Long, Integer> refs = offlineFlowIndexService.summarizeWorkingTreeDataSourceRefs(groupId);
            if (refs == null) {
                refs = offlineBranchSummaryService.summarizeWorkingTreeDataSourceRefs(groupId);
            }
            return new OfflineAnalyticsResult(aggregateWeightedSchedules(rows), refs);
        }

        if (!viewingWorkingTree
                && selectedBranch != null
                && offlineFlowIndexService != null
                && offlineFlowIndexService.isEnabled()) {
            String headCommitId = offlineBranchSummaryService.resolveBranchHeadCommit(groupId, selectedBranch);
            if (headCommitId != null
                    && offlineFlowIndexService.isBranchIndexedAtCommit(groupId, selectedBranch, headCommitId)) {
                var rows = offlineFlowIndexService.summarizeScheduleDistributionForBranch(groupId, selectedBranch);
                Map<Long, Integer> refs = offlineFlowIndexService.summarizeDataSourceRefsForBranch(groupId, selectedBranch);
                return new OfflineAnalyticsResult(
                        aggregateWeightedSchedules(rows),
                        refs != null ? refs : Map.of()
                );
            }
        }

        BranchAnalyticsSnapshot snapshot = offlineBranchSummaryService.summarizeBranchAnalytics(groupId, selectedBranch);
        if (snapshot == null || !snapshot.exists()) {
            return new OfflineAnalyticsResult(ScheduleDistributionAggregator.empty(), Map.of());
        }
        List<FlowScheduleInput> inputs = new ArrayList<>(snapshot.schedules().size());
        for (FlowScheduleEntry entry : snapshot.schedules()) {
            inputs.add(new FlowScheduleInput(
                    true,
                    entry.period() != null || entry.cron() != null,
                    entry.enabled(),
                    entry.period(),
                    entry.cron()
            ));
        }
        return new OfflineAnalyticsResult(
                ScheduleDistributionAggregator.aggregate(inputs),
                snapshot.dataSourceRefCounts() != null ? snapshot.dataSourceRefCounts() : Map.of()
        );
    }

    private ScheduleDistribution aggregateWeightedSchedules(
            List<com.wbdata.offline.mapper.WbOfflineFlowIndexMapper.ScheduleDistRow> rows) {
        List<WeightedFlowScheduleInput> inputs = new ArrayList<>(rows.size());
        for (var row : rows) {
            boolean parseOk = OfflineFlowIndexService.PARSE_STATUS_OK.equals(row.parseStatus());
            int weight = row.cnt() == null ? 0 : row.cnt().intValue();
            inputs.add(new WeightedFlowScheduleInput(
                    parseOk,
                    Boolean.TRUE.equals(row.hasSchedule()),
                    Boolean.TRUE.equals(row.scheduleEnabled()),
                    row.schedulePeriod(),
                    row.scheduleCron(),
                    weight
            ));
        }
        return ScheduleDistributionAggregator.aggregateWeighted(inputs);
    }

    private DataSourceUsageSummary buildDataSourceUsage(Long groupId,
                                                        LocalDate fromDate,
                                                        LocalDate toDate,
                                                        Map<Long, Integer> offlineRefCounts) {
        List<DataSource> rows = dataSourceMapper.selectList(
                new LambdaQueryWrapper<DataSource>()
                        .eq(DataSource::getGroupId, groupId)
                        .orderByAsc(DataSource::getName)
                        .orderByAsc(DataSource::getId)
        );
        if (rows == null || rows.isEmpty()) {
            return new DataSourceUsageSummary(0, 0, List.of(), List.of());
        }

        int enabledCount = 0;
        Map<String, Integer> typeCounts = new LinkedHashMap<>();
        for (DataSource row : rows) {
            if ("ENABLED".equalsIgnoreCase(row.getStatus())) {
                enabledCount++;
            }
            String typeKey = normalizeType(row.getType());
            typeCounts.merge(typeKey, 1, Integer::sum);
        }

        List<DataSourceTypeCount> byType = typeCounts.entrySet().stream()
                .map(entry -> new DataSourceTypeCount(entry.getKey(), entry.getValue()))
                .sorted(Comparator
                        .comparingInt(DataSourceTypeCount::count).reversed()
                        .thenComparing(DataSourceTypeCount::type))
                .toList();

        Map<Long, Integer> queryCounts = loadQueryCounts(groupId, fromDate, toDate);
        List<DataSourceUsageItem> items = new ArrayList<>(rows.size());
        for (DataSource row : rows) {
            int offlineRef = offlineRefCounts.getOrDefault(row.getId(), 0);
            int queryCount = queryCounts.getOrDefault(row.getId(), 0);
            int totalUsage = offlineRef + queryCount;
            items.add(new DataSourceUsageItem(
                    row.getId(),
                    row.getName(),
                    normalizeType(row.getType()),
                    offlineRef,
                    queryCount,
                    totalUsage
            ));
        }

        Map<Long, Boolean> enabledById = new LinkedHashMap<>();
        for (DataSource row : rows) {
            enabledById.put(row.getId(), "ENABLED".equalsIgnoreCase(row.getStatus()));
        }

        List<DataSourceUsageItem> topItems = items.stream()
                .sorted(Comparator
                        .comparingInt(DataSourceUsageItem::totalUsage).reversed()
                        .thenComparing(item -> enabledById.getOrDefault(item.id(), false), Comparator.reverseOrder())
                        .thenComparing(DataSourceUsageItem::name, String.CASE_INSENSITIVE_ORDER))
                .limit(MAX_TOP_DATASOURCES)
                .toList();

        return new DataSourceUsageSummary(rows.size(), enabledCount, byType, topItems);
    }

    private Map<Long, Integer> loadQueryCounts(Long groupId, LocalDate fromDate, LocalDate toDate) {
        if (queryDailyMapper == null) {
            return Map.of();
        }
        List<DataSourceQueryCountRow> countRows = queryDailyMapper.sumByGroupAndDateRange(groupId, fromDate, toDate);
        if (countRows == null || countRows.isEmpty()) {
            return Map.of();
        }
        Map<Long, Integer> result = new LinkedHashMap<>(countRows.size());
        for (DataSourceQueryCountRow row : countRows) {
            if (row == null || row.dataSourceId() == null) {
                continue;
            }
            int safeCount = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, row.totalCount()));
            result.put(row.dataSourceId(), safeCount);
        }
        return result;
    }

    private ExecutionAnalyticsAggregator.Result emptyExecutionAnalytics(int enabledDataSourceCount,
                                                                       int scheduledFlowCount) {
        KpiSummary kpi = new KpiSummary(
                null,
                null,
                0,
                0,
                0.0d,
                0,
                null,
                null,
                null,
                enabledDataSourceCount,
                scheduledFlowCount,
                List.of(),
                List.of(),
                List.of()
        );
        return new ExecutionAnalyticsAggregator.Result(kpi, List.of(), List.of());
    }

    private String normalizeRange(@Nullable String requestedRange) {
        if (requestedRange == null || requestedRange.isBlank()) {
            return DEFAULT_RANGE;
        }
        String normalized = requestedRange.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "7d", "14d", "30d" -> normalized;
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "range 仅支持 7d、14d 或 30d");
        };
    }

    private int parseRangeDays(String normalizedRange) {
        return switch (normalizedRange) {
            case "7d" -> 7;
            case "30d" -> 30;
            default -> 14;
        };
    }

    private String resolveSelectedBranch(@Nullable String normalizedRequest,
                                         @Nullable String workingTreeBranch,
                                         List<String> gitBranches) {
        if (normalizedRequest != null) {
            return normalizedRequest;
        }
        if (gitBranches.contains(DEFAULT_BRANCH)) {
            return DEFAULT_BRANCH;
        }
        if (workingTreeBranch != null) {
            return workingTreeBranch;
        }
        if (!gitBranches.isEmpty()) {
            return gitBranches.getFirst();
        }
        return DEFAULT_BRANCH;
    }

    private List<String> mergeAvailableBranches(@Nullable String selectedBranch,
                                                @Nullable String workingTreeBranch,
                                                List<String> gitBranches,
                                                List<String> syncedBranches) {
        Set<String> merged = new LinkedHashSet<>();
        if (gitBranches.contains(DEFAULT_BRANCH)
                || syncedBranches.contains(DEFAULT_BRANCH)
                || DEFAULT_BRANCH.equals(workingTreeBranch)
                || DEFAULT_BRANCH.equals(selectedBranch)) {
            merged.add(DEFAULT_BRANCH);
        }
        if (workingTreeBranch != null) {
            merged.add(workingTreeBranch);
        }
        merged.addAll(syncedBranches);
        gitBranches.stream()
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .forEach(merged::add);
        if (selectedBranch != null) {
            merged.add(selectedBranch);
        }
        return List.copyOf(merged);
    }

    private List<String> normalizeBranches(@Nullable List<String> branches) {
        if (branches == null || branches.isEmpty()) {
            return List.of();
        }
        Set<String> deduplicated = new LinkedHashSet<>();
        for (String branch : branches) {
            if (branch != null && !branch.isBlank()) {
                deduplicated.add(branch.trim());
            }
        }
        return List.copyOf(deduplicated);
    }

    private String normalizeType(@Nullable String type) {
        if (type == null || type.isBlank()) {
            return "OTHER";
        }
        return type.trim().toUpperCase(Locale.ROOT);
    }

    @Nullable
    private String blankToNull(@Nullable String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private record OfflineAnalyticsResult(
            ScheduleDistribution scheduleDistribution,
            Map<Long, Integer> dataSourceRefCounts
    ) {
    }
}
