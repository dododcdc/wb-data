package com.wbdata.common.concurrency;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class DistributedLockTest {

    @Test
    void mysqlStoreAcquiresByInsertOrExpiredTakeoverAndReleasesOnlyByOwner() {
        WbDistributedLockMapper mapper = mock(WbDistributedLockMapper.class);
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-30T10:00:00Z"), ZoneOffset.UTC);
        MySqlDistributedLockStore store = new MySqlDistributedLockStore(mapper, fixedClock, "node-a");

        when(mapper.insertIfAbsent(eq("sched:alert"), any(), any(), any())).thenReturn(1);
        Optional<DistributedLockPort.LockHandle> acquired = store.tryAcquire("sched:alert", Duration.ofMinutes(5));
        assertThat(acquired).isPresent();
        assertThat(acquired.get().ownerToken()).startsWith("node-a:");

        store.release(acquired.get());
        verify(mapper).deleteByOwner("sched:alert", acquired.get().ownerToken());

        // When row already exists, expired takeover succeeds; non-expired fails
        when(mapper.insertIfAbsent(eq("sched:backfill"), any(), any(), any())).thenReturn(0);
        when(mapper.takeoverIfExpired(eq("sched:backfill"), any(), any(), any())).thenReturn(1, 0);

        assertThat(store.tryAcquire("sched:backfill", Duration.ofMinutes(2))).isPresent();
        assertThat(store.tryAcquire("sched:backfill", Duration.ofMinutes(2))).isEmpty();
    }

    @Test
    void executorEnforcesMinHoldDurationAndHandlesContention() {
        DistributedLockPort lockPort = mock(DistributedLockPort.class);
        HaProperties haProps = new HaProperties();
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-30T10:00:00Z"), ZoneOffset.UTC);
        DistributedLockExecutor executor = new DistributedLockExecutor(lockPort, haProps, fixedClock);

        DistributedLockPort.LockHandle handle = new DistributedLockPort.LockHandle(
                "sched:cleanup", "node-a:1", Instant.parse("2026-12-30T10:00:00Z"), Instant.parse("2026-12-30T10:10:00Z"));
        when(lockPort.tryAcquire("sched:cleanup", Duration.ofMinutes(10))).thenReturn(Optional.of(handle));

        AtomicInteger runs = new AtomicInteger();
        boolean executed = executor.runIfAcquired(
                "sched:cleanup", Duration.ofMinutes(10), Duration.ofSeconds(30), runs::incrementAndGet);
        assertThat(executed).isTrue();
        assertThat(runs.get()).isEqualTo(1);
        // Min-hold extends/shrinks lease to acquiredAt + 30s instead of deleting immediately
        verify(lockPort).updateLease(handle, Instant.parse("2026-12-30T10:00:30Z"));
        verify(lockPort, never()).release(handle);

        // Contention on blocking executeWithLock throws 409 CONFLICT
        when(lockPort.tryAcquireBlocking("backfill:batch:1", Duration.ofSeconds(60), Duration.ofSeconds(2)))
                .thenReturn(Optional.empty());
        assertThatThrownBy(() -> executor.executeWithLock(
                "backfill:batch:1", Duration.ofSeconds(60), Duration.ofSeconds(2), () -> "ok"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        // When ha.enabled=false, runs directly without touching lockPort
        haProps.setEnabled(false);
        assertThat(executor.executeWithLock("any", Duration.ofSeconds(10), Duration.ofSeconds(1), () -> "direct"))
                .isEqualTo("direct");
    }
}
