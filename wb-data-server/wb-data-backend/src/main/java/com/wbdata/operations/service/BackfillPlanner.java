package com.wbdata.operations.service;

import com.cronutils.model.time.ExecutionTime;
import com.wbdata.offline.entity.WbOfflineFlowDependency;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.operations.dto.BackfillIntradayFilter;
import com.wbdata.operations.dto.BackfillPreviewResponse;
import com.wbdata.operations.dto.BackfillTimeRange;
import com.wbdata.operations.entity.WbBackfillBatch;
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
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeSet;

/**
 * 批量补数规划器：负责计算业务期时间点列表、同分支下游拓扑图与选定子图的依赖关系。
 */
final class BackfillPlanner {

    static final int MAX_PERIODS = 366;
    static final int MAX_TOTAL_INSTANCES = 2000;
    static final int MAX_CONCURRENCY = 5;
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

    record ResolvedRange(ZonedDateTime start, ZonedDateTime end, String rawStart, String rawEnd) {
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
            warnings.add("起点任务未配置标准定时调度，已按每日计划时间生成补数时间点。");
            int rawScanCount = 0;
            outer:
            for (ResolvedRange range : ranges) {
                ZonedDateTime cursor = range.start();
                while (!cursor.isAfter(range.end())) {
                    rawMatchedSet.add(cursor);
                    rawScanCount++;
                    if (rawScanCount > effectiveMaxPeriods && BackfillIntradayFilter.MODE_ALL.equals(filterMode)) {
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

        // Probe daily slots from cron + matched points so intraday UI knows available slots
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

        // Apply intraday filter
        List<ZonedDateTime> filteredTimes = applyIntradayFilter(
                rawFireTimes, filterMode, lastCount, selectedSlotSet, warnings);

        // Apply manual single-point exclusions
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
            warnings.add("选定区间超过单批次最大业务期上限（" + effectiveMaxPeriods + " 期），请缩小时间范围或开启日内筛选。");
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
            String text = raw.trim();
            try {
                LocalTime parsed = text.length() <= 5
                        ? LocalTime.parse(text, TIME_HM_FMT)
                        : LocalTime.parse(text, TIME_HMS_FMT);
                slots.add(formatTimeSlot(parsed));
            } catch (DateTimeParseException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的时刻点格式: " + text);
            }
        }
        return slots;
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

    static List<BackfillPreviewResponse.FlowNode> planFlowGraph(WbOfflineFlowIndex rootFlow,
                                                                List<WbOfflineFlowIndex> branchFlows,
                                                                List<WbOfflineFlowDependency> branchDeps,
                                                                boolean includeDownstream,
                                                                List<String> requestedSelectedIds) {
        Map<String, WbOfflineFlowIndex> byFlowId = new LinkedHashMap<>();
        for (WbOfflineFlowIndex flow : branchFlows) {
            if (flow != null && flow.getFlowId() != null && !flow.getFlowId().isBlank()) {
                byFlowId.put(flow.getFlowId(), flow);
            }
        }
        String rootId = rootFlow.getFlowId();
        byFlowId.putIfAbsent(rootId, rootFlow);

        if (!includeDownstream) {
            return List.of(new BackfillPreviewResponse.FlowNode(
                    rootId,
                    rootFlow.getFlowPath(),
                    0,
                    true,
                    true,
                    List.of()
            ));
        }

        // Build intra-group, intra-branch directed edges
        Adjacency adj = buildIntraGroupAdjacency(rootFlow.getGroupId(), byFlowId.keySet(), branchDeps);
        Map<String, Set<String>> downstreamAdj = adj.downstream();
        Map<String, Set<String>> upstreamAdj = adj.upstream();

        // BFS from root to collect all reachable downstream flows
        Set<String> reachable = new LinkedHashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        reachable.add(rootId);
        queue.add(rootId);
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            for (String next : downstreamAdj.getOrDefault(cur, Set.of())) {
                if (reachable.add(next)) {
                    queue.add(next);
                }
            }
        }

        // Kahn topological sort on reachable subgraph (root always pinned first)
        Map<String, Integer> inDegree = new HashMap<>();
        for (String id : reachable) {
            inDegree.put(id, 0);
        }
        for (String u : reachable) {
            for (String v : downstreamAdj.getOrDefault(u, Set.of())) {
                if (reachable.contains(v)) {
                    inDegree.merge(v, 1, Integer::sum);
                }
            }
        }
        // Ignore any edge pointing back into root (safety against malformed cycles)
        inDegree.put(rootId, 0);

        PriorityQueue<String> ready = new PriorityQueue<>(
                Comparator.<String, Boolean>comparing(id -> !rootId.equals(id)).thenComparing(Comparator.naturalOrder()));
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
                if (!reachable.contains(v) || rootId.equals(v)) {
                    continue;
                }
                int nextDeg = inDegree.merge(v, -1, Integer::sum);
                if (nextDeg == 0) {
                    ready.add(v);
                }
            }
        }
        // Append any remaining cyclic nodes deterministically (should not happen in valid DAGs)
        for (String id : reachable) {
            if (!topoOrder.contains(id)) {
                topoOrder.add(id);
            }
        }

        Set<String> selectedSet = new HashSet<>();
        selectedSet.add(rootId);
        if (requestedSelectedIds == null || requestedSelectedIds.isEmpty()) {
            selectedSet.addAll(topoOrder);
        } else {
            for (String id : requestedSelectedIds) {
                if (id != null && reachable.contains(id.trim())) {
                    selectedSet.add(id.trim());
                }
            }
        }

        // Compute nearest selected upstream ancestors inside the reachable subgraph so skipping
        // an intermediate node still preserves transitive ordering.
        List<BackfillPreviewResponse.FlowNode> result = new ArrayList<>(topoOrder.size());
        for (int i = 0; i < topoOrder.size(); i++) {
            String flowId = topoOrder.get(i);
            WbOfflineFlowIndex flow = byFlowId.get(flowId);
            List<String> upstreams = resolveNearestSelectedUpstreams(flowId, rootId, reachable, selectedSet, upstreamAdj);
            result.add(new BackfillPreviewResponse.FlowNode(
                    flowId,
                    flow.getFlowPath(),
                    i,
                    rootId.equals(flowId),
                    selectedSet.contains(flowId),
                    upstreams
            ));
        }
        return result;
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
                                                                String rootId,
                                                                Set<String> reachable,
                                                                Set<String> selectedSet,
                                                                Map<String, Set<String>> upstreamAdj) {
        if (rootId.equals(flowId)) {
            return List.of();
        }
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
