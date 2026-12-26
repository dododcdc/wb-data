package com.wbdata.operations.service;

import com.wbdata.git.dto.GitSyncConfigResponse;
import com.wbdata.git.service.GitSyncConfigService;
import com.wbdata.group.dto.GroupOwnerInfo;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.offline.entity.WbOfflineFlowDependency;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionPage;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.mapper.WbOfflineFlowDependencyMapper;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import com.wbdata.operations.dto.OperationsTopologyResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 运维中心全局依赖全景图服务：
 * 按分支加载项目组全部已发布任务及其同组上下游依赖关系，并批量拉取指定业务日期的 Kestra 执行态进行染色汇总。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OperationsTopologyService {

    static final String DEFAULT_TIMEZONE = "Asia/Shanghai";
    static final String STATUS_NOT_RUN = "NOT_RUN";
    private static final int MAX_KESTRA_PAGES = 10;
    private static final int KESTRA_PAGE_SIZE = 200;

    private final WbOfflineFlowIndexMapper flowIndexMapper;
    private final WbOfflineFlowDependencyMapper dependencyMapper;
    private final GitSyncConfigService gitSyncConfigService;
    private final KestraClient kestraClient;

    @Nullable
    private GroupOwnerService groupOwnerService;

    @Autowired(required = false)
    public void setGroupOwnerService(@Nullable GroupOwnerService groupOwnerService) {
        this.groupOwnerService = groupOwnerService;
    }

    public OperationsTopologyResponse getTopology(Long groupId,
                                                  @Nullable String requestedBranch,
                                                  @Nullable String requestedDate) {
        ZoneId zone = ZoneId.of(DEFAULT_TIMEZONE);
        LocalDate targetDate = parseDate(requestedDate, zone);

        List<GitSyncConfigResponse> enabledConfigs = gitSyncConfigService.listEnabledSyncConfigs(groupId).stream()
                .filter(c -> c != null && !isBlank(c.branch()) && !isBlank(c.namespace()))
                .toList();
        List<String> syncedBranches = enabledConfigs.stream()
                .map(GitSyncConfigResponse::branch)
                .distinct()
                .toList();

        if (enabledConfigs.isEmpty()) {
            return new OperationsTopologyResponse(
                    isBlank(requestedBranch) ? "" : requestedBranch.trim(),
                    List.of(),
                    "",
                    targetDate.toString(),
                    zone.getId(),
                    new OperationsTopologyResponse.StatusSummary(0, 0, 0, 0, 0, 0),
                    List.of(),
                    List.of()
            );
        }

        GitSyncConfigResponse selectedConfig = resolveSyncConfig(enabledConfigs, requestedBranch);
        List<WbOfflineFlowIndex> flows = flowIndexMapper.findByGroupAndBranch(groupId, selectedConfig.branch()).stream()
                .filter(f -> f != null && !isBlank(f.getFlowId()))
                .sorted(Comparator.comparing(WbOfflineFlowIndex::getFlowId))
                .toList();

        if (flows.isEmpty()) {
            return new OperationsTopologyResponse(
                    selectedConfig.branch(),
                    syncedBranches,
                    selectedConfig.namespace(),
                    targetDate.toString(),
                    zone.getId(),
                    new OperationsTopologyResponse.StatusSummary(0, 0, 0, 0, 0, 0),
                    List.of(),
                    List.of()
            );
        }

        Set<String> flowIdSet = new LinkedHashSet<>();
        Set<Long> ownerIds = new LinkedHashSet<>();
        List<Long> flowIndexIds = new ArrayList<>(flows.size());
        for (WbOfflineFlowIndex f : flows) {
            flowIdSet.add(f.getFlowId());
            flowIndexIds.add(f.getId());
            if (f.getOwnerUserId() != null) {
                ownerIds.add(f.getOwnerUserId());
            }
        }

        List<WbOfflineFlowDependency> deps = dependencyMapper.findByFlowIndexIds(flowIndexIds);
        Map<String, Integer> downstreamCounts = BackfillPlanner.countDownstreamsByFlow(groupId, flows, deps);

        Map<String, Set<String>> intraUpstreams = new HashMap<>();
        Map<String, Integer> externalUpstreamCounts = new HashMap<>();
        Set<String> seenEdgeKeys = new LinkedHashSet<>();
        List<OperationsTopologyResponse.TopologyEdge> edges = new ArrayList<>();

        for (WbOfflineFlowDependency dep : deps) {
            if (dep == null || isBlank(dep.getUpstreamFlowId()) || isBlank(dep.getDownstreamFlowId())) {
                continue;
            }
            if (!groupId.equals(dep.getDownstreamGroupId()) || !flowIdSet.contains(dep.getDownstreamFlowId())) {
                continue;
            }
            if (groupId.equals(dep.getUpstreamGroupId()) && flowIdSet.contains(dep.getUpstreamFlowId())
                    && !dep.getUpstreamFlowId().equals(dep.getDownstreamFlowId())) {
                String key = dep.getUpstreamFlowId() + "->" + dep.getDownstreamFlowId();
                if (seenEdgeKeys.add(key)) {
                    edges.add(new OperationsTopologyResponse.TopologyEdge(dep.getUpstreamFlowId(), dep.getDownstreamFlowId()));
                    intraUpstreams.computeIfAbsent(dep.getDownstreamFlowId(), k -> new HashSet<>())
                            .add(dep.getUpstreamFlowId());
                }
            } else if (!groupId.equals(dep.getUpstreamGroupId())) {
                externalUpstreamCounts.merge(dep.getDownstreamFlowId(), 1, Integer::sum);
            }
        }

        Map<Long, GroupOwnerInfo> ownerMap = (groupOwnerService == null || ownerIds.isEmpty())
                ? Map.of()
                : groupOwnerService.resolveOwners(groupId, ownerIds);

        Map<String, FlowDayStats> statsByFlow = fetchDayExecutionStats(selectedConfig.namespace(), targetDate, zone);

        int successCount = 0;
        int failedCount = 0;
        int runningCount = 0;
        int stoppedCount = 0;
        int notRunCount = 0;

        List<OperationsTopologyResponse.TopologyFlowNode> nodes = new ArrayList<>(flows.size());
        for (WbOfflineFlowIndex f : flows) {
            FlowDayStats stats = statsByFlow.get(f.getFlowId());
            String latestStatus = stats == null ? STATUS_NOT_RUN : stats.latestStatus;
            switch (classifyBucket(latestStatus)) {
                case SUCCESS -> successCount++;
                case FAILED -> failedCount++;
                case RUNNING -> runningCount++;
                case STOPPED -> stoppedCount++;
                case NOT_RUN -> notRunCount++;
            }
            GroupOwnerInfo owner = f.getOwnerUserId() == null ? null : ownerMap.get(f.getOwnerUserId());
            nodes.add(new OperationsTopologyResponse.TopologyFlowNode(
                    f.getFlowId(),
                    f.getFlowPath(),
                    BackfillService.isScheduledFlow(f),
                    f.getSchedulePeriod(),
                    f.getScheduleCron(),
                    Boolean.TRUE.equals(f.getScheduleEnabled()),
                    f.getOwnerUserId(),
                    owner == null ? null : owner.displayName(),
                    owner == null ? null : owner.username(),
                    intraUpstreams.getOrDefault(f.getFlowId(), Set.of()).size(),
                    externalUpstreamCounts.getOrDefault(f.getFlowId(), 0),
                    downstreamCounts.getOrDefault(f.getFlowId(), 0),
                    latestStatus,
                    stats == null ? null : stats.latestExecutionId,
                    stats == null ? null : stats.latestStartDate,
                    stats == null ? null : stats.latestEndDate,
                    stats == null ? null : stats.latestDurationMs,
                    stats == null ? 0 : stats.runCount,
                    stats == null ? 0 : stats.failedCount
            ));
        }

        return new OperationsTopologyResponse(
                selectedConfig.branch(),
                syncedBranches,
                selectedConfig.namespace(),
                targetDate.toString(),
                zone.getId(),
                new OperationsTopologyResponse.StatusSummary(
                        nodes.size(), successCount, failedCount, runningCount, stoppedCount, notRunCount
                ),
                nodes,
                edges
        );
    }

    private GitSyncConfigResponse resolveSyncConfig(List<GitSyncConfigResponse> enabledConfigs,
                                                    @Nullable String requestedBranch) {
        if (!isBlank(requestedBranch)) {
            String trimmed = requestedBranch.trim();
            for (GitSyncConfigResponse cfg : enabledConfigs) {
                if (trimmed.equals(cfg.branch())) {
                    return cfg;
                }
            }
        }
        // Prefer main / prod branch by default
        for (GitSyncConfigResponse cfg : enabledConfigs) {
            if ("main".equals(cfg.branch())) {
                return cfg;
            }
        }
        return enabledConfigs.getFirst();
    }

    private LocalDate parseDate(@Nullable String raw, ZoneId zone) {
        if (isBlank(raw)) {
            return LocalDate.now(zone);
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效日期格式，请使用 YYYY-MM-DD: " + raw);
        }
    }

    private static final class FlowDayStats {
        String latestStatus;
        String latestExecutionId;
        Instant latestStartDate;
        Instant latestEndDate;
        Long latestDurationMs;
        int runCount;
        int failedCount;
    }

    private Map<String, FlowDayStats> fetchDayExecutionStats(String namespace, LocalDate date, ZoneId zone) {
        Instant from = date.atStartOfDay(zone).toInstant();
        Instant to = date.plusDays(1).atStartOfDay(zone).toInstant().minusSeconds(1);

        Map<String, String> filters = new LinkedHashMap<>();
        filters.put("filters[namespace][EQUALS]", namespace);
        filters.put("startDate", DateTimeFormatter.ISO_INSTANT.format(from.truncatedTo(ChronoUnit.SECONDS)));
        filters.put("endDate", DateTimeFormatter.ISO_INSTANT.format(to.truncatedTo(ChronoUnit.SECONDS)));

        Map<String, FlowDayStats> map = new HashMap<>();
        for (int page = 1; page <= MAX_KESTRA_PAGES; page++) {
            KestraExecutionPage result;
            try {
                result = kestraClient.searchExecutionsPage(
                        filters, page, KESTRA_PAGE_SIZE, OperationsExecutionContext.SORT_START_DATE_DESC);
            } catch (RuntimeException ex) {
                log.warn("拉取全景图当日执行记录失败 namespace={}, date={}, page={}: {}",
                        namespace, date, page, ex.getMessage());
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "查询 Kestra 执行记录失败，请稍后重试", ex);
            }
            List<KestraExecutionSnapshot> rows = result == null ? List.of() : result.results();
            if (rows == null || rows.isEmpty()) {
                break;
            }
            for (KestraExecutionSnapshot snap : rows) {
                if (snap == null || isBlank(snap.flowId())) {
                    continue;
                }
                String effectiveStatus = OperationsForceSuccess.effectiveStatus(snap);
                FlowDayStats stats = map.computeIfAbsent(snap.flowId(), k -> new FlowDayStats());
                stats.runCount++;
                if (classifyBucket(effectiveStatus) == StatusBucket.FAILED) {
                    stats.failedCount++;
                }
                // Results are ordered startDate DESC; first encountered is latest (also guard with instant compare)
                if (stats.latestExecutionId == null || isNewer(snap.startDate(), stats.latestStartDate)) {
                    stats.latestExecutionId = snap.id();
                    stats.latestStatus = effectiveStatus == null ? STATUS_NOT_RUN : effectiveStatus.toUpperCase(Locale.ROOT);
                    stats.latestStartDate = snap.startDate();
                    stats.latestEndDate = snap.endDate();
                    stats.latestDurationMs = computeDurationMs(snap.startDate(), snap.endDate());
                }
            }
            if (rows.size() < KESTRA_PAGE_SIZE) {
                break;
            }
        }
        return map;
    }

    private static boolean isNewer(@Nullable Instant candidate, @Nullable Instant current) {
        if (candidate == null) {
            return false;
        }
        return current == null || candidate.isAfter(current);
    }

    private static Long computeDurationMs(@Nullable Instant start, @Nullable Instant end) {
        if (start == null || end == null || end.isBefore(start)) {
            return null;
        }
        return Duration.between(start, end).toMillis();
    }

    enum StatusBucket {
        SUCCESS,
        FAILED,
        RUNNING,
        STOPPED,
        NOT_RUN
    }

    static StatusBucket classifyBucket(@Nullable String status) {
        if (status == null || status.isBlank() || STATUS_NOT_RUN.equalsIgnoreCase(status)) {
            return StatusBucket.NOT_RUN;
        }
        return switch (status.trim().toUpperCase(Locale.ROOT)) {
            case "SUCCESS", "WARNING", "FORCE_SUCCESS" -> StatusBucket.SUCCESS;
            case "FAILED" -> StatusBucket.FAILED;
            case "RUNNING", "CREATED", "QUEUED", "RESTARTED", "RETRYING", "PAUSED" -> StatusBucket.RUNNING;
            case "KILLED", "CANCELLED" -> StatusBucket.STOPPED;
            default -> StatusBucket.NOT_RUN;
        };
    }

    private static boolean isBlank(@Nullable String val) {
        return val == null || val.isBlank();
    }
}
