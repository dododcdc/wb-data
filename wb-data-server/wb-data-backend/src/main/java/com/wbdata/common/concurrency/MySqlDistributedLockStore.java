package com.wbdata.common.concurrency;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

/**
 * 基于 MySQL InnoDB 主键唯一约束与条件更新实现的跨副本租约锁（零额外中间件）。
 */
@Slf4j
@Component
public class MySqlDistributedLockStore implements DistributedLockPort {

    private static final long POLL_INTERVAL_MS = 40L;

    private final WbDistributedLockMapper lockMapper;
    private final Clock clock;
    private final String nodeId;

    @Autowired
    public MySqlDistributedLockStore(WbDistributedLockMapper lockMapper) {
        this(lockMapper, Clock.systemUTC(), "node-" + UUID.randomUUID().toString().substring(0, 8));
    }

    MySqlDistributedLockStore(WbDistributedLockMapper lockMapper, Clock clock, String nodeId) {
        this.lockMapper = lockMapper;
        this.clock = clock;
        this.nodeId = nodeId;
    }

    @Override
    public Optional<LockHandle> tryAcquire(String lockName, Duration leaseDuration) {
        if (lockName == null || lockName.isBlank()) {
            throw new IllegalArgumentException("lockName must not be blank");
        }
        String normalizedName = lockName.trim();
        Duration safeLease = leaseDuration == null || leaseDuration.isZero() || leaseDuration.isNegative()
                ? Duration.ofSeconds(30)
                : leaseDuration;

        Instant now = Instant.now(clock);
        Instant lockedUntil = now.plus(safeLease);
        String ownerToken = nodeId + ":" + UUID.randomUUID();

        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        LocalDateTime untilUtc = LocalDateTime.ofInstant(lockedUntil, ZoneOffset.UTC);

        if (lockMapper.insertIfAbsent(normalizedName, ownerToken, untilUtc, nowUtc) == 1) {
            return Optional.of(new LockHandle(normalizedName, ownerToken, now, lockedUntil));
        }
        if (lockMapper.takeoverIfExpired(normalizedName, ownerToken, untilUtc, nowUtc) == 1) {
            return Optional.of(new LockHandle(normalizedName, ownerToken, now, lockedUntil));
        }
        return Optional.empty();
    }

    @Override
    public Optional<LockHandle> tryAcquireBlocking(String lockName, Duration leaseDuration, Duration waitTimeout) {
        long timeoutMs = waitTimeout == null ? 0L : Math.max(0L, waitTimeout.toMillis());
        long deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L;

        while (true) {
            Optional<LockHandle> acquired = tryAcquire(lockName, leaseDuration);
            if (acquired.isPresent()) {
                return acquired;
            }
            long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
            if (remainingMs <= 0L) {
                return Optional.empty();
            }
            try {
                Thread.sleep(Math.min(POLL_INTERVAL_MS, remainingMs));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
    }

    @Override
    public boolean updateLease(LockHandle handle, Instant newLockedUntil) {
        if (handle == null || newLockedUntil == null) {
            return false;
        }
        LocalDateTime nowUtc = LocalDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC);
        LocalDateTime untilUtc = LocalDateTime.ofInstant(newLockedUntil, ZoneOffset.UTC);
        return lockMapper.updateLeaseByOwner(handle.lockName(), handle.ownerToken(), untilUtc, nowUtc) == 1;
    }

    @Override
    public void release(LockHandle handle) {
        if (handle == null) {
            return;
        }
        try {
            lockMapper.deleteByOwner(handle.lockName(), handle.ownerToken());
        } catch (RuntimeException ex) {
            log.warn("释放分布式锁失败（将由租约自动过期）: lockName={}, error={}", handle.lockName(), ex.getMessage());
        }
    }
}
