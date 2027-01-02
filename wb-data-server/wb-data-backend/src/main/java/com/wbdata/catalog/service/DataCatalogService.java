package com.wbdata.catalog.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.catalog.dto.CatalogFlowRef;
import com.wbdata.catalog.dto.CatalogLineageEdge;
import com.wbdata.catalog.dto.CatalogLineageNode;
import com.wbdata.catalog.dto.CatalogTableDetailResponse;
import com.wbdata.catalog.dto.CatalogTableListResponse;
import com.wbdata.catalog.dto.CatalogTableSummary;
import com.wbdata.catalog.service.SqlTableLineageParser.LineageResult;
import com.wbdata.catalog.service.SqlTableLineageParser.StatementLineage;
import com.wbdata.catalog.service.SqlTableLineageParser.TableRef;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.plugin.DataSourceConnectionInfoFactory;
import com.wbdata.datasource.plugin.DataSourcePluginRegistry;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.catalog.dto.CatalogTableListResponse.BranchAssetCount;
import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.dto.OfflineFlowDocumentResponse;
import com.wbdata.offline.dto.OfflineFlowNodeResponse;
import com.wbdata.offline.dto.OfflineFlowStageResponse;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import com.wbdata.offline.repo.service.GitWorktreeManager;
import com.wbdata.offline.repo.service.OfflineRepoStatusService;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import org.springframework.beans.factory.annotation.Autowired;
import com.wbdata.offline.transfer.dto.TransferConfig;
import com.wbdata.offline.transfer.dto.TransferEndpointConfig;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.DataSourceConnectionInfo;
import com.wbdata.plugin.api.DataSourcePlugin;
import com.wbdata.quality.dto.QualityCheckRunResponse;
import com.wbdata.quality.dto.QualityNodeConfig;
import com.wbdata.quality.dto.QualityRuleConfig;
import com.wbdata.quality.entity.WbQualityCheckLog;
import com.wbdata.quality.mapper.WbQualityCheckLogMapper;
import com.wbdata.quality.service.QualityExecutionService;
import com.wbdata.sql.PostgresSchemaSupport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 轻量级数据资产目录与表级血缘服务。
 */
@Slf4j
@Service
public class DataCatalogService {

    private static final int MAX_LINEAGE_DEPTH = 3;
    private static final int MAX_LINEAGE_NODES = 40;
    private static final int RECENT_QUALITY_LOG_LIMIT = 10;
    private static final int MAX_CACHE_ENTRIES = 64;
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);

    private final WbOfflineFlowIndexMapper flowIndexMapper;
    private final OfflineRepoStatusService repoStatusService;
    private final OfflineFlowDocumentService flowDocumentService;
    private final DataSourceService dataSourceService;
    private final DataSourcePluginRegistry pluginRegistry;
    private final DataSourceConnectionInfoFactory connectionInfoFactory;
    private final WbQualityCheckLogMapper qualityLogMapper;
    private final QualityExecutionService qualityExecutionService;
    private final ObjectMapper lenientMapper;
    @Nullable
    private GitWorktreeManager worktreeManager;

    @Autowired(required = false)
    public void setWorktreeManager(@Nullable GitWorktreeManager worktreeManager) {
        this.worktreeManager = worktreeManager;
    }

    private final Map<String, CachedStaticSnapshot> snapshotCache = Collections.synchronizedMap(
            new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedStaticSnapshot> eldest) {
                    return size() > MAX_CACHE_ENTRIES;
                }
            }
    );

    public DataCatalogService(WbOfflineFlowIndexMapper flowIndexMapper,
                              OfflineRepoStatusService repoStatusService,
                              OfflineFlowDocumentService flowDocumentService,
                              DataSourceService dataSourceService,
                              DataSourcePluginRegistry pluginRegistry,
                              DataSourceConnectionInfoFactory connectionInfoFactory,
                              WbQualityCheckLogMapper qualityLogMapper,
                              QualityExecutionService qualityExecutionService) {
        this.flowIndexMapper = flowIndexMapper;
        this.repoStatusService = repoStatusService;
        this.flowDocumentService = flowDocumentService;
        this.dataSourceService = dataSourceService;
        this.pluginRegistry = pluginRegistry;
        this.connectionInfoFactory = connectionInfoFactory;
        this.qualityLogMapper = qualityLogMapper;
        this.qualityExecutionService = qualityExecutionService;
        this.lenientMapper = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    public CatalogTableListResponse listTables(Long groupId,
                                               @Nullable String keyword,
                                               @Nullable Long dataSourceId,
                                               @Nullable String qualityStatus,
                                               boolean refresh,
                                               @Nullable Integer page,
                                               @Nullable Integer pageSize) {
        return listTables(groupId, null, keyword, dataSourceId, qualityStatus, refresh, page, pageSize);
    }

    public CatalogTableListResponse listTables(Long groupId,
                                               @Nullable String requestedBranch,
                                               @Nullable String keyword,
                                               @Nullable Long dataSourceId,
                                               @Nullable String qualityStatus,
                                               boolean refresh,
                                               @Nullable Integer page,
                                               @Nullable Integer pageSize) {
        String branch = resolveTargetBranch(groupId, requestedBranch);
        CatalogSnapshot snapshot = getOrBuildSnapshot(groupId, branch, refresh);
        BranchDiscovery discovery = discoverBranches(groupId, snapshot.branch());
        int safePage = page == null || page < 1 ? 1 : page;
        int safeSize = pageSize == null || pageSize < 1 ? 20 : Math.min(pageSize, 100);

        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        String qualityFilter = qualityStatus == null ? "" : qualityStatus.trim().toUpperCase(Locale.ROOT);

        List<CatalogTableSummary> all = snapshot.allSummaries();
        long producedCount = 0;
        long consumedCount = 0;
        long qualityCoveredCount = 0;
        long alertCount = 0;
        for (CatalogTableSummary item : all) {
            if (item.producerCount() > 0) producedCount++;
            if (item.consumerCount() > 0) consumedCount++;
            if (item.qualityRuleTaskCount() > 0 || item.latestQualityStatus() != null) qualityCoveredCount++;
            if (WbQualityCheckLog.STATUS_WARNED.equals(item.latestQualityStatus())
                    || WbQualityCheckLog.STATUS_BLOCKED.equals(item.latestQualityStatus())
                    || WbQualityCheckLog.STATUS_ERROR.equals(item.latestQualityStatus())) {
                alertCount++;
            }
        }

        List<CatalogTableSummary> filtered = new ArrayList<>();
        for (CatalogTableSummary item : all) {
            if (dataSourceId != null && !dataSourceId.equals(item.dataSourceId())) {
                continue;
            }
            if (!qualityFilter.isEmpty()) {
                if ("NONE".equals(qualityFilter)) {
                    if (item.latestQualityStatus() != null || item.qualityRuleTaskCount() > 0) {
                        continue;
                    }
                } else if (!qualityFilter.equals(item.latestQualityStatus())) {
                    continue;
                }
            }
            if (!kw.isEmpty() && !matchesKeyword(item, snapshot.tableEntries().get(item.tableKey()), kw)) {
                continue;
            }
            filtered.add(item);
        }

        int fromIndex = Math.min((safePage - 1) * safeSize, filtered.size());
        int toIndex = Math.min(fromIndex + safeSize, filtered.size());
        List<CatalogTableSummary> pageRecords = filtered.subList(fromIndex, toIndex);

        return new CatalogTableListResponse(
                snapshot.branch(),
                discovery.availableBranches(),
                discovery.otherBranchesWithAssets(),
                snapshot.scannedAt(),
                snapshot.scannedFlowCount(),
                all.size(),
                filtered.size(),
                producedCount,
                consumedCount,
                qualityCoveredCount,
                alertCount,
                safePage,
                safeSize,
                pageRecords
        );
    }

    public CatalogTableDetailResponse getTableDetail(Long groupId,
                                                     Long dataSourceId,
                                                     @Nullable String database,
                                                     String table) {
        return getTableDetail(groupId, null, dataSourceId, database, table);
    }

    public CatalogTableDetailResponse getTableDetail(Long groupId,
                                                     @Nullable String requestedBranch,
                                                     Long dataSourceId,
                                                     @Nullable String database,
                                                     String table) {
        if (dataSourceId == null || table == null || table.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少有效的数据源或表名");
        }
        String branch = resolveTargetBranch(groupId, requestedBranch);
        CatalogSnapshot snapshot = getOrBuildSnapshot(groupId, branch, false);
        MutableTableEntry entry = findTableEntry(snapshot.tableEntries(), dataSourceId, database, table);
        if (entry == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未在当前项目组血缘资产中找到该表");
        }

        CatalogTableSummary summary = snapshot.summaryByKey().get(entry.tableKey);
        LineageSubgraph subgraph = buildLineageSubgraph(snapshot, entry.tableKey);

        LiveMetadataResult liveMetadata = probeLiveMetadata(groupId, entry);
        List<QualityCheckRunResponse> recentQualityLogs = loadRecentQualityLogs(groupId, entry);

        return new CatalogTableDetailResponse(
                summary,
                snapshot.branch(),
                List.copyOf(entry.producers.values()),
                List.copyOf(entry.consumers.values()),
                List.copyOf(entry.qualityTasks.values()),
                subgraph.nodes(),
                subgraph.edges(),
                liveMetadata.columns(),
                liveMetadata.ddl(),
                liveMetadata.error(),
                recentQualityLogs
        );
    }

    private LiveMetadataResult probeLiveMetadata(Long groupId, MutableTableEntry entry) {
        if (entry.table.contains("${") || (entry.database != null && entry.database.contains("${"))) {
            return new LiveMetadataResult(List.of(), "", "表名或库名包含参数占位符，跳过实时结构探测");
        }
        DataSource ds = dataSourceService.getById(entry.dataSourceId);
        if (ds == null || !groupId.equals(ds.getGroupId())) {
            return new LiveMetadataResult(List.of(), "", "关联数据源不存在或已无权限访问");
        }
        if (ds.getStatus() != null && !"ENABLED".equalsIgnoreCase(ds.getStatus())) {
            return new LiveMetadataResult(List.of(), "", "关联数据源当前未启用，已跳过实时结构探测");
        }
        var pluginOpt = pluginRegistry.getPlugin(ds.getType());
        if (pluginOpt.isEmpty()) {
            return new LiveMetadataResult(List.of(), "", "暂不支持该数据源类型的实时元数据探测: " + ds.getType());
        }
        DataSourcePlugin plugin = pluginOpt.get();
        boolean isPostgres = "POSTGRESQL".equalsIgnoreCase(ds.getType());
        String connectionDb = isPostgres
                ? ds.getDatabaseName()
                : (!isBlank(entry.database) ? entry.database : ds.getDatabaseName());
        String metadataTableArg = isPostgres
                ? ((!isBlank(entry.database) ? entry.database : resolveDefaultSqlDb(ds)) + "." + entry.table)
                : entry.table;
        try {
            DataSourceConnectionInfo connInfo = connectionInfoFactory.pooled(ds, connectionDb);
            List<ColumnMetadata> fetchedCols = plugin.getColumns(connInfo, connectionDb, metadataTableArg);
            List<ColumnMetadata> columns = fetchedCols == null ? List.of() : fetchedCols;
            String ddl = "";
            try {
                String fetchedDdl = plugin.getTableDdl(connInfo, connectionDb, metadataTableArg);
                ddl = fetchedDdl == null ? "" : fetchedDdl;
            } catch (RuntimeException ddlEx) {
                log.debug("读取表 DDL 失败 dsId={}, table={}: {}", ds.getId(), entry.table, ddlEx.getMessage());
            }
            return new LiveMetadataResult(columns, ddl, null);
        } catch (RuntimeException ex) {
            return new LiveMetadataResult(List.of(), "", "实时读取表结构失败: " + ex.getMessage());
        }
    }

    private CatalogSnapshot getOrBuildSnapshot(Long groupId, String branch, boolean forceRefresh) {
        List<WbOfflineFlowIndex> indexedFlows = flowIndexMapper.findByGroupAndBranch(groupId, branch);
        List<WbQualityCheckLog> latestQualityLogs = qualityLogMapper.findLatestPerTableByGroup(groupId);
        List<DataSource> groupDataSources = dataSourceService.lambdaQuery()
                .eq(DataSource::getGroupId, groupId)
                .list();
        String staticFingerprint = computeStaticFingerprint(branch, indexedFlows, groupDataSources);

        String cacheKey = groupId + ":" + branch;
        Instant now = Instant.now();
        StaticLineageSnapshot staticSnapshot = null;
        if (!forceRefresh) {
            CachedStaticSnapshot cached = snapshotCache.get(cacheKey);
            if (cached != null
                    && cached.fingerprint().equals(staticFingerprint)
                    && Duration.between(cached.cachedAt(), now).compareTo(CACHE_TTL) < 0) {
                staticSnapshot = cached.snapshot();
            }
        }
        if (staticSnapshot == null) {
            staticSnapshot = buildStaticSnapshot(groupId, branch, indexedFlows, groupDataSources);
            snapshotCache.put(cacheKey, new CachedStaticSnapshot(staticFingerprint, now, staticSnapshot));
        }

        return overlayQualityStatuses(staticSnapshot, groupDataSources, latestQualityLogs);
    }

    private StaticLineageSnapshot buildStaticSnapshot(Long groupId,
                                                      String branch,
                                                      List<WbOfflineFlowIndex> indexedFlows,
                                                      List<DataSource> groupDataSources) {
        Map<Long, DataSource> dsMap = new HashMap<>();
        for (DataSource ds : groupDataSources) {
            dsMap.put(ds.getId(), ds);
        }

        Map<String, MutableTableEntry> tableEntries = new LinkedHashMap<>();
        Map<String, MutableEdge> edgeMap = new LinkedHashMap<>();
        int scannedFlows = 0;
        java.nio.file.Path worktreePath = worktreeManager == null
                ? null
                : worktreeManager.findExistingWorktree(groupId, branch).orElse(null);

        for (WbOfflineFlowIndex flowIndex : indexedFlows) {
            if (flowIndex == null || isBlank(flowIndex.getFlowPath())) {
                continue;
            }
            OfflineFlowDocumentResponse doc;
            try {
                doc = worktreePath != null
                        ? OfflineBranchContext.withWorkspace(groupId, branch, worktreePath,
                                () -> flowDocumentService.getFlowDocument(groupId, flowIndex.getFlowPath()))
                        : flowDocumentService.getFlowDocument(groupId, flowIndex.getFlowPath());
            } catch (RuntimeException ex) {
                log.debug("扫描血缘跳过无法解析的任务 groupId={}, path={}: {}",
                        groupId, flowIndex.getFlowPath(), ex.getMessage());
                continue;
            }
            scannedFlows++;
            FlowScanMeta flowMeta = new FlowScanMeta(
                    !isBlank(doc.flowId()) ? doc.flowId() : flowIndex.getFlowId(),
                    flowIndex.getFlowPath(),
                    Boolean.TRUE.equals(flowIndex.getHasSchedule()),
                    Boolean.TRUE.equals(flowIndex.getScheduleEnabled()),
                    flowIndex.getSchedulePeriod(),
                    doc.ownerName()
            );

            if (doc.stages() == null) {
                continue;
            }
            for (OfflineFlowStageResponse stage : doc.stages()) {
                if (stage == null || stage.nodes() == null) {
                    continue;
                }
                for (OfflineFlowNodeResponse node : stage.nodes()) {
                    if (node != null) {
                        processNode(node, flowMeta, dsMap, tableEntries, edgeMap);
                    }
                }
            }
        }

        Map<String, Set<String>> downstreamAdj = new HashMap<>();
        Map<String, Set<String>> upstreamAdj = new HashMap<>();
        for (MutableEdge edge : edgeMap.values()) {
            downstreamAdj.computeIfAbsent(edge.sourceKey, ignored -> new LinkedHashSet<>()).add(edge.targetKey);
            upstreamAdj.computeIfAbsent(edge.targetKey, ignored -> new LinkedHashSet<>()).add(edge.sourceKey);
        }

        Map<String, StaticTableEntry> frozenTables = new LinkedHashMap<>(tableEntries.size());
        for (Map.Entry<String, MutableTableEntry> e : tableEntries.entrySet()) {
            frozenTables.put(e.getKey(), StaticTableEntry.from(e.getValue()));
        }

        Map<String, MutableEdge> frozenEdges = Collections.unmodifiableMap(new LinkedHashMap<>(edgeMap));
        Map<String, Set<String>> frozenUpstream = freezeAdjacency(upstreamAdj);
        Map<String, Set<String>> frozenDownstream = freezeAdjacency(downstreamAdj);

        return new StaticLineageSnapshot(
                branch,
                LocalDateTime.now(),
                scannedFlows,
                Collections.unmodifiableMap(frozenTables),
                frozenEdges,
                frozenUpstream,
                frozenDownstream
        );
    }

    private static Map<String, Set<String>> freezeAdjacency(Map<String, Set<String>> source) {
        Map<String, Set<String>> frozen = new HashMap<>(source.size());
        for (Map.Entry<String, Set<String>> e : source.entrySet()) {
            frozen.put(e.getKey(), Collections.unmodifiableSet(new LinkedHashSet<>(e.getValue())));
        }
        return Collections.unmodifiableMap(frozen);
    }

    private CatalogSnapshot overlayQualityStatuses(StaticLineageSnapshot staticSnapshot,
                                                   List<DataSource> groupDataSources,
                                                   List<WbQualityCheckLog> latestQualityLogs) {
        Map<Long, DataSource> dsMap = new HashMap<>(groupDataSources.size());
        for (DataSource ds : groupDataSources) {
            dsMap.put(ds.getId(), ds);
        }

        Map<String, MutableTableEntry> tableEntries = new LinkedHashMap<>(staticSnapshot.tableEntries().size());
        for (Map.Entry<String, StaticTableEntry> e : staticSnapshot.tableEntries().entrySet()) {
            tableEntries.put(e.getKey(), e.getValue().toMutableCopy());
        }

        attachLatestQualityStatuses(latestQualityLogs, dsMap, tableEntries);

        Map<String, Set<String>> upstreamAdj = staticSnapshot.upstreamAdj();
        Map<String, Set<String>> downstreamAdj = staticSnapshot.downstreamAdj();
        Map<String, CatalogTableSummary> summaryByKey = new LinkedHashMap<>(tableEntries.size());
        List<CatalogTableSummary> summaries = new ArrayList<>(tableEntries.size());
        for (MutableTableEntry entry : tableEntries.values()) {
            CatalogTableSummary summary = new CatalogTableSummary(
                    entry.tableKey,
                    entry.dataSourceId,
                    entry.dataSourceName,
                    entry.dataSourceType,
                    entry.database,
                    entry.table,
                    entry.producers.size(),
                    entry.consumers.size(),
                    entry.qualityTasks.size(),
                    upstreamAdj.getOrDefault(entry.tableKey, Set.of()).size(),
                    downstreamAdj.getOrDefault(entry.tableKey, Set.of()).size(),
                    entry.latestQualityStatus,
                    entry.latestQualityAt,
                    entry.latestQualityExecutionId,
                    entry.resolvePrimaryOwner()
            );
            summaryByKey.put(entry.tableKey, summary);
            summaries.add(summary);
        }

        summaries.sort(Comparator
                .comparingInt((CatalogTableSummary s) -> s.producerCount() + s.consumerCount() + s.qualityRuleTaskCount()).reversed()
                .thenComparing(CatalogTableSummary::table, String.CASE_INSENSITIVE_ORDER));

        return new CatalogSnapshot(
                staticSnapshot.branch(),
                staticSnapshot.scannedAt(),
                staticSnapshot.scannedFlowCount(),
                tableEntries,
                summaryByKey,
                List.copyOf(summaries),
                staticSnapshot.edgeMap(),
                upstreamAdj,
                downstreamAdj
        );
    }

    private List<QualityCheckRunResponse> loadRecentQualityLogs(Long groupId, MutableTableEntry entry) {
        List<QualityCheckRunResponse> direct = qualityExecutionService.listRecentByTable(
                groupId, entry.dataSourceId, entry.database, entry.table, RECENT_QUALITY_LOG_LIMIT);
        if ((direct != null && !direct.isEmpty()) || !"POSTGRESQL".equalsIgnoreCase(entry.dataSourceType)) {
            return direct == null ? List.of() : direct;
        }
        DataSource ds = dataSourceService.getById(entry.dataSourceId);
        if (ds == null || isBlank(ds.getDatabaseName())) {
            return List.of();
        }
        String defaultSchema = resolveDefaultSqlDb(ds);
        String pgTableKey = (!isBlank(entry.database) && !entry.database.equalsIgnoreCase(defaultSchema))
                ? entry.database + "." + entry.table
                : entry.table;
        List<QualityCheckRunResponse> byDb = qualityExecutionService.listRecentByTable(
                groupId, entry.dataSourceId, ds.getDatabaseName(), pgTableKey, RECENT_QUALITY_LOG_LIMIT);
        return byDb == null ? List.of() : byDb;
    }

    private void attachLatestQualityStatuses(List<WbQualityCheckLog> latestQualityLogs,
                                             Map<Long, DataSource> dsMap,
                                             Map<String, MutableTableEntry> tableEntries) {
        for (WbQualityCheckLog qLog : latestQualityLogs) {
            if (qLog == null || qLog.getDatasourceId() == null || isBlank(qLog.getTargetTable())) {
                continue;
            }
            DataSource ds = dsMap.get(qLog.getDatasourceId());
            NormalizedTableRef normalized = normalizeEndpointTable(
                    ds, ds != null ? ds.getType() : null, qLog.getTargetDatabase(), qLog.getTargetTable());
            MutableTableEntry entry = findTableEntry(tableEntries, qLog.getDatasourceId(), normalized.database(), normalized.table());
            if (entry == null) {
                entry = getOrCreateTable(tableEntries, qLog.getDatasourceId(), ds,
                        normalized.database(), normalized.table(), qLog.getDatasourceName());
            }
            if (entry.latestQualityAt == null
                    || (qLog.getCreatedAt() != null && qLog.getCreatedAt().isAfter(entry.latestQualityAt))) {
                entry.latestQualityStatus = qLog.getOverallStatus();
                entry.latestQualityAt = qLog.getCreatedAt();
                entry.latestQualityExecutionId = qLog.getExecutionId();
            }
        }
    }

    @Nullable
    private MutableTableEntry findTableEntry(Map<String, MutableTableEntry> tableEntries,
                                             Long dataSourceId,
                                             @Nullable String database,
                                             String table) {
        String exactKey = buildTableKey(dataSourceId, database, table);
        MutableTableEntry exact = tableEntries.get(exactKey);
        if (exact != null) {
            return exact;
        }
        // Only fall back to table-name match when database is unspecified to avoid cross-database mismatch
        if (!isBlank(database)) {
            return null;
        }
        String normTbl = table.trim().toLowerCase(Locale.ROOT);
        for (MutableTableEntry candidate : tableEntries.values()) {
            if (dataSourceId.equals(candidate.dataSourceId)
                    && candidate.table.toLowerCase(Locale.ROOT).equals(normTbl)) {
                return candidate;
            }
        }
        return null;
    }

    private void processNode(OfflineFlowNodeResponse node,
                             FlowScanMeta flowMeta,
                             Map<Long, DataSource> dsMap,
                             Map<String, MutableTableEntry> tableEntries,
                             Map<String, MutableEdge> edgeMap) {
        String kind = node.kind() == null ? "" : node.kind().trim().toUpperCase(Locale.ROOT);
        String taskId = node.taskId() == null ? "node" : node.taskId();

        if ("TRANSFER".equals(kind) && node.transfer() != null) {
            processTransferNode(node.transfer(), taskId, kind, flowMeta, dsMap, tableEntries, edgeMap);
            return;
        }

        if ("DATA_QUALITY".equals(kind) && node.dataSourceId() != null && !isBlank(node.scriptContent())) {
            processQualityNode(node, taskId, kind, flowMeta, dsMap, tableEntries);
            return;
        }

        if (node.dataSourceId() != null && !isBlank(node.scriptContent())
                && ("MYSQL".equals(kind) || "POSTGRESQL".equals(kind) || "CLICKHOUSE".equals(kind)
                || "HIVE_SQL".equals(kind) || "SQL".equals(kind))) {
            DataSource ds = dsMap.get(node.dataSourceId());
            String defaultDb = resolveDefaultSqlDb(ds);
            applySqlLineage(node.scriptContent(), node.dataSourceId(), ds, defaultDb,
                    taskId, kind, flowMeta, tableEntries, edgeMap);
        }
    }

    private void processTransferNode(TransferConfig transfer,
                                     String taskId,
                                     String kind,
                                     FlowScanMeta flowMeta,
                                     Map<Long, DataSource> dsMap,
                                     Map<String, MutableTableEntry> tableEntries,
                                     Map<String, MutableEdge> edgeMap) {
        TransferEndpointConfig src = transfer.source();
        TransferEndpointConfig tgt = transfer.target();
        MutableTableEntry srcEntry = null;
        MutableTableEntry tgtEntry = null;

        if (src != null && src.dataSourceId() != null && !isBlank(src.table())) {
            DataSource srcDs = dsMap.get(src.dataSourceId());
            NormalizedTableRef normalizedSrc = normalizeEndpointTable(srcDs, src.dataSourceType(), src.database(), src.table());
            srcEntry = getOrCreateTable(tableEntries, src.dataSourceId(), srcDs, normalizedSrc.database(), normalizedSrc.table(), null);
            srcEntry.consumers.putIfAbsent(flowMeta.nodeKey(taskId), flowMeta.toRef(taskId, kind, "CONSUMER"));
        }
        if (tgt != null && tgt.dataSourceId() != null && !isBlank(tgt.table())) {
            DataSource tgtDs = dsMap.get(tgt.dataSourceId());
            NormalizedTableRef normalizedTgt = normalizeEndpointTable(tgtDs, tgt.dataSourceType(), tgt.database(), tgt.table());
            tgtEntry = getOrCreateTable(tableEntries, tgt.dataSourceId(), tgtDs, normalizedTgt.database(), normalizedTgt.table(), null);
            tgtEntry.producers.putIfAbsent(flowMeta.nodeKey(taskId), flowMeta.toRef(taskId, kind, "PRODUCER"));
        }
        if (srcEntry != null && tgtEntry != null && !srcEntry.tableKey.equals(tgtEntry.tableKey)) {
            addEdge(edgeMap, srcEntry.tableKey, tgtEntry.tableKey, flowMeta.flowId(), "TRANSFER");
        }
        if (tgt != null && tgt.dataSourceId() != null) {
            DataSource tgtDs = dsMap.get(tgt.dataSourceId());
            String tgtSqlDefaultDb = isPostgresType(tgtDs, tgt.dataSourceType())
                    ? resolveDefaultSqlDb(tgtDs)
                    : (!isBlank(tgt.database()) ? tgt.database() : resolveDefaultSqlDb(tgtDs));
            if (tgt.preSql() != null && !tgt.preSql().isEmpty()) {
                applySqlLineage(String.join(";\n", tgt.preSql()), tgt.dataSourceId(), tgtDs, tgtSqlDefaultDb,
                        taskId, kind, flowMeta, tableEntries, edgeMap);
            }
            if (tgt.postSql() != null && !tgt.postSql().isEmpty()) {
                applySqlLineage(String.join(";\n", tgt.postSql()), tgt.dataSourceId(), tgtDs, tgtSqlDefaultDb,
                        taskId, kind, flowMeta, tableEntries, edgeMap);
            }
        }
    }

    private void processQualityNode(OfflineFlowNodeResponse node,
                                    String taskId,
                                    String kind,
                                    FlowScanMeta flowMeta,
                                    Map<Long, DataSource> dsMap,
                                    Map<String, MutableTableEntry> tableEntries) {
        DataSource ds = dsMap.get(node.dataSourceId());
        try {
            QualityNodeConfig cfg = lenientMapper.readValue(node.scriptContent(), QualityNodeConfig.class);
            String defaultDb = isPostgresType(ds, node.dataSourceType())
                    ? resolveDefaultSqlDb(ds)
                    : (!isBlank(cfg.database()) ? cfg.database() : resolveDefaultSqlDb(ds));
            if (!isBlank(cfg.table())) {
                NormalizedTableRef normalized = normalizeEndpointTable(ds, node.dataSourceType(), cfg.database(), cfg.table());
                MutableTableEntry target = getOrCreateTable(tableEntries, node.dataSourceId(), ds, normalized.database(), normalized.table(), null);
                target.qualityTasks.putIfAbsent(flowMeta.nodeKey(taskId), flowMeta.toRef(taskId, kind, "QUALITY"));
            }
            if (cfg.rules() != null) {
                for (QualityRuleConfig rule : cfg.rules()) {
                    if (rule != null && rule.isEnabled() && "CUSTOM_SQL".equalsIgnoreCase(rule.type()) && !isBlank(rule.customSql())) {
                        LineageResult parsed = SqlTableLineageParser.parse(rule.customSql(), defaultDb, ds != null ? ds.getType() : null);
                        for (TableRef ref : parsed.readTables()) {
                            MutableTableEntry t = getOrCreateTable(tableEntries, node.dataSourceId(), ds, ref.database(), ref.table(), null);
                            t.qualityTasks.putIfAbsent(flowMeta.nodeKey(taskId), flowMeta.toRef(taskId, kind, "QUALITY"));
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("忽略无法解析的质量校验节点配置 flow={}, task={}: {}", flowMeta.flowId(), taskId, ex.getMessage());
        }
    }

    private void applySqlLineage(String sql,
                                 Long dataSourceId,
                                 @Nullable DataSource ds,
                                 String defaultDb,
                                 String taskId,
                                 String kind,
                                 FlowScanMeta flowMeta,
                                 Map<String, MutableTableEntry> tableEntries,
                                 Map<String, MutableEdge> edgeMap) {
        LineageResult lineage = SqlTableLineageParser.parse(sql, defaultDb, ds != null ? ds.getType() : null);
        for (StatementLineage stmt : lineage.statements()) {
            List<MutableTableEntry> stmtReads = new ArrayList<>();
            List<MutableTableEntry> stmtWrites = new ArrayList<>();
            for (TableRef readRef : stmt.readTables()) {
                MutableTableEntry entry = getOrCreateTable(tableEntries, dataSourceId, ds,
                        readRef.database(), readRef.table(), null);
                entry.consumers.putIfAbsent(flowMeta.nodeKey(taskId), flowMeta.toRef(taskId, kind, "CONSUMER"));
                stmtReads.add(entry);
            }
            for (TableRef writeRef : stmt.writeTables()) {
                MutableTableEntry entry = getOrCreateTable(tableEntries, dataSourceId, ds,
                        writeRef.database(), writeRef.table(), null);
                entry.producers.putIfAbsent(flowMeta.nodeKey(taskId), flowMeta.toRef(taskId, kind, "PRODUCER"));
                stmtWrites.add(entry);
            }
            for (MutableTableEntry read : stmtReads) {
                for (MutableTableEntry write : stmtWrites) {
                    if (!read.tableKey.equals(write.tableKey)) {
                        addEdge(edgeMap, read.tableKey, write.tableKey, flowMeta.flowId(), "SQL");
                    }
                }
            }
        }
    }

    private record NormalizedTableRef(String database, String table) {
    }

    private static boolean isPostgresType(@Nullable DataSource ds, @Nullable String fallbackType) {
        String type = ds != null && !isBlank(ds.getType()) ? ds.getType() : fallbackType;
        return "POSTGRESQL".equalsIgnoreCase(type);
    }

    private static NormalizedTableRef normalizeEndpointTable(@Nullable DataSource ds,
                                                             @Nullable String fallbackType,
                                                             @Nullable String configuredDb,
                                                             String rawTable) {
        String trimmedTable = rawTable == null ? "" : rawTable.trim();
        if (isPostgresType(ds, fallbackType)) {
            String defaultSchema = PostgresSchemaSupport.resolveDefaultSchema(
                    ds == null ? null : ds.getConnectionParams());
            PostgresSchemaSupport.SchemaTable parts = PostgresSchemaSupport.splitSchemaAndTable(trimmedTable, defaultSchema);
            return new NormalizedTableRef(parts.schema(), parts.table());
        }
        String resolvedDb = !isBlank(configuredDb) ? configuredDb : resolveDefaultSqlDb(ds);
        return new NormalizedTableRef(resolvedDb, trimmedTable);
    }

    private static String resolveDefaultSqlDb(@Nullable DataSource ds) {
        if (ds == null) {
            return "";
        }
        if ("POSTGRESQL".equalsIgnoreCase(ds.getType())) {
            return PostgresSchemaSupport.resolveDefaultSchema(ds.getConnectionParams());
        }
        return ds.getDatabaseName() == null ? "" : ds.getDatabaseName();
    }

    private LineageSubgraph buildLineageSubgraph(CatalogSnapshot snapshot, String centerKey) {
        Map<String, Integer> depthMap = new LinkedHashMap<>();
        depthMap.put(centerKey, 0);

        Deque<String> upQueue = new ArrayDeque<>();
        upQueue.add(centerKey);
        while (!upQueue.isEmpty() && depthMap.size() < MAX_LINEAGE_NODES) {
            String current = upQueue.poll();
            int curDepth = depthMap.get(current);
            if (curDepth <= -MAX_LINEAGE_DEPTH) continue;
            for (String prev : snapshot.upstreamAdj().getOrDefault(current, Set.of())) {
                if (!depthMap.containsKey(prev) && depthMap.size() < MAX_LINEAGE_NODES) {
                    depthMap.put(prev, curDepth - 1);
                    upQueue.add(prev);
                }
            }
        }

        Deque<String> downQueue = new ArrayDeque<>();
        downQueue.add(centerKey);
        while (!downQueue.isEmpty() && depthMap.size() < MAX_LINEAGE_NODES) {
            String current = downQueue.poll();
            int curDepth = depthMap.get(current);
            if (curDepth >= MAX_LINEAGE_DEPTH) continue;
            for (String next : snapshot.downstreamAdj().getOrDefault(current, Set.of())) {
                if (!depthMap.containsKey(next) && depthMap.size() < MAX_LINEAGE_NODES) {
                    depthMap.put(next, curDepth + 1);
                    downQueue.add(next);
                }
            }
        }

        List<CatalogLineageNode> nodes = new ArrayList<>(depthMap.size());
        for (Map.Entry<String, Integer> e : depthMap.entrySet()) {
            CatalogTableSummary s = snapshot.summaryByKey().get(e.getKey());
            if (s == null) continue;
            nodes.add(new CatalogLineageNode(
                    s.tableKey(),
                    s.dataSourceId(),
                    s.dataSourceName(),
                    s.dataSourceType(),
                    s.database(),
                    s.table(),
                    e.getValue(),
                    s.tableKey().equals(centerKey),
                    s.latestQualityStatus(),
                    s.producerCount(),
                    s.consumerCount()
            ));
        }

        List<CatalogLineageEdge> edges = new ArrayList<>();
        for (MutableEdge edge : snapshot.edgeMap().values()) {
            if (depthMap.containsKey(edge.sourceKey) && depthMap.containsKey(edge.targetKey)) {
                edges.add(new CatalogLineageEdge(
                        edge.sourceKey,
                        edge.targetKey,
                        List.copyOf(edge.flowIds),
                        edge.edgeKind
                ));
            }
        }

        return new LineageSubgraph(nodes, edges);
    }

    private MutableTableEntry getOrCreateTable(Map<String, MutableTableEntry> tableEntries,
                                               Long dataSourceId,
                                               @Nullable DataSource ds,
                                               @Nullable String database,
                                               String table,
                                               @Nullable String fallbackDsName) {
        String cleanDb = database == null ? "" : SqlTableLineageParser.normalizeIdentifier(database);
        String cleanTbl = SqlTableLineageParser.normalizeIdentifier(table);
        String key = buildTableKey(dataSourceId, cleanDb, cleanTbl);
        return tableEntries.computeIfAbsent(key, ignored -> {
            String dsName = ds != null ? ds.getName() : (!isBlank(fallbackDsName) ? fallbackDsName : "数据源 #" + dataSourceId);
            String dsType = ds != null ? ds.getType() : "UNKNOWN";
            return new MutableTableEntry(key, dataSourceId, dsName, dsType, cleanDb, cleanTbl);
        });
    }

    private void addEdge(Map<String, MutableEdge> edgeMap,
                         String sourceKey,
                         String targetKey,
                         String flowId,
                         String edgeKind) {
        String edgeKey = sourceKey + "->" + targetKey;
        MutableEdge edge = edgeMap.computeIfAbsent(edgeKey, ignored -> new MutableEdge(sourceKey, targetKey, edgeKind));
        if (!isBlank(flowId)) {
            edge.flowIds.add(flowId);
        }
        if ("TRANSFER".equals(edgeKind)) {
            edge.edgeKind = "TRANSFER";
        }
    }

    private boolean matchesKeyword(CatalogTableSummary item, @Nullable MutableTableEntry entry, String kw) {
        if (containsIgnoreCase(item.table(), kw)
                || containsIgnoreCase(item.database(), kw)
                || containsIgnoreCase(item.dataSourceName(), kw)
                || containsIgnoreCase(item.ownerName(), kw)) {
            return true;
        }
        if (entry != null) {
            for (CatalogFlowRef ref : entry.producers.values()) {
                if (containsIgnoreCase(ref.flowId(), kw)) return true;
            }
            for (CatalogFlowRef ref : entry.consumers.values()) {
                if (containsIgnoreCase(ref.flowId(), kw)) return true;
            }
            for (CatalogFlowRef ref : entry.qualityTasks.values()) {
                if (containsIgnoreCase(ref.flowId(), kw)) return true;
            }
        }
        return false;
    }

    private String resolveTargetBranch(Long groupId, @Nullable String requestedBranch) {
        if (!isBlank(requestedBranch)) {
            return requestedBranch.trim();
        }
        return resolveBranch(groupId);
    }

    private record BranchDiscovery(List<String> availableBranches, List<BranchAssetCount> otherBranchesWithAssets) {
    }

    private BranchDiscovery discoverBranches(Long groupId, String activeBranch) {
        Set<String> available = new LinkedHashSet<>();
        String defaultBranch = resolveBranch(groupId);
        available.add(defaultBranch);
        available.add(activeBranch);
        Map<String, Integer> countsByBranch = new LinkedHashMap<>();
        List<WbOfflineFlowIndex> allRows = flowIndexMapper.findByGroup(groupId);
        if (allRows != null) {
            for (WbOfflineFlowIndex row : allRows) {
                if (row == null || isBlank(row.getBranch())) {
                    continue;
                }
                String rowBranch = row.getBranch().trim();
                available.add(rowBranch);
                countsByBranch.merge(rowBranch, 1, Integer::sum);
            }
        }
        List<String> sortedBranches = available.stream()
                .sorted(Comparator
                        .comparing((String b) -> !defaultBranch.equals(b))
                        .thenComparing(String.CASE_INSENSITIVE_ORDER))
                .toList();
        List<BranchAssetCount> others = countsByBranch.entrySet().stream()
                .filter(entry -> !entry.getKey().equals(activeBranch) && entry.getValue() > 0)
                .map(entry -> new BranchAssetCount(entry.getKey(), entry.getValue()))
                .sorted(Comparator
                        .comparingInt(BranchAssetCount::flowCount).reversed()
                        .thenComparing(BranchAssetCount::branch, String.CASE_INSENSITIVE_ORDER))
                .toList();
        return new BranchDiscovery(sortedBranches, others);
    }

    private String resolveBranch(Long groupId) {
        try {
            String branch = repoStatusService.getCurrentBranch(groupId);
            return isBlank(branch) ? "main" : branch.trim();
        } catch (RuntimeException ex) {
            return "main";
        }
    }

    private String computeStaticFingerprint(String branch,
                                            List<WbOfflineFlowIndex> indexedFlows,
                                            List<DataSource> dataSources) {
        StringBuilder sb = new StringBuilder(branch).append('|');
        indexedFlows.stream()
                .filter(f -> f != null && f.getFlowPath() != null)
                .sorted(Comparator.comparing(WbOfflineFlowIndex::getFlowPath))
                .forEach(f -> sb.append(f.getFlowPath()).append(':')
                        .append(f.getFileMtimeMs()).append(':')
                        .append(f.getFileSize()).append(':')
                        .append(f.getScheduleEnabled()).append(';'));
        sb.append('|');
        dataSources.stream()
                .filter(d -> d != null && d.getId() != null)
                .sorted(Comparator.comparing(DataSource::getId))
                .forEach(d -> sb.append(d.getId()).append(':')
                        .append(d.getName()).append(':')
                        .append(d.getType()).append(':')
                        .append(d.getStatus()).append(':')
                        .append(d.getDatabaseName()).append(';'));
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            return Integer.toHexString(sb.toString().hashCode());
        }
    }

    static String buildTableKey(Long dataSourceId, @Nullable String database, String table) {
        String dbPart = database == null ? "" : database.trim().toLowerCase(Locale.ROOT);
        String tblPart = table.trim().toLowerCase(Locale.ROOT);
        return dataSourceId + ":" + dbPart + ":" + tblPart;
    }

    private static boolean containsIgnoreCase(@Nullable String value, String lowerKw) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerKw);
    }

    private static boolean isBlank(@Nullable String value) {
        return value == null || value.isBlank();
    }

    private record FlowScanMeta(
            String flowId,
            String flowPath,
            boolean hasSchedule,
            boolean scheduleEnabled,
            @Nullable String schedulePeriod,
            @Nullable String ownerName
    ) {
        String nodeKey(String taskId) {
            return flowPath + ":" + taskId;
        }

        CatalogFlowRef toRef(String taskId, String kind, String relation) {
            return new CatalogFlowRef(flowId, flowPath, taskId, kind, relation,
                    hasSchedule, scheduleEnabled, schedulePeriod, ownerName);
        }
    }

    private record LiveMetadataResult(List<ColumnMetadata> columns, String ddl, @Nullable String error) {
    }

    private record CachedStaticSnapshot(String fingerprint, Instant cachedAt, StaticLineageSnapshot snapshot) {
    }

    private record LineageSubgraph(List<CatalogLineageNode> nodes, List<CatalogLineageEdge> edges) {
    }

    private record StaticLineageSnapshot(
            String branch,
            LocalDateTime scannedAt,
            int scannedFlowCount,
            Map<String, StaticTableEntry> tableEntries,
            Map<String, MutableEdge> edgeMap,
            Map<String, Set<String>> upstreamAdj,
            Map<String, Set<String>> downstreamAdj
    ) {
    }

    private record StaticTableEntry(
            String tableKey,
            Long dataSourceId,
            String dataSourceName,
            String dataSourceType,
            String database,
            String table,
            Map<String, CatalogFlowRef> producers,
            Map<String, CatalogFlowRef> consumers,
            Map<String, CatalogFlowRef> qualityTasks
    ) {
        static StaticTableEntry from(MutableTableEntry src) {
            return new StaticTableEntry(
                    src.tableKey,
                    src.dataSourceId,
                    src.dataSourceName,
                    src.dataSourceType,
                    src.database,
                    src.table,
                    Collections.unmodifiableMap(new LinkedHashMap<>(src.producers)),
                    Collections.unmodifiableMap(new LinkedHashMap<>(src.consumers)),
                    Collections.unmodifiableMap(new LinkedHashMap<>(src.qualityTasks))
            );
        }

        MutableTableEntry toMutableCopy() {
            MutableTableEntry copy = new MutableTableEntry(
                    tableKey, dataSourceId, dataSourceName, dataSourceType, database, table);
            copy.producers.putAll(producers);
            copy.consumers.putAll(consumers);
            copy.qualityTasks.putAll(qualityTasks);
            return copy;
        }
    }

    private record CatalogSnapshot(
            String branch,
            LocalDateTime scannedAt,
            int scannedFlowCount,
            Map<String, MutableTableEntry> tableEntries,
            Map<String, CatalogTableSummary> summaryByKey,
            List<CatalogTableSummary> allSummaries,
            Map<String, MutableEdge> edgeMap,
            Map<String, Set<String>> upstreamAdj,
            Map<String, Set<String>> downstreamAdj
    ) {
    }

    private static final class MutableTableEntry {
        final String tableKey;
        final Long dataSourceId;
        final String dataSourceName;
        final String dataSourceType;
        final String database;
        final String table;
        final Map<String, CatalogFlowRef> producers = new LinkedHashMap<>();
        final Map<String, CatalogFlowRef> consumers = new LinkedHashMap<>();
        final Map<String, CatalogFlowRef> qualityTasks = new LinkedHashMap<>();
        String latestQualityStatus;
        LocalDateTime latestQualityAt;
        String latestQualityExecutionId;

        MutableTableEntry(String tableKey, Long dataSourceId, String dataSourceName,
                          String dataSourceType, String database, String table) {
            this.tableKey = tableKey;
            this.dataSourceId = dataSourceId;
            this.dataSourceName = dataSourceName;
            this.dataSourceType = dataSourceType;
            this.database = database;
            this.table = table;
        }

        @Nullable
        String resolvePrimaryOwner() {
            for (CatalogFlowRef ref : producers.values()) {
                if (!isBlank(ref.ownerName())) return ref.ownerName();
            }
            for (CatalogFlowRef ref : consumers.values()) {
                if (!isBlank(ref.ownerName())) return ref.ownerName();
            }
            for (CatalogFlowRef ref : qualityTasks.values()) {
                if (!isBlank(ref.ownerName())) return ref.ownerName();
            }
            return null;
        }
    }

    private static final class MutableEdge {
        final String sourceKey;
        final String targetKey;
        final Set<String> flowIds = new LinkedHashSet<>();
        String edgeKind;

        MutableEdge(String sourceKey, String targetKey, String edgeKind) {
            this.sourceKey = sourceKey;
            this.targetKey = targetKey;
            this.edgeKind = edgeKind;
        }
    }
}
