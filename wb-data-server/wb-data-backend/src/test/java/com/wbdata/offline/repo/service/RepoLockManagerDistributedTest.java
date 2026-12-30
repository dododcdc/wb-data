package com.wbdata.offline.repo.service;

import com.wbdata.common.concurrency.DistributedLockExecutor;
import com.wbdata.common.concurrency.DistributedLockPort;
import com.wbdata.common.concurrency.HaProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class RepoLockManagerDistributedTest {

    @Test
    void acquiresUnifiedGroupDistributedLocksOnlyOnOutermostMutationsAndPropagatesTimeout() {
        List<String> acquiredLocks = new ArrayList<>();
        DistributedLockPort lockPort = mock(DistributedLockPort.class);
        when(lockPort.tryAcquireBlocking(anyString(), any(Duration.class), any(Duration.class)))
                .thenAnswer(inv -> {
                    String name = inv.getArgument(0);
                    acquiredLocks.add(name);
                    return Optional.of(new DistributedLockPort.LockHandle(name, "node-a:1", Instant.now()));
                });

        HaProperties haProps = new HaProperties();
        DistributedLockExecutor executor = new DistributedLockExecutor(lockPort, haProps);
        try {
            RepoLockManager lockManager = new RepoLockManager();
            lockManager.setDistributedLockExecutor(executor);

            // Nested withGraphLock -> withLock(10) -> reentrant withLock(10) -> withBranchWriteLock(10, "dev")
            // Only outermost graph lock and outermost group lock acquire distributed locks (no double-lock deadlock)
            String out = lockManager.withGraphLock(() ->
                    lockManager.withLock(10L, () ->
                            lockManager.withLock(10L, () ->
                                    lockManager.withBranchWriteLock(10L, "dev", () -> "done"))));
            assertThat(out).isEqualTo("done");
            assertThat(acquiredLocks).containsExactly("offline:graph", "offline:group:10");

            // Standalone branch write lock acquires the SAME unified offline:group:{groupId} key to exclude concurrent group-wide writes on other replicas
            acquiredLocks.clear();
            lockManager.withBranchWriteLock(10L, "feature/x", () -> {});
            assertThat(acquiredLocks).containsExactly("offline:group:10");

            // Contended timed lock returns Optional.empty()
            when(lockPort.tryAcquireBlocking(eq("offline:group:99"), any(Duration.class), any(Duration.class)))
                    .thenReturn(Optional.empty());
            Optional<String> timed = lockManager.withLockTimed(99L, 50L, () -> "never");
            assertThat(timed).isEmpty();
        } finally {
            executor.shutdown();
        }
    }
}
