package com.wbdata.offline.repo.service;

import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.web.server.ResponseStatusException;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.wbdata.offline.repo.service.OfflineGitTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * P1-7：GitProcessRunner 流读取与 ls-remote 严格化回归测试。
 */
class GitProcessRunnerAndLsRemoteStrictTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        OfflineBranchContext.clear();
    }

    private Path[] initRemoteAndRepo() throws Exception {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.resolve("repos").toString());
        Path remote = tempDir.resolve("remote.git");
        git(tempDir, "init", "--bare", "-b", "main", remote.toString());
        Path repo = properties.resolveRepoPath(1L);
        Files.createDirectories(repo);
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.name", "WB Test");
        git(repo, "config", "user.email", "wb@example.com");
        write(repo, "_flows/alpha/flow.yaml", "id: alpha\nnamespace: pg-1\ntasks: []\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "init");
        git(repo, "remote", "add", "origin", remote.toUri().toString());
        git(repo, "push", "-u", "origin", "main");
        git(repo, "fetch", "origin");
        return new Path[]{repo, remote};
    }

    private GitCommandService newService(Path remote) {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.resolve("repos").toString());
        OfflineGitRemotePort port = Mockito.mock(OfflineGitRemotePort.class);
        Mockito.when(port.repositoryExists(Mockito.anyLong(), Mockito.anyString())).thenReturn(true);
        Mockito.when(port.buildDisplayUrl(Mockito.anyLong(), Mockito.anyString())).thenReturn(remote.toUri().toString());
        return new GitCommandService(properties, port, Mockito.mock(OfflineFlowDocumentService.class),
                Mockito.mock(OfflinePublishHistoryPort.class), new RepoLockManager());
    }

    @Test
    void p1_7_commonPoolSaturationDoesNotStarveLsRemoteStreamReadingAndReturnsReal40HexSha() throws Exception {
        Path[] rr = initRemoteAndRepo();
        Path repo = rr[0];
        GitCommandService service = newService(rr[1]);
        String expectedSha = git(repo, "rev-parse", "HEAD");

        ForkJoinPool common = ForkJoinPool.commonPool();
        int parallelism = Math.max(1, ForkJoinPool.getCommonPoolParallelism());
        CountDownLatch started = new CountDownLatch(parallelism);
        CountDownLatch release = new CountDownLatch(1);
        List<Future<?>> blockers = new ArrayList<>();
        for (int i = 0; i < parallelism + 2; i++) {
            blockers.add(common.submit(() -> {
                started.countDown();
                try {
                    release.await(25, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).as("commonPool 工作线程应全部就位被占住").isTrue();
            long start = System.nanoTime();
            String sha = service.readRemoteBranchSha(1L, "main");
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertThat(sha).as("占满 ForkJoinPool.commonPool 时 ls-remote 仍须读到真实 40 位 SHA，绝不能因读流饥饿返回空字节→null")
                    .isNotNull().isEqualTo(expectedSha).hasSize(40);
            assertThat(elapsedMs).isLessThan(8_000L);
        } finally {
            release.countDown();
            for (Future<?> f : blockers) {
                f.cancel(true);
            }
        }
    }

    /**
     * 反射桥：优先调用修复后的包级 readStreamFully(InputStream)；
     * 在 b91c51a 原实现上该方法不存在时回退到私有 readStreamAsync(InputStream).get()，
     * 从而在原实现上真实触发“吞 IOException 返回空 byte[0]”的行为红灯，而非编译失败。
     */
    private static byte[] readStreamViaRunner(InputStream in) throws Exception {
        try {
            Method m = GitProcessRunner.class.getDeclaredMethod("readStreamFully", InputStream.class);
            m.setAccessible(true);
            try {
                return (byte[]) m.invoke(null, in);
            } catch (InvocationTargetException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof Exception e) {
                    throw e;
                }
                if (cause instanceof Error err) {
                    throw err;
                }
                throw new RuntimeException(cause);
            }
        } catch (NoSuchMethodException oldImpl) {
            Method legacy = GitProcessRunner.class.getDeclaredMethod("readStreamAsync", InputStream.class);
            legacy.setAccessible(true);
            Object future = legacy.invoke(null, in);
            return (byte[]) ((java.util.concurrent.CompletableFuture<?>) future).get(5, TimeUnit.SECONDS);
        }
    }

    private static final class FailingAfterPrefixInputStream extends InputStream {
        private int calls;

        @Override
        public int read() throws IOException {
            return read(new byte[1], 0, 1) < 0 ? -1 : 0;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            calls++;
            if (calls > 1) {
                throw new IOException("forced-stream-read-IOException-marker");
            }
            b[off] = 'x';
            return 1;
        }
    }

    @Test
    void p1_7_streamReadIOExceptionThrowsExceptionInsteadOfReturningEmptyByteArray() {
        FailingAfterPrefixInputStream failing = new FailingAfterPrefixInputStream();
        Throwable thrown = catchThrowable(() -> readStreamViaRunner(failing));

        assertThat(thrown)
                .as("流读取 IOException 必须抛出异常（IO 异常或 ExecutionFailureException 包装），严禁吞掉返回空 byte[0]")
                .isNotNull();
        Throwable cursor = thrown;
        boolean foundMarker = false;
        while (cursor != null) {
            if (cursor.getMessage() != null && cursor.getMessage().contains("forced-stream-read-IOException-marker")) {
                foundMarker = true;
                break;
            }
            cursor = cursor.getCause();
        }
        assertThat(foundMarker).as("异常原因链必须保留原始流 IOException，实际=" + thrown).isTrue();
    }

    @Test
    void p1_7_largeStdinWriteAndStdoutDrainDoNotDeadlockAndFinishWithinTimeout() throws Exception {
        Path[] rr = initRemoteAndRepo();
        String largeContent = "0123456789abcdef".repeat(131_072); // 2MB stdin
        GitProcessRunner.ExecutionResult result = GitProcessRunner.execute(
                rr[0], true, Map.of(), largeContent, false, 10L, "hash-object", "--stdin");
        assertThat(result.exitCode()).isEqualTo(0);
        assertThat(new String(result.stdout(), StandardCharsets.UTF_8).trim()).matches("[0-9a-f]{40}");
    }

    @Test
    void p1_7_timeoutKillsProcessAndDescendantsAndLeavesNoOrphanOrReaderThread() throws Exception {
        Path[] rr = initRemoteAndRepo();
        // scheme 只能含字母数字与 -+.（RFC 3986），纯字母开头 + hex 保证 git 识别为外部 remote helper
        String token = "wbdataa" + Long.toHexString(System.nanoTime());
        Path binDir = tempDir.resolve("fake-bin-" + token);
        Files.createDirectories(binDir);
        Path pidFile = tempDir.resolve("child-" + token + ".pid");
        Path script = binDir.resolve("git-remote-" + token);
        String scriptBody = "#!/bin/sh\nsleep 30 &\necho $! > '" + pidFile.toString() + "'\nwait\n";
        Files.writeString(script, scriptBody, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));

        String originalPath = System.getenv("PATH");
        Map<String, String> env = Map.of("PATH", binDir.toString() + File.pathSeparator + originalPath);

        long start = System.nanoTime();
        Throwable thrown = catchThrowable(() -> GitProcessRunner.execute(
                rr[0], false, env, null, false, 1L, "ls-remote", token + "://dummy"));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        assertThat(thrown).isInstanceOf(GitProcessRunner.ExecutionFailureException.class);
        assertThat(((GitProcessRunner.ExecutionFailureException) thrown).kind())
                .isEqualTo(GitProcessRunner.FailureKind.TIMEOUT);
        assertThat(elapsedMs).isLessThan(6_000L);

        assertThat(Files.exists(pidFile)).as("测试 helper 子进程 PID 文件应已写出").isTrue();
        long childPid = Long.parseLong(Files.readString(pidFile).trim());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (System.nanoTime() < deadline) {
            boolean childAlive = ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false);
            boolean scriptAlive = Arrays.stream(psLines()).anyMatch(line -> line.contains(token));
            if (!childAlive && !scriptAlive) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false))
                .as("超时销毁后孙进程 sleep 不得成为孤儿继续存活").isFalse();
        assertThat(Arrays.stream(psLines()).noneMatch(line -> line.contains(token)))
                .as("ps 中不得残留 fake remote helper 子进程").isTrue();
    }

    private static String[] psLines() {
        try {
            Process p = new ProcessBuilder("ps", "-axo", "command").start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor(5, TimeUnit.SECONDS);
            return out.split("\\R");
        } catch (Exception e) {
            return new String[0];
        }
    }

    @Test
    void p1_7_lsRemoteUsesExitCodeFlagAndStrict40Or64LowerHexExactTabSeparatedRef() throws Exception {
        Path[] rr = initRemoteAndRepo();
        AtomicReference<List<String>> seenArgs = new AtomicReference<>();

        // 1) 真实本地裸库：验证命令带 --exit-code、完整 ref refs/heads/main，且能返回真实 40 位 SHA
        OfflineProperties props = new OfflineProperties();
        props.setRepoBaseDir(tempDir.resolve("repos").toString());
        OfflineGitRemotePort port = Mockito.mock(OfflineGitRemotePort.class);
        Mockito.when(port.buildDisplayUrl(Mockito.anyLong(), Mockito.anyString())).thenReturn(rr[1].toUri().toString());
        GitCommandService captureService = new GitCommandService(
                props, port, Mockito.mock(OfflineFlowDocumentService.class), Mockito.mock(OfflinePublishHistoryPort.class),
                new RepoLockManager()) {
            @Override
            protected String runRemoteGit(Path repoPath, OfflineGitRemotePort remotePort, Long groupId, String... args) {
                seenArgs.set(Arrays.asList(args));
                return super.runRemoteGit(repoPath, remotePort, groupId, args);
            }
        };
        String sha = captureService.readRemoteBranchSha(1L, "main");
        assertThat(sha).matches("[0-9a-f]{40}");
        assertThat(seenArgs.get()).contains("--exit-code", "--heads", "origin", "refs/heads/main");

        // 2) 格式严格性：41 位、63 位、尾随第三列、大写 hex 一律抛非 2xx（绝不能用 {40,64} 模糊匹配）
        List<String> badOutputs = List.of(
                "a".repeat(41) + "\trefs/heads/main",
                "a".repeat(63) + "\trefs/heads/main",
                "a".repeat(65) + "\trefs/heads/main",
                "a".repeat(40) + "\trefs/heads/main\textra-col",
                "A".repeat(40) + "\trefs/heads/main",
                "a".repeat(40) + " refs/heads/main",
                "a".repeat(40) + "\trefs/heads/main\n" + "b".repeat(40) + "\trefs/heads/other"
        );
        for (String bad : badOutputs) {
            GitCommandService stubService = new GitCommandService(
                    props, port, Mockito.mock(OfflineFlowDocumentService.class), Mockito.mock(OfflinePublishHistoryPort.class),
                    new RepoLockManager()) {
                @Override
                protected String runRemoteGit(Path repoPath, OfflineGitRemotePort remotePort, Long groupId, String... args) {
                    return bad;
                }
            };
            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> stubService.readRemoteBranchSha(1L, "main"),
                    "应拒绝非严格格式的 ls-remote 输出: " + bad.replace("\t", "\\t").replace("\n", "\\n"));
            assertThat(ex.getStatusCode().is2xxSuccessful()).isFalse();
        }

        // 3) 控制组：合法 40 位小写 hex + TAB + 精确 ref → 正常返回
        String good = "a".repeat(40) + "\trefs/heads/main\n";
        GitCommandService goodStub = new GitCommandService(
                props, port, Mockito.mock(OfflineFlowDocumentService.class), Mockito.mock(OfflinePublishHistoryPort.class),
                new RepoLockManager()) {
            @Override
            protected String runRemoteGit(Path repoPath, OfflineGitRemotePort remotePort, Long groupId, String... args) {
                return good;
            }
        };
        assertThat(goodStub.readRemoteBranchSha(1L, "main")).isEqualTo("a".repeat(40));
    }

    @Test
    void p1_7_lsRemoteMissingBranchReturnsNullOnlyOnCleanExit2AndSimilarPrefixBranchIsNotMatched() throws Exception {
        Path[] rr = initRemoteAndRepo();
        // 远端只有 refs/heads/feature/b/sub 和 refs/heads/feature/bc，没有 refs/heads/feature/b
        git(rr[0], "push", "origin", "main:refs/heads/feature/b/sub");
        git(rr[0], "push", "origin", "main:refs/heads/feature/bc");
        GitCommandService service = newService(rr[1]);

        assertThat(service.readRemoteBranchSha(1L, "feature/b")).isNull();
        assertThat(service.readRemoteBranchSha(1L, "feature/bc")).isEqualTo(git(rr[0], "rev-parse", "main"));

        // ls-remote 非零失败（非退出码 2 语义）→ 抛非 2xx，绝不返回 null
        OfflineProperties props = new OfflineProperties();
        props.setRepoBaseDir(tempDir.resolve("repos").toString());
        GitCommandService failStub = new GitCommandService(
                props, Mockito.mock(OfflineGitRemotePort.class), Mockito.mock(OfflineFlowDocumentService.class),
                Mockito.mock(OfflinePublishHistoryPort.class), new RepoLockManager()) {
            @Override
            protected String runRemoteGit(Path repoPath, OfflineGitRemotePort remotePort, Long groupId, String... args) {
                throw new GitRepositoryOperations.GitException("fatal: Authentication failed", false, false, true);
            }
        };
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> failStub.readRemoteBranchSha(1L, "feature/missing"));
        assertThat(ex.getStatusCode().value()).isEqualTo(502);
        assertThat(ex.getReason()).contains("远端");

        GitCommandService timeoutStub = new GitCommandService(
                props, Mockito.mock(OfflineGitRemotePort.class), Mockito.mock(OfflineFlowDocumentService.class),
                Mockito.mock(OfflinePublishHistoryPort.class), new RepoLockManager()) {
            @Override
            protected String runRemoteGit(Path repoPath, OfflineGitRemotePort remotePort, Long groupId, String... args) {
                throw new GitRepositoryOperations.GitException("远端 Git 操作超时", true, false, false);
            }
        };
        ResponseStatusException timeoutEx = assertThrows(ResponseStatusException.class,
                () -> timeoutStub.readRemoteBranchSha(1L, "main"));
        assertThat(timeoutEx.getStatusCode().value()).isEqualTo(504);
    }
}
