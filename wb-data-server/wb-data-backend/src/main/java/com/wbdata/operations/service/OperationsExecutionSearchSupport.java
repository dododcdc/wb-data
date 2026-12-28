package com.wbdata.operations.service;

import com.wbdata.group.dto.GroupOwnerInfo;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.kestra.KestraExecutionPage;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.operations.dto.OperationsExecutionListItem;
import com.wbdata.operations.dto.OperationsExecutionListResponse;
import com.wbdata.operations.dto.OperationsExecutionQuery;
import com.wbdata.operations.dto.OperationsExecutionStatusCounts;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Execution search, filter construction, virtual-thread count/page queries,
 * owner resolution, and dashboard execution window sampling.
 */
final class OperationsExecutionSearchSupport {

    private final OperationsExecutionContext ctx;

    OperationsExecutionSearchSupport(OperationsExecutionContext ctx) {
        this.ctx = ctx;
    }

    OperationsExecutionListResponse listExecutions(Long groupId, OperationsExecutionQuery query) {
        OperationsExecutionQuery effectiveQuery = query == null
                ? new OperationsExecutionQuery(null, null, null, null, null, null, null, null)
                : query;
        if (effectiveQuery.from() != null
                && effectiveQuery.to() != null
                && effectiveQuery.from().isAfter(effectiveQuery.to())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "时间范围不合法");
        }
        Instant to = effectiveQuery.to() == null ? Instant.now() : effectiveQuery.to();
        Instant from = effectiveQuery.from() == null ? to.minus(Duration.ofHours(24)) : effectiveQuery.from();
        LinkedHashMap<String, String> namespaceToBranch = ctx.scopedNamespaces(groupId);
        List<String> targetNamespaces = ctx.targetNamespaces(namespaceToBranch, ctx.blankToNull(effectiveQuery.branch()))
                .stream()
                .filter(ctx::isBusinessNamespace)
                .toList();
        int pageSize = normalizePageSize(effectiveQuery.pageSize());
        if (targetNamespaces.isEmpty()) {
            return new OperationsExecutionListResponse(
                    namespaceToBranch.values().stream().toList(),
                    ctx.blankToNull(effectiveQuery.branch()),
                    from,
                    to,
                    OperationsExecutionContext.DEFAULT_PAGE,
                    pageSize,
                    0,
                    0,
                    List.of(),
                    new OperationsExecutionStatusCounts(0, 0, 0, 0, 0)
            );
        }

        int requestedPage = effectiveQuery.page() == null || effectiveQuery.page() < OperationsExecutionContext.DEFAULT_PAGE
                ? OperationsExecutionContext.DEFAULT_PAGE
                : effectiveQuery.page();
        String flowFilter = ctx.blankToNull(effectiveQuery.flowId());
        String branchFilter = ctx.blankToNull(effectiveQuery.branch());
        List<String> ownedFlowIds = resolveOwnedFlowIdsForFilter(
                groupId, "__all__".equals(branchFilter) ? null : branchFilter, effectiveQuery.ownerUserId(), flowFilter);
        if (ownedFlowIds != null && ownedFlowIds.isEmpty()) {
            return new OperationsExecutionListResponse(
                    namespaceToBranch.values().stream().toList(),
                    ctx.blankToNull(effectiveQuery.branch()),
                    from,
                    to,
                    OperationsExecutionContext.DEFAULT_PAGE,
                    pageSize,
                    0,
                    0,
                    List.of(),
                    new OperationsExecutionStatusCounts(0, 0, 0, 0, 0)
            );
        }
        String statusRaw = ctx.blankToNull(effectiveQuery.status());
        String normalizedStatus = statusRaw == null ? null : statusRaw.toUpperCase(Locale.ROOT);
        Map<String, String> baseFilters = buildBaseSearchFilters(targetNamespaces, from, to, flowFilter, ownedFlowIds);
        Optional<Map<String, String>> pageFiltersOpt = buildStatusFilters(baseFilters, normalizedStatus);

        KestraExecutionPage mainPage;
        Long fetchedTotalCount;
        Long fetchedSuccessCount;
        Long fetchedFailedCount;
        Long fetchedActiveCount;
        Long fetchedStoppedCount;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<KestraExecutionPage> pageFuture = pageFiltersOpt.isPresent()
                    ? executor.submit(() -> safePage(ctx.kestraClient.searchExecutionsPage(
                            pageFiltersOpt.get(),
                            requestedPage,
                            pageSize,
                            OperationsExecutionContext.SORT_START_DATE_DESC)))
                    : null;
            Future<Long> totalFuture = normalizedStatus == null
                    ? null
                    : submitCountQuery(executor, baseFilters);
            Future<Long> successFuture = "SUCCESS".equals(normalizedStatus)
                    ? null
                    : submitCountQuery(executor, withSingleState(baseFilters, "SUCCESS"));
            Future<Long> failedFuture = "FAILED".equals(normalizedStatus)
                    ? null
                    : submitCountQuery(executor, withSingleState(baseFilters, "FAILED"));
            Future<Long> activeFuture = "ACTIVE".equals(normalizedStatus)
                    ? null
                    : submitCountQuery(executor, withStateIn(baseFilters, OperationsExecutionContext.ACTIVE_STATES_PARAM));
            Future<Long> stoppedFuture = "STOPPED".equals(normalizedStatus)
                    ? null
                    : submitCountQuery(executor, withStateIn(baseFilters, OperationsExecutionContext.STOPPED_STATES_PARAM));

            mainPage = pageFuture == null ? KestraExecutionPage.empty() : awaitFuture(pageFuture);
            fetchedTotalCount = totalFuture == null ? null : awaitFuture(totalFuture);
            fetchedSuccessCount = successFuture == null ? null : awaitFuture(successFuture);
            fetchedFailedCount = failedFuture == null ? null : awaitFuture(failedFuture);
            fetchedActiveCount = activeFuture == null ? null : awaitFuture(activeFuture);
            fetchedStoppedCount = stoppedFuture == null ? null : awaitFuture(stoppedFuture);
        }

        if (pageFiltersOpt.isPresent()) {
            if (requestedPage > OperationsExecutionContext.DEFAULT_PAGE
                    && mainPage.results().isEmpty()
                    && mainPage.total() == 0) {
                KestraExecutionPage firstPage = safePage(ctx.kestraClient.searchExecutionsPage(
                        pageFiltersOpt.get(),
                        OperationsExecutionContext.DEFAULT_PAGE,
                        pageSize,
                        OperationsExecutionContext.SORT_START_DATE_DESC));
                int firstTotal = toCount(firstPage.total());
                int firstTotalPages = firstTotal == 0 ? 0 : (int) Math.ceil((double) firstTotal / pageSize);
                if (firstTotalPages <= OperationsExecutionContext.DEFAULT_PAGE) {
                    mainPage = firstPage;
                } else {
                    int clampedPage = normalizePage(effectiveQuery.page(), firstTotalPages);
                    mainPage = safePage(ctx.kestraClient.searchExecutionsPage(
                            pageFiltersOpt.get(),
                            clampedPage,
                            pageSize,
                            OperationsExecutionContext.SORT_START_DATE_DESC));
                }
            } else {
                int initialTotal = toCount(mainPage.total());
                int initialTotalPages = initialTotal == 0 ? 0 : (int) Math.ceil((double) initialTotal / pageSize);
                if (initialTotalPages > 0 && requestedPage > initialTotalPages) {
                    int clampedPage = normalizePage(effectiveQuery.page(), initialTotalPages);
                    mainPage = safePage(ctx.kestraClient.searchExecutionsPage(
                            pageFiltersOpt.get(),
                            clampedPage,
                            pageSize,
                            OperationsExecutionContext.SORT_START_DATE_DESC));
                }
            }
        }

        int total = toCount(mainPage.total());
        int totalPages = total == 0 ? 0 : (int) Math.ceil((double) total / pageSize);
        int effectivePage = normalizePage(effectiveQuery.page(), totalPages);
        int totalCount = fetchedTotalCount == null ? total : toCount(fetchedTotalCount);
        int successCount = fetchedSuccessCount == null ? total : toCount(fetchedSuccessCount);
        int failedCount = fetchedFailedCount == null ? total : toCount(fetchedFailedCount);
        int activeCount = fetchedActiveCount == null ? total : toCount(fetchedActiveCount);
        int stoppedCount = fetchedStoppedCount == null ? total : toCount(fetchedStoppedCount);

        Map<String, KestraExecutionSnapshot> snapshotsById = new LinkedHashMap<>();
        List<OperationsExecutionListItem> rawPageItems = new ArrayList<>(mainPage.results().size());
        for (KestraExecutionSnapshot execution : mainPage.results()) {
            if (!ctx.isBusinessExecution(execution, namespaceToBranch)) {
                continue;
            }
            if (execution.id() != null) {
                snapshotsById.put(execution.id(), execution);
            }
            rawPageItems.add(toListItem(execution, namespaceToBranch.get(execution.namespace())));
        }

        Set<String> manualRerunIds = ctx.findRerunIds(rawPageItems.stream().map(OperationsExecutionListItem::id).toList());
        Map<String, Long> flowOwnerIdMap = loadFlowOwnerIdMap(groupId, rawPageItems);
        Map<Long, GroupOwnerInfo> ownerInfoMap = resolvePageOwners(groupId, flowOwnerIdMap);
        List<OperationsExecutionListItem> pageExecutions = rawPageItems.stream()
                .map(item -> {
                    OperationsRerunClassifier.Classification classification = OperationsRerunClassifier.classify(
                            snapshotsById.get(item.id()), manualRerunIds);
                    String branchKey = item.branch() == null || item.branch().isBlank() ? "main" : item.branch().trim();
                    Long ownerUserId = flowOwnerIdMap.getOrDefault(branchKey + "::" + item.flowId(),
                            flowOwnerIdMap.get(item.flowId()));
                    GroupOwnerInfo ownerInfo = ownerUserId == null ? null : ownerInfoMap.get(ownerUserId);
                    return new OperationsExecutionListItem(
                            item.id(), item.namespace(), item.flowId(), item.branch(), item.status(),
                            item.plannedAt(), item.createdAt(), item.startDate(), item.endDate(),
                            item.durationMs(), item.rerunnable(), item.stoppable(),
                            classification.rerun(), classification.rerunType(), classification.retryAttempt(),
                            classification.partialRerun(), classification.rerunSelectedTaskCount(),
                            classification.rerunTotalTaskCount(), item.markableSuccess(),
                            ownerUserId,
                            ownerInfo != null ? ownerInfo.effectiveName() : null,
                            ownerInfo != null ? ownerInfo.username() : null,
                            ownerInfo != null ? ownerInfo.status() : null,
                            item.businessPeriod());
                })
                .toList();

        return new OperationsExecutionListResponse(
                namespaceToBranch.values().stream().toList(),
                ctx.blankToNull(effectiveQuery.branch()),
                from,
                to,
                effectivePage,
                pageSize,
                total,
                totalPages,
                pageExecutions,
                new OperationsExecutionStatusCounts(totalCount, successCount, failedCount, activeCount, stoppedCount)
        );
    }

    OperationsExecutionService.DashboardExecutionWindow listExecutionWindowForDashboard(
            Long groupId,
            @Nullable String requestedBranch,
            Instant from,
            Instant to,
            int maxRecords) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "时间范围不合法");
        }
        Instant effectiveTo = to == null ? Instant.now() : to;
        Instant effectiveFrom = from == null ? effectiveTo.minus(Duration.ofDays(14)) : from;
        LinkedHashMap<String, String> namespaceToBranch = ctx.scopedNamespaces(groupId);
        List<String> syncedBranches = namespaceToBranch.values().stream().distinct().toList();
        String normalizedBranch = ctx.blankToNull(requestedBranch);
        if (normalizedBranch != null && !syncedBranches.contains(normalizedBranch)) {
            return new OperationsExecutionService.DashboardExecutionWindow(syncedBranches, false, 0, List.of());
        }
        List<String> targetNamespaces = ctx.targetNamespaces(namespaceToBranch, normalizedBranch)
                .stream()
                .filter(ctx::isBusinessNamespace)
                .toList();
        if (targetNamespaces.isEmpty()) {
            return new OperationsExecutionService.DashboardExecutionWindow(syncedBranches, false, 0, List.of());
        }

        int boundedMax = Math.max(1, Math.min(maxRecords, 2000));
        Map<String, String> baseFilters = buildBaseSearchFilters(targetNamespaces, effectiveFrom, effectiveTo, null, null);
        int activeCount;
        List<OperationsExecutionService.ExecutionSample> samples = new ArrayList<>();
        int firstFetchSize = Math.min(OperationsExecutionContext.MAX_PAGE_SIZE, boundedMax);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Long> activeFuture = submitCountQuery(
                    executor, withStateIn(baseFilters, OperationsExecutionContext.ACTIVE_STATES_PARAM));
            Future<KestraExecutionPage> page1Future = executor.submit(() -> safePage(ctx.kestraClient.searchExecutionsPage(
                    baseFilters, 1, firstFetchSize, OperationsExecutionContext.SORT_START_DATE_DESC)));
            activeCount = toCount(awaitFuture(activeFuture));
            KestraExecutionPage page1 = awaitFuture(page1Future);
            List<KestraExecutionSnapshot> page1Results = page1.results();
            appendDashboardSamples(samples, page1Results, namespaceToBranch, boundedMax);

            if (page1Results != null && page1Results.size() >= firstFetchSize && samples.size() < boundedMax) {
                long reportedTotal = page1.total();
                if (reportedTotal > page1Results.size()) {
                    int targetCount = (int) Math.min(reportedTotal, boundedMax);
                    int maxPageSize = OperationsExecutionContext.MAX_PAGE_SIZE;
                    int totalPagesNeeded = Math.min(10, (targetCount + maxPageSize - 1) / maxPageSize);
                    if (totalPagesNeeded >= 2) {
                        List<Future<KestraExecutionPage>> pageFutures = new ArrayList<>(totalPagesNeeded - 1);
                        for (int p = 2; p <= totalPagesNeeded; p++) {
                            final int pageNum = p;
                            int remainingEstimate = Math.max(1, boundedMax - (pageNum - 1) * maxPageSize);
                            int fetchSize = Math.min(maxPageSize, remainingEstimate);
                            pageFutures.add(executor.submit(() -> safePage(ctx.kestraClient.searchExecutionsPage(
                                    baseFilters, pageNum, fetchSize, OperationsExecutionContext.SORT_START_DATE_DESC))));
                        }
                        for (Future<KestraExecutionPage> pageFuture : pageFutures) {
                            KestraExecutionPage nextPage = awaitFuture(pageFuture);
                            appendDashboardSamples(samples, nextPage.results(), namespaceToBranch, boundedMax);
                            if (samples.size() >= boundedMax) {
                                break;
                            }
                        }
                    }
                } else if (reportedTotal <= 0) {
                    int page = 2;
                    while (samples.size() < boundedMax && page <= 10) {
                        int remaining = boundedMax - samples.size();
                        int fetchSize = Math.min(OperationsExecutionContext.MAX_PAGE_SIZE, remaining);
                        KestraExecutionPage execPage = safePage(ctx.kestraClient.searchExecutionsPage(
                                baseFilters, page, fetchSize, OperationsExecutionContext.SORT_START_DATE_DESC));
                        List<KestraExecutionSnapshot> results = execPage.results();
                        if (results == null || results.isEmpty()) {
                            break;
                        }
                        appendDashboardSamples(samples, results, namespaceToBranch, boundedMax);
                        if (results.size() < fetchSize) {
                            break;
                        }
                        page++;
                    }
                }
            }
        }
        return new OperationsExecutionService.DashboardExecutionWindow(
                syncedBranches, true, activeCount, List.copyOf(samples));
    }

    private void appendDashboardSamples(List<OperationsExecutionService.ExecutionSample> samples,
                                        List<KestraExecutionSnapshot> results,
                                        Map<String, String> namespaceToBranch,
                                        int boundedMax) {
        if (results == null || results.isEmpty()) {
            return;
        }
        for (KestraExecutionSnapshot execution : results) {
            if (!ctx.isBusinessExecution(execution, namespaceToBranch)) {
                continue;
            }
            Instant startTime = execution.startDate() != null ? execution.startDate() : execution.createdAt();
            samples.add(new OperationsExecutionService.ExecutionSample(
                    execution.flowId(),
                    OperationsForceSuccess.effectiveStatus(execution),
                    startTime,
                    ctx.durationMs(execution.startDate(), execution.endDate())
            ));
            if (samples.size() >= boundedMax) {
                break;
            }
        }
    }

    @Nullable
    private List<String> resolveOwnedFlowIdsForFilter(Long groupId,
                                                      @Nullable String branchFilter,
                                                      @Nullable Long ownerUserId,
                                                      @Nullable String flowFilter) {
        if (ownerUserId == null) {
            return null;
        }
        var indexService = ctx.getOfflineFlowIndexService();
        if (indexService == null || !indexService.isEnabled()) {
            return List.of();
        }
        List<WbOfflineFlowIndex> rows = branchFilter != null
                ? indexService.listFlowsByGroupAndBranchAndOwner(groupId, branchFilter, ownerUserId)
                : indexService.listFlowsByGroupAndOwnerAllBranches(groupId, ownerUserId);
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        String normalizedFlowFilter = flowFilter == null ? null : flowFilter.toLowerCase(Locale.ROOT);
        LinkedHashSet<String> matchedIds = new LinkedHashSet<>();
        for (WbOfflineFlowIndex row : rows) {
            String flowId = row.getFlowId();
            if (flowId == null || flowId.isBlank()) {
                continue;
            }
            if (normalizedFlowFilter == null || flowId.toLowerCase(Locale.ROOT).contains(normalizedFlowFilter)) {
                matchedIds.add(flowId);
            }
        }
        return List.copyOf(matchedIds);
    }

    private Map<String, Long> loadFlowOwnerIdMap(Long groupId, List<OperationsExecutionListItem> items) {
        var indexService = ctx.getOfflineFlowIndexService();
        if (items.isEmpty() || indexService == null || !indexService.isEnabled()) {
            return Map.of();
        }
        Map<String, Set<String>> flowIdsByBranch = new LinkedHashMap<>();
        for (OperationsExecutionListItem item : items) {
            if (item == null || item.flowId() == null || item.flowId().isBlank()) {
                continue;
            }
            String branchKey = item.branch() == null || item.branch().isBlank() ? "main" : item.branch().trim();
            flowIdsByBranch.computeIfAbsent(branchKey, ignored -> new LinkedHashSet<>()).add(item.flowId());
        }
        if (flowIdsByBranch.isEmpty()) {
            return Map.of();
        }
        return indexService.findFlowOwnersByGroupAndBranches(groupId, flowIdsByBranch);
    }

    private Map<Long, GroupOwnerInfo> resolvePageOwners(Long groupId, Map<String, Long> flowOwnerIdMap) {
        var groupOwnerService = ctx.getGroupOwnerService();
        if (groupOwnerService == null || flowOwnerIdMap.isEmpty()) {
            return Map.of();
        }
        Set<Long> ownerIds = new LinkedHashSet<>(flowOwnerIdMap.values());
        return ownerIds.isEmpty() ? Map.of() : groupOwnerService.resolveOwners(groupId, ownerIds);
    }

    private Map<String, String> buildBaseSearchFilters(List<String> namespaces,
                                                       Instant from,
                                                       Instant to,
                                                       @Nullable String flowFilter,
                                                       @Nullable List<String> ownedFlowIds) {
        Map<String, String> filters = new LinkedHashMap<>();
        if (namespaces.size() == 1) {
            filters.put("filters[namespace][EQUALS]", namespaces.getFirst());
        } else {
            filters.put("filters[namespace][IN]", String.join(",", namespaces));
        }
        filters.put("startDate", toKestraSearchInstant(from));
        filters.put("endDate", toKestraSearchInstant(to));
        if (ownedFlowIds != null && !ownedFlowIds.isEmpty()) {
            if (ownedFlowIds.size() == 1) {
                filters.put("filters[flowId][EQUALS]", ownedFlowIds.getFirst());
            } else {
                filters.put("filters[flowId][IN]", String.join(",", ownedFlowIds));
            }
        } else if (flowFilter != null) {
            filters.put("filters[flowId][REGEX]", toCaseInsensitiveContainsRegex(flowFilter));
        }
        return filters;
    }

    private Optional<Map<String, String>> buildStatusFilters(Map<String, String> baseFilters,
                                                             @Nullable String statusFilter) {
        if (statusFilter == null) {
            return Optional.of(new LinkedHashMap<>(baseFilters));
        }
        return switch (statusFilter) {
            case "SUCCESS" -> Optional.of(withSingleState(baseFilters, "SUCCESS"));
            case OperationsForceSuccess.STATUS_FORCE_SUCCESS -> {
                Map<String, String> filters = withSingleState(baseFilters, "SUCCESS");
                filters.put("filters[labels][EQUALS][" + OperationsForceSuccess.LABEL_FORCE_SUCCESS + "]", "true");
                yield Optional.of(filters);
            }
            case "ACTIVE" -> Optional.of(withStateIn(baseFilters, OperationsExecutionContext.ACTIVE_STATES_PARAM));
            case "STOPPED" -> Optional.of(withStateIn(baseFilters, OperationsExecutionContext.STOPPED_STATES_PARAM));
            default -> OperationsExecutionContext.KNOWN_KESTRA_STATES.contains(statusFilter)
                    ? Optional.of(withSingleState(baseFilters, statusFilter))
                    : Optional.empty();
        };
    }

    private Map<String, String> withSingleState(Map<String, String> baseFilters, String state) {
        Map<String, String> filters = new LinkedHashMap<>(baseFilters);
        filters.put("filters[state][EQUALS]", state);
        return filters;
    }

    private Map<String, String> withStateIn(Map<String, String> baseFilters, String statesCsv) {
        Map<String, String> filters = new LinkedHashMap<>(baseFilters);
        filters.put("filters[state][IN]", statesCsv);
        return filters;
    }

    private Future<Long> submitCountQuery(ExecutorService executor, Map<String, String> filters) {
        return executor.submit(() -> safePage(ctx.kestraClient.searchExecutionsPage(filters, 1, 1, null)).total());
    }

    private KestraExecutionPage safePage(KestraExecutionPage page) {
        return page == null ? KestraExecutionPage.empty() : page;
    }

    private <T> T awaitFuture(Future<T> future) {
        try {
            return future.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("查询 Kestra 执行列表被中断", ex);
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException("查询 Kestra 执行列表失败", ex.getCause());
        }
    }

    private int toCount(long total) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, total));
    }

    private String toCaseInsensitiveContainsRegex(String literal) {
        StringBuilder escaped = new StringBuilder(literal.length() + 16);
        for (int i = 0; i < literal.length(); i++) {
            char c = literal.charAt(i);
            if (OperationsExecutionContext.REGEX_META_CHARS.indexOf(c) >= 0) {
                escaped.append('\\');
            }
            escaped.append(c);
        }
        return "(?i).*" + escaped + ".*";
    }

    private String toKestraSearchInstant(Instant instant) {
        return DateTimeFormatter.ISO_INSTANT.format(instant.truncatedTo(ChronoUnit.MILLIS));
    }

    private OperationsExecutionListItem toListItem(KestraExecutionSnapshot execution, String branch) {
        String effectiveStatus = OperationsForceSuccess.effectiveStatus(execution);
        return new OperationsExecutionListItem(
                execution.id(),
                execution.namespace(),
                execution.flowId(),
                branch,
                effectiveStatus,
                ctx.readPlannedTime(execution),
                execution.createdAt(),
                execution.startDate(),
                execution.endDate(),
                OperationsForceSuccess.actualDurationMs(
                        execution, ctx.durationMs(execution.startDate(), execution.endDate())),
                ctx.rerunnable(effectiveStatus),
                ctx.stoppable(effectiveStatus),
                false,
                "NONE",
                null,
                false,
                null,
                null,
                OperationsForceSuccess.canMarkSuccess(effectiveStatus),
                null,
                null,
                null,
                null,
                BackfillService.businessDateLabel(ctx.labels(execution).get(BackfillService.LABEL_BACKFILL_KEY))
        );
    }

    private int normalizePage(@Nullable Integer requestedPage, int totalPages) {
        int page = requestedPage == null || requestedPage < OperationsExecutionContext.DEFAULT_PAGE
                ? OperationsExecutionContext.DEFAULT_PAGE
                : requestedPage;
        if (totalPages == 0) {
            return OperationsExecutionContext.DEFAULT_PAGE;
        }
        return Math.min(page, totalPages);
    }

    private int normalizePageSize(@Nullable Integer requestedPageSize) {
        if (requestedPageSize == null || requestedPageSize < 1) {
            return OperationsExecutionContext.DEFAULT_PAGE_SIZE;
        }
        return Math.min(requestedPageSize, OperationsExecutionContext.MAX_PAGE_SIZE);
    }
}
