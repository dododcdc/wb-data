package com.wbdata.offline.repo.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RepoLockManagerTest {

    @Test
    void serializesActionsForSameGroup() throws Exception {
        RepoLockManager manager = new RepoLockManager();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch allowFirstToFinish = new CountDownLatch(1);
        List<String> events = java.util.Collections.synchronizedList(new ArrayList<>());

        try (var executor = Executors.newFixedThreadPool(2)) {
            executor.submit(() -> manager.withLock(1L, () -> {
                events.add("first-start");
                firstStarted.countDown();
                await(allowFirstToFinish);
                events.add("first-end");
            }));

            assertThat(firstStarted.await(1, TimeUnit.SECONDS)).isTrue();

            var second = executor.submit(() -> manager.withLock(1L, () -> events.add("second")));
            Thread.sleep(100);

            assertThat(second.isDone()).isFalse();
            allowFirstToFinish.countDown();
            second.get(1, TimeUnit.SECONDS);
        }

        assertThat(events).containsExactly("first-start", "first-end", "second");
    }

    @Test
    void allowsConcurrentReadsOnSameBranchAndConcurrentWritesAcrossDifferentBranches() throws Exception {
        RepoLockManager manager = new RepoLockManager();
        CountDownLatch bothReadersEntered = new CountDownLatch(2);
        CountDownLatch releaseReaders = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(2)) {
            var r1 = executor.submit(() -> manager.withBranchReadLock(1L, "main", () -> {
                bothReadersEntered.countDown();
                await(releaseReaders);
            }));
            var r2 = executor.submit(() -> manager.withBranchReadLock(1L, "main", () -> {
                bothReadersEntered.countDown();
                await(releaseReaders);
            }));
            assertThat(bothReadersEntered.await(1, TimeUnit.SECONDS)).isTrue();
            releaseReaders.countDown();
            r1.get(1, TimeUnit.SECONDS);
            r2.get(1, TimeUnit.SECONDS);
        }

        CountDownLatch bothBranchWritersEntered = new CountDownLatch(2);
        CountDownLatch releaseWriters = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var w1 = executor.submit(() -> manager.withBranchWriteLock(1L, "main", () -> {
                bothBranchWritersEntered.countDown();
                await(releaseWriters);
            }));
            var w2 = executor.submit(() -> manager.withBranchWriteLock(1L, "feature-a", () -> {
                bothBranchWritersEntered.countDown();
                await(releaseWriters);
            }));
            assertThat(bothBranchWritersEntered.await(1, TimeUnit.SECONDS)).isTrue();
            releaseWriters.countDown();
            w1.get(1, TimeUnit.SECONDS);
            w2.get(1, TimeUnit.SECONDS);
        }
    }

    @Test
    void serializesBranchReadAgainstSameBranchWriteAndGroupWriteLock() throws Exception {
        RepoLockManager manager = new RepoLockManager();
        CountDownLatch writerEntered = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        List<String> events = java.util.Collections.synchronizedList(new ArrayList<>());

        try (var executor = Executors.newFixedThreadPool(2)) {
            var writer = executor.submit(() -> manager.withBranchWriteLock(1L, "main", () -> {
                events.add("write-start");
                writerEntered.countDown();
                await(releaseWriter);
                events.add("write-end");
            }));
            assertThat(writerEntered.await(1, TimeUnit.SECONDS)).isTrue();

            var reader = executor.submit(() -> manager.withBranchReadLock(1L, "main", () -> events.add("read")));
            Thread.sleep(80);
            assertThat(reader.isDone()).isFalse();

            releaseWriter.countDown();
            writer.get(1, TimeUnit.SECONDS);
            reader.get(1, TimeUnit.SECONDS);
        }

        assertThat(events).containsExactly("write-start", "write-end", "read");

        CountDownLatch groupWriterEntered = new CountDownLatch(1);
        CountDownLatch releaseGroupWriter = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var groupWriter = executor.submit(() -> manager.withLock(1L, () -> {
                groupWriterEntered.countDown();
                await(releaseGroupWriter);
            }));
            assertThat(groupWriterEntered.await(1, TimeUnit.SECONDS)).isTrue();

            var branchReader = executor.submit(() -> manager.withBranchReadLock(1L, "feature-a", () -> "ok"));
            Thread.sleep(80);
            assertThat(branchReader.isDone()).isFalse();

            releaseGroupWriter.countDown();
            groupWriter.get(1, TimeUnit.SECONDS);
            assertThat(branchReader.get(1, TimeUnit.SECONDS)).isEqualTo("ok");
        }
    }

    @Test
    void rejectsLockOrderViolationsAndReadToWriteUpgrades() {
        RepoLockManager manager = new RepoLockManager();
        assertThatThrownBy(() -> manager.withBranchReadLock(1L, "main", () -> manager.withGraphLock(() -> null)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> manager.withBranchReadLock(1L, "main", () -> manager.withLock(1L, () -> null)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> manager.withBranchReadLock(1L, "main", () -> manager.withBranchWriteLock(1L, "main", () -> null)))
                .isInstanceOf(IllegalStateException.class);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(1, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
