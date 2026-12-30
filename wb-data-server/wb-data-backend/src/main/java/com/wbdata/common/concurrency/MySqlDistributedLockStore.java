package com.wbdata.common.concurrency;

import com.wbdata.common.concurrency.mapper.WbDistributedLockMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * 基于 MySQL InnoDB 主键唯一约束与数据库服务端 {@code UTC_TIMESTAMP(3)} 实现的跨副本租约锁（消除节点间 JVM 时钟偏差）。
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
        long leaseMicros = toPositiveMicros(leaseDuration, Duration.ofSeconds(30));
        String ownerToken = nodeId + ":" + UUID.randomUUID();
        Instant acquiredAt = Instant.now(clock);

        if (lockMapper.insertIfAbsent(normalizedName, ownerToken, leaseMicros) == 1) {
            return Optional.of(new LockHandle(normalizedName, ownerToken, acquiredAt));
        }
        if (lockMapper.takeoverIfExpired(normalizedName, ownerToken, leaseMicros) == 1) {
            return Optional.of(new LockHandle(normalizedName, ownerToken, acquiredAt));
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
    public boolean updateLeaseFromNow(LockHandle handle, Duration leaseFromNow) {
        if (handle == null || leaseFromNow == null || leaseFromNow.isZero() || leaseFromNow.isNegative()) {
            return false;
        }
        long micros = Math.max(1_000L, leaseFromNow.toNanos() / 1_000L);
        return lockMapper.updateLeaseFromNowByOwner(handle.lockName(), handle.ownerToken(), micros) == 1;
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

    private static long toPositiveMicros(Duration duration, Duration fallback) {
        Duration effective = (duration == null || duration.isZero() || duration.isNegative()) ? fallback : duration;
        return Math.max(1_000L, effective.toNanos() / 1_000L);
    }
}
