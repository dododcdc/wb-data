package com.wbdata.common.concurrency;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * 跨副本分布式租约锁端口（默认 MySQL 实现；未来可无缝替换为 Redis 等实现）。
 */
public interface DistributedLockPort {

    record LockHandle(
            String lockName,
            String ownerToken,
            Instant acquiredAt,
            Instant lockedUntil
    ) {
    }

    Optional<LockHandle> tryAcquire(String lockName, Duration leaseDuration);

    Optional<LockHandle> tryAcquireBlocking(String lockName, Duration leaseDuration, Duration waitTimeout);

    boolean updateLease(LockHandle handle, Instant newLockedUntil);

    void release(LockHandle handle);
}
