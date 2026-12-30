package com.wbdata.common.concurrency;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 统一的跨副本分布式锁执行器：
 * - 定时任务使用 {@link #runIfAcquired(String, Duration, Duration, Runnable)}，支持最小持有时长（防止节点时钟偏差导致同一 cron 重复跑）；
 * - 关键业务写操作使用 {@link #executeWithLock(String, Duration, Duration, Supplier)} 或 {@link #tryExecuteWithLock(String, Duration, Duration, Supplier)}。
 */
@Slf4j
@Component
public class DistributedLockExecutor {

    private final DistributedLockPort lockPort;
    private final HaProperties haProperties;
    private final Clock clock;

    @Autowired
    public DistributedLockExecutor(DistributedLockPort lockPort, HaProperties haProperties) {
        this(lockPort, haProperties, Clock.systemUTC());
    }

    DistributedLockExecutor(DistributedLockPort lockPort, HaProperties haProperties, Clock clock) {
        this.lockPort = lockPort;
        this.haProperties = haProperties;
        this.clock = clock;
    }

    public boolean runIfAcquired(String lockName, Duration leaseDuration, Runnable task) {
        return runIfAcquired(lockName, leaseDuration, Duration.ZERO, task);
    }

    public boolean runIfAcquired(String lockName, Duration leaseDuration, Duration minHoldDuration, Runnable task) {
        if (!haProperties.isEnabled()) {
            task.run();
            return true;
        }
        Optional<DistributedLockPort.LockHandle> acquired;
        try {
            acquired = lockPort.tryAcquire(lockName, leaseDuration);
        } catch (RuntimeException ex) {
            log.warn("获取分布式定时任务锁失败，跳过本轮执行: lockName={}, error={}", lockName, ex.getMessage());
            return false;
        }
        if (acquired.isEmpty()) {
            log.debug("未抢到分布式锁，跳过本轮执行: lockName={}", lockName);
            return false;
        }
        DistributedLockPort.LockHandle handle = acquired.get();
        try {
            task.run();
            return true;
        } finally {
            releaseWithMinHold(handle, minHoldDuration);
        }
    }

    public <T> Optional<T> tryExecuteWithLock(
            String lockName,
            Duration leaseDuration,
            Duration waitTimeout,
            Supplier<T> action) {
        if (!haProperties.isEnabled()) {
            return Optional.ofNullable(action.get());
        }
        Optional<DistributedLockPort.LockHandle> acquired = lockPort.tryAcquireBlocking(lockName, leaseDuration, waitTimeout);
        if (acquired.isEmpty()) {
            return Optional.empty();
        }
        DistributedLockPort.LockHandle handle = acquired.get();
        try {
            return Optional.ofNullable(action.get());
        } finally {
            lockPort.release(handle);
        }
    }

    public <T> T executeWithLock(
            String lockName,
            Duration leaseDuration,
            Duration waitTimeout,
            Supplier<T> action) {
        if (!haProperties.isEnabled()) {
            return action.get();
        }
        Optional<DistributedLockPort.LockHandle> acquired = lockPort.tryAcquireBlocking(lockName, leaseDuration, waitTimeout);
        if (acquired.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前操作正在其他节点执行，请稍后重试");
        }
        DistributedLockPort.LockHandle handle = acquired.get();
        try {
            return action.get();
        } finally {
            lockPort.release(handle);
        }
    }

    public HaProperties haProperties() {
        return haProperties;
    }

    private void releaseWithMinHold(DistributedLockPort.LockHandle handle, Duration minHoldDuration) {
        if (minHoldDuration != null && !minHoldDuration.isZero() && !minHoldDuration.isNegative()) {
            Instant holdUntil = handle.acquiredAt().plus(minHoldDuration);
            Instant now = Instant.now(clock);
            if (holdUntil.isAfter(now)) {
                try {
                    lockPort.updateLease(handle, holdUntil);
                    return;
                } catch (RuntimeException ex) {
                    log.debug("调整分布式锁最小持有期失败，退回立即释放: lockName={}", handle.lockName());
                }
            }
        }
        lockPort.release(handle);
    }
}
