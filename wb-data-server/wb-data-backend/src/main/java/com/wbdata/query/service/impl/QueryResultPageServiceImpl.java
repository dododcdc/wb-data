package com.wbdata.query.service.impl;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.event.DataSourceInvalidatedEvent;
import com.wbdata.datasource.service.AuthorizedDataSourceService;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.QueryExecutionListener;
import com.wbdata.plugin.api.QueryResult;
import com.wbdata.query.dto.QueryPageResponse;
import com.wbdata.query.exception.HighRiskSqlConfirmationRequiredException;
import com.wbdata.query.exception.QueryCancelledException;
import com.wbdata.query.exception.QueryReadOnlyBlockedException;
import com.wbdata.query.mapper.WbDatasourceQueryDailyMapper;
import com.wbdata.query.service.ActiveQueryRegistry;
import com.wbdata.query.service.QueryHistoryService;
import com.wbdata.query.service.QueryResultPageService;
import com.wbdata.query.service.QueryService;
import com.wbdata.sql.QuerySqlInspector;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class QueryResultPageServiceImpl implements QueryResultPageService {

    public static final int INTERACTIVE_FETCH_LIMIT = 5_000;
    public static final int DEFAULT_PAGE_SIZE = 100;
    public static final int MIN_PAGE_SIZE = 10;
    public static final int MAX_PAGE_SIZE = 500;
    private static final long CACHE_MAX_TOTAL_ROWS = 50_000L;
    private static final long CACHE_IDLE_TTL_MINUTES = 10L;

    private final QueryService queryService;
    private final AuthorizedDataSourceService authorizedDataSourceService;
    private final int interactiveFetchLimit;
    private final Cache<String, CachedQuerySession> sessionCache;
    @Nullable
    private WbDatasourceQueryDailyMapper queryDailyMapper;
    @Nullable
    private QueryHistoryService queryHistoryService;
    @Nullable
    private ActiveQueryRegistry activeQueryRegistry;

    @Autowired(required = false)
    public void setQueryDailyMapper(@Nullable WbDatasourceQueryDailyMapper queryDailyMapper) {
        this.queryDailyMapper = queryDailyMapper;
    }

    @Autowired(required = false)
    public void setQueryHistoryService(@Nullable QueryHistoryService queryHistoryService) {
        this.queryHistoryService = queryHistoryService;
    }

    @Autowired(required = false)
    public void setActiveQueryRegistry(@Nullable ActiveQueryRegistry activeQueryRegistry) {
        this.activeQueryRegistry = activeQueryRegistry;
    }

    @Autowired
    public QueryResultPageServiceImpl(QueryService queryService,
                                      AuthorizedDataSourceService authorizedDataSourceService) {
        this.queryService = queryService;
        this.authorizedDataSourceService = authorizedDataSourceService;
        this.interactiveFetchLimit = INTERACTIVE_FETCH_LIMIT;
        this.sessionCache = Caffeine.newBuilder()
                .maximumWeight(CACHE_MAX_TOTAL_ROWS)
                .<String, CachedQuerySession>weigher((_id, session) -> Math.max(1, session.rows().size()))
                .expireAfterAccess(CACHE_IDLE_TTL_MINUTES, TimeUnit.MINUTES)
                .build();
    }

    QueryResultPageServiceImpl(QueryService queryService,
                               AuthorizedDataSourceService authorizedDataSourceService,
                               long maxTotalRows,
                               int interactiveFetchLimit) {
        this.queryService = queryService;
        this.authorizedDataSourceService = authorizedDataSourceService;
        this.interactiveFetchLimit = interactiveFetchLimit;
        this.sessionCache = Caffeine.newBuilder()
                .executor(Runnable::run)
                .maximumWeight(Math.max(1L, maxTotalRows))
                .<String, CachedQuerySession>weigher((_id, session) -> Math.max(1, session.rows().size()))
                .expireAfterAccess(CACHE_IDLE_TTL_MINUTES, TimeUnit.MINUTES)
                .build();
    }

    void cleanUpCacheForTest() {
        sessionCache.cleanUp();
    }

    int cachedSessionCountForTest() {
        sessionCache.cleanUp();
        return sessionCache.asMap().size();
    }

    @Override
    public QueryPageResponse executePagedQuery(Long dataSourceId,
                                             String sql,
                                             String database,
                                             Integer requestedPage,
                                             Integer requestedPageSize) {
        return executePagedQuery(dataSourceId, sql, database, requestedPage, requestedPageSize, false);
    }

    @Override
    public QueryPageResponse executePagedQuery(Long dataSourceId,
                                             String sql,
                                             String database,
                                             Integer requestedPage,
                                             Integer requestedPageSize,
                                             boolean confirmHighRisk) {
        return executePagedQuery(dataSourceId, sql, database, requestedPage, requestedPageSize, confirmHighRisk, null);
    }

    @Override
    public QueryPageResponse executePagedQuery(Long dataSourceId,
                                             String sql,
                                             String database,
                                             Integer requestedPage,
                                             Integer requestedPageSize,
                                             boolean confirmHighRisk,
                                             @Nullable String queryId) {
        Long ownerId = AuthContext.require().id();
        DataSource dataSource = authorizedDataSourceService.requireEnabledDataSource(dataSourceId, Permission.QUERY_USE);
        int pageSize = normalizePageSize(requestedPageSize);
        int page = requestedPage == null || requestedPage < 1 ? 1 : requestedPage;
        QuerySqlInspector.Inspection inspection = QuerySqlInspector.inspect(sql, dataSource.getType());
        WriteAuditContext auditCtx = new WriteAuditContext(ownerId, dataSource, database, inspection, confirmHighRisk, sql);

        long startNanos = System.nanoTime();
        QueryResult raw;
        ActiveQueryRegistry.ActiveQueryHandle activeHandle = activeQueryRegistry != null
                ? activeQueryRegistry.register(queryId, ownerId, dataSourceId)
                : null;
        try (ActiveQueryRegistry.ActiveQueryHandle ignored = activeHandle) {
            if (activeHandle != null) {
                QueryExecutionListener listener = activeHandle.asExecutionListener();
                raw = queryService.executeQuery(dataSourceId, sql, database, interactiveFetchLimit, confirmHighRisk, listener);
                if (activeHandle.isCancelled()) {
                    throw new QueryCancelledException(activeHandle.queryId());
                }
            } else {
                raw = queryService.executeQuery(dataSourceId, sql, database, interactiveFetchLimit, confirmHighRisk);
            }
        } catch (HighRiskSqlConfirmationRequiredException ex) {
            recordWriteAudit("QUERY_HIGH_RISK_PROMPTED", "BLOCKED", auditCtx);
            throw ex;
        } catch (QueryReadOnlyBlockedException ex) {
            recordWriteAudit("QUERY_READONLY_BLOCKED", "DENIED", auditCtx);
            throw ex;
        } catch (QueryCancelledException ex) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNanos));
            recordHistoryFailure(dataSource, ownerId, database, sql, elapsedMs, ex);
            throw ex;
        } catch (RuntimeException ex) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNanos));
            if (activeHandle != null && activeHandle.isCancelled()) {
                QueryCancelledException cancelled = new QueryCancelledException(activeHandle.queryId());
                recordHistoryFailure(dataSource, ownerId, database, sql, elapsedMs, cancelled);
                throw cancelled;
            }
            recordHistoryFailure(dataSource, ownerId, database, sql, elapsedMs, ex);
            if (!inspection.singleStatement()) {
                recordWriteAudit("QUERY_MULTI_STATEMENT_BLOCKED", "DENIED", auditCtx);
            } else if (!inspection.readOnlyQuery()) {
                recordWriteAudit("QUERY_WRITE_EXECUTE", "FAILED", auditCtx);
            }
            throw ex;
        }
        if (inspection.singleStatement() && !inspection.readOnlyQuery()) {
            recordWriteAudit("QUERY_WRITE_EXECUTE", "SUCCESS", auditCtx);
        }
        recordDailyQueryCount(dataSource);
        List<ColumnMetadata> columns = raw.columns() != null ? List.copyOf(raw.columns()) : List.of();
        List<Map<String, Object>> allRows = raw.rows() != null ? List.copyOf(raw.rows()) : List.of();
        recordHistorySuccess(dataSource, ownerId, database, sql, raw.executionTimeMs(), columns.isEmpty() ? null : allRows.size());

        if (columns.isEmpty() || allRows.isEmpty()) {
            return new QueryPageResponse(
                    null,
                    columns,
                    allRows,
                    raw.executionTimeMs(),
                    raw.message(),
                    raw.truncated(),
                    raw.rowLimit(),
                    1,
                    pageSize,
                    allRows.size(),
                    0,
                    false,
                    false
            );
        }

        String resultId = UUID.randomUUID().toString();
        CachedQuerySession session = new CachedQuerySession(
                resultId,
                ownerId,
                dataSource.getGroupId(),
                dataSource.getId(),
                columns,
                allRows,
                raw.executionTimeMs(),
                raw.message(),
                raw.truncated(),
                raw.rowLimit()
        );
        sessionCache.put(resultId, session);
        return sliceSession(session, page, pageSize);
    }

    @Override
    public QueryPageResponse getPage(String resultId, Integer requestedPage, Integer requestedPageSize) {
        Long ownerId = AuthContext.require().id();
        if (resultId == null || resultId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "查询结果缓存已过期或不存在，请重新执行 SQL");
        }
        CachedQuerySession session = sessionCache.getIfPresent(resultId);
        if (session == null || !Objects.equals(session.ownerId(), ownerId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "查询结果缓存已过期或不存在，请重新执行 SQL");
        }
        DataSource dataSource = authorizedDataSourceService.requireDataSource(session.dataSourceId(), Permission.QUERY_USE);
        if (!Objects.equals(session.groupId(), dataSource.getGroupId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "数据源所属项目组已变更，请重新执行 SQL");
        }
        return sliceSession(session, requestedPage, normalizePageSize(requestedPageSize));
    }

    @EventListener
    public void onDataSourceInvalidated(DataSourceInvalidatedEvent event) {
        if (event == null || event.dataSourceId() == null) {
            return;
        }
        Long targetId = event.dataSourceId();
        sessionCache.asMap().entrySet().removeIf(entry -> Objects.equals(entry.getValue().dataSourceId(), targetId));
    }

    private void recordDailyQueryCount(DataSource dataSource) {
        if (queryDailyMapper == null || dataSource == null || dataSource.getGroupId() == null || dataSource.getId() == null) {
            return;
        }
        try {
            queryDailyMapper.incrementDailyCount(dataSource.getGroupId(), dataSource.getId(), LocalDate.now());
        } catch (RuntimeException ex) {
            log.debug("记录自助查询日级计数失败，已忽略: groupId={}, dataSourceId={}, error={}",
                    dataSource.getGroupId(), dataSource.getId(), ex.getMessage());
        }
    }

    private void recordHistorySuccess(DataSource dataSource,
                                      Long userId,
                                      String database,
                                      String sql,
                                      long executionTimeMs,
                                      Integer rowCount) {
        if (queryHistoryService == null || dataSource == null || dataSource.getGroupId() == null) {
            return;
        }
        queryHistoryService.recordSuccess(
                dataSource.getGroupId(), userId, dataSource, database, sql, executionTimeMs, rowCount);
    }

    private void recordHistoryFailure(DataSource dataSource,
                                      Long userId,
                                      String database,
                                      String sql,
                                      long executionTimeMs,
                                      RuntimeException ex) {
        if (queryHistoryService == null || dataSource == null || dataSource.getGroupId() == null) {
            return;
        }
        String errorMessage = resolveErrorMessage(ex);
        queryHistoryService.recordFailure(
                dataSource.getGroupId(), userId, dataSource, database, sql, executionTimeMs, errorMessage);
    }

    private void recordWriteAudit(String event, String result, WriteAuditContext ctx) {
        String target = "group:" + ctx.dataSource().getGroupId() + "/datasource:" + ctx.dataSource().getId();
        String safeDb = (ctx.database() != null && !ctx.database().isBlank())
                ? sanitizeAuditField(ctx.database(), 64)
                : sanitizeAuditField(ctx.dataSource().getDatabaseName(), 64);
        String keyword = ctx.inspection().leadingKeyword() != null ? ctx.inspection().leadingKeyword() : "-";
        String highRisk = ctx.inspection().highRiskKind() != null ? ctx.inspection().highRiskKind().name() : "NONE";
        String snippet = sanitizeAuditField(ctx.sql(), 200);
        SecurityAuditLogger.record(
                event,
                ctx.actorUserId(),
                target,
                result,
                "db=" + safeDb + " keyword=" + keyword + " highRisk=" + highRisk
                        + " confirmed=" + ctx.confirmHighRisk() + " sql=" + snippet
        );
    }

    private record WriteAuditContext(
            Long actorUserId,
            DataSource dataSource,
            String database,
            QuerySqlInspector.Inspection inspection,
            boolean confirmHighRisk,
            String sql
    ) {
    }

    private static String sanitizeAuditField(@Nullable String value, int maxLen) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        String singleLine = value.replaceAll("[\\r\\n\\t]+", " ").replaceAll(" {2,}", " ").trim();
        if (singleLine.length() <= maxLen) {
            return singleLine;
        }
        return singleLine.substring(0, maxLen) + "...";
    }

    private static String resolveErrorMessage(RuntimeException ex) {
        if (ex instanceof ResponseStatusException rse && rse.getReason() != null && !rse.getReason().isBlank()) {
            return rse.getReason();
        }
        if (ex.getMessage() != null && !ex.getMessage().isBlank()) {
            return ex.getMessage();
        }
        return ex.getClass().getSimpleName();
    }

    private static int normalizePageSize(Integer requestedPageSize) {
        if (requestedPageSize == null) {
            return DEFAULT_PAGE_SIZE;
        }
        return Math.min(Math.max(requestedPageSize, MIN_PAGE_SIZE), MAX_PAGE_SIZE);
    }

    private static QueryPageResponse sliceSession(CachedQuerySession session, Integer requestedPage, int pageSize) {
        int totalRows = session.rows().size();
        int totalPages = (totalRows + pageSize - 1) / pageSize;
        int page = requestedPage == null ? 1 : Math.min(Math.max(requestedPage, 1), totalPages);
        int fromIndex = (page - 1) * pageSize;
        int toIndex = Math.min(fromIndex + pageSize, totalRows);
        List<Map<String, Object>> pageRows = List.copyOf(session.rows().subList(fromIndex, toIndex));

        return new QueryPageResponse(
                session.resultId(),
                session.columns(),
                pageRows,
                session.executionTimeMs(),
                session.message(),
                session.truncated(),
                session.rowLimit(),
                page,
                pageSize,
                totalRows,
                totalPages,
                page < totalPages,
                page > 1
        );
    }

    private record CachedQuerySession(
            String resultId,
            Long ownerId,
            Long groupId,
            Long dataSourceId,
            List<ColumnMetadata> columns,
            List<Map<String, Object>> rows,
            long executionTimeMs,
            String message,
            boolean truncated,
            int rowLimit
    ) {
    }
}
