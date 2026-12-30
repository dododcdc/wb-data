package com.wbdata.offline.repo.service;

import com.wbdata.common.concurrency.DistributedLockExecutor;
import com.wbdata.offline.config.OfflineBranchContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * 离线仓库并发锁管理器：
 * - 依赖拓扑变更互斥锁 {@code withGraphLock(...)} 用于全局依赖校验、删任务、删目录与回滚等慢路径；
 * - 项目组级写锁 {@code withLock(groupId, ...)} 用于切分支/建分支/合并/推送等仓库级结构变更；
 * - 分支级读写锁 {@code withBranchReadLock} / {@code withBranchWriteLock} 仅持有项目组读锁 + (groupId, branch) 读写锁，
 *   支持同分支并发读、同组多分支并发写，彼此隔离不阻塞；
 * - 强制保持「dependencyMutationLock -> groupLock -> branchLock」的固定加锁顺序，且禁止读锁升级写锁以防死锁。
 */
@Component
public class RepoLockManager {

    private record GroupBranchKey(Long groupId, String branch) {
    }

    private final ConcurrentHashMap<Long, ReentrantReadWriteLock> groupLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<GroupBranchKey, ReentrantReadWriteLock> branchLocks = new ConcurrentHashMap<>();
    private final ReentrantLock dependencyMutationLock = new ReentrantLock(true);
    private final ThreadLocal<Integer> groupOrBranchDepth = ThreadLocal.withInitial(() -> 0);
    private final ThreadLocal<Integer> groupReadOnlyDepth = ThreadLocal.withInitial(() -> 0);
    private final ThreadLocal<Integer> branchReadOnlyDepth = ThreadLocal.withInitial(() -> 0);
    @Nullable
    private DistributedLockExecutor distributedLockExecutor;

    @Autowired(required = false)
    public void setDistributedLockExecutor(@Nullable DistributedLockExecutor distributedLockExecutor) {
        this.distributedLockExecutor = distributedLockExecutor;
    }

    private boolean isDistributedRepoLockActive() {
        return distributedLockExecutor != null
                && distributedLockExecutor.haProperties().isEnabled()
                && distributedLockExecutor.haProperties().isDistributedRepoLockEnabled();
    }

    private Duration repoLockLease() {
        long seconds = distributedLockExecutor != null
                ? Math.max(15L, distributedLockExecutor.haProperties().getRepoLockLeaseSeconds())
                : 120L;
        return Duration.ofSeconds(seconds);
    }

    private Duration repoLockWait() {
        long millis = distributedLockExecutor != null
                ? Math.max(1_000L, distributedLockExecutor.haProperties().getRepoLockWaitMillis())
                : 15_000L;
        return Duration.ofMillis(millis);
    }

    public <T> T withLock(Long groupId, Supplier<T> action) {
        if (groupReadOnlyDepth.get() > 0) {
            throw new IllegalStateException("禁止在项目组只读锁内升级为项目组写锁");
        }
        ReentrantReadWriteLock groupLock = groupLocks.computeIfAbsent(groupId, ignored -> new ReentrantReadWriteLock());
        boolean outermostGroupWrite = !groupLock.isWriteLockedByCurrentThread();
        groupLock.writeLock().lock();
        int previousDepth = groupOrBranchDepth.get();
        groupOrBranchDepth.set(previousDepth + 1);
        try {
            if (outermostGroupWrite && isDistributedRepoLockActive()) {
                return distributedLockExecutor.executeWithLock(
                        "offline:group:" + groupId, repoLockLease(), repoLockWait(), action);
            }
            return action.get();
        } finally {
            restoreDepth(groupOrBranchDepth, previousDepth);
            groupLock.writeLock().unlock();
        }
    }

    public void withLock(Long groupId, Runnable action) {
        withLock(groupId, () -> {
            action.run();
            return null;
        });
    }

    /**
     * 在指定毫秒预算内尝试获取项目组写锁：拿到锁后执行 action 返回 Optional.of(...)；
     * 预算耗尽仍未拿到锁或等待被中断时返回 Optional.empty()（由调用方映射 409/423 中文提示）。
     */
    public <T> Optional<T> withLockTimed(Long groupId, long timeoutMillis, Supplier<T> action) {
        if (groupReadOnlyDepth.get() > 0) {
            throw new IllegalStateException("禁止在项目组只读锁内升级为项目组写锁");
        }
        ReentrantReadWriteLock groupLock = groupLocks.computeIfAbsent(groupId, ignored -> new ReentrantReadWriteLock());
        boolean outermostGroupWrite = !groupLock.isWriteLockedByCurrentThread();
        long startNanos = System.nanoTime();
        boolean acquired;
        try {
            acquired = groupLock.writeLock().tryLock(Math.max(0L, timeoutMillis), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        if (!acquired) {
            return Optional.empty();
        }
        int previousDepth = groupOrBranchDepth.get();
        groupOrBranchDepth.set(previousDepth + 1);
        try {
            if (outermostGroupWrite && isDistributedRepoLockActive()) {
                long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
                long remainingMs = Math.max(0L, timeoutMillis - elapsedMs);
                return distributedLockExecutor.tryExecuteWithLock(
                        "offline:group:" + groupId, repoLockLease(), Duration.ofMillis(remainingMs), action);
            }
            return Optional.ofNullable(action.get());
        } finally {
            restoreDepth(groupOrBranchDepth, previousDepth);
            groupLock.writeLock().unlock();
        }
    }

    public <T> T withBranchReadLock(Long groupId, Supplier<T> action) {
        return withBranchReadLock(groupId, resolveBranch(groupId), action);
    }

    public void withBranchReadLock(Long groupId, Runnable action) {
        withBranchReadLock(groupId, resolveBranch(groupId), action);
    }

    public <T> T withBranchReadLock(Long groupId, @Nullable String branch, Supplier<T> action) {
        String normalizedBranch = normalizeBranch(branch);
        ReentrantReadWriteLock groupLock = groupLocks.computeIfAbsent(groupId, ignored -> new ReentrantReadWriteLock());
        ReentrantReadWriteLock branchLock = branchLocks.computeIfAbsent(
                new GroupBranchKey(groupId, normalizedBranch), ignored -> new ReentrantReadWriteLock());

        boolean groupReadOnly = !groupLock.isWriteLockedByCurrentThread();
        groupLock.readLock().lock();
        int prevDepth = groupOrBranchDepth.get();
        int prevGroupRead = groupReadOnlyDepth.get();
        groupOrBranchDepth.set(prevDepth + 1);
        if (groupReadOnly) {
            groupReadOnlyDepth.set(prevGroupRead + 1);
        }
        try {
            boolean branchReadOnly = !branchLock.isWriteLockedByCurrentThread();
            branchLock.readLock().lock();
            int prevBranchRead = branchReadOnlyDepth.get();
            if (branchReadOnly) {
                branchReadOnlyDepth.set(prevBranchRead + 1);
            }
            try {
                return action.get();
            } finally {
                if (branchReadOnly) {
                    restoreDepth(branchReadOnlyDepth, prevBranchRead);
                }
                branchLock.readLock().unlock();
            }
        } finally {
            if (groupReadOnly) {
                restoreDepth(groupReadOnlyDepth, prevGroupRead);
            }
            restoreDepth(groupOrBranchDepth, prevDepth);
            groupLock.readLock().unlock();
        }
    }

    public void withBranchReadLock(Long groupId, @Nullable String branch, Runnable action) {
        withBranchReadLock(groupId, branch, () -> {
            action.run();
            return null;
        });
    }

    public <T> T withBranchWriteLock(Long groupId, Supplier<T> action) {
        return withBranchWriteLock(groupId, resolveBranch(groupId), action);
    }

    public void withBranchWriteLock(Long groupId, Runnable action) {
        withBranchWriteLock(groupId, resolveBranch(groupId), action);
    }

    public <T> T withBranchWriteLock(Long groupId, @Nullable String branch, Supplier<T> action) {
        String normalizedBranch = normalizeBranch(branch);
        ReentrantReadWriteLock groupLock = groupLocks.computeIfAbsent(groupId, ignored -> new ReentrantReadWriteLock());
        ReentrantReadWriteLock branchLock = branchLocks.computeIfAbsent(
                new GroupBranchKey(groupId, normalizedBranch), ignored -> new ReentrantReadWriteLock());

        if (branchReadOnlyDepth.get() > 0 && !branchLock.isWriteLockedByCurrentThread()) {
            throw new IllegalStateException("禁止在分支只读锁内升级为分支写锁");
        }

        boolean groupReadOnly = !groupLock.isWriteLockedByCurrentThread();
        groupLock.readLock().lock();
        int prevDepth = groupOrBranchDepth.get();
        int prevGroupRead = groupReadOnlyDepth.get();
        groupOrBranchDepth.set(prevDepth + 1);
        if (groupReadOnly) {
            groupReadOnlyDepth.set(prevGroupRead + 1);
        }
        try {
            boolean outermostBranchWrite = groupReadOnly && !branchLock.isWriteLockedByCurrentThread();
            branchLock.writeLock().lock();
            try {
                if (outermostBranchWrite && isDistributedRepoLockActive()) {
                    String lockKey = "offline:group:" + groupId + ":branch:" + normalizedBranch;
                    if (lockKey.length() > 128) {
                        lockKey = "offline:group:" + groupId + ":branch:" + Integer.toHexString(normalizedBranch.hashCode());
                    }
                    return distributedLockExecutor.executeWithLock(lockKey, repoLockLease(), repoLockWait(), action);
                }
                return action.get();
            } finally {
                branchLock.writeLock().unlock();
            }
        } finally {
            if (groupReadOnly) {
                restoreDepth(groupReadOnlyDepth, prevGroupRead);
            }
            restoreDepth(groupOrBranchDepth, prevDepth);
            groupLock.readLock().unlock();
        }
    }

    public void withBranchWriteLock(Long groupId, @Nullable String branch, Runnable action) {
        withBranchWriteLock(groupId, branch, () -> {
            action.run();
            return null;
        });
    }

    /** Serializes dependency topology mutations (graph validation + write) while keeping reads and other groups unblocked. */
    public <T> T withGraphLock(Supplier<T> action) {
        if (groupOrBranchDepth.get() > 0 && !dependencyMutationLock.isHeldByCurrentThread()) {
            throw new IllegalStateException("必须在获取项目组锁之前获取依赖图锁");
        }
        boolean outermostGraph = !dependencyMutationLock.isHeldByCurrentThread();
        dependencyMutationLock.lock();
        try {
            if (outermostGraph && isDistributedRepoLockActive()) {
                return distributedLockExecutor.executeWithLock(
                        "offline:graph", repoLockLease(), repoLockWait(), action);
            }
            return action.get();
        } finally {
            dependencyMutationLock.unlock();
        }
    }

    private static String resolveBranch(Long groupId) {
        return normalizeBranch(OfflineBranchContext.currentBranch(groupId));
    }

    private static String normalizeBranch(@Nullable String branch) {
        if (branch == null) {
            return OfflineBranchContext.MAIN_BRANCH;
        }
        String trimmed = branch.trim();
        return trimmed.isEmpty() ? OfflineBranchContext.MAIN_BRANCH : trimmed;
    }

    private static void restoreDepth(ThreadLocal<Integer> holder, int previousDepth) {
        if (previousDepth == 0) {
            holder.remove();
        } else {
            holder.set(previousDepth);
        }
    }
}
