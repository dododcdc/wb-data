package com.wbdata.operations.service;

import com.cronutils.model.time.ExecutionTime;
import com.wbdata.offline.entity.WbOfflineFlowDependency;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.enums.OfflineSchedulePeriod;
import com.wbdata.operations.dto.BackfillIntradayFilter;
import com.wbdata.operations.dto.BackfillPreviewResponse;
import com.wbdata.operations.dto.BackfillTimeRange;
import com.wbdata.operations.entity.WbBackfillBatch;
import com.wbdata.schedule.DependencyAlignment;
import com.wbdata.schedule.SchedulePeriodKeys;
import com.wbdata.schedule.StandardSchedulePeriod;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 批量补数规划器：
 * - 支持多起点任务与可选深度的同分支下游拓扑图（DAG）计算；
 * - 支持各任务按自身 Cron/时区生成计划实例，并复用 {@link DependencyAlignment} 计算跨周期/同周期实例级依赖；
 * - 支持多段精确到秒时间区间、高频任务日内筛选与单实例剔除。
 */
final class BackfillPlanner {

    static final int MAX_PERIODS = 366;
    static final int MAX_TOTAL_INSTANCES = 2000;
    static final int MAX_CONCURRENCY = 5;
    static final int MAX_ROOT_FLOWS = 30;
    static final int MAX_TIME_RANGES = 20;
    static final int MAX_RAW_SCAN_POINTS = 50_000;
    static final int MAX_DAILY_SLOTS_FOR_CHECKBOXES = 48;
    static final String DEFAULT_TIMEZONE = "Asia/Shanghai";

    private static final DateTimeFormatter KEY_DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter KEY_DATETIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter KEY_DATETIME_SEC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter LOCAL_DATETIME_SPACE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter LOCAL_DATETIME_SEC_SPACE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter TIME_HM_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter TIME_HMS_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private BackfillPlanner() {
    }

    static String itemKey(String flowId, String plannedTime) {
        return flowId + "@" + plannedTime;
    }

    record ResolvedRange(ZonedDateTime start, ZonedDateTime end, String rawStart, String rawEnd) {
    }

    record FlowGraphPlan(
            List<BackfillPreviewResponse.FlowNode> nodes,
            List<BackfillPreviewResponse.FlowEdge> edges
    ) {
    }

    record TimePlanResult(
            String schedulePeriod,
            String scheduleCron,
            String timezone,
            boolean fallbackManualDaily,
            boolean supportsIntradayFilter,
            List<String> dailyTimeSlots,
            String summaryStartTime,
            String summaryEndTime,
            List<BackfillPreviewResponse.TimePoint> timePoints,
            boolean periodLimitExceeded,
            List<String> warnings
    ) {
    }

    record BatchExecutionPlan(
            List<String> rootFlowIds,
            String schedulePeriod,
            String scheduleCron,
            String timezone,
            boolean fallbackManualDaily,
            boolean supportsIntradayFilter,
            List<String> dailyTimeSlots,
            String summaryStartTime,
            String summaryEndTime,
            List<BackfillPreviewResponse.FlowNode> flowNodes,
            List<BackfillPreviewResponse.FlowEdge> flowEdges,
            List<BackfillPreviewResponse.TimePoint> timePoints,
            List<BackfillPreviewResponse.PlannedInstance> instances,
            boolean periodLimitExceeded,
            List<String> warnings
    ) {
    }

    private record GeneratedFire(
            String flowId,
            int topoOrder,
            ZonedDateTime zdt,
            String scheduleKey,
            String plannedTime,
            String itemKey,
            String standardScheduleKey
    ) {
    }

    static ZoneId resolveZone(String rawTimezone) {
        if (rawTimezone == null || rawTimezone.isBlank()) {
            return ZoneId.of(DEFAULT_TIMEZONE);
        }
        try {
            return ZoneId.of(rawTimezone.trim());
        } catch (Exception ex) {
            return ZoneId.of(DEFAULT_TIMEZONE);
        }
    }

    static ZonedDateTime parseBoundary(String raw, ZoneId zone, boolean isEnd) {
        if (raw == null || raw.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, isEnd ? "结束时间不能为空" : "开始时间不能为空");
        }
        String text = raw.trim();
        try {
            if (text.length() == 10 && text.charAt(4) == '-' && text.charAt(7) == '-') {
                LocalDate date = LocalDate.parse(text);
                return isEnd ? date.atTime(23, 59, 59).atZone(zone) : date.atStartOfDay(zone);
            }
        } catch (DateTimeParseException ignored) {
        }
        try {
            return OffsetDateTime.parse(text).atZoneSameInstant(zone);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return Instant.parse(text).atZone(zone);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(text).atZone(zone);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(text, LOCAL_DATETIME_SEC_SPACE_FMT).atZone(zone);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(text, LOCAL_DATETIME_SPACE_FMT).atZone(zone);
        } catch (DateTimeParseException ignored) {
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法解析时间格式: " + text);
    }

    static String normalizeRunOrder(String rawOrder) {
        if (rawOrder == null || rawOrder.isBlank()) {
            return WbBackfillBatch.ORDER_ASC;
        }
        String upper = rawOrder.trim().toUpperCase(Locale.ROOT);
        if (WbBackfillBatch.ORDER_ASC.equals(upper) || WbBackfillBatch.ORDER_DESC.equals(upper)) {
            return upper;
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的执行顺序: " + rawOrder);
    }

    static String normalizeFailurePolicy(String rawPolicy) {
        if (rawPolicy == null || rawPolicy.isBlank()) {
            return WbBackfillBatch.FAILURE_STOP;
        }
        String upper = rawPolicy.trim().toUpperCase(Locale.ROOT);
        if (WbBackfillBatch.FAILURE_STOP.equals(upper) || WbBackfillBatch.FAILURE_CONTINUE.equals(upper)) {
            return upper;
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的失败策略: " + rawPolicy);
    }

    static TimePlanResult planTimePoints(WbOfflineFlowIndex rootFlow,
                                         String startRaw,
                                         String endRaw,
                                         String runOrder) {
        return planTimePoints(rootFlow, startRaw, endRaw, null, null, null, runOrder, MAX_PERIODS);
    }

    static TimePlanResult planTimePoints(WbOfflineFlowIndex rootFlow,
                                         String startRaw,
                                         String endRaw,
                                         List<BackfillTimeRange> rawRanges,
                                         BackfillIntradayFilter intradayFilter,
                                         List<String> excludedPlannedTimes,
                                         String runOrder,
                                         int maxPeriodsLimit) {
        return planTimePointsInternal(
                rootFlow, startRaw, endRaw, rawRanges, intradayFilter, excludedPlannedTimes,
                runOrder, maxPeriodsLimit, false
        );
    }

    private static TimePlanResult planTimePointsInternal(WbOfflineFlowIndex rootFlow,
                                                         String startRaw,
                                                         String endRaw,
                                                         List<BackfillTimeRange> rawRanges,
                                                         BackfillIntradayFilter intradayFilter,
                                                         List<String> excludedPlannedTimes,
                                                         String runOrder,
                                                         int maxPeriodsLimit,
                                                         boolean onlyFilterWhenIntraday) {
        int effectiveMaxPeriods = Math.max(1, maxPeriodsLimit);
        ZoneId zone = resolveZone(rootFlow.getScheduleTimezone());
        List<ResolvedRange> ranges = resolveRanges(startRaw, endRaw, rawRanges, zone);

        ZonedDateTime minStart = ranges.stream()
                .map(ResolvedRange::start)
                .min(Comparator.comparing(ZonedDateTime::toInstant))
                .orElseThrow();
        ZonedDateTime maxEnd = ranges.stream()
                .map(ResolvedRange::end)
                .max(Comparator.comparing(ZonedDateTime::toInstant))
                .orElseThrow();

        String filterMode = normalizeIntradayFilterMode(intradayFilter);
        int lastCount = resolveLastCount(intradayFilter, filterMode);
        Set<String> selectedSlotSet = resolveSelectedSlotSet(intradayFilter, filterMode);

        List<String> warnings = new ArrayList<>();
        String rawPeriod = rootFlow.getSchedulePeriod() == null ? "" : rootFlow.getSchedulePeriod().trim().toUpperCase(Locale.ROOT);
        String cron = rootFlow.getScheduleCron() == null ? "" : rootFlow.getScheduleCron().trim();
        Optional<ExecutionTime> cronTime = (!cron.isEmpty()) ? OperationsScheduleWindows.cronTime(cron) : Optional.empty();

        TreeSet<ZonedDateTime> rawMatchedSet = new TreeSet<>(Comparator.comparing(ZonedDateTime::toInstant));
        boolean fallbackManualDaily = false;
        boolean rawScanExceeded = false;
        String resolvedPeriod;

        if (cronTime.isPresent()) {
            resolvedPeriod = rawPeriod.isEmpty() ? "CRON" : rawPeriod;
            ExecutionTime et = cronTime.get();
            boolean canEarlyStop = BackfillIntradayFilter.MODE_ALL.equals(filterMode)
                    && (excludedPlannedTimes == null || excludedPlannedTimes.isEmpty());
            int rawScanCount = 0;

            outer:
            for (ResolvedRange range : ranges) {
                ZonedDateTime cursor = range.start().minusSeconds(1);
                while (true) {
                    Optional<ZonedDateTime> next = et.nextExecution(cursor);
                    if (next.isEmpty() || next.get().isAfter(range.end())) {
                        break;
                    }
                    ZonedDateTime hit = next.get();
                    rawMatchedSet.add(hit);
                    rawScanCount++;
                    if (canEarlyStop && rawMatchedSet.size() > effectiveMaxPeriods) {
                        rawScanExceeded = true;
                        break outer;
                    }
                    if (rawScanCount >= MAX_RAW_SCAN_POINTS) {
                        rawScanExceeded = true;
                        break outer;
                    }
                    cursor = hit;
                }
            }
        } else {
            fallbackManualDaily = true;
            resolvedPeriod = "MANUAL_DAILY";
            warnings.add("任务 " + rootFlow.getFlowId() + " 未配置标准定时调度，已按每日计划时间生成补数时间点。");
            int rawScanCount = 0;
            outer:
            for (ResolvedRange range : ranges) {
                ZonedDateTime cursor = range.start();
                while (!cursor.isAfter(range.end())) {
                    rawMatchedSet.add(cursor);
                    rawScanCount++;
                    if (BackfillIntradayFilter.MODE_ALL.equals(filterMode)
                            && (excludedPlannedTimes == null || excludedPlannedTimes.isEmpty())
                            && rawMatchedSet.size() > effectiveMaxPeriods) {
                        rawScanExceeded = true;
                        break outer;
                    }
                    if (rawScanCount >= MAX_RAW_SCAN_POINTS) {
                        rawScanExceeded = true;
                        break outer;
                    }
                    cursor = cursor.plusDays(1);
                }
            }
        }

        List<ZonedDateTime> rawFireTimes = new ArrayList<>(rawMatchedSet);

        TreeSet<LocalTime> probedTimes = new TreeSet<>();
        if (cronTime.isPresent()) {
            probeDailyTimes(cronTime.get(), zone, minStart.toLocalDate(), rawFireTimes, probedTimes);
        } else {
            for (ZonedDateTime zdt : rawFireTimes) {
                probedTimes.add(zdt.toLocalTime().withNano(0));
                if (probedTimes.size() > MAX_DAILY_SLOTS_FOR_CHECKBOXES) {
                    break;
                }
            }
        }
        boolean supportsIntradayFilter = probedTimes.size() >= 2 || hasDuplicateDates(rawFireTimes);
        List<String> dailyTimeSlots = probedTimes.size() > MAX_DAILY_SLOTS_FOR_CHECKBOXES
                ? List.of()
                : probedTimes.stream().map(BackfillPlanner::formatTimeSlot).toList();

        String effectiveFilterMode = (onlyFilterWhenIntraday && !supportsIntradayFilter)
                ? BackfillIntradayFilter.MODE_ALL
                : filterMode;
        List<ZonedDateTime> filteredTimes = applyIntradayFilter(
                rawFireTimes, effectiveFilterMode, lastCount, selectedSlotSet, warnings);

        if (excludedPlannedTimes != null && !excludedPlannedTimes.isEmpty()) {
            Set<String> excludedSet = new HashSet<>();
            for (String raw : excludedPlannedTimes) {
                if (raw != null && !raw.isBlank()) {
                    excludedSet.add(raw.trim());
                }
            }
            if (!excludedSet.isEmpty()) {
                filteredTimes = filteredTimes.stream()
                        .filter(zdt -> !excludedSet.contains(zdt.toInstant().toString()))
                        .toList();
            }
        }

        boolean exceeded = rawScanExceeded || filteredTimes.size() > effectiveMaxPeriods;
        List<ZonedDateTime> fireTimes = new ArrayList<>(filteredTimes);
        if (fireTimes.size() > effectiveMaxPeriods) {
            fireTimes = new ArrayList<>(fireTimes.subList(0, effectiveMaxPeriods));
        }
        if (exceeded) {
            warnings.add("任务 " + rootFlow.getFlowId() + " 命中业务期超过上限（" + effectiveMaxPeriods + " 期），请缩小时间范围或开启日内筛选。");
        }

        if (WbBackfillBatch.ORDER_DESC.equals(normalizeRunOrder(runOrder))) {
            Collections.reverse(fireTimes);
        }

        boolean hasSeconds = fireTimes.stream().anyMatch(z -> z.getSecond() != 0);
        boolean dateTimeKey = hasSeconds
                || "HOURLY".equals(resolvedPeriod)
                || "CUSTOM".equals(resolvedPeriod)
                || supportsIntradayFilter
                || hasDuplicateDates(fireTimes);
        DateTimeFormatter keyFormatter = hasSeconds
                ? KEY_DATETIME_SEC_FMT
                : (dateTimeKey ? KEY_DATETIME_FMT : KEY_DATE_FMT);

        List<BackfillPreviewResponse.TimePoint> points = new ArrayList<>(fireTimes.size());
        for (int i = 0; i < fireTimes.size(); i++) {
            ZonedDateTime zdt = fireTimes.get(i);
            points.add(new BackfillPreviewResponse.TimePoint(i, keyFormatter.format(zdt), zdt.toInstant().toString()));
        }

        String summaryStart = ranges.size() == 1 ? ranges.get(0).rawStart() : KEY_DATETIME_SEC_FMT.format(minStart);
        String summaryEnd = ranges.size() == 1 ? ranges.get(0).rawEnd() : KEY_DATETIME_SEC_FMT.format(maxEnd);

        return new TimePlanResult(
                resolvedPeriod,
                cron.isEmpty() ? null : cron,
                zone.getId(),
                fallbackManualDaily,
                supportsIntradayFilter,
                dailyTimeSlots,
                summaryStart,
                summaryEnd,
                points,
                exceeded,
                warnings
        );
    }

    /**
     * 多起点 + 跨周期完整补数执行规划：
     * 1. 计算多起点合并下游拓扑图；
     * 2. 每个选中任务按自身 Cron/时区生成计划实例（高频任务应用日内筛选，低频任务不受影响）；
     * 3. 复用 {@link DependencyAlignment} 计算批次内实例级依赖（支持天任务依赖小时任务等跨周期对齐）；
     * 4. 应用单实例剔除（保持传递依赖不断链）并按全局时间顺序编排 periodIndex。
     */
    static BatchExecutionPlan planBatchExecution(List<WbOfflineFlowIndex> rootFlows,
                                                 List<WbOfflineFlowIndex> branchFlows,
                                                 List<WbOfflineFlowDependency> branchDeps,
                                                 boolean includeDownstream,
                                                 Integer maxDownstreamDepth,
                                                 List<String> requestedSelectedIds,
                                                 String startRaw,
                                                 String endRaw,
                                                 List<BackfillTimeRange> rawRanges,
                                                 BackfillIntradayFilter intradayFilter,
                                                 List<String> excludedPlannedTimes,
                                                 List<String> excludedItemKeys,
                                                 String runOrder,
                                                 int maxPeriodsLimit) {
        if (rootFlows == null || rootFlows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请至少选择一个起点任务");
        }
        if (rootFlows.size() > MAX_ROOT_FLOWS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "单批次最多支持选择 " + MAX_ROOT_FLOWS + " 个起点任务");
        }

        String normalizedOrder = normalizeRunOrder(runOrder);
        Map<String, WbOfflineFlowIndex> flowById = new LinkedHashMap<>();
        for (WbOfflineFlowIndex flow : branchFlows) {
            if (flow != null && flow.getFlowId() != null && !flow.getFlowId().isBlank()) {
                flowById.put(flow.getFlowId(), flow);
            }
        }
        for (WbOfflineFlowIndex root : rootFlows) {
            flowById.putIfAbsent(root.getFlowId(), root);
        }

        FlowGraphPlan graph = planFlowGraph(
                rootFlows, branchFlows, branchDeps, includeDownstream, maxDownstreamDepth, requestedSelectedIds);

        List<BackfillPreviewResponse.FlowNode> selectedNodes = graph.nodes().stream()
                .filter(BackfillPreviewResponse.FlowNode::selected)
                .toList();

        // Validate intraday filter syntax once even if no flow is high-frequency
        normalizeIntradayFilterMode(intradayFilter);

        Set<String> allWarnings = new LinkedHashSet<>();
        boolean anyFallback = false;
        boolean anySupportsIntraday = false;
        boolean anyPeriodExceeded = false;
        TreeSet<LocalTime> aggregatedSlots = new TreeSet<>();
        boolean slotOverflow = false;
        Set<String> distinctPeriods = new LinkedHashSet<>();
        String summaryStart = null;
        String summaryEnd = null;

        // Per-flow generated instances (ordered chronologically ascending for dependency alignment)
        Map<String, List<GeneratedFire>> firesByFlow = new LinkedHashMap<>();
        Map<String, NavigableMap<Instant, GeneratedFire>> fireIndexByInstant = new HashMap<>();
        Map<String, Map<String, GeneratedFire>> fireIndexByStdKey = new HashMap<>();

        for (BackfillPreviewResponse.FlowNode node : selectedNodes) {
            WbOfflineFlowIndex flow = flowById.get(node.flowId());
            TimePlanResult flowPlan = planTimePointsInternal(
                    flow,
                    startRaw,
                    endRaw,
                    rawRanges,
                    intradayFilter,
                    null,
                    WbBackfillBatch.ORDER_ASC,
                    maxPeriodsLimit,
                    true
            );
            if (summaryStart == null) {
                summaryStart = flowPlan.summaryStartTime();
                summaryEnd = flowPlan.summaryEndTime();
            }
            anyFallback |= flowPlan.fallbackManualDaily();
            anyPeriodExceeded |= flowPlan.periodLimitExceeded();
            distinctPeriods.add(flowPlan.schedulePeriod());
            allWarnings.addAll(flowPlan.warnings());

            if (flowPlan.supportsIntradayFilter()) {
                anySupportsIntraday = true;
                if (flowPlan.dailyTimeSlots().isEmpty()) {
                    slotOverflow = true;
                } else {
                    for (String slot : flowPlan.dailyTimeSlots()) {
                        aggregatedSlots.add(parseLocalTimeSlot(slot));
                    }
                }
            }

            ZoneId flowZone = resolveZone(flow.getScheduleTimezone());
            Optional<StandardSchedulePeriod> stdPeriod = resolveStandardPeriod(flow.getSchedulePeriod());

            List<GeneratedFire> list = new ArrayList<>(flowPlan.timePoints().size());
            NavigableMap<Instant, GeneratedFire> byInstant = new TreeMap<>();
            Map<String, GeneratedFire> byStdKey = new HashMap<>();

            for (BackfillPreviewResponse.TimePoint tp : flowPlan.timePoints()) {
                Instant inst = Instant.parse(tp.plannedTime());
                ZonedDateTime zdt = inst.atZone(flowZone);
                String key = itemKey(node.flowId(), tp.plannedTime());
                String stdKey = stdPeriod.map(p -> SchedulePeriodKeys.key(p, zdt)).orElse(null);
                GeneratedFire fire = new GeneratedFire(
                        node.flowId(), node.topoOrder(), zdt, tp.scheduleKey(), tp.plannedTime(), key, stdKey
                );
                list.add(fire);
                byInstant.put(inst, fire);
                if (stdKey != null) {
                    byStdKey.putIfAbsent(stdKey, fire);
                }
            }
            firesByFlow.put(node.flowId(), list);
            fireIndexByInstant.put(node.flowId(), byInstant);
            fireIndexByStdKey.put(node.flowId(), byStdKey);
        }

        // Build full instance-level dependency graph before exclusions
        Map<String, GeneratedFire> fireByItemKey = new LinkedHashMap<>();
        Map<String, List<String>> rawUpstreamItemKeys = new HashMap<>();

        for (BackfillPreviewResponse.FlowNode node : selectedNodes) {
            WbOfflineFlowIndex downFlow = flowById.get(node.flowId());
            List<GeneratedFire> downFires = firesByFlow.getOrDefault(node.flowId(), List.of());
            for (GeneratedFire downFire : downFires) {
                fireByItemKey.put(downFire.itemKey(), downFire);
                Set<String> upKeys = new LinkedHashSet<>();
                for (String upFlowId : node.upstreamFlowIds()) {
                    WbOfflineFlowIndex upFlow = flowById.get(upFlowId);
                    NavigableMap<Instant, GeneratedFire> upByInstant = fireIndexByInstant.get(upFlowId);
                    Map<String, GeneratedFire> upByStdKey = fireIndexByStdKey.get(upFlowId);
                    if (upFlow == null || upByInstant == null || upByInstant.isEmpty()) {
                        continue;
                    }
                    resolveUpstreamInstanceKey(downFlow, downFire, upFlow, upByInstant, upByStdKey)
                            .ifPresent(upKeys::add);
                }
                rawUpstreamItemKeys.put(downFire.itemKey(), List.copyOf(upKeys));
            }
        }

        // Apply exclusions (supports both exact excludedItemKeys and legacy excludedPlannedTimes)
        Set<String> excludedItemSet = new HashSet<>();
        if (excludedItemKeys != null) {
            for (String k : excludedItemKeys) {
                if (k != null && !k.isBlank()) {
                    excludedItemSet.add(k.trim());
                }
            }
        }
        Set<String> excludedTimeSet = new HashSet<>();
        if (excludedPlannedTimes != null) {
            for (String t : excludedPlannedTimes) {
                if (t != null && !t.isBlank()) {
                    excludedTimeSet.add(t.trim());
                }
            }
        }

        Set<String> keptItemKeys = new LinkedHashSet<>();
        for (GeneratedFire fire : fireByItemKey.values()) {
            if (excludedItemSet.contains(fire.itemKey()) || excludedTimeSet.contains(fire.plannedTime())) {
                continue;
            }
            keptItemKeys.add(fire.itemKey());
        }

        // Assign chronological periodIndex across all distinct plannedTime instants of kept items
        TreeSet<Instant> distinctInstants = new TreeSet<>();
        for (String key : keptItemKeys) {
            distinctInstants.add(Instant.parse(fireByItemKey.get(key).plannedTime()));
        }
        List<Instant> orderedInstants = new ArrayList<>(distinctInstants);
        if (WbBackfillBatch.ORDER_DESC.equals(normalizedOrder)) {
            Collections.reverse(orderedInstants);
        }
        Map<String, Integer> periodIndexByPlannedTime = new HashMap<>();
        for (int i = 0; i < orderedInstants.size(); i++) {
            periodIndexByPlannedTime.put(orderedInstants.get(i).toString(), i);
        }

        // Build final PlannedInstance list with transitive upstream pruning for excluded instances
        Map<String, Integer> instanceCountByFlow = new HashMap<>();
        List<BackfillPreviewResponse.PlannedInstance> instances = new ArrayList<>(keptItemKeys.size());
        Map<Integer, BackfillPreviewResponse.TimePoint> representativeTimePointByPeriod = new TreeMap<>();

        for (String key : keptItemKeys) {
            GeneratedFire fire = fireByItemKey.get(key);
            int periodIdx = periodIndexByPlannedTime.get(fire.plannedTime());
            List<String> effectiveUps = resolveKeptUpstreamItemKeys(key, keptItemKeys, rawUpstreamItemKeys);
            instances.add(new BackfillPreviewResponse.PlannedInstance(
                    fire.itemKey(),
                    fire.flowId(),
                    periodIdx,
                    fire.topoOrder(),
                    fire.scheduleKey(),
                    fire.plannedTime(),
                    effectiveUps
            ));
            instanceCountByFlow.merge(fire.flowId(), 1, Integer::sum);
            representativeTimePointByPeriod.putIfAbsent(
                    periodIdx,
                    new BackfillPreviewResponse.TimePoint(periodIdx, fire.scheduleKey(), fire.plannedTime())
            );
        }

        instances.sort(Comparator.comparingInt(BackfillPreviewResponse.PlannedInstance::periodIndex)
                .thenComparingInt(BackfillPreviewResponse.PlannedInstance::topoOrder)
                .thenComparing(BackfillPreviewResponse.PlannedInstance::flowId));

        List<BackfillPreviewResponse.FlowNode> enrichedNodes = graph.nodes().stream()
                .map(n -> new BackfillPreviewResponse.FlowNode(
                        n.flowId(),
                        n.flowPath(),
                        n.topoOrder(),
                        n.depth(),
                        n.root(),
                        n.selected(),
                        n.schedulePeriod(),
                        n.scheduleCron(),
                        n.timezone(),
                        instanceCountByFlow.getOrDefault(n.flowId(), 0),
                        n.upstreamFlowIds()
                ))
                .toList();

        List<String> dailySlots = (slotOverflow || aggregatedSlots.size() > MAX_DAILY_SLOTS_FOR_CHECKBOXES)
                ? List.of()
                : aggregatedSlots.stream().map(BackfillPlanner::formatTimeSlot).toList();

        WbOfflineFlowIndex primaryRoot = rootFlows.get(0);
        String batchPeriod = distinctPeriods.size() == 1
                ? distinctPeriods.iterator().next()
                : (distinctPeriods.isEmpty() ? "DAILY" : "MIXED");
        String batchCron = rootFlows.size() == 1 && distinctPeriods.size() == 1
                ? (primaryRoot.getScheduleCron() == null || primaryRoot.getScheduleCron().isBlank() ? null : primaryRoot.getScheduleCron().trim())
                : null;
        String batchTimezone = resolveZone(primaryRoot.getScheduleTimezone()).getId();

        return new BatchExecutionPlan(
                rootFlows.stream().map(WbOfflineFlowIndex::getFlowId).toList(),
                batchPeriod,
                batchCron,
                batchTimezone,
                anyFallback,
                anySupportsIntraday,
                dailySlots,
                summaryStart == null ? (startRaw == null ? "" : startRaw.trim()) : summaryStart,
                summaryEnd == null ? (endRaw == null ? "" : endRaw.trim()) : summaryEnd,
                enrichedNodes,
                graph.edges(),
                new ArrayList<>(representativeTimePointByPeriod.values()),
                instances,
                anyPeriodExceeded,
                new ArrayList<>(allWarnings)
        );
    }

    private static Optional<String> resolveUpstreamInstanceKey(WbOfflineFlowIndex downFlow,
                                                               GeneratedFire downFire,
                                                               WbOfflineFlowIndex upFlow,
                                                               NavigableMap<Instant, GeneratedFire> upByInstant,
                                                               Map<String, GeneratedFire> upByStdKey) {
        ZoneId downZone = resolveZone(downFlow.getScheduleTimezone());
        ZoneId upZone = resolveZone(upFlow.getScheduleTimezone());
        Optional<StandardSchedulePeriod> downPeriod = resolveStandardPeriod(downFlow.getSchedulePeriod());
        Optional<StandardSchedulePeriod> upPeriod = resolveStandardPeriod(upFlow.getSchedulePeriod());
        String downCron = downFlow.getScheduleCron() == null ? "" : downFlow.getScheduleCron().trim();
        String upCron = upFlow.getScheduleCron() == null ? "" : upFlow.getScheduleCron().trim();

        if (downPeriod.isPresent() && upPeriod.isPresent()
                && OperationsScheduleWindows.cronTime(downCron).isPresent()
                && OperationsScheduleWindows.cronTime(upCron).isPresent()) {
            Optional<DependencyAlignment.Target> aligned = DependencyAlignment.resolve(
                    downPeriod.get(), downCron, downZone, downFire.zdt(),
                    upPeriod.get(), upCron, upZone,
                    OperationsScheduleWindows.CRON_FIRE_LOOKUP
            );
            if (aligned.isPresent()) {
                DependencyAlignment.Target target = aligned.get();
                if (target.mode() == DependencyAlignment.Mode.SAME_PERIOD) {
                    // Prefer exact same-instant match for sub-period crons (e.g., 0,30 * * * *) before period-key fallback.
                    GeneratedFire exactSame = upByInstant.get(downFire.zdt().toInstant());
                    if (exactSame != null) {
                        return Optional.of(exactSame.itemKey());
                    }
                    if (target.expectedUpstreamFire() != null) {
                        GeneratedFire exactExpected = upByInstant.get(target.expectedUpstreamFire().toInstant());
                        if (exactExpected != null) {
                            return Optional.of(exactExpected.itemKey());
                        }
                    }
                    GeneratedFire matched = upByStdKey.get(target.upstreamScheduleKey());
                    if (matched != null) {
                        return Optional.of(matched.itemKey());
                    }
                    return Optional.empty();
                }
                if (target.expectedUpstreamFire() != null) {
                    Instant expectedInst = target.expectedUpstreamFire().toInstant();
                    GeneratedFire exact = upByInstant.get(expectedInst);
                    if (exact != null) {
                        return Optional.of(exact.itemKey());
                    }
                    // When intraday filter pruned the exact upstream fire, align to the latest remaining
                    // in-batch upstream fire on the same calendar day in upstream's timezone.
                    Map.Entry<Instant, GeneratedFire> floor = upByInstant.floorEntry(expectedInst);
                    if (floor != null
                            && floor.getValue().zdt().toLocalDate().equals(target.expectedUpstreamFire().toLocalDate())) {
                        return Optional.of(floor.getValue().itemKey());
                    }
                    return Optional.empty();
                }
            }
        }

        // Fallback for CUSTOM cron / MANUAL_DAILY
        Instant downInst = downFire.zdt().toInstant();
        GeneratedFire sameInstant = upByInstant.get(downInst);
        if (sameInstant != null) {
            return Optional.of(sameInstant.itemKey());
        }
        LocalDate downDateInUpZone = downFire.zdt().withZoneSameInstant(upZone).toLocalDate();
        Map.Entry<Instant, GeneratedFire> floor = upByInstant.floorEntry(downInst);
        if (floor != null && floor.getValue().zdt().toLocalDate().equals(downDateInUpZone)) {
            return Optional.of(floor.getValue().itemKey());
        }
        return Optional.empty();
    }

    private static List<String> resolveKeptUpstreamItemKeys(String itemKey,
                                                            Set<String> keptItemKeys,
                                                            Map<String, List<String>> rawUpstreamItemKeys) {
        Set<String> directKept = new LinkedHashSet<>();
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        visited.add(itemKey);
        for (String up : rawUpstreamItemKeys.getOrDefault(itemKey, List.of())) {
            if (visited.add(up)) {
                queue.add(up);
            }
        }
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            if (keptItemKeys.contains(cur)) {
                directKept.add(cur);
            } else {
                for (String up : rawUpstreamItemKeys.getOrDefault(cur, List.of())) {
                    if (visited.add(up)) {
                        queue.add(up);
                    }
                }
            }
        }
        return List.copyOf(directKept);
    }

    private static Optional<StandardSchedulePeriod> resolveStandardPeriod(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            OfflineSchedulePeriod period = OfflineSchedulePeriod.valueOf(raw.trim().toUpperCase(Locale.ROOT));
            if (period == OfflineSchedulePeriod.CUSTOM) {
                return Optional.empty();
            }
            return Optional.of(period.toStandardPeriod());
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    static List<BackfillPreviewResponse.FlowNode> planFlowGraph(WbOfflineFlowIndex rootFlow,
                                                                List<WbOfflineFlowIndex> branchFlows,
                                                                List<WbOfflineFlowDependency> branchDeps,
                                                                boolean includeDownstream,
                                                                List<String> requestedSelectedIds) {
        return planFlowGraph(List.of(rootFlow), branchFlows, branchDeps, includeDownstream, null, requestedSelectedIds).nodes();
    }

    static FlowGraphPlan planFlowGraph(List<WbOfflineFlowIndex> rootFlows,
                                       List<WbOfflineFlowIndex> branchFlows,
                                       List<WbOfflineFlowDependency> branchDeps,
                                       boolean includeDownstream,
                                       Integer maxDownstreamDepth,
                                       List<String> requestedSelectedIds) {
        Map<String, WbOfflineFlowIndex> byFlowId = new LinkedHashMap<>();
        for (WbOfflineFlowIndex flow : branchFlows) {
            if (flow != null && flow.getFlowId() != null && !flow.getFlowId().isBlank()) {
                byFlowId.put(flow.getFlowId(), flow);
            }
        }
        Set<String> rootIds = new LinkedHashSet<>();
        Long groupId = rootFlows.get(0).getGroupId();
        for (WbOfflineFlowIndex root : rootFlows) {
            byFlowId.putIfAbsent(root.getFlowId(), root);
            rootIds.add(root.getFlowId());
        }

        Adjacency adj = buildIntraGroupAdjacency(groupId, byFlowId.keySet(), branchDeps);
        Map<String, Set<String>> downstreamAdj = adj.downstream();
        Map<String, Set<String>> upstreamAdj = adj.upstream();

        Map<String, Integer> depthMap = new LinkedHashMap<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        for (String rId : rootIds) {
            depthMap.put(rId, 0);
            queue.add(rId);
        }

        if (includeDownstream) {
            int depthLimit = (maxDownstreamDepth != null && maxDownstreamDepth > 0)
                    ? maxDownstreamDepth
                    : Integer.MAX_VALUE;
            while (!queue.isEmpty()) {
                String cur = queue.poll();
                int curDepth = depthMap.get(cur);
                if (curDepth >= depthLimit) {
                    continue;
                }
                for (String next : downstreamAdj.getOrDefault(cur, Set.of())) {
                    int nextDepth = curDepth + 1;
                    if (!depthMap.containsKey(next)) {
                        depthMap.put(next, nextDepth);
                        queue.add(next);
                    }
                }
            }
        }

        Set<String> reachable = depthMap.keySet();

        // Kahn topological sort on reachable subgraph (also preserves ordering between multiple roots!)
        Map<String, Integer> inDegree = new HashMap<>();
        for (String id : reachable) {
            inDegree.put(id, 0);
        }
        List<BackfillPreviewResponse.FlowEdge> edges = new ArrayList<>();
        for (String u : reachable) {
            for (String v : downstreamAdj.getOrDefault(u, Set.of())) {
                if (reachable.contains(v)) {
                    inDegree.merge(v, 1, Integer::sum);
                    edges.add(new BackfillPreviewResponse.FlowEdge(u, v));
                }
            }
        }

        PriorityQueue<String> ready = new PriorityQueue<>(
                Comparator.<String, Integer>comparing(id -> depthMap.getOrDefault(id, 0))
                        .thenComparing(id -> !rootIds.contains(id))
                        .thenComparing(Comparator.naturalOrder()));
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                ready.add(entry.getKey());
            }
        }

        List<String> topoOrder = new ArrayList<>(reachable.size());
        while (!ready.isEmpty()) {
            String u = ready.poll();
            topoOrder.add(u);
            for (String v : downstreamAdj.getOrDefault(u, Set.of())) {
                if (!reachable.contains(v)) {
                    continue;
                }
                int nextDeg = inDegree.merge(v, -1, Integer::sum);
                if (nextDeg == 0) {
                    ready.add(v);
                }
            }
        }
        for (String id : reachable) {
            if (!topoOrder.contains(id)) {
                topoOrder.add(id);
            }
        }

        Set<String> selectedSet = new HashSet<>(rootIds);
        if (!includeDownstream || requestedSelectedIds == null || requestedSelectedIds.isEmpty()) {
            selectedSet.addAll(topoOrder);
        } else {
            for (String id : requestedSelectedIds) {
                if (id != null && reachable.contains(id.trim())) {
                    selectedSet.add(id.trim());
                }
            }
        }

        List<BackfillPreviewResponse.FlowNode> result = new ArrayList<>(topoOrder.size());
        for (int i = 0; i < topoOrder.size(); i++) {
            String flowId = topoOrder.get(i);
            WbOfflineFlowIndex flow = byFlowId.get(flowId);
            List<String> upstreams = resolveNearestSelectedUpstreams(flowId, reachable, selectedSet, upstreamAdj);
            result.add(new BackfillPreviewResponse.FlowNode(
                    flowId,
                    flow.getFlowPath(),
                    i,
                    depthMap.getOrDefault(flowId, 0),
                    rootIds.contains(flowId),
                    selectedSet.contains(flowId),
                    flow.getSchedulePeriod(),
                    flow.getScheduleCron(),
                    resolveZone(flow.getScheduleTimezone()).getId(),
                    0,
                    upstreams
            ));
        }
        return new FlowGraphPlan(result, edges);
    }

    static Map<String, Integer> countDownstreamsByFlow(Long groupId,
                                                       List<WbOfflineFlowIndex> branchFlows,
                                                       List<WbOfflineFlowDependency> branchDeps) {
        Set<String> flowIds = new HashSet<>();
        for (WbOfflineFlowIndex flow : branchFlows) {
            if (flow != null && flow.getFlowId() != null) {
                flowIds.add(flow.getFlowId());
            }
        }
        Map<String, Set<String>> adj = buildIntraGroupAdjacency(groupId, flowIds, branchDeps).downstream();
        Map<String, Integer> counts = new HashMap<>();
        for (String start : flowIds) {
            Set<String> visited = new HashSet<>();
            ArrayDeque<String> q = new ArrayDeque<>();
            for (String next : adj.getOrDefault(start, Set.of())) {
                if (visited.add(next)) {
                    q.add(next);
                }
            }
            while (!q.isEmpty()) {
                String cur = q.poll();
                for (String next : adj.getOrDefault(cur, Set.of())) {
                    if (!start.equals(next) && visited.add(next)) {
                        q.add(next);
                    }
                }
            }
            counts.put(start, visited.size());
        }
        return counts;
    }

    private record Adjacency(Map<String, Set<String>> downstream, Map<String, Set<String>> upstream) {
    }

    private static Adjacency buildIntraGroupAdjacency(Long groupId,
                                                      Set<String> flowIds,
                                                      List<WbOfflineFlowDependency> branchDeps) {
        Map<String, Set<String>> downstream = new HashMap<>();
        Map<String, Set<String>> upstream = new HashMap<>();
        for (WbOfflineFlowDependency dep : branchDeps) {
            if (dep == null) {
                continue;
            }
            if (!groupId.equals(dep.getUpstreamGroupId()) || !groupId.equals(dep.getDownstreamGroupId())) {
                continue;
            }
            String up = dep.getUpstreamFlowId();
            String down = dep.getDownstreamFlowId();
            if (up == null || down == null || up.equals(down)) {
                continue;
            }
            if (!flowIds.contains(up) || !flowIds.contains(down)) {
                continue;
            }
            downstream.computeIfAbsent(up, k -> new LinkedHashSet<>()).add(down);
            upstream.computeIfAbsent(down, k -> new LinkedHashSet<>()).add(up);
        }
        return new Adjacency(downstream, upstream);
    }

    private static List<String> resolveNearestSelectedUpstreams(String flowId,
                                                                Set<String> reachable,
                                                                Set<String> selectedSet,
                                                                Map<String, Set<String>> upstreamAdj) {
        Set<String> directSelected = new LinkedHashSet<>();
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> q = new ArrayDeque<>();
        visited.add(flowId);
        for (String up : upstreamAdj.getOrDefault(flowId, Set.of())) {
            if (reachable.contains(up) && visited.add(up)) {
                q.add(up);
            }
        }
        while (!q.isEmpty()) {
            String cur = q.poll();
            if (selectedSet.contains(cur)) {
                directSelected.add(cur);
            } else {
                for (String up : upstreamAdj.getOrDefault(cur, Set.of())) {
                    if (reachable.contains(up) && visited.add(up)) {
                        q.add(up);
                    }
                }
            }
        }
        return List.copyOf(directSelected);
    }

    private static List<ResolvedRange> resolveRanges(String startRaw,
                                                     String endRaw,
                                                     List<BackfillTimeRange> rawRanges,
                                                     ZoneId zone) {
        List<BackfillTimeRange> inputs;
        if (rawRanges != null && !rawRanges.isEmpty()) {
            if (rawRanges.size() > MAX_TIME_RANGES) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "单批次最多支持 " + MAX_TIME_RANGES + " 段补数时间范围");
            }
            inputs = rawRanges;
        } else {
            inputs = List.of(new BackfillTimeRange(startRaw, endRaw));
        }

        List<ResolvedRange> resolved = new ArrayList<>(inputs.size());
        for (int i = 0; i < inputs.size(); i++) {
            BackfillTimeRange item = inputs.get(i);
            if (item == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "第 " + (i + 1) + " 段补数时间范围不能为空");
            }
            ZonedDateTime start = parseBoundary(item.startTime(), zone, false);
            ZonedDateTime end = parseBoundary(item.endTime(), zone, true);
            if (end.isBefore(start)) {
                String prefix = inputs.size() > 1 ? "第 " + (i + 1) + " 段" : "";
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, prefix + "结束时间不能早于开始时间");
            }
            resolved.add(new ResolvedRange(start, end, item.startTime().trim(), item.endTime().trim()));
        }
        return resolved;
    }

    private static String normalizeIntradayFilterMode(BackfillIntradayFilter filter) {
        if (filter == null || filter.mode() == null || filter.mode().isBlank()) {
            return BackfillIntradayFilter.MODE_ALL;
        }
        String mode = filter.mode().trim().toUpperCase(Locale.ROOT);
        if (BackfillIntradayFilter.MODE_ALL.equals(mode)
                || BackfillIntradayFilter.MODE_LAST_N.equals(mode)
                || BackfillIntradayFilter.MODE_SELECTED_TIMES.equals(mode)) {
            return mode;
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的日内筛选模式: " + filter.mode());
    }

    private static int resolveLastCount(BackfillIntradayFilter filter, String mode) {
        if (!BackfillIntradayFilter.MODE_LAST_N.equals(mode)) {
            return 0;
        }
        int count = filter.lastCount() == null ? 1 : filter.lastCount();
        if (count < 1 || count > 1440) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "每日最后执行次数需在 1 ~ 1440 之间");
        }
        return count;
    }

    private static Set<String> resolveSelectedSlotSet(BackfillIntradayFilter filter, String mode) {
        if (!BackfillIntradayFilter.MODE_SELECTED_TIMES.equals(mode) || filter.dailyTimes() == null) {
            return Set.of();
        }
        Set<String> slots = new LinkedHashSet<>();
        for (String raw : filter.dailyTimes()) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            slots.add(formatTimeSlot(parseLocalTimeSlot(raw.trim())));
        }
        return slots;
    }

    private static LocalTime parseLocalTimeSlot(String text) {
        try {
            return text.length() <= 5
                    ? LocalTime.parse(text, TIME_HM_FMT)
                    : LocalTime.parse(text, TIME_HMS_FMT);
        } catch (DateTimeParseException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的时刻点格式: " + text);
        }
    }

    private static void probeDailyTimes(ExecutionTime et,
                                        ZoneId zone,
                                        LocalDate seedDate,
                                        List<ZonedDateTime> matchedFireTimes,
                                        TreeSet<LocalTime> target) {
        LocalDate probeDate = !matchedFireTimes.isEmpty() ? matchedFireTimes.get(0).toLocalDate() : seedDate;
        ZonedDateTime dayStart = probeDate.atStartOfDay(zone);
        ZonedDateTime dayEnd = probeDate.atTime(23, 59, 59).atZone(zone);
        ZonedDateTime cursor = dayStart.minusSeconds(1);
        while (target.size() <= MAX_DAILY_SLOTS_FOR_CHECKBOXES) {
            Optional<ZonedDateTime> next = et.nextExecution(cursor);
            if (next.isEmpty() || next.get().isAfter(dayEnd)) {
                break;
            }
            target.add(next.get().toLocalTime().withNano(0));
            cursor = next.get();
        }
        for (ZonedDateTime zdt : matchedFireTimes) {
            if (target.size() > MAX_DAILY_SLOTS_FOR_CHECKBOXES) {
                break;
            }
            target.add(zdt.toLocalTime().withNano(0));
        }
    }

    private static List<ZonedDateTime> applyIntradayFilter(List<ZonedDateTime> rawFireTimes,
                                                           String filterMode,
                                                           int lastCount,
                                                           Set<String> selectedSlotSet,
                                                           List<String> warnings) {
        if (BackfillIntradayFilter.MODE_ALL.equals(filterMode) || rawFireTimes.isEmpty()) {
            return rawFireTimes;
        }
        if (BackfillIntradayFilter.MODE_LAST_N.equals(filterMode)) {
            Map<LocalDate, List<ZonedDateTime>> byDay = new LinkedHashMap<>();
            for (ZonedDateTime zdt : rawFireTimes) {
                byDay.computeIfAbsent(zdt.toLocalDate(), k -> new ArrayList<>()).add(zdt);
            }
            List<ZonedDateTime> kept = new ArrayList<>();
            for (List<ZonedDateTime> dayPoints : byDay.values()) {
                int from = Math.max(0, dayPoints.size() - lastCount);
                kept.addAll(dayPoints.subList(from, dayPoints.size()));
            }
            return kept;
        }
        if (BackfillIntradayFilter.MODE_SELECTED_TIMES.equals(filterMode)) {
            if (selectedSlotSet.isEmpty()) {
                warnings.add("已启用指定每日时刻筛选，请至少勾选一个时刻点。");
                return List.of();
            }
            return rawFireTimes.stream()
                    .filter(zdt -> selectedSlotSet.contains(formatTimeSlot(zdt.toLocalTime())))
                    .toList();
        }
        return rawFireTimes;
    }

    static String formatTimeSlot(LocalTime time) {
        LocalTime normalized = time.withNano(0);
        return normalized.getSecond() == 0
                ? TIME_HM_FMT.format(normalized)
                : TIME_HMS_FMT.format(normalized);
    }

    private static boolean hasDuplicateDates(List<ZonedDateTime> fireTimes) {
        Set<LocalDate> seen = new HashSet<>();
        for (ZonedDateTime zdt : fireTimes) {
            if (!seen.add(zdt.toLocalDate())) {
                return true;
            }
        }
        return false;
    }
}
