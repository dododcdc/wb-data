package com.wbdata.offline.repo.service;

import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.wbdata.offline.repo.service.OfflineGitTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * P1-12：请求级总超时预算闭合（含锁等待、多步远端子命令预算扣减、push 成功后卡住的监听器限时收尾）。
 * 预算配置通过反射 setter 桥设置：b91c51a 无该配置时忽略并自然跑出超时叠加/超预算红灯。
 */
class GitPushBudgetAndLockTimeoutTest {

    private static final String X_FLOW = "_flows/alpha/flow.yaml";

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        OfflineBranchContext.clear();
    }

    private record Setup(OfflineProperties properties, RepoLockManager lockManager,
                         OfflineGitRemotePort port, OfflineFlowDocumentService flowDoc,
                         OfflinePublishHistoryPort historyPort, Path repo, Path remote) {}

    private Setup newSetup(String name) throws Exception {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.resolve(name).toString());
        properties.setRepoDirPrefix("wb-data-");
        Path remote = tempDir.resolve(name + "-remote.git");
        git(tempDir, "init", "--bare", "-b", "main", remote.toString());
        Path repo = properties.resolveRepoPath(1L);
        Files.createDirectories(repo);
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.name", "WB Test");
        git(repo, "config", "user.email", "wb@example.com");
        write(repo, ".kestraignore", "_flows/\n");
        write(repo, X_FLOW, "id: alpha\nnamespace: pg-1\ntasks: []\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "init");
        git(repo, "remote", "add", "origin", remote.toUri().toString());
        git(repo, "push", "-u", "origin", "main");
        git(repo, "switch", "-c", "feature/budget-" + name);
        git(repo, "push", "-u", "origin", "feature/budget-" + name);

        OfflineGitRemotePort port = Mockito.mock(OfflineGitRemotePort.class);
        Mockito.when(port.repositoryExists(1L, "wb-data-1")).thenReturn(true);
        Mockito.when(port.buildDisplayUrl(1L, "wb-data-1")).thenReturn(remote.toUri().toString());
        OfflineFlowDocumentService flowDoc = Mockito.mock(OfflineFlowDocumentService.class);
        Mockito.when(flowDoc.resolveManagedFiles(Mockito.eq(1L), anyString()))
                .thenAnswer(inv -> java.util.List.of(inv.getArgument(1)));
        OfflinePublishHistoryPort historyPort = Mockito.mock(OfflinePublishHistoryPort.class);
        Mockito.when(historyPort.recordPush(Mockito.anyLong(), Mockito.nullable(Long.class), anyString(),
                Mockito.nullable(String.class), anyString())).thenReturn(99L);
        Mockito.when(historyPort.recordPushWithFlows(Mockito.anyLong(), Mockito.nullable(Long.class), anyString(),
                Mockito.nullable(String.class), anyString(), anyMap())).thenCallRealMethod();
        Mockito.when(historyPort.resolvePostPushSync(Mockito.anyLong(), anyString(),
                Mockito.nullable(Long.class), Mockito.anyBoolean(), Mockito.nullable(String.class)))
                .thenReturn(new OfflinePublishHistoryPort.PushSyncStatus(false, false, null));
        return new Setup(properties, new RepoLockManager(), port, flowDoc, historyPort, repo, remote);
    }

    @Test
    void p1_12_totalBudgetStopsStackedSlowRemoteSubcommandsBeforePushWith504() throws Exception {
        Setup s = newSetup("slow-multi");
        s.properties().setGitRemoteTimeoutSeconds(60L);
        setPropertyIfPresent(s.properties(), "gitPushBudgetSeconds", 4L);
        write(s.repo(), "scripts/alpha.sql", "select 2;\n");
        write(s.repo(), X_FLOW, "id: alpha\nnamespace: pg-1\n# slow\n");
        git(s.repo(), "add", "-A");
        git(s.repo(), "commit", "-m", "alpha budget change");
        String localHead = git(s.repo(), "rev-parse", "HEAD");
        String remoteBefore = remoteBranchSha(s.remote(), "feature/budget-slow-multi");

        AtomicInteger pushCalls = new AtomicInteger();
        GitCommandService service = new GitCommandService(
                s.properties(), s.port(), s.flowDoc(), s.historyPort(), s.lockManager()) {
            @Override
            protected String runRemoteGit(Path repoPath, OfflineGitRemotePort remotePort, Long groupId, String... args) {
                String sub = args.length > 0 ? args[0] : "";
                if ("ls-remote".equals(sub) || "fetch".equals(sub) || "push".equals(sub)) {
                    if ("push".equals(sub)) {
                        pushCalls.incrementAndGet();
                    }
                    try {
                        Thread.sleep(2_000L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new GitException("interrupted", false, false, false);
                    }
                }
                return super.runRemoteGit(repoPath, remotePort, groupId, args);
            }
        };

        ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "wb-budget-test-caller");
            t.setDaemon(true);
            return t;
        });
        long start = System.nanoTime();
        try {
            Future<Object> future = exec.submit(() -> {
                try {
                    service.pushCurrentFlow(1L, X_FLOW, 9L);
                    return "RETURNED_SUCCESS";
                } catch (Throwable t) {
                    return t;
                }
            });
            Object outcome;
            try {
                outcome = future.get(5_800L, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                future.cancel(true);
                fail("接口未在 4s 预算附近返回（多步远端子命令超时叠加，仍在后台继续执行）");
                return;
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertThat(outcome).as("预算耗尽必须在进入 git push 前抛 ResponseStatusException(504)，实际=" + outcome)
                    .isInstanceOf(ResponseStatusException.class);
            ResponseStatusException rse = (ResponseStatusException) outcome;
            assertThat(rse.getStatusCode().value()).isEqualTo(504);
            assertThat(rse.getReason()).isNotBlank().contains("超时");
            assertThat(elapsedMs).as("多步 2s 假远端子命令不得在 4s 预算上叠加成 6/8s 以上，实际 elapsedMs=" + elapsedMs)
                    .isLessThan(5_800L);
            assertThat(pushCalls.get()).as("剩余预算不足进入远端写操作时不得发起 git push").isZero();
            assertThat(remoteBranchSha(s.remote(), "feature/budget-slow-multi")).isEqualTo(remoteBefore);
            assertThat(git(s.repo(), "rev-parse", "HEAD")).isEqualTo(localHead);
        } finally {
            exec.shutdownNow();
            exec.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void p1_12_postPushStuckListenerIsBoundedByRemainingBudgetAndReturns200PushedTrue() throws Exception {
        Setup s = newSetup("stuck-listener");
        setPropertyIfPresent(s.properties(), "gitPushBudgetSeconds", 4L);
        write(s.repo(), X_FLOW, "id: alpha\nnamespace: pg-1\n# v2\n");
        git(s.repo(), "add", X_FLOW);
        git(s.repo(), "commit", "-m", "alpha stuck listener push");

        GitCommandService service = new GitCommandService(
                s.properties(), s.port(), s.flowDoc(), s.historyPort(), s.lockManager());
        AtomicBoolean listenerInterrupted = new AtomicBoolean(false);
        service.setApplicationEventPublisher(event -> {
            try {
                Thread.sleep(8_000L);
            } catch (InterruptedException e) {
                listenerInterrupted.set(true);
                Thread.currentThread().interrupt();
            }
        });

        ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "wb-budget-listener-caller");
            t.setDaemon(true);
            return t;
        });
        long start = System.nanoTime();
        try {
            Future<Object> future = exec.submit(() -> {
                try {
                    return service.pushCurrentFlow(1L, X_FLOW, 9L);
                } catch (Throwable t) {
                    return t;
                }
            });
            Object outcome;
            try {
                outcome = future.get(6_500L, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                future.cancel(true);
                fail("push 成功后监听器卡住超过剩余预算，接口未在预算内返回（前端 90s 后仍超时的风险）");
                return;
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertThat(outcome).as("push 已成功时监听器超时必须只转 warning 并返回成功结果: " + outcome)
                    .isInstanceOf(GitCommandService.PushResult.class);
            GitCommandService.PushResult result = (GitCommandService.PushResult) outcome;
            assertThat(result.pushed()).isTrue();
            assertThat(result.success()).isTrue();
            assertThat(result.afterSha()).isEqualTo(remoteBranchSha(s.remote(), "feature/budget-stuck-listener"));
            assertThat(result.syncTriggered()).isFalse();
            assertThat(result.warning())
                    .as("限时取消等待的 warning 文案须准确说明同步触发结果未在时限内确认，不能武断写死未触发")
                    .isNotNull()
                    .contains("确认")
                    .contains("同步");
            assertThat(elapsedMs).isLessThan(5_800L);
        } finally {
            exec.shutdownNow();
            exec.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void p1_12_pushLockContentionReturns409WithinBudgetWithChineseMessage() throws Exception {
        Setup s = newSetup("lock-contention");
        setPropertyIfPresent(s.properties(), "gitPushBudgetSeconds", 2L);
        write(s.repo(), X_FLOW, "id: alpha\nnamespace: pg-1\n# lock\n");
        git(s.repo(), "add", X_FLOW);
        git(s.repo(), "commit", "-m", "alpha lock test");
        String remoteBefore = remoteBranchSha(s.remote(), "feature/budget-lock-contention");

        GitCommandService service = new GitCommandService(
                s.properties(), s.port(), s.flowDoc(), s.historyPort(), s.lockManager());

        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        ExecutorService holderExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "wb-lock-holder");
            t.setDaemon(true);
            return t;
        });
        ExecutorService callerExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "wb-lock-caller");
            t.setDaemon(true);
            return t;
        });
        try {
            Future<?> holderFuture = holderExec.submit(() -> s.lockManager().withLock(1L, () -> {
                lockHeld.countDown();
                try {
                    releaseHolder.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            assertThat(lockHeld.await(3, TimeUnit.SECONDS)).isTrue();

            long start = System.nanoTime();
            Future<Object> callerFuture = callerExec.submit(() -> {
                try {
                    return service.pushCurrentFlow(1L, X_FLOW, 9L);
                } catch (Throwable t) {
                    return t;
                }
            });
            Object outcome;
            try {
                outcome = callerFuture.get(5_500L, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                callerFuture.cancel(true);
                fail("锁被占用时推送未在总预算（2s）内快速失败，仍无限阻塞等待锁");
                return;
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertThat(outcome).isInstanceOf(ResponseStatusException.class);
            ResponseStatusException rse = (ResponseStatusException) outcome;
            assertThat(rse.getStatusCode().value()).isIn(409, 423);
            assertThat(rse.getReason()).contains("推送").contains("执行");
            assertThat(elapsedMs).isLessThan(4_500L);
            assertThat(remoteBranchSha(s.remote(), "feature/budget-lock-contention")).isEqualTo(remoteBefore);
        } finally {
            releaseHolder.countDown();
            holderExec.shutdownNow();
            callerExec.shutdownNow();
            holderExec.awaitTermination(6, TimeUnit.SECONDS);
            callerExec.awaitTermination(6, TimeUnit.SECONDS);
        }
    }

    @Test
    void p1_12_defaultBudgetIs80SecondsConfigurableAndNonPositiveFallsBackTo80() throws Exception {
        OfflineProperties defaults = new OfflineProperties();
        // 反射桥：b91c51a 上无 getter 时直接失败给出明确缺配置断言（属于本配置契约红灯）
        long defaultVal = readLongPropertyIfPresent(defaults, "gitPushBudgetSeconds", -1L);
        assertThat(defaultVal).as("gitPushBudgetSeconds 默认必须为 80 秒（小于前端 90s axios 超时）").isEqualTo(80L);

        setPropertyIfPresent(defaults, "gitPushBudgetSeconds", 25L);
        assertThat(readLongPropertyIfPresent(defaults, "gitPushBudgetSeconds", -1L)).isEqualTo(25L);
        setPropertyIfPresent(defaults, "gitPushBudgetSeconds", 0L);
        assertThat(readLongPropertyIfPresent(defaults, "gitPushBudgetSeconds", -1L)).isEqualTo(80L);
        setPropertyIfPresent(defaults, "gitPushBudgetSeconds", -5L);
        assertThat(readLongPropertyIfPresent(defaults, "gitPushBudgetSeconds", -1L)).isEqualTo(80L);
    }

    private static long readLongPropertyIfPresent(Object target, String propertyName, long fallback) throws Exception {
        String getterName = "get" + propertyName.substring(0, 1).toUpperCase() + propertyName.substring(1);
        try {
            return ((Number) target.getClass().getMethod(getterName).invoke(target)).longValue();
        } catch (NoSuchMethodException e) {
            return fallback;
        }
    }
}
