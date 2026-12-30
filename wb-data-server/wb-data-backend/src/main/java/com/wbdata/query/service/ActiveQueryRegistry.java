package com.wbdata.query.service;

import com.wbdata.common.concurrency.HaProperties;
import com.wbdata.plugin.api.QueryExecutionListener;
import com.wbdata.query.dto.QueryCancelResponse;
import com.wbdata.query.enums.QueryCancelStatus;
import com.wbdata.query.exception.QueryCancelledException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 跟踪当前节点正在执行的交互式 SQL 查询及其 JDBC {@link Statement}，支持归属校验与主动取消。
 */
@Slf4j
@Service
public class ActiveQueryRegistry {

    private static final Pattern SAFE_QUERY_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Duration REMOTE_CANCEL_TTL = Duration.ofMinutes(2);

    private final ConcurrentHashMap<String, ActiveQueryEntry> activeQueries = new ConcurrentHashMap<>();
    @Nullable
    private final QueryCancelSignalPort cancelSignalPort;
    @Nullable
    private final HaProperties haProperties;

    public ActiveQueryRegistry() {
        this(null, null);
    }

    @Autowired
    public ActiveQueryRegistry(
            @Nullable QueryCancelSignalPort cancelSignalPort,
            @Nullable HaProperties haProperties) {
        this.cancelSignalPort = cancelSignalPort;
        this.haProperties = haProperties;
    }

    public ActiveQueryHandle register(@Nullable String requestedQueryId, Long ownerId, Long dataSourceId) {
        String queryId = normalizeOrGenerateQueryId(requestedQueryId);
        ActiveQueryEntry entry = new ActiveQueryEntry(queryId, ownerId, dataSourceId, Thread.currentThread());
        ActiveQueryEntry existing = activeQueries.putIfAbsent(queryId, entry);
        if (existing != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该查询标识正在执行中，请勿重复提交");
        }
        return new ActiveQueryHandle(entry);
    }

    public QueryCancelResponse cancel(String rawQueryId, Long requesterUserId, boolean systemAdmin) {
        String queryId = requireValidQueryId(rawQueryId);
        ActiveQueryEntry entry = activeQueries.get(queryId);
        if (entry == null) {
            if (isRemoteCancelEnabled()) {
                try {
                    cancelSignalPort.publish(queryId, requesterUserId, systemAdmin, REMOTE_CANCEL_TTL);
                    log.info("本地未命中活跃查询，已发布跨副本取消信令: queryId={}, requesterUserId={}",
                            queryId, requesterUserId);
                    return new QueryCancelResponse(queryId, true, QueryCancelStatus.CANCELLED);
                } catch (RuntimeException ex) {
                    log.warn("发布跨副本 SQL 取消信令失败: queryId={}, error={}", queryId, ex.getMessage());
                }
            }
            return new QueryCancelResponse(queryId, false, QueryCancelStatus.NOT_FOUND);
        }
        if (!Objects.equals(entry.ownerId, requesterUserId) && !systemAdmin) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权取消其他用户的查询");
        }

        Statement activeStatement;
        boolean firstCancel;
        synchronized (entry.lock) {
            if (entry.handleClosed || entry.statementClosed) {
                return new QueryCancelResponse(queryId, false, QueryCancelStatus.NOT_FOUND);
            }
            firstCancel = entry.cancelled.compareAndSet(false, true);
            activeStatement = entry.statement;
            if (activeStatement == null) {
                // 尚未创建 Statement（仍在建连或排队阶段），在锁内中断执行线程，确保严格先于 close() 的中断位清理。
                entry.executingThread.interrupt();
            }
        }

        if (activeStatement != null) {
            cancelStatementQuietly(activeStatement, entry);
        }

        if (firstCancel) {
            log.info("用户 {} 主动取消交互式查询: queryId={}, dataSourceId={}",
                    requesterUserId, queryId, entry.dataSourceId);
            return new QueryCancelResponse(queryId, true, QueryCancelStatus.CANCELLED);
        }
        return new QueryCancelResponse(queryId, true, QueryCancelStatus.ALREADY_CANCELLED);
    }

    public int activeCount() {
        return activeQueries.size();
    }

    /**
     * 仅在当前节点存在活跃查询时轮询跨副本取消信令，空闲期间零数据库开销。
     */
    @Scheduled(fixedDelayString = "${wbdata.ha.query-cancel-poll-millis:500}")
    public void pollRemoteCancelSignals() {
        if (!isRemoteCancelEnabled() || activeQueries.isEmpty()) {
            return;
        }
        List<String> localIds = List.copyOf(activeQueries.keySet());
        if (localIds.isEmpty()) {
            return;
        }
        List<QueryCancelSignalPort.CancelSignal> signals;
        try {
            signals = cancelSignalPort.findActiveSignals(localIds);
        } catch (RuntimeException ex) {
            log.debug("轮询跨副本 SQL 取消信令异常: {}", ex.getMessage());
            return;
        }
        for (QueryCancelSignalPort.CancelSignal signal : signals) {
            boolean authorized = false;
            try {
                ActiveQueryEntry entry = activeQueries.get(signal.queryId());
                if (entry != null && (Objects.equals(entry.ownerId, signal.requesterUserId()) || signal.requesterIsAdmin())) {
                    authorized = true;
                    cancel(signal.queryId(), signal.requesterUserId(), signal.requesterIsAdmin());
                }
            } catch (RuntimeException ex) {
                log.debug("执行跨副本 SQL 取消信令异常: queryId={}, error={}", signal.queryId(), ex.getMessage());
            } finally {
                try {
                    if (authorized) {
                        cancelSignalPort.consumeAll(signal.queryId());
                    } else {
                        // 非归属人的未授权信令仅删除其自身记录，不得误删合法归属人或管理员的取消信令
                        cancelSignalPort.consumeOne(signal.queryId(), signal.requesterUserId());
                    }
                } catch (RuntimeException ignored) {
                    // 消费清理失败将由过期时间兜底
                }
            }
        }
    }

    private boolean isRemoteCancelEnabled() {
        return cancelSignalPort != null && haProperties != null && haProperties.isRemoteQueryCancelActive();
    }

    private void cancelStatementQuietly(Statement statement, ActiveQueryEntry entry) {
        try {
            statement.cancel();
        } catch (SQLFeatureNotSupportedException | UnsupportedOperationException ex) {
            log.debug("JDBC 驱动不支持 Statement.cancel，回退中断执行线程: queryId={}", entry.queryId);
            synchronized (entry.lock) {
                if (!entry.handleClosed && !entry.statementClosed) {
                    entry.executingThread.interrupt();
                }
            }
        } catch (Throwable ex) {
            log.debug("调用 Statement.cancel 异常，已忽略: queryId={}, error={}", entry.queryId, ex.getMessage());
        }
    }

    private static String normalizeOrGenerateQueryId(@Nullable String rawQueryId) {
        if (rawQueryId == null || rawQueryId.isBlank()) {
            return UUID.randomUUID().toString();
        }
        return requireValidQueryId(rawQueryId);
    }

    private static String requireValidQueryId(String rawQueryId) {
        if (rawQueryId == null || rawQueryId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "查询标识不能为空");
        }
        String trimmed = rawQueryId.trim();
        if (!SAFE_QUERY_ID.matcher(trimmed).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的查询标识格式");
        }
        return trimmed;
    }

    public final class ActiveQueryHandle implements AutoCloseable {
        private final ActiveQueryEntry entry;

        private ActiveQueryHandle(ActiveQueryEntry entry) {
            this.entry = entry;
        }

        public String queryId() {
            return entry.queryId;
        }

        public boolean isCancelled() {
            return entry.cancelled.get();
        }

        public QueryExecutionListener asExecutionListener() {
            return new QueryExecutionListener() {
                @Override
                public void onStatementCreated(Statement statement) {
                    boolean alreadyCancelled;
                    synchronized (entry.lock) {
                        alreadyCancelled = entry.cancelled.get() || entry.handleClosed;
                        if (!alreadyCancelled) {
                            entry.statement = statement;
                            entry.statementClosed = false;
                        }
                    }
                    if (alreadyCancelled) {
                        cancelStatementQuietly(statement, entry);
                        throw new QueryCancelledException(entry.queryId);
                    }
                }

                @Override
                public void onStatementClosed(Statement statement) {
                    synchronized (entry.lock) {
                        if (entry.statement == statement) {
                            entry.statement = null;
                        }
                        entry.statementClosed = true;
                    }
                }
            };
        }

        @Override
        public void close() {
            synchronized (entry.lock) {
                entry.statement = null;
                entry.statementClosed = true;
                entry.handleClosed = true;
            }
            activeQueries.remove(entry.queryId, entry);
            // handleClosed 已在锁内可见，后续 cancel() 不会再中断执行线程；此时安全清除残留中断位。
            if (entry.cancelled.get() && Thread.currentThread() == entry.executingThread) {
                Thread.interrupted();
            }
        }
    }

    private static final class ActiveQueryEntry {
        final String queryId;
        final Long ownerId;
        final Long dataSourceId;
        final Thread executingThread;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final Object lock = new Object();
        Statement statement;
        boolean statementClosed;
        boolean handleClosed;

        ActiveQueryEntry(String queryId, Long ownerId, Long dataSourceId, Thread executingThread) {
            this.queryId = queryId;
            this.ownerId = ownerId;
            this.dataSourceId = dataSourceId;
            this.executingThread = executingThread;
        }
    }
}
