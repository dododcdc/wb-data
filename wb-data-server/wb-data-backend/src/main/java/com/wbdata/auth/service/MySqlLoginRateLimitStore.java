package com.wbdata.auth.service;

import com.wbdata.auth.entity.WbRateLimitBucket;
import com.wbdata.auth.mapper.WbRateLimitBucketMapper;
import com.wbdata.common.concurrency.DistributedLockExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DuplicateKeyException;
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
 * 基于 MySQL 行锁的跨副本共享限流存储（防止多副本部署放大爆破尝试次数上限）。
 */
@Slf4j
@Primary
@Component
public class MySqlLoginRateLimitStore implements LoginRateLimitStore {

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
    public Optional<BucketState> get(String scope, String key) {
        WbRateLimitBucket row = mapper.findOne(scope, key);
        if (row == null) {
            return Optional.empty();
        }
        return Optional.of(toState(row));
    }

    @Override
    @Transactional
    public BucketState increment(String scope, String key, Instant now, int maxHits, Duration window) {
        for (int attempt = 0; attempt < 2; attempt++) {
            WbRateLimitBucket existing = mapper.findForUpdate(scope, key);
            if (existing == null) {
                Instant expires = now.plus(window);
                Instant lockedUntil = maxHits <= 1 ? expires : null;
                WbRateLimitBucket fresh = buildRow(scope, key, 1, expires, lockedUntil, now);
                try {
                    mapper.insertBucket(fresh);
                    return new BucketState(1, expires, lockedUntil);
                } catch (DuplicateKeyException race) {
                    if (attempt == 1) {
                        throw race;
                    }
                    continue;
                }
            }

            BucketState current = toState(existing);
            if (current.lockedUntil() != null && current.lockedUntil().isAfter(now)) {
                return current;
            }

            BucketState next;
            if (!current.windowExpiresAt().isAfter(now)) {
                Instant expires = now.plus(window);
                Instant lockedUntil = maxHits <= 1 ? expires : null;
                next = new BucketState(1, expires, lockedUntil);
            } else {
                int nextCount = current.count() + 1;
                Instant lockedUntil = current.lockedUntil();
                Instant expires = current.windowExpiresAt();
                if (nextCount >= maxHits) {
                    lockedUntil = now.plus(window);
                    expires = lockedUntil;
                }
                next = new BucketState(nextCount, expires, lockedUntil);
            }
            mapper.updateBucket(buildRow(scope, key, next.count(), next.windowExpiresAt(), next.lockedUntil(), now));
            return next;
        }
        throw new IllegalStateException("Unexpected rate-limit increment retry exit");
    }

    @Override
    public void clear(String scope, String key) {
        mapper.deleteOne(scope, key);
    }

    @Scheduled(cron = "${wbdata.security.login.rate-limit-cleanup-cron:0 25 * * * *}")
    public void cleanupExpiredBucketsScheduled() {
        if (distributedLockExecutor != null) {
            distributedLockExecutor.runIfAcquired(
                    "sched:rate-limit-cleanup",
                    Duration.ofMinutes(5),
                    Duration.ofSeconds(30),
                    this::cleanupExpiredBuckets);
            return;
        }
        cleanupExpiredBuckets();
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

    private static WbRateLimitBucket buildRow(
            String scope, String key, int count, Instant windowExpiresAt, Instant lockedUntil, Instant now) {
        WbRateLimitBucket row = new WbRateLimitBucket();
        row.setScope(scope);
        row.setBucketKey(key);
        row.setHitCount(count);
        row.setWindowExpiresAt(LocalDateTime.ofInstant(windowExpiresAt, ZoneOffset.UTC));
        row.setLockedUntil(lockedUntil != null ? LocalDateTime.ofInstant(lockedUntil, ZoneOffset.UTC) : null);
        row.setUpdatedAt(LocalDateTime.ofInstant(now, ZoneOffset.UTC));
        return row;
    }
}
