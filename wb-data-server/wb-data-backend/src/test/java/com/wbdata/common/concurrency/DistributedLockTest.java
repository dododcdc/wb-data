package com.wbdata.common.concurrency;

import com.wbdata.common.concurrency.mapper.WbDistributedLockMapper;
import com.wbdata.common.config.MybatisPlusConfig;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.http.HttpStatus;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class DistributedLockTest {

    @Test
    void mysqlStoreAcquiresByInsertOrExpiredTakeoverAndReleasesOnlyByOwner() {
        WbDistributedLockMapper mapper = mock(WbDistributedLockMapper.class);
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-30T10:00:00Z"), ZoneOffset.UTC);
        MySqlDistributedLockStore store = new MySqlDistributedLockStore(mapper, fixedClock, "node-a");

        when(mapper.insertIfAbsent(eq("sched:alert"), anyString(), eq(300_000_000L))).thenReturn(1);
        Optional<DistributedLockPort.LockHandle> acquired = store.tryAcquire("sched:alert", Duration.ofMinutes(5));
        assertThat(acquired).isPresent();
        assertThat(acquired.get().ownerToken()).startsWith("node-a:");

        store.release(acquired.get());
        verify(mapper).deleteByOwner("sched:alert", acquired.get().ownerToken());

        // When row already exists, expired takeover succeeds; non-expired fails
        when(mapper.insertIfAbsent(eq("sched:backfill"), anyString(), anyLong())).thenReturn(0);
        when(mapper.takeoverIfExpired(eq("sched:backfill"), anyString(), eq(120_000_000L))).thenReturn(1, 0);

        assertThat(store.tryAcquire("sched:backfill", Duration.ofMinutes(2))).isPresent();
        assertThat(store.tryAcquire("sched:backfill", Duration.ofMinutes(2))).isEmpty();
    }

    @Test
    void executorEnforcesMinHoldDurationAndHandlesContention() {
        DistributedLockPort lockPort = mock(DistributedLockPort.class);
        HaProperties haProps = new HaProperties();
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-30T10:00:00Z"), ZoneOffset.UTC);
        DistributedLockExecutor executor = new DistributedLockExecutor(lockPort, haProps, fixedClock);
        try {
            DistributedLockPort.LockHandle handle = new DistributedLockPort.LockHandle(
                    "sched:cleanup", "node-a:1", Instant.parse("2026-12-30T10:00:00Z"));
            when(lockPort.tryAcquire("sched:cleanup", Duration.ofMinutes(10))).thenReturn(Optional.of(handle));
            when(lockPort.updateLeaseFromNow(handle, Duration.ofSeconds(30))).thenReturn(true);

            AtomicInteger runs = new AtomicInteger();
            boolean executed = executor.runIfAcquired(
                    "sched:cleanup", Duration.ofMinutes(10), Duration.ofSeconds(30), runs::incrementAndGet);
            assertThat(executed).isTrue();
            assertThat(runs.get()).isEqualTo(1);
            verify(lockPort).updateLeaseFromNow(handle, Duration.ofSeconds(30));
            verify(lockPort, never()).release(handle);

            when(lockPort.tryAcquireBlocking("backfill:batch:1", Duration.ofSeconds(60), Duration.ofSeconds(2)))
                    .thenReturn(Optional.empty());
            assertThatThrownBy(() -> executor.executeWithLock(
                    "backfill:batch:1", Duration.ofSeconds(60), Duration.ofSeconds(2), () -> "ok"))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

            haProps.setEnabled(false);
            assertThat(executor.executeWithLock("any", Duration.ofSeconds(10), Duration.ofSeconds(1), () -> "direct"))
                    .isEqualTo("direct");
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void allBackendMapperInterfacesMatchMybatisPlusMapperScanPattern() throws Exception {
        MapperScan scan = MybatisPlusConfig.class.getAnnotation(MapperScan.class);
        assertThat(scan).isNotNull();
        String[] patterns = scan.value();
        assertThat(patterns).contains("com.wbdata.**.mapper");

        AntPathMatcher matcher = new AntPathMatcher(".");
        Path srcMainJava = Path.of("src/main/java");
        assertThat(Files.isDirectory(srcMainJava)).isTrue();

        List<String> unmatched;
        try (Stream<Path> walk = Files.walk(srcMainJava)) {
            unmatched = walk
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .filter(p -> {
                        try {
                            String content = Files.readString(p);
                            return content.contains("extends BaseMapper")
                                    || content.contains("org.apache.ibatis.annotations.Mapper");
                        } catch (Exception ex) {
                            return false;
                        }
                    })
                    .map(p -> srcMainJava.relativize(p.getParent()).toString().replace('/', '.').replace('\\', '.'))
                    .filter(pkg -> {
                        for (String pattern : patterns) {
                            if (matcher.match(pattern, pkg)) {
                                return false;
                            }
                        }
                        return true;
                    })
                    .toList();
        }
        assertThat(unmatched)
                .as("All MyBatis mapper interfaces must reside under a package matched by @MapperScan")
                .isEmpty();
    }
}
