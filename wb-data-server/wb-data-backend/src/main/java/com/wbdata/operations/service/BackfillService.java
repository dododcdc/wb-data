package com.wbdata.operations.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.git.dto.GitSyncConfigResponse;
import com.wbdata.git.service.GitSyncConfigService;
import com.wbdata.offline.entity.WbOfflineFlowDependency;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.kestra.KestraLogEntry;
import com.wbdata.offline.kestra.KestraTaskRunSnapshot;
import com.wbdata.offline.mapper.WbOfflineFlowDependencyMapper;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import com.wbdata.offline.parameter.dto.FlowParameterSnapshot;
import com.wbdata.offline.parameter.service.ExecutionParameterSnapshotRegistry;
import com.wbdata.offline.parameter.service.ExecutionTimeContext;
import com.wbdata.offline.parameter.service.FlowParameterMetadata;
import com.wbdata.operations.dto.BackfillBatchDetailResponse;
import com.wbdata.operations.dto.BackfillBatchFilter;
import com.wbdata.operations.dto.BackfillBatchListResponse;
import com.wbdata.operations.dto.BackfillBatchSummaryResponse;
import com.wbdata.operations.dto.BackfillCandidateFlowResponse;
import com.wbdata.operations.dto.BackfillCreatorSummary;
import com.wbdata.operations.dto.BackfillIntradayFilter;
import com.wbdata.operations.dto.BackfillItemResponse;
import com.wbdata.operations.dto.BackfillPreviewRequest;
import com.wbdata.operations.dto.BackfillPreviewResponse;
import com.wbdata.operations.dto.BackfillTimeRange;
import com.wbdata.operations.dto.CreateBackfillRequest;
import com.wbdata.operations.entity.WbBackfillBatch;
import com.wbdata.operations.entity.WbBackfillItem;
import com.wbdata.operations.mapper.WbBackfillBatchMapper;
import com.wbdata.operations.mapper.WbBackfillItemMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 离线任务批量补数核心服务：
 * - 提供候选任务查询、补数计划预览、批次创建、暂停/恢复/取消/失败重试；
 * - 推进活跃补数批次的状态机，严格保证同业务期内拓扑依赖顺序与最大并发度控制。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BackfillService {

    static final String LABEL_BACKFILL_BATCH_ID = "wbdataBackfillBatchId";
    static final String LABEL_BACKFILL_ITEM_ID = "wbdataBackfillItemId";
    static final String LABEL_BACKFILL_KEY = "wbdataBackfillKey";
    static final String BYPASS_GATE_INPUT = "wbdata_bypass_gate";

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {
    };

    private final WbBackfillBatchMapper batchMapper;
    private final WbBackfillItemMapper itemMapper;
    private final WbOfflineFlowIndexMapper flowIndexMapper;
    private final WbOfflineFlowDependencyMapper dependencyMapper;
    private final GitSyncConfigService gitSyncConfigService;
    private final KestraClient kestraClient;
    private final ExecutionParameterSnapshotRegistry parameterSnapshotRegistry;
    private final ObjectMapper objectMapper;

    @Value("${wbdata.backfill.max-periods:366}")
    private int maxPeriods = BackfillPlanner.MAX_PERIODS;

    @Value("${wbdata.backfill.max-total-instances:2000}")
    private int maxTotalInstances = BackfillPlanner.MAX_TOTAL_INSTANCES;

    private final ConcurrentHashMap<Long, ReentrantLock> batchLocks = new ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.wbdata.common.concurrency.DistributedLockExecutor distributedLockExecutor;

    private static final DateTimeFormatter FILTER_LOCAL_DATETIME_SEC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter FILTER_LOCAL_DATETIME_MIN_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    static boolean isScheduledFlow(WbOfflineFlowIndex flow) {
        return flow != null
                && Boolean.TRUE.equals(flow.getHasSchedule())
                && flow.getScheduleCron() != null
                && !flow.getScheduleCron().isBlank();
    }

    public List<BackfillCandidateFlowResponse> listCandidates(Long groupId, String branch) {
        GitSyncConfigResponse syncConfig = resolveEnabledSyncConfig(groupId, branch);
        List<WbOfflineFlowIndex> flows = flowIndexMapper.findByGroupAndBranch(groupId, syncConfig.branch())
                .stream()
                .filter(f -> f != null && !isBlank(f.getFlowId()) && isScheduledFlow(f))
                .toList();
        if (flows.isEmpty()) {
            return List.of();
        }
        List<Long> flowIndexIds = flows.stream().map(WbOfflineFlowIndex::getId).toList();
        List<WbOfflineFlowDependency> deps = dependencyMapper.findByFlowIndexIds(flowIndexIds);
        Map<String, Integer> downstreamCounts = BackfillPlanner.countDownstreamsByFlow(groupId, flows, deps);

        return flows.stream()
                .sorted(Comparator.comparing(WbOfflineFlowIndex::getFlowId))
                .map(f -> new BackfillCandidateFlowResponse(
                        f.getFlowId(),
                        f.getFlowPath(),
                        f.getBranch(),
                        syncConfig.namespace(),
                        Boolean.TRUE.equals(f.getHasSchedule()),
                        Boolean.TRUE.equals(f.getScheduleEnabled()),
                        f.getSchedulePeriod(),
                        f.getScheduleCron(),
                        f.getScheduleTimezone(),
                        downstreamCounts.getOrDefault(f.getFlowId(), 0)
                ))
                .toList();
    }

    private record PlanContext(
            GitSyncConfigResponse syncConfig,
            List<WbOfflineFlowIndex> rootFlows,
            Map<String, WbOfflineFlowIndex> flowById,
            BackfillPlanner.BatchExecutionPlan executionPlan
    ) {
    }

    private List<String> resolveRootFlowIds(String singleRootFlowId, List<String> multiRootFlowIds) {
        Set<String> ids = new java.util.LinkedHashSet<>();
        if (multiRootFlowIds != null) {
            for (String id : multiRootFlowIds) {
                if (!isBlank(id)) {
                    ids.add(id.trim());
                }
            }
        }
        if (ids.isEmpty() && !isBlank(singleRootFlowId)) {
            ids.add(singleRootFlowId.trim());
        }
        if (ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请至少选择一个起点任务");
        }
        if (ids.size() > BackfillPlanner.MAX_ROOT_FLOWS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "单批次最多支持选择 " + BackfillPlanner.MAX_ROOT_FLOWS + " 个起点任务");
        }
        return List.copyOf(ids);
    }

    private PlanContext buildPlanContext(Long groupId,
                                         String branch,
                                         String rootFlowId,
                                         List<String> rootFlowIds,
                                         boolean includeDownstream,
                                         Integer maxDownstreamDepth,
                                         List<String> selectedFlowIds,
                                         String startTime,
                                         String endTime,
                                         List<BackfillTimeRange> timeRanges,
                                         BackfillIntradayFilter intradayFilter,
                                         List<String> excludedPlannedTimes,
                                         List<String> excludedItemKeys,
                                         String runOrder) {
        GitSyncConfigResponse syncConfig = resolveEnabledSyncConfig(groupId, branch);
        List<String> resolvedRootIds = resolveRootFlowIds(rootFlowId, rootFlowIds);
        List<WbOfflineFlowIndex> allBranchFlows = flowIndexMapper.findByGroupAndBranch(groupId, syncConfig.branch());
        Map<String, WbOfflineFlowIndex> allFlowById = new LinkedHashMap<>();
        List<WbOfflineFlowIndex> scheduledFlows = new ArrayList<>();
        Map<String, WbOfflineFlowIndex> flowById = new LinkedHashMap<>();
        for (WbOfflineFlowIndex f : allBranchFlows) {
            if (f != null && !isBlank(f.getFlowId())) {
                allFlowById.put(f.getFlowId(), f);
                if (isScheduledFlow(f)) {
                    scheduledFlows.add(f);
                    flowById.put(f.getFlowId(), f);
                }
            }
        }
        List<WbOfflineFlowIndex> roots = new ArrayList<>(resolvedRootIds.size());
        for (String id : resolvedRootIds) {
            WbOfflineFlowIndex found = allFlowById.get(id);
            if (found == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到任务: " + id);
            }
            if (!isScheduledFlow(found)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "任务 " + id + " 未配置定时调度，暂不支持发起补数（请先配置定时调度并发布同步）");
            }
            roots.add(found);
        }
        List<WbOfflineFlowDependency> branchDeps = scheduledFlows.isEmpty()
                ? List.of()
                : dependencyMapper.findByFlowIndexIds(scheduledFlows.stream().map(WbOfflineFlowIndex::getId).toList());
        BackfillPlanner.BatchExecutionPlan executionPlan = BackfillPlanner.planBatchExecution(
                roots,
                scheduledFlows,
                branchDeps,
                includeDownstream,
                maxDownstreamDepth,
                selectedFlowIds,
                startTime,
                endTime,
                timeRanges,
                intradayFilter,
                excludedPlannedTimes,
                excludedItemKeys,
                runOrder,
                maxPeriods
        );
        return new PlanContext(syncConfig, roots, flowById, executionPlan);
    }

    public BackfillPreviewResponse preview(Long groupId, BackfillPreviewRequest request) {
        if (request == null || isBlank(request.branch())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择分支和起点任务");
        }
        PlanContext plan = buildPlanContext(
                groupId,
                request.branch(),
                request.rootFlowId(),
                request.rootFlowIds(),
                Boolean.TRUE.equals(request.includeDownstream()),
                request.maxDownstreamDepth(),
                request.selectedFlowIds(),
                request.startTime(),
                request.endTime(),
                request.timeRanges(),
                request.intradayFilter(),
                null,
                null,
                request.runOrder()
        );

        BackfillPlanner.BatchExecutionPlan exec = plan.executionPlan();
        int totalInstances = exec.instances().size();
        List<String> warnings = new ArrayList<>(exec.warnings());
        if (totalInstances == 0) {
            warnings.add("选定时间范围内未匹配到任何计划执行实例。");
        }
        if (totalInstances > maxTotalInstances) {
            warnings.add("总实例数 " + totalInstances + " 超过单批次上限（" + maxTotalInstances + "），请缩小时间范围、开启日内筛选或减少下游任务。");
        }

        WbOfflineFlowIndex primaryRoot = plan.rootFlows().get(0);
        return new BackfillPreviewResponse(
                plan.syncConfig().branch(),
                plan.syncConfig().namespace(),
                primaryRoot.getFlowId(),
                primaryRoot.getFlowPath(),
                exec.rootFlowIds(),
                exec.schedulePeriod(),
                exec.scheduleCron(),
                exec.timezone(),
                exec.fallbackManualDaily(),
                exec.supportsIntradayFilter(),
                exec.dailyTimeSlots(),
                maxPeriods,
                maxTotalInstances,
                exec.flowNodes(),
                exec.flowEdges(),
                exec.timePoints(),
                exec.instances(),
                totalInstances,
                warnings
        );
    }

    public BackfillBatchDetailResponse triggerInitialAdvanceAndGetDetail(Long groupId, Long batchId) {
        try {
            advanceBatch(batchId);
        } catch (RuntimeException ex) {
            log.warn("新建补数批次 {} 后首次推进异常，将由后台调度重试: {}", batchId, ex.getMessage());
        }
        return getBatchDetail(groupId, batchId);
    }

    @Transactional
    public WbBackfillBatch createBatch(Long groupId,
                                       Long userId,
                                       String userDisplayName,
                                       CreateBackfillRequest request) {
        if (request == null || isBlank(request.branch())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择分支和起点任务");
        }
        int maxConcurrency = request.maxConcurrency() == null ? 1 : request.maxConcurrency();
        if (maxConcurrency < 1 || maxConcurrency > BackfillPlanner.MAX_CONCURRENCY) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "并发度需在 1 ~ " + BackfillPlanner.MAX_CONCURRENCY + " 之间");
        }
        String runOrder = BackfillPlanner.normalizeRunOrder(request.runOrder());
        String failurePolicy = BackfillPlanner.normalizeFailurePolicy(request.failurePolicy());
        boolean includeDownstream = Boolean.TRUE.equals(request.includeDownstream());
        boolean bypassExternalGate = request.bypassExternalGate() == null || request.bypassExternalGate();

        PlanContext plan = buildPlanContext(
                groupId,
                request.branch(),
                request.rootFlowId(),
                request.rootFlowIds(),
                includeDownstream,
                request.maxDownstreamDepth(),
                request.selectedFlowIds(),
                request.startTime(),
                request.endTime(),
                request.timeRanges(),
                request.intradayFilter(),
                request.excludedPlannedTimes(),
                request.excludedItemKeys(),
                runOrder
        );
        GitSyncConfigResponse syncConfig = plan.syncConfig();
        WbOfflineFlowIndex primaryRoot = plan.rootFlows().get(0);
        BackfillPlanner.BatchExecutionPlan exec = plan.executionPlan();
        List<BackfillPreviewResponse.FlowNode> selectedNodes = exec.flowNodes().stream()
                .filter(BackfillPreviewResponse.FlowNode::selected)
                .toList();
        Map<String, BackfillPreviewResponse.FlowNode> nodeByFlowId = new LinkedHashMap<>();
        for (BackfillPreviewResponse.FlowNode node : selectedNodes) {
            nodeByFlowId.put(node.flowId(), node);
        }

        if (exec.periodLimitExceeded()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "选定时间区间超过单任务最大业务期上限（" + maxPeriods + " 期）");
        }
        if (exec.instances().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "选定时间范围内未匹配到任何计划执行实例");
        }
        int totalItems = exec.instances().size();
        if (totalItems > maxTotalInstances) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "总补数实例数（" + totalItems + "）超过单批次上限（" + maxTotalInstances + "）");
        }

        List<String> selectedFlowIds = selectedNodes.stream().map(BackfillPreviewResponse.FlowNode::flowId).toList();
        List<String> plannedTimes = exec.timePoints().stream().map(BackfillPreviewResponse.TimePoint::plannedTime).toList();

        String batchName = isBlank(request.name())
                ? buildDefaultName(exec.rootFlowIds(), exec.timePoints())
                : request.name().trim();
        if (batchName.length() > 128) {
            batchName = batchName.substring(0, 128);
        }

        LocalDateTime now = LocalDateTime.now();
        WbBackfillBatch batch = new WbBackfillBatch();
        batch.setGroupId(groupId);
        batch.setName(batchName);
        batch.setBranch(syncConfig.branch());
        batch.setNamespace(syncConfig.namespace());
        batch.setRootFlowId(primaryRoot.getFlowId());
        batch.setRootFlowPath(primaryRoot.getFlowPath());
        batch.setRootFlowIdsJson(writeJson(exec.rootFlowIds()));
        batch.setIncludeDownstream(includeDownstream);
        batch.setSelectedFlowIdsJson(writeJson(selectedFlowIds));
        batch.setSchedulePeriod(exec.schedulePeriod());
        batch.setTimezone(exec.timezone());
        batch.setStartTime(exec.summaryStartTime());
        batch.setEndTime(exec.summaryEndTime());
        batch.setPlannedTimesJson(writeJson(plannedTimes));
        batch.setRunOrder(runOrder);
        batch.setMaxConcurrency(maxConcurrency);
        batch.setFailurePolicy(failurePolicy);
        batch.setBypassExternalGate(bypassExternalGate);
        batch.setStatus(WbBackfillBatch.STATUS_RUNNING);
        batch.setTotalItems(totalItems);
        batch.setPendingItems(totalItems);
        batch.setRunningItems(0);
        batch.setSuccessItems(0);
        batch.setFailedItems(0);
        batch.setSkippedItems(0);
        batch.setCancelledItems(0);
        batch.setCreatedBy(userId);
        batch.setCreatedByName(isBlank(userDisplayName) ? null : userDisplayName.trim());
        batch.setCreatedAt(now);
        batch.setStartedAt(now);
        batch.setUpdatedAt(now);
        batchMapper.insert(batch);

        for (BackfillPreviewResponse.PlannedInstance inst : exec.instances()) {
            BackfillPreviewResponse.FlowNode node = nodeByFlowId.get(inst.flowId());
            WbOfflineFlowIndex flow = plan.flowById().get(inst.flowId());
            WbBackfillItem item = new WbBackfillItem();
            item.setBatchId(batch.getId());
            item.setGroupId(groupId);
            item.setPeriodIndex(inst.periodIndex());
            item.setScheduleKey(inst.scheduleKey());
            item.setPlannedTime(inst.plannedTime());
            item.setTopoOrder(inst.topoOrder());
            item.setFlowId(inst.flowId());
            item.setFlowPath(node != null ? node.flowPath() : (flow != null ? flow.getFlowPath() : ""));
            item.setNamespace(syncConfig.namespace());
            item.setItemKey(inst.itemKey());
            item.setUpstreamFlowIdsJson(writeJson(node != null ? node.upstreamFlowIds() : List.of()));
            item.setUpstreamItemKeysJson(writeJson(inst.upstreamItemKeys()));
            item.setStatus(WbBackfillItem.STATUS_PENDING);
            item.setUpdatedAt(now);
            itemMapper.insert(item);
        }
        return batch;
    }

    public List<BackfillCreatorSummary> listCreators(Long groupId) {
        List<BackfillCreatorSummary> creators = batchMapper.listCreators(groupId);
        return creators == null ? List.of() : creators;
    }

    public BackfillBatchListResponse listBatches(Long groupId,
                                                 BackfillBatchFilter filter,
                                                 Integer page,
                                                 Integer pageSize) {
        int safePage = page == null || page < 1 ? 1 : page;
        int safeSize = pageSize == null || pageSize < 1 ? 20 : Math.min(pageSize, 100);
        String status = filter == null ? null : filter.status();
        String branch = filter == null ? null : filter.branch();
        String keyword = filter == null ? null : filter.keyword();
        Long createdBy = filter == null ? null : filter.createdBy();
        String createdFrom = filter == null ? null : filter.createdFrom();
        String createdTo = filter == null ? null : filter.createdTo();
        String normalizedStatus = isBlank(status) ? null : status.trim().toUpperCase(Locale.ROOT);
        String normalizedBranch = isBlank(branch) ? null : branch.trim();
        String keywordLike = isBlank(keyword) ? null : "%" + WbOfflineFlowIndexMapper.escapeLikeValue(keyword.trim()) + "%";
        LocalDateTime parsedFrom = parseFilterDateTime(createdFrom, false);
        LocalDateTime parsedTo = parseFilterDateTime(createdTo, true);
        if (parsedFrom != null && parsedTo != null && parsedFrom.isAfter(parsedTo)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "发起开始时间不能晚于结束时间");
        }

        long total = batchMapper.countFiltered(groupId, normalizedStatus, normalizedBranch, keywordLike, createdBy, parsedFrom, parsedTo);
        int offset = (safePage - 1) * safeSize;
        List<WbBackfillBatch> rows = total == 0 || offset >= total
                ? List.of()
                : batchMapper.findFilteredPage(groupId, normalizedStatus, normalizedBranch, keywordLike, createdBy, parsedFrom, parsedTo, safeSize, offset);
        List<BackfillBatchSummaryResponse> records = rows.stream()
                .map(this::toSummary)
                .toList();
        return new BackfillBatchListResponse(records, total, safePage, safeSize);
    }

    static LocalDateTime parseFilterDateTime(String raw, boolean isEnd) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.trim();
        try {
            if (text.length() == 10 && text.charAt(4) == '-' && text.charAt(7) == '-') {
                LocalDate date = LocalDate.parse(text);
                return isEnd ? date.atTime(23, 59, 59) : date.atStartOfDay();
            }
        } catch (DateTimeParseException ignored) {
        }
        ZoneId serverZone = ZoneId.systemDefault();
        try {
            return Instant.parse(text).atZone(serverZone).toLocalDateTime();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return OffsetDateTime.parse(text).atZoneSameInstant(serverZone).toLocalDateTime();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(text);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(text, FILTER_LOCAL_DATETIME_SEC_FMT);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(text, FILTER_LOCAL_DATETIME_MIN_FMT);
        } catch (DateTimeParseException ignored) {
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法解析发起时间格式: " + text);
    }

    public BackfillBatchDetailResponse getBatchDetail(Long groupId, Long batchId) {
        WbBackfillBatch batch = requireBatch(groupId, batchId);
        List<WbBackfillItem> items = itemMapper.findByBatchIdOrdered(batchId);
        return new BackfillBatchDetailResponse(
                toSummary(batch),
                items.stream().map(this::toItemResponse).toList()
        );
    }

    public BackfillBatchDetailResponse pauseBatch(Long groupId, Long batchId) {
        return withBatchLock(batchId, () -> {
            WbBackfillBatch batch = requireBatch(groupId, batchId);
            if (!WbBackfillBatch.STATUS_RUNNING.equals(batch.getStatus())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅运行中的补数批次可以暂停");
            }
            batch.setStatus(WbBackfillBatch.STATUS_PAUSED);
            batch.setUpdatedAt(LocalDateTime.now());
            batchMapper.updateById(batch);
            return getBatchDetail(groupId, batchId);
        });
    }

    public BackfillBatchDetailResponse resumeBatch(Long groupId, Long batchId) {
        withBatchLock(batchId, () -> {
            WbBackfillBatch batch = requireBatch(groupId, batchId);
            if (!WbBackfillBatch.STATUS_PAUSED.equals(batch.getStatus())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅已暂停的补数批次可以恢复");
            }
            batch.setStatus(WbBackfillBatch.STATUS_RUNNING);
            batch.setFinishedAt(null);
            batch.setUpdatedAt(LocalDateTime.now());
            batchMapper.updateById(batch);
            return null;
        });
        safeAdvanceBatch(batchId, "恢复补数批次后首次推进异常，将由后台调度重试");
        return getBatchDetail(groupId, batchId);
    }

    public BackfillBatchDetailResponse cancelBatch(Long groupId, Long batchId) {
        return withBatchLock(batchId, () -> {
            WbBackfillBatch batch = requireBatch(groupId, batchId);
            if (!WbBackfillBatch.STATUS_RUNNING.equals(batch.getStatus())
                    && !WbBackfillBatch.STATUS_PAUSED.equals(batch.getStatus())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前状态不支持取消");
            }
            List<WbBackfillItem> items = itemMapper.findByBatchIdOrdered(batchId);
            LocalDateTime now = LocalDateTime.now();
            for (WbBackfillItem item : items) {
                boolean wasRunning = WbBackfillItem.STATUS_RUNNING.equals(item.getStatus());
                boolean wasPending = WbBackfillItem.STATUS_PENDING.equals(item.getStatus());
                if (!wasRunning && !wasPending) {
                    continue;
                }
                if (wasRunning && !isBlank(item.getExecutionId())) {
                    try {
                        kestraClient.killExecution(item.getExecutionId());
                    } catch (RuntimeException ex) {
                        log.warn("取消补数批次 {} 时停止执行 {} 失败: {}", batchId, item.getExecutionId(), ex.getMessage());
                    }
                }
                item.setStatus(WbBackfillItem.STATUS_CANCELLED);
                item.setErrorMessage("用户手动取消补数批次");
                item.setFinishedAt(now);
                item.setUpdatedAt(now);
                itemMapper.updateById(item);
            }
            recomputeBatchCounters(batch, items, WbBackfillBatch.STATUS_CANCELLED, now);
            batchMapper.updateById(batch);
            return new BackfillBatchDetailResponse(
                    toSummary(batch),
                    items.stream().map(this::toItemResponse).toList()
            );
        });
    }

    public BackfillBatchDetailResponse retryFailed(Long groupId, Long batchId) {
        withBatchLock(batchId, () -> {
            WbBackfillBatch batch = requireBatch(groupId, batchId);
            if (WbBackfillBatch.STATUS_RUNNING.equals(batch.getStatus())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "批次正在运行中，请先暂停或等待完成");
            }
            List<WbBackfillItem> items = itemMapper.findByBatchIdOrdered(batchId);
            LocalDateTime now = LocalDateTime.now();
            int affectedCount = 0;
            for (WbBackfillItem item : items) {
                if (WbBackfillItem.STATUS_FAILED.equals(item.getStatus()) && !isBlank(item.getExecutionId())) {
                    // Honor manual force-success done in OperationsCenter so we don't re-run an already force-succeeded task
                    try {
                        KestraExecutionSnapshot snapshot = kestraClient.getExecution(item.getExecutionId());
                        String effective = OperationsForceSuccess.effectiveStatus(snapshot);
                        if (isSuccessStatus(effective)) {
                            item.setStatus(WbBackfillItem.STATUS_SUCCESS);
                            item.setErrorMessage(null);
                            item.setFinishedAt(now);
                            item.setUpdatedAt(now);
                            itemMapper.updateById(item);
                            affectedCount++;
                            continue;
                        }
                    } catch (RuntimeException ex) {
                        log.warn("重试前复查失败实例状态异常 batchId={}, itemId={}: {}", batchId, item.getId(), ex.getMessage());
                    }
                }
                if (WbBackfillItem.STATUS_FAILED.equals(item.getStatus())
                        || WbBackfillItem.STATUS_SKIPPED.equals(item.getStatus())
                        || WbBackfillItem.STATUS_CANCELLED.equals(item.getStatus())) {
                    item.setStatus(WbBackfillItem.STATUS_PENDING);
                    item.setExecutionId(null);
                    item.setErrorMessage(null);
                    item.setStartedAt(null);
                    item.setFinishedAt(null);
                    item.setUpdatedAt(now);
                    itemMapper.updateById(item);
                    affectedCount++;
                }
            }
            if (affectedCount == 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "没有需要重试的失败、跳过或已取消实例");
            }
            boolean hasPending = items.stream().anyMatch(i -> WbBackfillItem.STATUS_PENDING.equals(i.getStatus()));
            String nextStatus = hasPending ? WbBackfillBatch.STATUS_RUNNING : WbBackfillBatch.STATUS_COMPLETED;
            recomputeBatchCounters(batch, items, nextStatus, now);
            if (WbBackfillBatch.STATUS_RUNNING.equals(nextStatus)) {
                batch.setFinishedAt(null);
            }
            batchMapper.updateById(batch);
            return null;
        });
        safeAdvanceBatch(batchId, "重试失败补数批次后首次推进异常，将由后台调度重试");
        return getBatchDetail(groupId, batchId);
    }

    private void safeAdvanceBatch(Long batchId, String warnPrefix) {
        try {
            advanceBatch(batchId);
        } catch (RuntimeException ex) {
            log.warn("{} batchId={}: {}", warnPrefix, batchId, ex.getMessage());
        }
    }

    public void advanceActiveBatches() {
        List<WbBackfillBatch> active = batchMapper.findByStatus(WbBackfillBatch.STATUS_RUNNING);
        for (WbBackfillBatch batch : active) {
            try {
                advanceBatch(batch.getId());
            } catch (RuntimeException ex) {
                log.warn("推进补数批次 {} 失败: {}", batch.getId(), ex.getMessage());
            }
        }
        // Also reconcile paused batches that still have in-flight executions so their statuses stay accurate
        List<WbBackfillBatch> paused = batchMapper.findByStatus(WbBackfillBatch.STATUS_PAUSED);
        for (WbBackfillBatch batch : paused) {
            if (batch.getRunningItems() != null && batch.getRunningItems() > 0) {
                try {
                    advanceBatch(batch.getId());
                } catch (RuntimeException ex) {
                    log.warn("刷新已暂停补数批次 {} 运行态失败: {}", batch.getId(), ex.getMessage());
                }
            }
        }
    }

    public void advanceBatch(Long batchId) {
        withBatchLock(batchId, () -> {
            WbBackfillBatch batch = batchMapper.selectById(batchId);
            if (batch == null) {
                return null;
            }
            boolean isRunning = WbBackfillBatch.STATUS_RUNNING.equals(batch.getStatus());
            boolean isPaused = WbBackfillBatch.STATUS_PAUSED.equals(batch.getStatus());
            if (!isRunning && !isPaused) {
                return null;
            }

            List<WbBackfillItem> items = itemMapper.findByBatchIdOrdered(batchId);
            LocalDateTime now = LocalDateTime.now();
            boolean newlyFailed = false;

            // 1. Poll in-flight RUNNING items from Kestra
            for (WbBackfillItem item : items) {
                if (!WbBackfillItem.STATUS_RUNNING.equals(item.getStatus())) {
                    continue;
                }
                if (isBlank(item.getExecutionId())) {
                    markItemFailed(item, "缺少执行实例 ID", now);
                    newlyFailed = true;
                    continue;
                }
                try {
                    KestraExecutionSnapshot snapshot = kestraClient.getExecution(item.getExecutionId());
                    String effectiveStatus = OperationsForceSuccess.effectiveStatus(snapshot);
                    if (isSuccessStatus(effectiveStatus)) {
                        item.setStatus(WbBackfillItem.STATUS_SUCCESS);
                        item.setErrorMessage(null);
                        item.setFinishedAt(now);
                        item.setUpdatedAt(now);
                        itemMapper.updateById(item);
                    } else if (isFailureStatus(effectiveStatus)) {
                        markItemFailed(item, buildFailureMessage(item, snapshot, effectiveStatus), now);
                        newlyFailed = true;
                    }
                } catch (RuntimeException ex) {
                    log.warn("查询补数执行状态失败 batchId={}, itemId={}, execId={}: {}",
                            batchId, item.getId(), item.getExecutionId(), ex.getMessage());
                }
            }

            // 2. Propagate intra-period downstream skips & STOP_ON_FAILURE cancellation (only future periods)
            propagateFailures(batch, items, now);

            // 3. Dispatch eligible PENDING items when batch is RUNNING
            if (isRunning) {
                Integer earliestFailedPeriod = findEarliestFailedPeriod(items);
                boolean stopPolicyActive = WbBackfillBatch.FAILURE_STOP.equals(batch.getFailurePolicy())
                        && (newlyFailed || earliestFailedPeriod != null);
                // When STOP_ON_FAILURE is active with concurrency > 1, earlier periods (< earliestFailedPeriod)
                // already in progress may finish their remaining downstream steps while later periods stay cancelled.
                dispatchReadyItems(batch, items, now, stopPolicyActive ? earliestFailedPeriod : null);
                propagateFailures(batch, items, LocalDateTime.now());
            }

            // 4. Recompute counters and transition terminal status when no pending/running items remain
            // (applies to both RUNNING and PAUSED so a paused batch never gets stuck after all items end).
            String nextBatchStatus = batch.getStatus();
            long pendingCount = items.stream().filter(i -> WbBackfillItem.STATUS_PENDING.equals(i.getStatus())).count();
            long runningCount = items.stream().filter(i -> WbBackfillItem.STATUS_RUNNING.equals(i.getStatus())).count();
            if (pendingCount == 0 && runningCount == 0) {
                long successCount = items.stream().filter(i -> WbBackfillItem.STATUS_SUCCESS.equals(i.getStatus())).count();
                long failedCount = items.stream().filter(i -> WbBackfillItem.STATUS_FAILED.equals(i.getStatus())).count();
                long skippedCount = items.stream().filter(i -> WbBackfillItem.STATUS_SKIPPED.equals(i.getStatus())).count();
                long cancelledCount = items.stream().filter(i -> WbBackfillItem.STATUS_CANCELLED.equals(i.getStatus())).count();
                if (failedCount == 0 && skippedCount == 0 && cancelledCount == 0) {
                    nextBatchStatus = WbBackfillBatch.STATUS_COMPLETED;
                } else if (successCount > 0) {
                    nextBatchStatus = WbBackfillBatch.STATUS_PARTIAL_FAILED;
                } else {
                    nextBatchStatus = WbBackfillBatch.STATUS_FAILED;
                }
            }

            recomputeBatchCounters(batch, items, nextBatchStatus, LocalDateTime.now());
            batchMapper.updateById(batch);
            return null;
        });
    }

    private Integer findEarliestFailedPeriod(List<WbBackfillItem> items) {
        Integer earliest = null;
        for (WbBackfillItem item : items) {
            if (WbBackfillItem.STATUS_FAILED.equals(item.getStatus()) && item.getPeriodIndex() != null) {
                if (earliest == null || item.getPeriodIndex() < earliest) {
                    earliest = item.getPeriodIndex();
                }
            }
        }
        return earliest;
    }

    private record ItemIndex(
            Map<Integer, Map<String, WbBackfillItem>> byPeriod,
            Map<String, WbBackfillItem> byItemKey
    ) {
    }

    private ItemIndex indexItems(List<WbBackfillItem> items) {
        Map<Integer, Map<String, WbBackfillItem>> byPeriod = new LinkedHashMap<>();
        Map<String, WbBackfillItem> byItemKey = new LinkedHashMap<>();
        for (WbBackfillItem item : items) {
            byPeriod.computeIfAbsent(item.getPeriodIndex(), k -> new LinkedHashMap<>())
                    .put(item.getFlowId(), item);
            if (!isBlank(item.getItemKey())) {
                byItemKey.put(item.getItemKey(), item);
            }
        }
        return new ItemIndex(byPeriod, byItemKey);
    }

    private List<WbBackfillItem> resolveUpstreamItems(WbBackfillItem item, ItemIndex index) {
        List<WbBackfillItem> result = new ArrayList<>();
        if (item.getUpstreamItemKeysJson() != null) {
            for (String upKey : readStringList(item.getUpstreamItemKeysJson())) {
                result.add(index.byItemKey().get(upKey));
            }
            return result;
        }
        Map<String, WbBackfillItem> periodMap = index.byPeriod().get(item.getPeriodIndex());
        for (String upId : readStringList(item.getUpstreamFlowIdsJson())) {
            result.add(periodMap == null ? null : periodMap.get(upId));
        }
        return result;
    }

    private void propagateFailures(WbBackfillBatch batch, List<WbBackfillItem> items, LocalDateTime now) {
        ItemIndex index = indexItems(items);
        Integer earliestFailedPeriod = findEarliestFailedPeriod(items);

        boolean changed;
        do {
            changed = false;
            for (WbBackfillItem item : items) {
                if (!WbBackfillItem.STATUS_PENDING.equals(item.getStatus())) {
                    continue;
                }
                WbBackfillItem blockedUp = findBlockedUpstream(item, index);
                if (blockedUp != null) {
                    String reason = WbBackfillItem.STATUS_CANCELLED.equals(blockedUp.getStatus())
                            ? "上游任务 " + blockedUp.getFlowId() + " 已取消，自动跳过"
                            : "上游任务 " + blockedUp.getFlowId() + " 补数失败，已自动跳过";
                    item.setStatus(WbBackfillItem.STATUS_SKIPPED);
                    item.setErrorMessage(reason);
                    item.setFinishedAt(now);
                    item.setUpdatedAt(now);
                    itemMapper.updateById(item);
                    changed = true;
                }
            }

            // STOP_ON_FAILURE cancels remaining PENDING items at or after earliestFailedPeriod
            // (preserving strictly earlier periods already in progress under maxConcurrency > 1,
            // while preventing multi-root deadlocks when another independent root shares earliestFailedPeriod).
            if (!changed && earliestFailedPeriod != null && WbBackfillBatch.FAILURE_STOP.equals(batch.getFailurePolicy())) {
                for (WbBackfillItem item : items) {
                    if (WbBackfillItem.STATUS_PENDING.equals(item.getStatus())
                            && item.getPeriodIndex() != null
                            && item.getPeriodIndex() >= earliestFailedPeriod) {
                        item.setStatus(WbBackfillItem.STATUS_CANCELLED);
                        item.setErrorMessage("命中失败中止策略，已取消后续执行");
                        item.setFinishedAt(now);
                        item.setUpdatedAt(now);
                        itemMapper.updateById(item);
                        changed = true;
                    }
                }
            }
        } while (changed);
    }

    private WbBackfillItem findBlockedUpstream(WbBackfillItem item, ItemIndex index) {
        for (WbBackfillItem upItem : resolveUpstreamItems(item, index)) {
            if (upItem != null && (WbBackfillItem.STATUS_FAILED.equals(upItem.getStatus())
                    || WbBackfillItem.STATUS_SKIPPED.equals(upItem.getStatus())
                    || WbBackfillItem.STATUS_CANCELLED.equals(upItem.getStatus()))) {
                return upItem;
            }
        }
        return null;
    }

    private void dispatchReadyItems(WbBackfillBatch batch,
                                    List<WbBackfillItem> items,
                                    LocalDateTime now,
                                    Integer maxAllowedPeriodExclusive) {
        int maxConcurrency = batch.getMaxConcurrency() == null ? 1 : Math.max(1, batch.getMaxConcurrency());
        int currentRunning = 0;
        Set<Integer> activePeriods = new HashSet<>();
        ItemIndex index = indexItems(items);

        for (WbBackfillItem item : items) {
            if (WbBackfillItem.STATUS_RUNNING.equals(item.getStatus())) {
                currentRunning++;
                activePeriods.add(item.getPeriodIndex());
            }
        }

        if (currentRunning >= maxConcurrency) {
            return;
        }

        Map<String, String> flowSourceCache = new HashMap<>();
        for (WbBackfillItem item : items) {
            if (currentRunning >= maxConcurrency) {
                break;
            }
            if (!WbBackfillItem.STATUS_PENDING.equals(item.getStatus())) {
                continue;
            }
            if (maxAllowedPeriodExclusive != null
                    && item.getPeriodIndex() != null
                    && item.getPeriodIndex() >= maxAllowedPeriodExclusive) {
                continue;
            }
            if (!activePeriods.contains(item.getPeriodIndex()) && activePeriods.size() >= maxConcurrency) {
                continue;
            }
            if (!allUpstreamsSucceeded(item, index)) {
                continue;
            }

            try {
                KestraExecutionSnapshot created = triggerKestraItem(batch, item, flowSourceCache);
                item.setStatus(WbBackfillItem.STATUS_RUNNING);
                item.setExecutionId(created.id());
                item.setErrorMessage(null);
                item.setStartedAt(now);
                item.setFinishedAt(null);
                item.setUpdatedAt(now);
                itemMapper.updateById(item);

                currentRunning++;
                activePeriods.add(item.getPeriodIndex());
            } catch (RuntimeException ex) {
                log.warn("触发补数执行失败 batchId={}, itemId={}, flowId={}: {}",
                        batch.getId(), item.getId(), item.getFlowId(), ex.getMessage());
                markItemFailed(item, "触发调度执行失败: " + ex.getMessage(), now);
                if (WbBackfillBatch.FAILURE_STOP.equals(batch.getFailurePolicy())) {
                    break;
                }
            }
        }
    }

    private KestraExecutionSnapshot triggerKestraItem(WbBackfillBatch batch,
                                                      WbBackfillItem item,
                                                      Map<String, String> flowSourceCache) {
        String flowSource = flowSourceCache.computeIfAbsent(item.getFlowId(), id -> {
            String src = kestraClient.getFlowSource(item.getNamespace(), id);
            if (isBlank(src)) {
                throw new IllegalStateException("命名空间 " + item.getNamespace() + " 中未找到已同步任务 " + id);
            }
            return src;
        });

        Map<String, String> inputs = new LinkedHashMap<>();
        String snapshotId = FlowParameterMetadata.readSnapshotId(flowSource);
        FlowParameterSnapshot snapshot = isBlank(snapshotId)
                ? null
                : parameterSnapshotRegistry.find(batch.getGroupId(), snapshotId).orElse(null);

        boolean needsPlannedTime = (snapshot != null && hasPlannedTimeParameter(snapshot))
                || FlowParameterMetadata.declaresInput(flowSource, ExecutionTimeContext.PLANNED_TIME_INPUT);
        if (needsPlannedTime) {
            inputs.put(ExecutionTimeContext.PLANNED_TIME_INPUT, item.getPlannedTime());
        }
        if (Boolean.TRUE.equals(batch.getBypassExternalGate())
                && FlowParameterMetadata.declaresInput(flowSource, BYPASS_GATE_INPUT)) {
            inputs.put(BYPASS_GATE_INPUT, "true");
        }

        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(LABEL_BACKFILL_BATCH_ID, String.valueOf(batch.getId()));
        labels.put(LABEL_BACKFILL_ITEM_ID, String.valueOf(item.getId()));
        labels.put(LABEL_BACKFILL_KEY, sanitizeLabelValue(item.getScheduleKey()));

        return kestraClient.createExecution(item.getNamespace(), item.getFlowId(), Map.copyOf(inputs), Map.copyOf(labels));
    }

    static String sanitizeLabelValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        // Kestra 1.3 Label.from(String) splits on ':' and expects exactly 2 parts, so strip colons/spaces.
        return raw.trim().replace(':', '-').replace(' ', '_');
    }

    private static final Pattern BACKFILL_LABEL_PATTERN =
            Pattern.compile("^(\\d{4}-\\d{2}-\\d{2})(?:_(\\d{2})-(\\d{2})(?:-(\\d{2}))?)?$");
    private static final DateTimeFormatter STRICT_DATE_FORMATTER =
            DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT);

    /** 把 wbdataBackfillKey 标签还原为业务点火时间（纯日期标签取当天 00:00），非法或 unknown 返回 null。 */
    @Nullable
    static LocalDateTime parseBackfillPlannedTime(@Nullable String rawLabel) {
        if (rawLabel == null || rawLabel.isBlank()) {
            return null;
        }
        Matcher matcher = BACKFILL_LABEL_PATTERN.matcher(rawLabel.trim());
        if (!matcher.matches()) {
            return null;
        }
        try {
            LocalDate date = LocalDate.parse(matcher.group(1), STRICT_DATE_FORMATTER);
            int hour = matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2));
            int minute = matcher.group(3) == null ? 0 : Integer.parseInt(matcher.group(3));
            int second = matcher.group(4) == null ? 0 : Integer.parseInt(matcher.group(4));
            return LocalDateTime.of(date, LocalTime.of(hour, minute, second));
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** 列表展示用的业务日期（yyyy-MM-dd），标签非法或缺失时返回 null。 */
    @Nullable
    static String businessDateLabel(@Nullable String rawLabel) {
        LocalDateTime parsed = parseBackfillPlannedTime(rawLabel);
        return parsed == null ? null : parsed.toLocalDate().toString();
    }

    private boolean allUpstreamsSucceeded(WbBackfillItem item, ItemIndex index) {
        for (WbBackfillItem upItem : resolveUpstreamItems(item, index)) {
            if (upItem == null || !WbBackfillItem.STATUS_SUCCESS.equals(upItem.getStatus())) {
                return false;
            }
        }
        return true;
    }

    private String buildFailureMessage(WbBackfillItem item,
                                         KestraExecutionSnapshot snapshot,
                                         String effectiveStatus) {
        String failedTaskId = null;
        if (snapshot != null && snapshot.taskRuns() != null) {
            for (KestraTaskRunSnapshot run : snapshot.taskRuns()) {
                if (run != null && !isBlank(run.taskId()) && isFailureStatus(run.status())) {
                    failedTaskId = run.taskId().trim();
                    break;
                }
            }
        }
        if (failedTaskId == null) {
            return "调度执行终止，状态: " + effectiveStatus;
        }
        String logSummary = null;
        try {
            List<KestraLogEntry> logs = kestraClient.getLogs(item.getExecutionId(), failedTaskId);
            if (logs != null) {
                for (int i = logs.size() - 1; i >= 0; i--) {
                    KestraLogEntry entry = logs.get(i);
                    if (entry == null || isBlank(entry.message())) {
                        continue;
                    }
                    String level = entry.level() == null ? "" : entry.level().toUpperCase(Locale.ROOT);
                    if ("ERROR".equals(level) || "FATAL".equals(level) || "WARN".equals(level)) {
                        logSummary = entry.message().replaceAll("\\s+", " ").trim();
                        if ("ERROR".equals(level) || "FATAL".equals(level)) {
                            break;
                        }
                    }
                }
            }
        } catch (RuntimeException ex) {
            log.debug("读取补数失败节点日志失败 executionId={}, taskId={}: {}",
                    item.getExecutionId(), failedTaskId, ex.getMessage());
        }
        String message = isBlank(logSummary)
                ? failedTaskId + " 执行失败（状态: " + effectiveStatus + "）"
                : failedTaskId + ": " + logSummary;
        return message.length() > 450 ? message.substring(0, 450) + "…" : message;
    }

    private void markItemFailed(WbBackfillItem item, String message, LocalDateTime now) {
        item.setStatus(WbBackfillItem.STATUS_FAILED);
        item.setErrorMessage(message);
        item.setFinishedAt(now);
        item.setUpdatedAt(now);
        itemMapper.updateById(item);
    }

    private void recomputeBatchCounters(WbBackfillBatch batch,
                                        List<WbBackfillItem> items,
                                        String nextStatus,
                                        LocalDateTime now) {
        int pending = 0, running = 0, success = 0, failed = 0, skipped = 0, cancelled = 0;
        for (WbBackfillItem item : items) {
            switch (item.getStatus()) {
                case WbBackfillItem.STATUS_PENDING -> pending++;
                case WbBackfillItem.STATUS_RUNNING -> running++;
                case WbBackfillItem.STATUS_SUCCESS -> success++;
                case WbBackfillItem.STATUS_FAILED -> failed++;
                case WbBackfillItem.STATUS_SKIPPED -> skipped++;
                case WbBackfillItem.STATUS_CANCELLED -> cancelled++;
                default -> {
                }
            }
        }
        batch.setTotalItems(items.size());
        batch.setPendingItems(pending);
        batch.setRunningItems(running);
        batch.setSuccessItems(success);
        batch.setFailedItems(failed);
        batch.setSkippedItems(skipped);
        batch.setCancelledItems(cancelled);
        batch.setStatus(nextStatus);
        batch.setUpdatedAt(now);
        if (isTerminalBatchStatus(nextStatus) && batch.getFinishedAt() == null) {
            batch.setFinishedAt(now);
        }
    }

    private boolean isTerminalBatchStatus(String status) {
        return WbBackfillBatch.STATUS_COMPLETED.equals(status)
                || WbBackfillBatch.STATUS_PARTIAL_FAILED.equals(status)
                || WbBackfillBatch.STATUS_FAILED.equals(status)
                || WbBackfillBatch.STATUS_CANCELLED.equals(status);
    }

    private boolean isSuccessStatus(String status) {
        if (status == null) {
            return false;
        }
        String upper = status.toUpperCase(Locale.ROOT);
        return "SUCCESS".equals(upper)
                || "WARNING".equals(upper)
                || OperationsForceSuccess.STATUS_FORCE_SUCCESS.equals(upper);
    }

    private boolean isFailureStatus(String status) {
        if (status == null) {
            return false;
        }
        String upper = status.toUpperCase(Locale.ROOT);
        return "FAILED".equals(upper) || "KILLED".equals(upper) || "CANCELLED".equals(upper);
    }

    private boolean hasPlannedTimeParameter(FlowParameterSnapshot snapshot) {
        return snapshot.definitions().stream()
                .anyMatch(d -> "SYSTEM_TIME".equals(d.valueSource())
                        && "PLANNED_TIME".equals(d.timeBasis() == null ? "PLANNED_TIME" : d.timeBasis()));
    }

    private GitSyncConfigResponse resolveEnabledSyncConfig(Long groupId, String branch) {
        if (isBlank(branch)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分支不能为空");
        }
        String trimmed = branch.trim();
        List<GitSyncConfigResponse> configs = gitSyncConfigService.listEnabledSyncConfigs(groupId);
        return configs.stream()
                .filter(c -> c != null && trimmed.equals(c.branch()) && !isBlank(c.namespace()))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "分支「" + trimmed + "」尚未开启调度同步，请先在项目组设置中启用"));
    }

    private WbBackfillBatch requireBatch(Long groupId, Long batchId) {
        WbBackfillBatch batch = batchMapper.findByIdAndGroup(batchId, groupId);
        if (batch == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "补数批次不存在");
        }
        return batch;
    }

    private String buildDefaultName(List<String> rootFlowIds, List<BackfillPreviewResponse.TimePoint> points) {
        String label = rootFlowIds.size() <= 1
                ? rootFlowIds.get(0)
                : rootFlowIds.get(0) + " 等" + rootFlowIds.size() + "个任务";
        if (points.isEmpty()) {
            return label + " 补数";
        }
        String first = points.get(0).scheduleKey();
        String last = points.get(points.size() - 1).scheduleKey();
        if (first.equals(last)) {
            return label + " 补数 (" + first + ")";
        }
        return label + " 补数 (" + first + " ~ " + last + ")";
    }

    private BackfillBatchSummaryResponse toSummary(WbBackfillBatch batch) {
        List<String> selectedFlowIds = readStringList(batch.getSelectedFlowIdsJson());
        List<String> rootFlowIds = readStringList(batch.getRootFlowIdsJson());
        if (rootFlowIds.isEmpty() && !isBlank(batch.getRootFlowId())) {
            rootFlowIds = List.of(batch.getRootFlowId());
        }
        List<String> plannedTimes = readStringList(batch.getPlannedTimesJson());
        return new BackfillBatchSummaryResponse(
                batch.getId(),
                batch.getName(),
                batch.getBranch(),
                batch.getNamespace(),
                batch.getRootFlowId(),
                batch.getRootFlowPath(),
                rootFlowIds,
                Boolean.TRUE.equals(batch.getIncludeDownstream()),
                selectedFlowIds,
                batch.getSchedulePeriod(),
                batch.getTimezone(),
                batch.getStartTime(),
                batch.getEndTime(),
                plannedTimes.size(),
                batch.getRunOrder(),
                batch.getMaxConcurrency() == null ? 1 : batch.getMaxConcurrency(),
                batch.getFailurePolicy(),
                Boolean.TRUE.equals(batch.getBypassExternalGate()),
                batch.getStatus(),
                nullToZero(batch.getTotalItems()),
                nullToZero(batch.getPendingItems()),
                nullToZero(batch.getRunningItems()),
                nullToZero(batch.getSuccessItems()),
                nullToZero(batch.getFailedItems()),
                nullToZero(batch.getSkippedItems()),
                nullToZero(batch.getCancelledItems()),
                batch.getCreatedBy(),
                batch.getCreatedByName(),
                batch.getCreatedAt(),
                batch.getStartedAt(),
                batch.getFinishedAt()
        );
    }

    private BackfillItemResponse toItemResponse(WbBackfillItem item) {
        return new BackfillItemResponse(
                item.getId(),
                item.getPeriodIndex() == null ? 0 : item.getPeriodIndex(),
                item.getScheduleKey(),
                item.getPlannedTime(),
                item.getTopoOrder() == null ? 0 : item.getTopoOrder(),
                item.getFlowId(),
                item.getFlowPath(),
                item.getNamespace(),
                item.getItemKey(),
                readStringList(item.getUpstreamFlowIdsJson()),
                readStringList(item.getUpstreamItemKeysJson()),
                item.getStatus(),
                item.getExecutionId(),
                item.getErrorMessage(),
                item.getStartedAt(),
                item.getFinishedAt()
        );
    }

    private <T> T withBatchLock(Long batchId, java.util.function.Supplier<T> action) {
        ReentrantLock lock = batchLocks.computeIfAbsent(batchId, k -> new ReentrantLock());
        boolean outermost = !lock.isHeldByCurrentThread();
        lock.lock();
        try {
            if (outermost && distributedLockExecutor != null) {
                return distributedLockExecutor.executeWithLock(
                        "backfill:batch:" + batchId,
                        java.time.Duration.ofSeconds(60),
                        java.time.Duration.ofSeconds(10),
                        action);
            }
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("序列化补数配置失败", ex);
        }
    }

    private List<String> readStringList(String json) {
        if (isBlank(json)) {
            return List.of();
        }
        try {
            List<String> list = objectMapper.readValue(json, STRING_LIST_TYPE);
            return list == null ? List.of() : list;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static int nullToZero(Integer val) {
        return val == null ? 0 : val;
    }

    private static boolean isBlank(String val) {
        return val == null || val.isBlank();
    }
}
