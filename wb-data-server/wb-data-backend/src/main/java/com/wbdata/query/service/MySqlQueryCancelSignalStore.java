package com.wbdata.query.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wbdata.common.concurrency.DistributedLockExecutor;
import com.wbdata.query.entity.WbQueryCancelSignal;
import com.wbdata.query.mapper.WbQueryCancelSignalMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;

@Slf4j
@Component
public class MySqlQueryCancelSignalStore implements QueryCancelSignalPort {

    private final WbQueryCancelSignalMapper mapper;
    private final Clock clock;
    @Autowired(required = false)
    private DistributedLockExecutor distributedLockExecutor;

    @Autowired
    public MySqlQueryCancelSignalStore(WbQueryCancelSignalMapper mapper) {
        this(mapper, Clock.systemUTC());
    }

    MySqlQueryCancelSignalStore(WbQueryCancelSignalMapper mapper, Clock clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    @Override
    public void publish(String queryId, Long requesterUserId, boolean requesterIsAdmin, Duration ttl) {
        Instant now = Instant.now(clock);
        Duration safeTtl = (ttl == null || ttl.isZero() || ttl.isNegative()) ? Duration.ofMinutes(2) : ttl;
        WbQueryCancelSignal entity = new WbQueryCancelSignal();
        entity.setQueryId(queryId);
        entity.setRequesterUserId(requesterUserId);
        entity.setRequesterIsAdmin(requesterIsAdmin);
        entity.setCreatedAt(LocalDateTime.ofInstant(now, ZoneOffset.UTC));
        entity.setExpiresAt(LocalDateTime.ofInstant(now.plus(safeTtl), ZoneOffset.UTC));
        mapper.upsertSignal(entity);
    }

    @Override
    public List<CancelSignal> findActiveSignals(Collection<String> queryIds) {
        if (queryIds == null || queryIds.isEmpty()) {
            return List.of();
        }
        LocalDateTime nowUtc = LocalDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC);
        List<WbQueryCancelSignal> rows = mapper.selectList(new LambdaQueryWrapper<WbQueryCancelSignal>()
                .in(WbQueryCancelSignal::getQueryId, queryIds)
                .gt(WbQueryCancelSignal::getExpiresAt, nowUtc));
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        return rows.stream()
                .map(row -> new CancelSignal(
                        row.getQueryId(),
                        row.getRequesterUserId(),
                        Boolean.TRUE.equals(row.getRequesterIsAdmin())))
                .toList();
    }

    @Override
    public void consumeAll(String queryId) {
        if (queryId != null && !queryId.isBlank()) {
            mapper.deleteByQueryId(queryId);
        }
    }

    @Override
    public void consumeOne(String queryId, Long requesterUserId) {
        if (queryId != null && !queryId.isBlank() && requesterUserId != null) {
            mapper.deleteByQueryIdAndRequester(queryId, requesterUserId);
        }
    }

    @Scheduled(cron = "${wbdata.ha.query-cancel-cleanup-cron:0 35 * * * *}")
    public void cleanupExpiredSignalsScheduled() {
        DistributedLockExecutor.runIfAcquiredOrDirect(
                distributedLockExecutor,
                "sched:query-cancel-signal-cleanup",
                Duration.ofMinutes(5),
                Duration.ofSeconds(30),
                this::cleanupExpiredSignals);
    }

    public int cleanupExpiredSignals() {
        try {
            return mapper.deleteExpired(LocalDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC));
        } catch (RuntimeException ex) {
            log.warn("清理过期 SQL 取消信令失败: {}", ex.getMessage());
            return 0;
        }
    }
}
