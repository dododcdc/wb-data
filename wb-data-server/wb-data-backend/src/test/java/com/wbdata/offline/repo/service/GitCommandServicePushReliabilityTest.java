package com.wbdata.offline.repo.service;

import com.sun.net.httpserver.HttpServer;
import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GitCommandServicePushReliabilityTest {

    private static final List<String> ALPHA_FILES = List.of(
            "_flows/alpha/flow.yaml",
            ".wb-data/kestra-flows/alpha.yaml",
            "scripts/alpha/n1.sql"
    );
    private static final List<String> BETA_FILES = List.of(
            "_flows/beta/flow.yaml",
            "_flows/beta/.layout.json",
            ".wb-data/kestra-flows/beta.yaml",
            "scripts/beta/n1.sql",
            "transfers/beta/t1.transfer.json"
    );

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        OfflineBranchContext.clear();
    }

    private record Harness(
            OfflineProperties properties,
            OfflineGitRemotePort remotePort,
            OfflineFlowDocumentService flowDoc,
            OfflinePublishHistoryPort historyPort,
            GitCommandService service
    ) {}

    private record BaseRepo(Path repo, Path remote, String mainSha) {}

    private Harness newHarness(GitCommandService serviceOverride) {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.toString());
        properties.setRepoDirPrefix("wb-data-");
        OfflineGitRemotePort remotePort = Mockito.mock(OfflineGitRemotePort.class);
        OfflineFlowDocumentService flowDoc = Mockito.mock(OfflineFlowDocumentService.class);
        OfflinePublishHistoryPort historyPort = Mockito.mock(OfflinePublishHistoryPort.class);
        when(historyPort.recordPush(
                Mockito.anyLong(), Mockito.nullable(Long.class), anyString(), any(), Mockito.anyString()))
                .thenReturn(99L);
        when(historyPort.recordPushWithFlows(
                Mockito.anyLong(), Mockito.nullable(Long.class), anyString(), any(), anyString(), anyMap()))
                .thenCallRealMethod();
        GitCommandService service = serviceOverride != null
                ? serviceOverride
                : new GitCommandService(properties, remotePort, flowDoc, historyPort, new RepoLockManager());
        return new Harness(properties, remotePort, flowDoc, historyPort, service);
    }

    private BaseRepo initBaseRepo(Harness h) throws Exception {
        Path remote = tempDir.resolve("remote.git");
        git(tempDir, "init", "--bare", "-b", "main", remote.toString());
        Path repo = h.properties().resolveRepoPath(1L);
        Files.createDirectories(repo);
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.name", "WB Test");
        git(repo, "config", "user.email", "wb@example.com");
        write(repo, ".kestraignore", "_flows/\nscripts/\n.wb-data/\n");
        write(repo, "_flows/.gitkeep", "");
        write(repo, "scripts/.gitkeep", "");
        write(repo, "_flows/other/flow.yaml", "id: other\nnamespace: pg-1\ntasks: []\n");
        write(repo, "scripts/other/o1.sh", "echo other-v1\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "chore: initialize offline repository");
        git(repo, "remote", "add", "origin", remote.toUri().toString());
        git(repo, "push", "-u", "origin", "main");
        git(repo, "fetch", "origin");
        String mainSha = git(repo, "rev-parse", "HEAD");

        when(h.remotePort().repositoryExists(1L, "wb-data-1")).thenReturn(true);
        when(h.remotePort().buildDisplayUrl(1L, "wb-data-1")).thenReturn(remote.toUri().toString());
        return new BaseRepo(repo, remote, mainSha);
    }

    private void commitAlphaFlow(Harness h, Path repo, String contentTag) throws Exception {
        write(repo, "_flows/alpha/flow.yaml", "id: alpha\nnamespace: pg-1\ntasks: []\n# " + contentTag + "\n");
        write(repo, ".wb-data/kestra-flows/alpha.yaml", "id: alpha\nnamespace: pg-1\ntasks: []\n# " + contentTag + "\n");
        write(repo, "scripts/alpha/n1.sql", "select '" + contentTag + "';\n");
        git(repo, "add", "-A", "--", "_flows/alpha", ".wb-data/kestra-flows/alpha.yaml", "scripts/alpha");
        git(repo, "commit", "-m", "feat: add alpha");
        when(h.flowDoc().resolveManagedFiles(1L, "_flows/alpha/flow.yaml")).thenReturn(ALPHA_FILES);
    }

    private void writeBetaFlow(Path repo) throws Exception {
        write(repo, "_flows/beta/flow.yaml", "id: beta\nnamespace: pg-1\ntasks: []\n");
        write(repo, "_flows/beta/.layout.json", "{\"n1\":{\"x\":1,\"y\":2}}\n");
        write(repo, ".wb-data/kestra-flows/beta.yaml", "id: beta\nnamespace: pg-1\ntasks: []\n");
        write(repo, "scripts/beta/n1.sql", "select 1;\n");
        write(repo, "transfers/beta/t1.transfer.json", "{\"version\":1}\n");
    }

    private static String remoteBranchSha(Path repo, String branch) throws Exception {
        String out = git(repo, "ls-remote", "--heads", "origin", "refs/heads/" + branch);
        return out.isBlank() ? null : out.lines().findFirst().orElseThrow().split("\\s+")[0];
    }

    @Test
    void firstPushToAbsentRemoteBranch_hasParentMainMergeBaseKestraIgnoreAndAlignedLocalHead() throws Exception {
        Harness h = newHarness(null);
        BaseRepo b = initBaseRepo(h);
        git(b.repo(), "switch", "-c", "feature/new-first");
        commitAlphaFlow(h, b.repo(), "v1");

        GitCommandService.PushResult result = h.service().pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L);

        String remoteSha = remoteBranchSha(b.repo(), "feature/new-first");
        assertThat(remoteSha).isNotBlank();
        String parents = git(b.repo(), "show", "-s", "--format=%P", remoteSha);
        assertThat(parents).as("远端新分支提交必须有父提交，绝不能是孤儿根").isNotBlank();
        assertThat(isAncestor(b.repo(), b.mainSha(), remoteSha)).isTrue();
        assertThat(git(b.repo(), "merge-base", "refs/remotes/origin/main", remoteSha)).isNotBlank();

        String remoteTree = git(b.repo(), "ls-tree", "-r", "--name-only", remoteSha);
        assertThat(remoteTree).contains(".kestraignore", "_flows/.gitkeep", "scripts/.gitkeep")
                .contains(ALPHA_FILES.toArray(String[]::new));

        assertThat(result.success()).isTrue();
        assertThat(result.pushed()).isTrue();
        assertThat(result.branch()).isEqualTo("feature/new-first");
        assertThat(result.afterSha()).isEqualTo(remoteSha).hasSize(40);
        assertThat(result.warning()).isNull();
        assertThat(result.syncTriggered()).isFalse();

        String localHead = git(b.repo(), "rev-parse", "HEAD");
        assertThat(localHead).isEqualTo(remoteSha);
        assertThat(git(b.repo(), "log", "-1", "--pretty=%s", localHead)).isEqualTo("feat: add alpha");
        assertThat(git(b.repo(), "status", "--porcelain")).isEmpty();
        verify(h.historyPort()).recordPushWithFlows(
                eq(1L), eq(9L), eq("feature/new-first"), Mockito.isNull(), eq(remoteSha), anyMap());
    }

    @Test
    void selectiveFirstPushToAbsentRemoteBranch_keepsOtherFlowLocalOnlyAndLinearOnRemoteParent() throws Exception {
        Harness h = newHarness(null);
        BaseRepo b = initBaseRepo(h);
        git(b.repo(), "switch", "-c", "feature/selective-first");
        write(b.repo(), "scripts/other/o1.sh", "echo other-v2\n");
        git(b.repo(), "add", "scripts/other/o1.sh");
        git(b.repo(), "commit", "-m", "feat: update other");
        commitAlphaFlow(h, b.repo(), "v1");
        write(b.repo(), "scripts/other/o1.sh", "echo other-dirty\n");
        String localHeadBefore = git(b.repo(), "rev-parse", "HEAD");

        GitCommandService.PushResult result = h.service().pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L);

        String remoteSha = remoteBranchSha(b.repo(), "feature/selective-first");
        assertThat(result.pushed()).isTrue();
        assertThat(result.afterSha()).isEqualTo(remoteSha);
        assertThat(git(b.repo(), "show", "-s", "--format=%P", remoteSha)).isNotBlank();
        assertThat(git(b.repo(), "merge-base", "refs/heads/main", remoteSha)).isEqualTo(b.mainSha());
        assertThat(git(b.repo(), "show", remoteSha + ":scripts/other/o1.sh")).isEqualTo("echo other-v1");
        assertThat(git(b.repo(), "show", remoteSha + ":.kestraignore")).isEqualTo("_flows/\nscripts/\n.wb-data/");
        assertThat(git(b.repo(), "log", "-1", "--pretty=%s", remoteSha)).isEqualTo("feat: add alpha");

        String localHead = git(b.repo(), "rev-parse", "HEAD");
        assertThat(localHead)
                .as("选择性派生推送不通过合成合并提交改写本地 HEAD，本地分支保持推送前提交且不产生假差异")
                .isEqualTo(localHeadBefore);
        assertThat(git(b.repo(), "show", "HEAD:scripts/other/o1.sh")).isEqualTo("echo other-v2");
        assertThat(Files.readString(b.repo().resolve("scripts/other/o1.sh"))).isEqualTo("echo other-dirty\n");
        assertThat(git(b.repo(), "diff", "--cached", "--name-only")).isBlank();
        assertThat(h.service().hasUnpushedFlowChanges(1L, "_flows/alpha/flow.yaml")).isFalse();
        assertThat(h.service().hasUnpushedFlowChanges(1L, "_flows/other/flow.yaml")).isTrue();
    }

    @Test
    void commitCurrentFlowWithoutDeleteSet_reportsPendingDeletionsAndPushWarning() throws Exception {
        Harness h = newHarness(null);
        BaseRepo b = initBaseRepo(h);
        git(b.repo(), "switch", "-c", "feature/del-keep");
        writeBetaFlow(b.repo());
        commitAlphaFlow(h, b.repo(), "v1");
        git(b.repo(), "add", "-A");
        git(b.repo(), "commit", "-m", "feat: add beta and alpha");
        git(b.repo(), "push", "-u", "origin", "feature/del-keep");
        String beforeSha = git(b.repo(), "rev-parse", "HEAD");

        for (String p : BETA_FILES) {
            Files.delete(b.repo().resolve(p));
        }
        when(h.flowDoc().resolveManagedFiles(1L, "_flows/alpha/flow.yaml")).thenReturn(ALPHA_FILES);
        write(b.repo(), "scripts/alpha/n1.sql", "select 'v2';\n");

        GitCommandService.CommitResult commit = h.service().commitCurrentFlow(
                1L, "_flows/alpha/flow.yaml", "feat: update alpha", false);

        assertThat(commit.success()).isTrue();
        assertThat(commit.committedFiles()).contains("scripts/alpha/n1.sql").doesNotContain(BETA_FILES.toArray(String[]::new));
        assertThat(commit.pendingDeletions()).containsExactlyInAnyOrderElementsOf(BETA_FILES);

        // 兼容旧 3 参调用同样默认不携带删除集，但仍准确返回 pendingDeletions
        write(b.repo(), "scripts/alpha/n1.sql", "select 'v3';\n");
        GitCommandService.CommitResult legacyCommit = h.service().commitCurrentFlow(
                1L, "_flows/alpha/flow.yaml", "feat: update alpha v3");
        assertThat(legacyCommit.pendingDeletions()).containsExactlyInAnyOrderElementsOf(BETA_FILES);

        GitCommandService.PushResult push = h.service().pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L);
        assertThat(push.pushed()).isTrue();
        assertThat(push.afterSha()).isEqualTo(remoteBranchSha(b.repo(), "feature/del-keep"));
        assertThat(push.warning()).isNotNull().contains("未提交").contains("删除");
        assertThat(git(b.repo(), "ls-tree", "-r", "--name-only", push.afterSha()))
                .contains(".wb-data/kestra-flows/beta.yaml", ".kestraignore");
        assertThat(git(b.repo(), "rev-parse", beforeSha + ":scripts/other/o1.sh")).isEqualTo(
                git(b.repo(), "rev-parse", "main:scripts/other/o1.sh"));
        assertThat(isAncestor(b.repo(), b.mainSha(), push.afterSha())).isTrue();
    }

    @Test
    void commitCurrentFlowWithDeleteSet_commitsTaskDeletionsOnlyEvenWhenCurrentFlowUnchanged() throws Exception {
        Harness h = newHarness(null);
        BaseRepo b = initBaseRepo(h);
        git(b.repo(), "switch", "-c", "feature/del-all");
        writeBetaFlow(b.repo());
        commitAlphaFlow(h, b.repo(), "v1");
        write(b.repo(), "notes/readme.txt", "keep me in git\n");
        git(b.repo(), "add", "-A");
        git(b.repo(), "commit", "-m", "feat: add beta and alpha");
        git(b.repo(), "push", "-u", "origin", "feature/del-all");

        for (String p : BETA_FILES) {
            Files.delete(b.repo().resolve(p));
        }
        Files.delete(b.repo().resolve("notes/readme.txt"));
        when(h.flowDoc().resolveManagedFiles(1L, "_flows/alpha/flow.yaml")).thenReturn(ALPHA_FILES);

        GitCommandService.CommitResult commit = h.service().commitCurrentFlow(
                1L, "_flows/alpha/flow.yaml", "chore: cleanup deleted task beta", true);

        assertThat(commit.success()).isTrue();
        assertThat(commit.committedFiles()).containsAll(BETA_FILES);
        assertThat(commit.pendingDeletions()).isEmpty();

        assertThat(commit.commitSha()).isNotBlank();
        GitCommandService.PushResult push = h.service().pushCurrentFlow(
                1L, "_flows/alpha/flow.yaml", 9L, commit.commitSha(), true);
        assertThat(push.pushed()).isTrue();
        assertThat(push.warning()).isNull();
        String remoteTree = git(b.repo(), "ls-tree", "-r", "--name-only", push.afterSha());
        assertThat(remoteTree).contains(ALPHA_FILES.toArray(String[]::new)).contains(".kestraignore");
        for (String p : BETA_FILES) {
            assertThat(remoteTree).doesNotContain(p);
        }
        assertThat(remoteTree).contains("notes/readme.txt");
        assertThat(git(b.repo(), "status", "--porcelain")).contains("notes/readme.txt");
    }

    @Test
    void commitCurrentFlowWithDeleteSet_stillRejectsOutOfScopeStagedModifications() throws Exception {
        Harness h = newHarness(null);
        BaseRepo b = initBaseRepo(h);
        writeBetaFlow(b.repo());
        git(b.repo(), "add", "-A");
        git(b.repo(), "commit", "-m", "add beta");
        write(b.repo(), "scripts/other/o1.sh", "echo staged-other-change\n");
        git(b.repo(), "add", "scripts/other/o1.sh");
        Files.delete(b.repo().resolve("_flows/beta/flow.yaml"));
        when(h.flowDoc().resolveManagedFiles(1L, "_flows/alpha/flow.yaml")).thenReturn(ALPHA_FILES);
        write(b.repo(), "_flows/alpha/flow.yaml", "id: alpha\nnamespace: pg-1\ntasks: []\n# new\n");
        write(b.repo(), "scripts/alpha/n1.sql", "select 9;\n");

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> h.service().commitCurrentFlow(1L, "_flows/alpha/flow.yaml", "should fail", true));
        assertThat(ex.getReason()).contains("已暂存");
        assertThat(git(b.repo(), "log", "-1", "--pretty=%s")).isEqualTo("add beta");
    }

    @Test
    void lsRemoteGitFailure_neverReturnsNullNeverEntersCommitTreeReplayAndFailsWithChineseMessage() throws Exception {
        AtomicInteger commitTreeCalls = new AtomicInteger();
        AtomicInteger remotePushCalls = new AtomicInteger();

        class FailingLsRemoteService extends GitCommandService {
            FailingLsRemoteService(Harness h) {
                super(h.properties(), h.remotePort(), h.flowDoc(), h.historyPort(), new RepoLockManager());
            }

            @Override
            protected String runRemoteGit(Path repoPath, OfflineGitRemotePort remotePort, Long groupId, String... args) {
                if (args.length > 0 && "ls-remote".equals(args[0])) {
                    throw new GitRepositoryOperations.GitException(
                            "fatal: unable to access 'https://codeberg.org/g/wb-data-1.git/': The requested URL returned error: 504");
                }
                if (args.length > 0 && "push".equals(args[0])) {
                    remotePushCalls.incrementAndGet();
                }
                return super.runRemoteGit(repoPath, remotePort, groupId, args);
            }

            @Override
            protected String runGitWithEnvAndInput(Path repoPath, Map<String, String> env, String stdinInput,
                                                   long timeoutSeconds, String... args) {
                if (Arrays.asList(args).contains("commit-tree")) {
                    commitTreeCalls.incrementAndGet();
                }
                return super.runGitWithEnvAndInput(repoPath, env, stdinInput, timeoutSeconds, args);
            }
        }

        Harness h = newHarness(null);
        FailingLsRemoteService failing = new FailingLsRemoteService(h);
        h = new Harness(h.properties(), h.remotePort(), h.flowDoc(), h.historyPort(), failing);
        BaseRepo b = initBaseRepo(h);
        git(b.repo(), "switch", "-c", "feature/ls-fail");
        commitAlphaFlow(h, b.repo(), "v1");
        String localHeadBefore = git(b.repo(), "rev-parse", "HEAD");

        ResponseStatusException readEx = assertThrows(ResponseStatusException.class,
                () -> failing.readRemoteBranchSha(1L, "feature/ls-fail"));
        assertThat(readEx.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(readEx.getReason()).isNotBlank().contains("远端");

        ResponseStatusException pushEx = assertThrows(ResponseStatusException.class,
                () -> failing.pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L));
        assertThat(pushEx.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(pushEx.getReason()).isNotBlank().contains("远端").doesNotStartWith("{");
        assertThat(commitTreeCalls.get()).as("ls-remote 失败时严禁进入 commit-tree 空树/重放分支").isZero();
        assertThat(remotePushCalls.get()).as("未确认远端分支状态前不得盲目推送").isZero();
        assertThat(git(b.repo(), "rev-parse", "HEAD")).isEqualTo(localHeadBefore);
        assertThat(git(b.repo(), "status", "--porcelain")).isBlank();

        ResponseStatusException repoPushEx = assertThrows(ResponseStatusException.class,
                () -> failing.push(1L, 9L));
        assertThat(repoPushEx.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(repoPushEx.getReason()).isNotBlank().contains("远端");
        assertThat(remotePushCalls.get()).isZero();
    }

    @Test
    void lsRemoteRealHttpHang_timesOutWithinConfiguredLimitWithChineseTimeoutReason() throws Exception {
        Harness h = newHarness(null);
        BaseRepo b = initBaseRepo(h);
        commitAlphaFlow(h, b.repo(), "v1");
        h.properties().setGitRemoteTimeoutSeconds(1L);

        HttpServer hanging = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "qa-hang-http");
            t.setDaemon(true);
            return t;
        });
        hanging.setExecutor(executor);
        hanging.createContext("/", exchange -> {
            try {
                Thread.sleep(6_000);
                byte[] body = "error".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        hanging.start();
        try {
            String url = "http://127.0.0.1:" + hanging.getAddress().getPort() + "/wb-data-1.git";
            git(b.repo(), "remote", "set-url", "origin", url);
            when(h.remotePort().buildDisplayUrl(1L, "wb-data-1")).thenReturn(url);

            String headBefore = git(b.repo(), "rev-parse", "HEAD");
            long start = System.nanoTime();
            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> h.service().readRemoteBranchSha(1L, "main"));
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

            assertThat(ex.getStatusCode().value()).isEqualTo(504);
            assertThat(ex.getReason()).contains("无法连接远端仓库或读取分支超时");
            assertThat(elapsedMs).as("ls-remote 必须在配置的 1s 超时附近中止，而不是卡满服务端 6s 或 120s").isLessThan(4_500L);

            long pushStart = System.nanoTime();
            ResponseStatusException pushEx = assertThrows(ResponseStatusException.class,
                    () -> h.service().pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L));
            long pushElapsedMs = (System.nanoTime() - pushStart) / 1_000_000L;
            assertThat(pushEx.getStatusCode().value()).isEqualTo(504);
            assertThat(pushEx.getReason()).contains("超时");
            assertThat(pushElapsedMs).isLessThan(4_500L);
            assertThat(git(b.repo(), "rev-parse", "HEAD")).isEqualTo(headBefore);
            assertThat(git(b.repo(), "log", "-1", "--pretty=%s")).isEqualTo("feat: add alpha");
        } finally {
            hanging.stop(0);
            executor.shutdownNow();
        }
    }

    @Test
    void pushSucceeded_butPostPushLsRemoteFlaps_stillRecordsPublishAndPublishesEventForBothPushPaths() throws Exception {
        for (boolean flowPush : List.of(true, false)) {
            AtomicInteger lsRemoteCalls = new AtomicInteger();

            class FlapAfterPushService extends GitCommandService {
                FlapAfterPushService(OfflineProperties props, OfflineGitRemotePort rp, OfflineFlowDocumentService fd,
                                     OfflinePublishHistoryPort hp) {
                    super(props, rp, fd, hp, new RepoLockManager());
                }

                @Override
                protected String runRemoteGit(Path repoPath, OfflineGitRemotePort remotePort, Long groupId, String... args) {
                    if (args.length > 0 && "ls-remote".equals(args[0])) {
                        int call = lsRemoteCalls.incrementAndGet();
                        if (call > 1) {
                            throw new GitRepositoryOperations.GitException(
                                    "fatal: unable to access remote: The requested URL returned error: 504");
                        }
                    }
                    return super.runRemoteGit(repoPath, remotePort, groupId, args);
                }
            }

            OfflineProperties properties = new OfflineProperties();
            properties.setRepoBaseDir(tempDir.resolve(flowPush ? "f" : "r").toString());
            properties.setRepoDirPrefix("wb-data-");
            Path tempRoot = properties.getRepoBaseDir() == null ? null : Path.of(properties.getRepoBaseDir());
            Files.createDirectories(tempRoot);
            OfflineGitRemotePort remotePort = Mockito.mock(OfflineGitRemotePort.class);
            OfflineFlowDocumentService flowDoc = Mockito.mock(OfflineFlowDocumentService.class);
            OfflinePublishHistoryPort historyPort = Mockito.mock(OfflinePublishHistoryPort.class);
            when(historyPort.recordPush(
                    Mockito.anyLong(), Mockito.nullable(Long.class), anyString(), any(), Mockito.anyString()))
                    .thenReturn(99L);
            when(historyPort.recordPushWithFlows(
                    Mockito.anyLong(), Mockito.nullable(Long.class), anyString(), any(), anyString(), anyMap()))
                    .thenCallRealMethod();
            FlapAfterPushService service = new FlapAfterPushService(properties, remotePort, flowDoc, historyPort);
            List<Object> events = new ArrayList<>();
            service.setApplicationEventPublisher(events::add);

            Path remote = tempRoot.resolve("remote.git");
            git(tempRoot, "init", "--bare", "-b", "main", remote.toString());
            Path repo = properties.resolveRepoPath(1L);
            Files.createDirectories(repo);
            git(repo, "init", "-b", "main");
            git(repo, "config", "user.name", "WB Test");
            git(repo, "config", "user.email", "wb@example.com");
            write(repo, ".kestraignore", "_flows/\n");
            write(repo, "_flows/alpha/flow.yaml", "id: alpha\nnamespace: pg-1\ntasks: []\n");
            write(repo, "scripts/alpha/n1.sql", "select 1;\n");
            git(repo, "add", "-A");
            git(repo, "commit", "-m", "init");
            git(repo, "remote", "add", "origin", remote.toUri().toString());
            git(repo, "push", "-u", "origin", "main");
            git(repo, "switch", "-c", "feature/flap");
            git(repo, "push", "-u", "origin", "feature/flap");
            String beforeSha = git(repo, "rev-parse", "HEAD");

            write(repo, "scripts/alpha/n1.sql", "select 2;\n");
            git(repo, "add", "scripts/alpha/n1.sql");
            git(repo, "commit", "-m", "feat: alpha v2");
            String headSha = git(repo, "rev-parse", "HEAD");
            when(flowDoc.resolveManagedFiles(1L, "_flows/alpha/flow.yaml"))
                    .thenReturn(List.of("_flows/alpha/flow.yaml", "scripts/alpha/n1.sql"));
            when(remotePort.repositoryExists(1L, "wb-data-1")).thenReturn(true);
            when(remotePort.buildDisplayUrl(1L, "wb-data-1")).thenReturn(remote.toUri().toString());

            GitCommandService.PushResult result = assertDoesNotThrow(() -> flowPush
                    ? service.pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L)
                    : service.push(1L, 9L));

            assertThat(result.pushed()).isTrue();
            assertThat(result.success()).isTrue();
            assertThat(result.afterSha()).isEqualTo(headSha);
            assertThat(result.branch()).isEqualTo("feature/flap");
            assertThat(remoteBranchSha(repo, "feature/flap")).isEqualTo(headSha);
            assertThat(lsRemoteCalls.get()).as("push 成功后不得再做二次 ls-remote 网络探测").isEqualTo(1);
            verify(historyPort).recordPushWithFlows(
                    eq(1L), eq(9L), eq("feature/flap"), eq(beforeSha), eq(headSha), anyMap());
            assertThat(events).hasSize(1);
            GitRepoPushedEvent event = (GitRepoPushedEvent) events.get(0);
            assertThat(event.afterSha()).isEqualTo(headSha);
            assertThat(event.beforeSha()).isEqualTo(beforeSha);
            assertThat(event.branch()).isEqualTo("feature/flap");
        }
    }

    @Test
    void pushSucceeded_evenWhenPublishRecordOrEventListenerThrows_returnsPushedTrueWithChineseWarning() throws Exception {
        Harness h = newHarness(null);
        BaseRepo b = initBaseRepo(h);
        commitAlphaFlow(h, b.repo(), "v1");

        Mockito.doThrow(new IllegalStateException("database write timeout"))
                .when(h.historyPort()).recordPushWithFlows(
                        eq(1L), eq(9L), anyString(), any(), anyString(), anyMap());

        GitCommandService.PushResult recordFail = h.service().pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L);
        assertThat(recordFail.pushed()).isTrue();
        assertThat(recordFail.success()).isTrue();
        assertThat(recordFail.afterSha()).hasSize(40);
        verify(h.historyPort()).recordPushWithFlows(
                eq(1L), eq(9L), eq("main"), any(), eq(recordFail.afterSha()), anyMap());
        assertThat(recordFail.warning()).isNotNull().contains("推送").contains("发布记录");

        // 另起一条分支测试事件监听异常兜底
        git(b.repo(), "switch", "-c", "feature/event-fail");
        commitAlphaFlow(h, b.repo(), "v2");
        Mockito.doReturn(101L)
                .when(h.historyPort()).recordPushWithFlows(
                        eq(1L), eq(9L), anyString(), any(), anyString(), anyMap());
        h.service().setApplicationEventPublisher(event -> {
            throw new IllegalStateException("listener exploded");
        });

        GitCommandService.PushResult eventFail = h.service().pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L);
        assertThat(eventFail.pushed()).isTrue();
        assertThat(eventFail.afterSha()).isEqualTo(remoteBranchSha(b.repo(), "feature/event-fail"));
        assertThat(eventFail.warning()).isNotNull().contains("推送").contains("同步");
    }

    @Test
    void pushSyncOutcomeReflectsAutoSyncDisabledTriggeredAndTriggerFailure() throws Exception {
        Harness h = newHarness(null);
        BaseRepo b = initBaseRepo(h);
        git(b.repo(), "switch", "-c", "feature/sync-status");
        git(b.repo(), "push", "-u", "origin", "feature/sync-status");

        when(h.historyPort().resolvePostPushSync(eq(1L), eq("feature/sync-status"), any(), eq(true), any()))
                .thenReturn(new OfflinePublishHistoryPort.PushSyncStatus(false, false, null));
        commitAlphaFlow(h, b.repo(), "s1");
        GitCommandService.PushResult notEnabled = h.service().pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L);
        assertThat(notEnabled.pushed()).isTrue();
        assertThat(notEnabled.syncTriggered()).isFalse();
        assertThat(notEnabled.warning()).isNull();

        commitAlphaFlow(h, b.repo(), "s2");
        when(h.historyPort().resolvePostPushSync(eq(1L), eq("feature/sync-status"), any(), eq(true), any()))
                .thenReturn(new OfflinePublishHistoryPort.PushSyncStatus(true, true, null));
        GitCommandService.PushResult triggered = h.service().pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L);
        assertThat(triggered.pushed()).isTrue();
        assertThat(triggered.syncTriggered()).isTrue();
        assertThat(triggered.warning()).isNull();

        commitAlphaFlow(h, b.repo(), "s3");
        when(h.historyPort().resolvePostPushSync(eq(1L), eq("feature/sync-status"), any(), eq(true), any()))
                .thenReturn(new OfflinePublishHistoryPort.PushSyncStatus(true, false, "Kestra 服务连接超时"));
        GitCommandService.PushResult triggerFailed = h.service().pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L);
        assertThat(triggerFailed.pushed()).isTrue();
        assertThat(triggerFailed.syncTriggered()).isFalse();
        assertThat(triggerFailed.warning()).isNotNull()
                .contains("推送").contains("自动同步").contains("Kestra 服务连接超时");
    }

    @Test
    void pushFailureThenRetryFlowEndpoint_succeedsWithoutRecommitAndWithoutExtraCommits() throws Exception {
        AtomicInteger pushAttempts = new AtomicInteger();

        class FlakyPushService extends GitCommandService {
            FlakyPushService(OfflineProperties props, OfflineGitRemotePort rp, OfflineFlowDocumentService fd,
                             OfflinePublishHistoryPort hp) {
                super(props, rp, fd, hp, new RepoLockManager());
            }

            @Override
            protected String runRemoteGit(Path repoPath, OfflineGitRemotePort remotePort, Long groupId, String... args) {
                if (args.length > 0 && "push".equals(args[0])) {
                    if (pushAttempts.incrementAndGet() == 1) {
                        throw new GitRepositoryOperations.GitException(
                                "fatal: unable to access 'https://codeberg.org/x/y.git/': SSL connection timeout");
                    }
                }
                return super.runRemoteGit(repoPath, remotePort, groupId, args);
            }
        }

        // 1) 快路径（本地 HEAD 直接推送）：推送失败后重调只推已有本地提交，不造新 commit
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.resolve("fast").toString());
        properties.setRepoDirPrefix("wb-data-");
        OfflineGitRemotePort remotePort = Mockito.mock(OfflineGitRemotePort.class);
        OfflineFlowDocumentService flowDoc = Mockito.mock(OfflineFlowDocumentService.class);
        OfflinePublishHistoryPort historyPort = Mockito.mock(OfflinePublishHistoryPort.class);
        when(historyPort.recordPush(
                Mockito.anyLong(), Mockito.nullable(Long.class), anyString(), any(), Mockito.anyString()))
                .thenReturn(99L);
        when(historyPort.recordPushWithFlows(
                Mockito.anyLong(), Mockito.nullable(Long.class), anyString(), any(), anyString(), anyMap()))
                .thenCallRealMethod();
        FlakyPushService service = new FlakyPushService(properties, remotePort, flowDoc, historyPort);
        List<Object> events = new ArrayList<>();
        service.setApplicationEventPublisher(events::add);

        Files.createDirectories(Path.of(properties.getRepoBaseDir()));
        Path remote = Path.of(properties.getRepoBaseDir()).resolve("r.git");
        git(Path.of(properties.getRepoBaseDir()), "init", "--bare", "-b", "main", remote.toString());
        Path repo = properties.resolveRepoPath(1L);
        Files.createDirectories(repo);
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.name", "WB Test");
        git(repo, "config", "user.email", "wb@example.com");
        write(repo, ".kestraignore", "_flows/\n");
        write(repo, "_flows/alpha/flow.yaml", "id: alpha\nnamespace: pg-1\ntasks: []\n");
        write(repo, "scripts/other/o1.sh", "echo other-v1\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "init");
        git(repo, "remote", "add", "origin", remote.toUri().toString());
        git(repo, "push", "-u", "origin", "main");
        git(repo, "switch", "-c", "feature/retry");
        git(repo, "push", "-u", "origin", "feature/retry");
        String beforeSha = git(repo, "rev-parse", "HEAD");
        write(repo, "_flows/alpha/flow.yaml", "id: alpha\nnamespace: pg-1\ntasks:\n- id: a\n  type: noop\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "feat: alpha scheduled");
        String localHeadBefore = git(repo, "rev-parse", "HEAD");
        String commitCountBefore = git(repo, "rev-list", "--count", "HEAD");
        when(flowDoc.resolveManagedFiles(1L, "_flows/alpha/flow.yaml")).thenReturn(List.of("_flows/alpha/flow.yaml"));
        when(remotePort.repositoryExists(1L, "wb-data-1")).thenReturn(true);
        when(remotePort.buildDisplayUrl(1L, "wb-data-1")).thenReturn(remote.toUri().toString());

        ResponseStatusException firstFail = assertThrows(ResponseStatusException.class,
                () -> service.pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L));
        assertThat(firstFail.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(firstFail.getReason()).isNotBlank().contains("推送失败").doesNotStartWith("{");
        assertThat(remoteBranchSha(repo, "feature/retry")).isEqualTo(beforeSha);
        assertThat(git(repo, "rev-parse", "HEAD")).isEqualTo(localHeadBefore);
        assertThat(events).isEmpty();

        GitCommandService.PushResult retried = service.pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L);
        assertThat(retried.pushed()).isTrue();
        assertThat(retried.afterSha()).isEqualTo(localHeadBefore);
        assertThat(remoteBranchSha(repo, "feature/retry")).isEqualTo(localHeadBefore);
        assertThat(git(repo, "rev-list", "--count", "HEAD")).isEqualTo(commitCountBefore);
        assertThat(events).hasSize(1);

        // 2) 选择性推送路径（夹杂其他任务未推送提交）：第一次 push 失败绝不改本地 HEAD，重试成功且远端仅 1 个新提交
        AtomicInteger selectivePushAttempts = new AtomicInteger();
        GitCommandService selectiveService = new GitCommandService(
                properties, remotePort, flowDoc, historyPort, new RepoLockManager()) {
            @Override
            protected String runRemoteGit(Path repoPath, OfflineGitRemotePort rp, Long groupId, String... args) {
                if (args.length > 0 && "push".equals(args[0])
                        && Arrays.stream(args).anyMatch(a -> a.contains(":refs/heads/feature/retry-selective"))) {
                    if (selectivePushAttempts.incrementAndGet() == 1) {
                        throw new GitRepositoryOperations.GitException("fatal: remote error 504");
                    }
                }
                return super.runRemoteGit(repoPath, rp, groupId, args);
            }
        };
        git(repo, "switch", "-c", "feature/retry-selective");
        git(repo, "push", "-u", "origin", "feature/retry-selective");
        String selBefore = git(repo, "rev-parse", "HEAD");
        write(repo, "scripts/other/o1.sh", "echo other-v2\n");
        git(repo, "add", "scripts/other/o1.sh");
        git(repo, "commit", "-m", "feat: other unpushed");
        write(repo, "_flows/alpha/flow.yaml", "id: alpha\nnamespace: pg-1\n# selective-v2\n");
        git(repo, "add", "_flows/alpha/flow.yaml");
        git(repo, "commit", "-m", "feat: alpha selective v2");
        when(flowDoc.resolveManagedFiles(1L, "_flows/alpha/flow.yaml")).thenReturn(List.of("_flows/alpha/flow.yaml"));
        String selLocalHead = git(repo, "rev-parse", "HEAD");

        ResponseStatusException selFail = assertThrows(ResponseStatusException.class,
                () -> selectiveService.pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L));
        assertThat(selFail.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(selFail.getReason()).contains("推送失败");
        assertThat(git(repo, "rev-parse", "HEAD")).isEqualTo(selLocalHead);
        assertThat(remoteBranchSha(repo, "feature/retry-selective")).isEqualTo(selBefore);

        GitCommandService.PushResult selRetry = selectiveService.pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L);
        assertThat(selRetry.pushed()).isTrue();
        assertThat(selRetry.afterSha()).isEqualTo(remoteBranchSha(repo, "feature/retry-selective"));
        assertThat(git(repo, "rev-list", "--count", selBefore + ".." + selRetry.afterSha())).isEqualTo("1");
        assertThat(git(repo, "show", selRetry.afterSha() + ":_flows/alpha/flow.yaml")).contains("selective-v2");
        assertThat(git(repo, "show", selRetry.afterSha() + ":scripts/other/o1.sh")).isEqualTo("echo other-v1");
        String selLocalAfter = git(repo, "rev-parse", "HEAD");
        assertThat(selLocalAfter)
                .as("选择性派生重试不通过合成合并提交改写本地 HEAD，本地分支保持推送前提交")
                .isEqualTo(selLocalHead);
        assertThat(git(repo, "show", "HEAD:scripts/other/o1.sh")).isEqualTo("echo other-v2");

        // 第三次幂等重复调用：远端已包含当前任务变更，不再产生重复提交或重复事件
        int commitsBeforeThird = Integer.parseInt(git(repo, "rev-list", "--count", "HEAD"));
        GitCommandService.PushResult third = selectiveService.pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L);
        assertThat(third.pushed()).isTrue();
        assertThat(third.afterSha()).isEqualTo(selRetry.afterSha());
        assertThat(Integer.parseInt(git(repo, "rev-list", "--count", "HEAD"))).isEqualTo(commitsBeforeThird);
        assertThat(git(repo, "rev-list", "--count", selBefore + ".." + third.afterSha())).isEqualTo("1");
    }

    @Test
    void repoPush_networkOrAuthFailure_doesNotTriggerPullRebaseAndReportsChineseReason() throws Exception {
        AtomicBooleanHolder pullCalled = new AtomicBooleanHolder();
        Harness base = newHarness(null);
        BaseRepo b = initBaseRepo(base);

        GitCommandService service = new GitCommandService(
                base.properties(), base.remotePort(), base.flowDoc(), base.historyPort(), new RepoLockManager()) {
            @Override
            protected String runRemoteGit(Path repoPath, OfflineGitRemotePort rp, Long groupId, String... args) {
                if (args.length > 0 && "push".equals(args[0])) {
                    throw new GitRepositoryOperations.GitException("fatal: Authentication failed for remote repository");
                }
                if (args.length > 0 && "pull".equals(args[0])) {
                    pullCalled.value = true;
                }
                return super.runRemoteGit(repoPath, rp, groupId, args);
            }
        };

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () -> service.push(1L, 9L));
        assertThat(ex.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(pullCalled.value).as("认证失败/网络失败不得盲目 pull --rebase").isFalse();
        assertThat(ex.getReason()).isNotBlank().contains("认证").doesNotContain("回滚拉取");
        assertThat(git(b.repo(), "status", "--porcelain")).isBlank();
    }

    @Test
    void selectivePushWhenRemoteAdvancedOnOtherFlow_fastForwardsRemoteAndKeepsRemoteFiles() throws Exception {
        Harness h = newHarness(null);
        BaseRepo b = initBaseRepo(h);
        git(b.repo(), "switch", "-c", "feature/diverged-other");
        git(b.repo(), "push", "-u", "origin", "feature/diverged-other");

        Path otherClone = tempDir.resolve("other-clone");
        git(tempDir, "clone", "--branch", "feature/diverged-other", b.remote().toUri().toString(), otherClone.toString());
        git(otherClone, "config", "user.name", "Other");
        git(otherClone, "config", "user.email", "other@example.com");
        write(otherClone, "scripts/other/o1.sh", "echo other-remote-new\n");
        git(otherClone, "add", "-A");
        git(otherClone, "commit", "-m", "remote updates other script");
        git(otherClone, "push");
        String remoteBefore = git(otherClone, "rev-parse", "HEAD");

        commitAlphaFlow(h, b.repo(), "local-alpha");
        String localBeforePush = git(b.repo(), "rev-parse", "HEAD");

        GitCommandService.PushResult result = h.service().pushCurrentFlow(1L, "_flows/alpha/flow.yaml", 9L);
        assertThat(result.pushed()).isTrue();
        String remoteAfter = remoteBranchSha(b.repo(), "feature/diverged-other");
        assertThat(result.afterSha()).isEqualTo(remoteAfter);
        assertThat(isAncestor(b.repo(), remoteBefore, remoteAfter)).isTrue();
        assertThat(git(b.repo(), "show", remoteAfter + ":scripts/other/o1.sh")).isEqualTo("echo other-remote-new");
        assertThat(git(b.repo(), "show", remoteAfter + ":scripts/alpha/n1.sql")).isEqualTo("select 'local-alpha';");
        String localHeadAfter = git(b.repo(), "rev-parse", "HEAD");
        assertThat(localHeadAfter)
                .as("远端 Z 与本地 X 分叉时不自动移动本地 HEAD（跳过非安全对齐，避免索引/工作区假差异）")
                .isEqualTo(localBeforePush);
        assertThat(Files.readString(b.repo().resolve("scripts/other/o1.sh")))
                .as("推送收尾绝不改写本地工作区字节")
                .isEqualTo("echo other-v1\n");
        assertThat(git(b.repo(), "status", "--porcelain")).isEmpty();
    }

    @Test
    void pushRemoteTimeoutConfig_defaultIs60SecondsAndConfigurable() {
        OfflineProperties defaults = new OfflineProperties();
        assertThat(defaults.getGitRemoteTimeoutSeconds()).isEqualTo(60L);
        defaults.setGitRemoteTimeoutSeconds(45L);
        assertThat(defaults.getGitRemoteTimeoutSeconds()).isEqualTo(45L);
    }

    private static boolean isAncestor(Path repo, String ancestor, String descendant) throws Exception {
        return gitExit(repo, "merge-base", "--is-ancestor", ancestor, descendant) == 0;
    }

    private static int gitExit(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(dir.toString());
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        return p.waitFor();
    }

    private static void write(Path repo, String relative, String content) throws Exception {
        Path file = repo.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static String git(Path repo, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(repo.toString());
        cmd.addAll(List.of(args));
        Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        byte[] bytes = process.getInputStream().readAllBytes();
        int exit = process.waitFor();
        if (exit != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " failed: " + new String(bytes));
        }
        return new String(bytes, StandardCharsets.UTF_8).trim();
    }

    private static final class AtomicBooleanHolder {
        volatile boolean value;
    }
}
