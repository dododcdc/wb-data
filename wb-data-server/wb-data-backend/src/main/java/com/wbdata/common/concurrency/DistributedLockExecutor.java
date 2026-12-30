package com.wbdata.common.concurrency;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 统一的跨副本分布式锁执行器：
 * - 定时任务使用 {@link #runIfAcquiredOrDirect(DistributedLockExecutor, String, Duration, Duration, Runnable)}，
 *   支持最小持有时长（防止节点时钟偏差导致同一 cron 重复跑）；
 * - 关键业务写操作使用 {@link #executeWithLock(String, Duration, Duration, Supplier)} 或
 *   {@link #tryExecuteWithLock(String, Duration, Duration, Supplier)}，并在持锁期间自动续约租约。
 */
@Slf4j
@Component
public class DistributedLockExecutor {

    private final DistributedLockPort lockPort;
    private final HaProperties haProperties;
    private final Clock clock;
    private final ScheduledExecutorService renewalExecutor;

    @Autowired
    public DistributedLockExecutor(DistributedLockPort lockPort, HaProperties haProperties) {
        this(lockPort, haProperties, Clock.systemUTC());
    }

    DistributedLockExecutor(DistributedLockPort lockPort, HaProperties haProperties, Clock clock) {
        this.lockPort = lockPort;
        this.haProperties = haProperties;
        this.clock = clock;
        this.renewalExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread t = new Thread(runnable, "wb-distributed-lock-renewer");
            t.setDaemon(true);
            return t;
        });
    }

    @PreDestroy
    public void shutdown() {
        renewalExecutor.shutdownNow();
    }

    public static boolean runIfAcquiredOrDirect(
            @Nullable DistributedLockExecutor executor,
            String lockName,
            Duration leaseDuration,
            Duration minHoldDuration,
            Runnable task) {
        if (executor == null) {
            task.run();
            return true;
        }
        return executor.runIfAcquired(lockName, leaseDuration, minHoldDuration, task);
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
        ScheduledFuture<?> renewer = scheduleLeaseRenewal(handle, leaseDuration);
        try {
            task.run();
            return true;
        } finally {
            cancelQuietly(renewer);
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
        ScheduledFuture<?> renewer = scheduleLeaseRenewal(handle, leaseDuration);
        try {
            return Optional.ofNullable(action.get());
        } finally {
            cancelQuietly(renewer);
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
        ScheduledFuture<?> renewer = scheduleLeaseRenewal(handle, leaseDuration);
        try {
            return action.get();
        } finally {
            cancelQuietly(renewer);
            lockPort.release(handle);
        }
    }

    public boolean isDistributedRepoLockActive() {
        return haProperties.isDistributedRepoLockActive();
    }

    public Duration effectiveRepoLockLease() {
        return haProperties.effectiveRepoLockLease();
    }

    public Duration effectiveRepoLockWait() {
        return haProperties.effectiveRepoLockWait();
    }

    private ScheduledFuture<?> scheduleLeaseRenewal(DistributedLockPort.LockHandle handle, Duration leaseDuration) {
        if (leaseDuration == null || leaseDuration.toSeconds() < 6) {
            return null;
        }
        long periodMillis = Math.max(2_000L, leaseDuration.toMillis() / 3L);
        return renewalExecutor.scheduleAtFixedRate(() -> {
            try {
                lockPort.updateLeaseFromNow(handle, leaseDuration);
            } catch (RuntimeException ex) {
                log.debug("分布式锁续约失败: lockName={}, error={}", handle.lockName(), ex.getMessage());
            }
        }, periodMillis, periodMillis, TimeUnit.MILLISECONDS);
    }

    private static void cancelQuietly(@Nullable ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    private void releaseWithMinHold(DistributedLockPort.LockHandle handle, Duration minHoldDuration) {
        if (minHoldDuration != null && !minHoldDuration.isZero() && !minHoldDuration.isNegative()) {
            Instant holdUntil = handle.acquiredAt().plus(minHoldDuration);
            Duration remaining = Duration.between(Instant.now(clock), holdUntil);
            if (!remaining.isZero() && !remaining.isNegative()) {
                try {
                    if (lockPort.updateLeaseFromNow(handle, remaining)) {
                        return;
                    }
                } catch (RuntimeException ex) {
                    log.debug("调整分布式锁最小持有期失败，退回立即释放: lockName={}", handle.lockName());
                }
            }
        }
        lockPort.release(handle);
    }
}
