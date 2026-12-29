package com.wbdata.query.service;

import com.wbdata.plugin.api.QueryExecutionListener;
import com.wbdata.query.dto.QueryCancelResponse;
import com.wbdata.query.exception.QueryCancelledException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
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

    private final ConcurrentHashMap<String, ActiveQueryEntry> activeQueries = new ConcurrentHashMap<>();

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
            return new QueryCancelResponse(queryId, false, "NOT_FOUND");
        }
        if (!Objects.equals(entry.ownerId, requesterUserId) && !systemAdmin) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权取消其他用户的查询");
        }

        boolean firstCancel = entry.cancelled.compareAndSet(false, true);
        Statement activeStatement;
        synchronized (entry.lock) {
            activeStatement = entry.closed ? null : entry.statement;
        }

        if (activeStatement != null) {
            cancelStatementQuietly(activeStatement, entry);
        } else {
            // 尚未创建 Statement（仍在建连或排队阶段），通过中断执行线程尽快退出
            entry.executingThread.interrupt();
        }

        if (firstCancel) {
            log.info("用户 {} 主动取消交互式查询: queryId={}, dataSourceId={}",
                    requesterUserId, queryId, entry.dataSourceId);
            return new QueryCancelResponse(queryId, true, "CANCELLED");
        }
        return new QueryCancelResponse(queryId, true, "ALREADY_CANCELLED");
    }

    public int activeCount() {
        return activeQueries.size();
    }

    private void cancelStatementQuietly(Statement statement, ActiveQueryEntry entry) {
        try {
            statement.cancel();
        } catch (SQLFeatureNotSupportedException | UnsupportedOperationException ex) {
            log.debug("JDBC 驱动不支持 Statement.cancel，回退中断执行线程: queryId={}", entry.queryId);
            entry.executingThread.interrupt();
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
                        alreadyCancelled = entry.cancelled.get();
                        if (!alreadyCancelled) {
                            entry.statement = statement;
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
                        entry.closed = true;
                    }
                }
            };
        }

        @Override
        public void close() {
            synchronized (entry.lock) {
                entry.statement = null;
                entry.closed = true;
            }
            activeQueries.remove(entry.queryId, entry);
            // 若在取消阶段触发了线程中断，在请求结束前清除中断位，避免污染后续复用线程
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
        boolean closed;

        ActiveQueryEntry(String queryId, Long ownerId, Long dataSourceId, Thread executingThread) {
            this.queryId = queryId;
            this.ownerId = ownerId;
            this.dataSourceId = dataSourceId;
            this.executingThread = executingThread;
        }
    }
}
