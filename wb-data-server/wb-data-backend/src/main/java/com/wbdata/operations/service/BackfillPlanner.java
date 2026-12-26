package com.wbdata.operations.service;

import com.cronutils.model.time.ExecutionTime;
import com.wbdata.offline.entity.WbOfflineFlowDependency;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.operations.dto.BackfillPreviewResponse;
import com.wbdata.operations.entity.WbBackfillBatch;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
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

/**
 * 批量补数规划器：负责计算业务期时间点列表、同分支下游拓扑图与选定子图的依赖关系。
 */
final class BackfillPlanner {

    static final int MAX_PERIODS = 100;
    static final int MAX_TOTAL_INSTANCES = 500;
    static final int MAX_CONCURRENCY = 5;
    static final String DEFAULT_TIMEZONE = "Asia/Shanghai";

    private static final DateTimeFormatter KEY_DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter KEY_DATETIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter LOCAL_DATETIME_SPACE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter LOCAL_DATETIME_SEC_SPACE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private BackfillPlanner() {
    }

    record TimePlanResult(
            String schedulePeriod,
            String scheduleCron,
            String timezone,
            boolean fallbackManualDaily,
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
        ZoneId zone = resolveZone(rootFlow.getScheduleTimezone());
        ZonedDateTime start = parseBoundary(startRaw, zone, false);
        ZonedDateTime end = parseBoundary(endRaw, zone, true);
        if (end.isBefore(start)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "结束时间不能早于开始时间");
        }

        List<String> warnings = new ArrayList<>();
        String rawPeriod = rootFlow.getSchedulePeriod() == null ? "" : rootFlow.getSchedulePeriod().trim().toUpperCase(Locale.ROOT);
        String cron = rootFlow.getScheduleCron() == null ? "" : rootFlow.getScheduleCron().trim();
        Optional<ExecutionTime> cronTime = (!cron.isEmpty()) ? OperationsScheduleWindows.cronTime(cron) : Optional.empty();

        List<ZonedDateTime> fireTimes = new ArrayList<>();
        boolean fallbackManualDaily = false;
        boolean exceeded = false;
        String resolvedPeriod;

        if (cronTime.isPresent()) {
            resolvedPeriod = rawPeriod.isEmpty() ? "CRON" : rawPeriod;
            ExecutionTime et = cronTime.get();
            ZonedDateTime cursor = start.minusSeconds(1);
            while (true) {
                Optional<ZonedDateTime> next = et.nextExecution(cursor);
                if (next.isEmpty() || next.get().isAfter(end)) {
                    break;
                }
                fireTimes.add(next.get());
                if (fireTimes.size() > MAX_PERIODS) {
                    exceeded = true;
                    break;
                }
                cursor = next.get();
            }
        } else {
            fallbackManualDaily = true;
            resolvedPeriod = "MANUAL_DAILY";
            warnings.add("起点任务未配置标准定时调度，已按每日计划时间生成补数时间点。");
            ZonedDateTime cursor = start;
            while (!cursor.isAfter(end)) {
                fireTimes.add(cursor);
                if (fireTimes.size() > MAX_PERIODS) {
                    exceeded = true;
                    break;
                }
                cursor = cursor.plusDays(1);
            }
        }

        if (exceeded) {
            fireTimes = new ArrayList<>(fireTimes.subList(0, MAX_PERIODS));
            warnings.add("选定区间超过单批次最大业务期上限（" + MAX_PERIODS + " 期），请缩小时间范围。");
        }

        if (WbBackfillBatch.ORDER_DESC.equals(normalizeRunOrder(runOrder))) {
            Collections.reverse(fireTimes);
        }

        boolean dateTimeKey = "HOURLY".equals(resolvedPeriod) || "CUSTOM".equals(resolvedPeriod) || hasDuplicateDates(fireTimes);
        List<BackfillPreviewResponse.TimePoint> points = new ArrayList<>(fireTimes.size());
        for (int i = 0; i < fireTimes.size(); i++) {
            ZonedDateTime zdt = fireTimes.get(i);
            String key = dateTimeKey ? KEY_DATETIME_FMT.format(zdt) : KEY_DATE_FMT.format(zdt);
            points.add(new BackfillPreviewResponse.TimePoint(i, key, zdt.toInstant().toString()));
        }

        return new TimePlanResult(
                resolvedPeriod,
                cron.isEmpty() ? null : cron,
                zone.getId(),
                fallbackManualDaily,
                points,
                exceeded,
                warnings
        );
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
