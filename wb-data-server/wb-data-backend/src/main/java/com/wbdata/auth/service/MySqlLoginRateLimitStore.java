package com.wbdata.auth.service;

import com.wbdata.auth.entity.WbRateLimitBucket;
import com.wbdata.auth.mapper.WbRateLimitBucketMapper;
import com.wbdata.common.concurrency.DistributedLockExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

/**
 * 基于 MySQL 先 INSERT IGNORE 物化主键行再 FOR UPDATE 的跨副本共享限流存储：
 * 彻底规避 InnoDB REPEATABLE READ 下对不存在行加间隙锁再插入引发的死锁。
 */
@Slf4j
@Primary
@Component
public class MySqlLoginRateLimitStore implements LoginRateLimitStore {

    private static final LocalDateTime EPOCH_UTC = LocalDateTime.of(1970, 1, 1, 0, 0, 0);

    private final WbRateLimitBucketMapper mapper;
    private final Clock clock;
    @Autowired(required = false)
    private DistributedLockExecutor distributedLockExecutor;

    @Autowired
    public MySqlLoginRateLimitStore(WbRateLimitBucketMapper mapper) {
        this(mapper, Clock.systemUTC());
    }

    MySqlLoginRateLimitStore(WbRateLimitBucketMapper mapper, Clock clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    @Override
    public Optional<BucketState> get(RateLimitScope scope, String key) {
        WbRateLimitBucket row = mapper.findOne(scope.name(), key);
        if (row == null) {
            return Optional.empty();
        }
        return Optional.of(toState(row));
    }

    @Override
    @Transactional
    public BucketState increment(RateLimitScope scope, String key, Instant now, int maxHits, Duration window) {
        String scopeName = scope.name();
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);

        // 先通过 INSERT IGNORE 物化主键记录，使后续 FOR UPDATE 仅持主键点锁而不产生间隙锁死锁。
        mapper.insertPlaceholderIfAbsent(scopeName, key, EPOCH_UTC, nowUtc);
        WbRateLimitBucket existing = mapper.findForUpdate(scopeName, key);
        BucketState current = existing != null ? toState(existing) : null;
        BucketState next = BucketState.advance(current, now, maxHits, window);
        if (current == null || !next.equals(current)) {
            mapper.updateBucket(buildRow(scopeName, key, next, now));
        }
        return next;
    }

    @Override
    public void clear(RateLimitScope scope, String key) {
        mapper.deleteOne(scope.name(), key);
    }

    @Scheduled(cron = "${wbdata.security.login.rate-limit-cleanup-cron:0 25 * * * *}")
    public void cleanupExpiredBucketsScheduled() {
        DistributedLockExecutor.runIfAcquiredOrDirect(
                distributedLockExecutor,
                "sched:rate-limit-cleanup",
                Duration.ofMinutes(5),
                Duration.ofSeconds(30),
                this::cleanupExpiredBuckets);
    }

    public int cleanupExpiredBuckets() {
        try {
            int deleted = mapper.deleteExpired(LocalDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC));
            if (deleted > 0) {
                log.debug("已清理过期登录限流桶: count={}", deleted);
            }
            return deleted;
        } catch (RuntimeException ex) {
            log.warn("清理过期登录限流桶失败: {}", ex.getMessage());
            return 0;
        }
    }

    private static BucketState toState(WbRateLimitBucket row) {
        int count = row.getHitCount() == null ? 0 : row.getHitCount();
        Instant windowExp = row.getWindowExpiresAt().toInstant(ZoneOffset.UTC);
        Instant locked = row.getLockedUntil() != null ? row.getLockedUntil().toInstant(ZoneOffset.UTC) : null;
        return new BucketState(count, windowExp, locked);
    }

    private static WbRateLimitBucket buildRow(String scope, String key, BucketState state, Instant now) {
        WbRateLimitBucket row = new WbRateLimitBucket();
        row.setScope(scope);
        row.setBucketKey(key);
        row.setHitCount(state.count());
        row.setWindowExpiresAt(LocalDateTime.ofInstant(state.windowExpiresAt(), ZoneOffset.UTC));
        row.setLockedUntil(state.lockedUntil() != null ? LocalDateTime.ofInstant(state.lockedUntil(), ZoneOffset.UTC) : null);
        row.setUpdatedAt(LocalDateTime.ofInstant(now, ZoneOffset.UTC));
        return row;
    }
}
