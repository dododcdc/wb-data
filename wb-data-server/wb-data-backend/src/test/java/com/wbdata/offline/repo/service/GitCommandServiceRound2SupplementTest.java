package com.wbdata.offline.repo.service;

import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.test.web.servlet.MockMvc;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.wbdata.offline.repo.service.OfflineGitTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * 第 2 轮验收补正回归测试：P0-1 末刻外部 HEAD 移动无索引/工作区假差异与安全快进不造多余合并提交、
 * P1-4 远端已最新但有未提交改动返回 200 + pushed=true + 中文 warning 不误导、P1-11 ahead 同源判断、
 * P0-2 未传 commitSha 时当前任务自身已提交删除仍在推送范围内（只禁额外删除）。
 *
 * 全部通过真实本地 git 仓库 + 真实本地裸库 + standalone MockMvc 运行；仅调用 533d7f2 已有公开/受保护签名，
 * 可在 533d7f2 原实现上编译并跑出行为断言红灯（先红后绿）。
 */
class GitCommandServiceRound2SupplementTest {

    private static final String X_FLOW = "_flows/alpha/flow.yaml";
    private static final String X_MIRROR = ".wb-data/kestra-flows/alpha.yaml";

    @TempDir
    Path tempDir;

    private int seq = 0;

    @AfterEach
    void tearDown() {
        OfflineBranchContext.clear();
    }

    private record Base(OfflineProperties properties, OfflineGitRemotePort remotePort,
                        OfflineFlowDocumentService flowDoc, OfflinePublishHistoryPort historyPort,
                        Path repo, Path remote, String mainSha) {}

    private Base initBase(String branch) throws Exception {
        int id = ++seq;
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.resolve("repos-" + id).toString());
        properties.setRepoDirPrefix("wb-data-");
        Path remote = tempDir.resolve("remote-" + id + ".git");
        git(tempDir, "init", "--bare", "-b", "main", remote.toString());
        Path repo = properties.resolveRepoPath(1L);
        Files.createDirectories(repo);
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.name", "WB Test");
        git(repo, "config", "user.email", "wb@example.com");

        write(repo, ".kestraignore", "_flows/\nscripts/\n.wb-data/\n");
        write(repo, ".gitignore", "*.log\n");
        write(repo, X_FLOW, "id: alpha\nnamespace: pg-1\ntasks: []\n");
        write(repo, X_MIRROR, "id: alpha\nnamespace: pg-1\ntasks: []\n");
        write(repo, "scripts/alpha/n1.sql", "select 'alpha-base';\n");
        write(repo, "scripts/alpha/common.sql", "select 'common-base';\n");
        write(repo, "scripts/alpha/keep_uncommitted.sql", "select 'keep-uncommitted-base';\n");
        write(repo, "_flows/other/flow.yaml", "id: other\nnamespace: pg-1\ntasks: []\n");
        write(repo, ".wb-data/kestra-flows/other.yaml", "id: other\nnamespace: pg-1\ntasks: []\n");
        write(repo, "scripts/other/o1.sh", "echo other-base\n");
        write(repo, "scripts/other/z_keep.sql", "select 'z-keep-base';\n");
        write(repo, "docs/readme.txt", "readme-base\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "chore: init");
        git(repo, "remote", "add", "origin", remote.toUri().toString());
        git(repo, "push", "-u", "origin", "main");
        git(repo, "fetch", "origin");
        String mainSha = git(repo, "rev-parse", "HEAD");

        if (branch != null) {
            git(repo, "switch", "-c", branch);
            git(repo, "push", "-u", "origin", branch);
        }

        OfflineGitRemotePort remotePort = Mockito.mock(OfflineGitRemotePort.class);
        Mockito.when(remotePort.repositoryExists(1L, "wb-data-1")).thenReturn(true);
        Mockito.when(remotePort.buildDisplayUrl(1L, "wb-data-1")).thenReturn(remote.toUri().toString());
        OfflineFlowDocumentService flowDoc = Mockito.mock(OfflineFlowDocumentService.class);
        Mockito.when(flowDoc.resolveManagedFiles(eq(1L), anyString()))
                .thenAnswer(inv -> List.of(inv.getArgument(1)));
        OfflinePublishHistoryPort historyPort = Mockito.mock(OfflinePublishHistoryPort.class);
        Mockito.when(historyPort.recordPush(Mockito.anyLong(), Mockito.nullable(Long.class), anyString(),
                Mockito.nullable(String.class), anyString())).thenReturn(99L);
        return new Base(properties, remotePort, flowDoc, historyPort, repo, remote, mainSha);
    }

    private static GitCommandService plainService(Base b) {
        GitCommandService service = new GitCommandService(
                b.properties(), b.remotePort(), b.flowDoc(), b.historyPort(), new RepoLockManager());
        service.setApplicationEventPublisher(event -> { });
        return service;
    }

    private static MockMvc mvcOf(Base b, GitCommandService service) {
        return newMockMvc(service, new OfflineRepoStatusService(b.properties()));
    }

    private static boolean isAlphaScope(String path) {
        return path.equals(X_FLOW) || path.equals(X_MIRROR)
                || path.startsWith("_flows/alpha/") || path.startsWith("scripts/alpha/");
    }

    private static void commitAll(Path repo, String message) throws Exception {
        git(repo, "add", "-A");
        git(repo, "commit", "-m", message);
    }

    private static void performExternalCommit(Path repoPath, AtomicReference<String> shaRef,
                                              AtomicReference<String> idxRef) throws Exception {
        write(repoPath, "docs/readme.txt", "external-concurrent-readme\n");
        git(repoPath, "add", "docs/readme.txt");
        git(repoPath, "commit", "-m", "external concurrent commit");
        shaRef.set(git(repoPath, "rev-parse", "HEAD"));
        idxRef.set(git(repoPath, "ls-files", "--stage", "-z"));
        assertThat(git(repoPath, "status", "--porcelain")).as("外部并发提交完成后自身 index/worktree 干净").isEmpty();
    }

    @Test
    void p0_1_plannedTreeChangeNonEmptyConcurrentHeadMoveAtLastMomentLeavesNoFakeDiffOrClobber() throws Exception {
        String branch = "feature/p01-race";
        Base b = initBase(branch);

        // 外部协作者推入远端 Z 文件新提交，使远端 P 与本地 L 在 scripts/other/o1.sh 上计划变动非空（diff L M 非空）
        Path ext = tempDir.resolve("external-clone-" + seq);
        git(tempDir, "clone", "--branch", branch, b.remote().toUri().toString(), ext.toString());
        git(ext, "config", "user.name", "External");
        git(ext, "config", "user.email", "ext@example.com");
        write(ext, "scripts/other/o1.sh", "echo remote-z-advance\n");
        git(ext, "commit", "-am", "remote advances other script");
        git(ext, "push", "origin", branch);
        String remoteBefore = remoteBranchSha(b.remote(), branch);

        // 本地仅提交当前任务 X 变更（本地 HEAD 落后远端 Z 提交）
        write(b.repo(), "scripts/alpha/n1.sql", "select 'x-local-committed';\n");
        commitAll(b.repo(), "feat: local X change");
        String localHeadBefore = git(b.repo(), "rev-parse", "HEAD");
        assertThat(Files.readString(b.repo().resolve("scripts/other/o1.sh"))).isEqualTo("echo other-base\n");

        AtomicBoolean raced = new AtomicBoolean(false);
        AtomicReference<String> externalCommitSha = new AtomicReference<>();
        AtomicReference<String> externalIndexSnapshot = new AtomicReference<>();

        GitCommandService racingService = new GitCommandService(
                b.properties(), b.remotePort(), b.flowDoc(), b.historyPort(), new RepoLockManager()) {
            // 与修复后 GitCommandService 的保护钩子同签名；在 533d7f2 上方法尚未声明时不加 @Override 也可编译
            protected void beforeLocalBranchAlignRefUpdate(Path repoPath, String targetBranch) {
                if (raced.compareAndSet(false, true)) {
                    try {
                        performExternalCommit(repoPath, externalCommitSha, externalIndexSnapshot);
                    } catch (Exception ex) {
                        throw new IllegalStateException(ex);
                    }
                }
            }

            @Override
            protected String runGit(Path repoPath, String... args) {
                // 533d7f2 在 read-tree -m -u 之前做 CAS 前最后检查：在真实 read-tree 执行前的最后时刻插入外部并发提交
                if (args.length >= 3 && "read-tree".equals(args[0])
                        && Arrays.asList(args).contains("-m") && Arrays.asList(args).contains("-u")) {
                    if (raced.compareAndSet(false, true)) {
                        try {
                            performExternalCommit(repoPath, externalCommitSha, externalIndexSnapshot);
                        } catch (Exception ex) {
                            throw new IllegalStateException(ex);
                        }
                    }
                }
                return super.runGit(repoPath, args);
            }
        };
        racingService.setApplicationEventPublisher(event -> { });
        MockMvc mvc = mvcOf(b, racingService);

        HttpResp resp = flowPushHttp(mvc, X_FLOW, null, false);
        require2xx(resp);
        assertThat(resp.data().path("pushed").asBoolean()).isTrue();

        assertThat(raced.get()).as("末刻并发提交钩子必须实际执行").isTrue();
        assertThat(git(b.repo(), "rev-parse", "HEAD"))
                .as("外部并发提交的 HEAD 不得被推送收尾 CAS 覆盖")
                .isEqualTo(externalCommitSha.get());
        assertThat(nulPaths(b.repo(), "diff", "--name-only", "-z", "HEAD"))
                .as("外部并发提交后工作区相对新 HEAD 不得残留推送收尾造成的假差异")
                .isEmpty();
        assertThat(nulPaths(b.repo(), "diff", "--cached", "--name-only", "-z", "HEAD"))
                .as("外部并发提交后真实索引相对新 HEAD 不得残留推送收尾造成的假差异")
                .isEmpty();
        assertThat(git(b.repo(), "ls-files", "--stage", "-z"))
                .as("推送收尾不得改写外部并发提交后的真实索引项")
                .isEqualTo(externalIndexSnapshot.get());
        assertThat(Files.readString(b.repo().resolve("scripts/other/o1.sh")))
                .as("外部并发提交里 o1.sh 的字节不得被失败的对齐覆盖")
                .isEqualTo("echo other-base\n");
        assertThat(Files.readString(b.repo().resolve("docs/readme.txt")))
                .isEqualTo("external-concurrent-readme\n");

        String remoteAfter = remoteBranchSha(b.remote(), branch);
        assertThat(remoteAfter).isEqualTo(resp.data().path("afterSha").asText()).isNotEqualTo(remoteBefore);
        assertThat(nulPaths(b.remote(), "diff", "--name-only", "--no-renames", "-z", remoteBefore, remoteAfter))
                .containsExactly("scripts/alpha/n1.sql");
        assertThat(git(b.remote(), "show", remoteAfter + ":scripts/other/o1.sh")).isEqualTo("echo remote-z-advance");
    }

    private static String invokeAlignForTest(GitCommandService service, Path repoPath, String branch,
                                             String localHeadBefore, String pushedSha) throws Exception {
        var m = GitCommandService.class.getDeclaredMethod(
                "alignLocalBranchSafelyAfterPush", Path.class, Long.class, String.class, String.class, String.class);
        m.setAccessible(true);
        try {
            return (String) m.invoke(service, repoPath, 1L, branch, localHeadBefore, pushedSha);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw new AssertionError("对齐方法抛出未预期异常", e.getCause());
        }
    }

    @Test
    void p0_1_safeFastForwardWithIdenticalTreeAlignsDirectlyWithoutMergeCommitOrWorktreeWrites() throws Exception {
        String branch = "feature/ff-ident-direct";
        Base b = initBase(branch);

        // 本地 L 领先远端（本地 L 提交 X 变更），远端 P 为本地 L 的后代提交（如其他协作者同 tree 标记提交），L 到 P 可纯快进且 tree 相同
        write(b.repo(), "scripts/alpha/n1.sql", "select 'same-tree-x';\n");
        commitAll(b.repo(), "feat: X local commit L");
        String localHeadBefore = git(b.repo(), "rev-parse", "HEAD");
        String treeL = git(b.repo(), "rev-parse", "HEAD^{tree}");
        String pushedSha = git(b.repo(), "commit-tree", treeL, "-p", localHeadBefore, "-m", "chore: marker commit with identical tree");
        git(b.repo(), "push", "origin", pushedSha + ":refs/heads/" + branch);

        String indexBefore = git(b.repo(), "ls-files", "--stage", "-z");
        GitCommandService svc = plainService(b);
        String alignWarning = invokeAlignForTest(svc, b.repo(), branch, localHeadBefore, pushedSha);

        assertThat(git(b.repo(), "rev-parse", "HEAD"))
                .as("纯快进且 tree 相同时应直接 CAS 到 P 本身，不无谓创建双父合并提交")
                .isEqualTo(pushedSha);
        assertThat(git(b.repo(), "show", "-s", "--format=%P", "HEAD").split("\\s+")).hasSize(1);
        assertThat(git(b.repo(), "ls-files", "--stage", "-z")).isEqualTo(indexBefore);
        assertThat(nulPaths(b.repo(), "diff", "--name-only", "-z", "HEAD")).isEmpty();
        assertThat(nulPaths(b.repo(), "diff", "--cached", "--name-only", "-z", "HEAD")).isEmpty();
        assertThat(alignWarning).isNull();
    }

    @Test
    void p0_1_fastForwardWithDifferentTreeNeverTouchesIndexWorktreeOrLeavesFakeDiff() throws Exception {
        String branch = "feature/ff-diff-tree";
        Base b = initBase(branch);

        write(b.repo(), "scripts/alpha/n1.sql", "select 'base-before-ff';\n");
        commitAll(b.repo(), "feat: local commit L");
        String localHeadBefore = git(b.repo(), "rev-parse", "HEAD");
        // 构造 L 的后代 P（纯快进关系成立），但 P tree 比 L 多一个远端文件、改了 Z 脚本，计划变动非空
        write(b.repo(), "scripts/other/o1.sh", "echo target-in-P\n");
        git(b.repo(), "add", "scripts/other/o1.sh");
        String targetTree = git(b.repo(), "write-tree");
        git(b.repo(), "restore", "--staged", "--worktree", "scripts/other/o1.sh");
        String pushedSha = git(b.repo(), "commit-tree", targetTree, "-p", localHeadBefore, "-m", "target commit P with different tree");
        String indexBefore = git(b.repo(), "ls-files", "--stage", "-z");

        GitCommandService svc = plainService(b);
        String alignWarning = invokeAlignForTest(svc, b.repo(), branch, localHeadBefore, pushedSha);

        // 若无法在不改 index/worktree 的前提下原子安全对齐，则跳过本地移动只给 warning，绝不留索引/工作区假差异
        assertThat(git(b.repo(), "rev-parse", "HEAD"))
                .as("不在对齐中跑 read-tree 改写工作区，未证明原子安全时不移动本地 HEAD")
                .isEqualTo(localHeadBefore);
        assertThat(git(b.repo(), "ls-files", "--stage", "-z")).isEqualTo(indexBefore);
        assertThat(Files.readString(b.repo().resolve("scripts/other/o1.sh"))).isEqualTo("echo other-base\n");
        assertThat(nulPaths(b.repo(), "diff", "--name-only", "-z", "HEAD")).isEmpty();
        assertThat(nulPaths(b.repo(), "diff", "--cached", "--name-only", "-z", "HEAD")).isEmpty();
        assertThat(alignWarning).as("跳过对齐时必须给出中文 warning 说明").isNotNull().isNotBlank();
    }

    @Test
    void p0_1_divergentLocalZHistorySkipsLocalRewriteKeepingHeadIndexAndWorktreeBytesUntouched() throws Exception {
        String branch = "feature/nonff";
        Base b = initBase(branch);

        write(b.repo(), "scripts/other/o1.sh", "echo z-local-unpushed\n");
        commitAll(b.repo(), "feat: Z local unpushed");
        write(b.repo(), "scripts/alpha/n1.sql", "select 'x-local-unpushed';\n");
        commitAll(b.repo(), "feat: X local unpushed");
        write(b.repo(), "untracked-local.txt", "keep-untracked-bytes\n");
        String localHeadBefore = git(b.repo(), "rev-parse", "HEAD");
        String indexBefore = git(b.repo(), "ls-files", "--stage", "-z");
        String beforeRemote = remoteBranchSha(b.remote(), branch);

        MockMvc mvc = mvcOf(b, plainService(b));
        HttpResp resp = flowPushHttp(mvc, X_FLOW, null, false);

        require2xx(resp);
        assertThat(resp.data().path("pushed").asBoolean()).isTrue();
        assertThat(git(b.repo(), "rev-parse", "HEAD"))
                .as("本地有未推 Z 分叉历史时绝不移动本地 HEAD 或造对齐合并提交")
                .isEqualTo(localHeadBefore);
        assertThat(git(b.repo(), "ls-files", "--stage", "-z")).isEqualTo(indexBefore);
        assertThat(Files.readString(b.repo().resolve("scripts/other/o1.sh"))).isEqualTo("echo z-local-unpushed\n");
        assertThat(Files.readString(b.repo().resolve("untracked-local.txt"))).isEqualTo("keep-untracked-bytes\n");

        String remoteAfter = remoteBranchSha(b.remote(), branch);
        assertThat(resp.data().path("afterSha").asText()).isEqualTo(remoteAfter).isNotEqualTo(beforeRemote);
        assertThat(nulPaths(b.remote(), "diff", "--name-only", "--no-renames", "-z", beforeRemote, remoteAfter))
                .containsExactly("scripts/alpha/n1.sql");
        assertThat(git(b.remote(), "show", remoteAfter + ":scripts/other/o1.sh")).isEqualTo("echo other-base");
        assertThat(plainService(b).hasUnpushedFlowChanges(1L, X_FLOW)).isFalse();
    }

    @Test
    void p0_1_remoteFileVsLocalUntrackedChildAndRemoteDirVsLocalUntrackedFileConflictsUntouched() throws Exception {
        String branch = "feature/ancestor-conflict";
        Base b = initBase(branch);

        // 预置 Z 资产：远端为文件 scripts/z_conf/conflict_node，以及远端为目录的 scripts/z_conflict_dir/inner.sql
        write(b.repo(), "scripts/z_conf/conflict_node", "remote-file-at-conflict-node\n");
        write(b.repo(), "scripts/z_conflict_dir/inner.sql", "select 'remote-inner';\n");
        commitAll(b.repo(), "chore: add Z conflict fixtures");
        git(b.repo(), "push", "origin", "HEAD:refs/heads/" + branch);
        String beforeRemote = remoteBranchSha(b.remote(), branch);

        // 本地 Z 提交把文件 conflict_node 改为目录，并删除远端目录 z_conflict_dir
        git(b.repo(), "rm", "-q", "scripts/z_conf/conflict_node", "scripts/z_conflict_dir/inner.sql");
        write(b.repo(), "scripts/z_conf/conflict_node/local_tracked.sql", "select 'local-tracked-child';\n");
        commitAll(b.repo(), "chore: Z local turn file into dir and remove remote dir");
        // 在远端 P 将保留为文件的 conflict_node 目录下放入未跟踪子文件；在远端 P 为目录的 z_conflict_dir 路径放未跟踪普通文件
        write(b.repo(), "scripts/z_conf/conflict_node/untracked_child_keep.txt", "untracked-child-exact\n");
        write(b.repo(), "scripts/z_conflict_dir", "untracked-file-at-remote-dir-path\n");

        write(b.repo(), "scripts/alpha/n1.sql", "select 'alpha-push-only';\n");
        // 只提交 X 文件，保持上述未跟踪冲突项未跟踪
        git(b.repo(), "add", "scripts/alpha/n1.sql");
        git(b.repo(), "commit", "-m", "feat: X commit only");
        String headBeforePush = git(b.repo(), "rev-parse", "HEAD");
        String idxBeforePush = git(b.repo(), "ls-files", "--stage", "-z");

        MockMvc mvc = mvcOf(b, plainService(b));
        HttpResp resp = flowPushHttp(mvc, X_FLOW, null, false);

        require2xx(resp);
        assertThat(resp.data().path("pushed").asBoolean()).isTrue();
        assertThat(git(b.repo(), "rev-parse", "HEAD")).isEqualTo(headBeforePush);
        assertThat(git(b.repo(), "ls-files", "--stage", "-z")).isEqualTo(idxBeforePush);
        assertThat(Files.readString(b.repo().resolve("scripts/z_conflict_dir")))
                .isEqualTo("untracked-file-at-remote-dir-path\n");
        assertThat(Files.readString(b.repo().resolve("scripts/z_conf/conflict_node/untracked_child_keep.txt")))
                .isEqualTo("untracked-child-exact\n");
        assertThat(Files.readString(b.repo().resolve("scripts/z_conf/conflict_node/local_tracked.sql")))
                .isEqualTo("select 'local-tracked-child';\n");

        String remoteAfter = remoteBranchSha(b.remote(), branch);
        assertThat(nulPaths(b.remote(), "diff", "--name-only", "--no-renames", "-z", beforeRemote, remoteAfter))
                .containsExactly("scripts/alpha/n1.sql");
        assertThat(git(b.remote(), "cat-file", "-t", remoteAfter + ":scripts/z_conf/conflict_node")).isEqualTo("blob");
        assertThat(git(b.remote(), "cat-file", "-t", remoteAfter + ":scripts/z_conflict_dir/inner.sql")).isEqualTo("blob");
    }

    @Test
    void p1_4_remoteAlreadyLatestWithDirtyWorktreeAndUncommittedDeletionReturns200LatestWithWarningNot400() throws Exception {
        for (boolean includeFlag : new boolean[]{false, true}) {
            String branch = "feature/dirty-latest-" + includeFlag;
            Base b = initBase(branch);
            MockMvc mvc = mvcOf(b, plainService(b));
            String remoteBefore = remoteBranchSha(b.remote(), branch);
            String localHeadBefore = git(b.repo(), "rev-parse", "HEAD");
            String commitCountBefore = git(b.repo(), "rev-list", "--count", "HEAD");
            String indexBefore = git(b.repo(), "ls-files", "--stage", "-z");

            // 当前任务只有未提交脏修改 + 未提交删除，无任何未推的已提交差异
            write(b.repo(), "scripts/alpha/n1.sql", "select 'uncommitted-dirty';\n");
            Files.delete(b.repo().resolve("scripts/alpha/common.sql"));

            HttpResp st = getJson(mvc, "/api/v1/groups/1/offline/repo/commit/flow/status?path=" + X_FLOW);
            require2xx(st);
            assertThat(st.data().path("ahead").asBoolean()).as("未提交改动不构成已提交 ahead").isFalse();
            assertThat(st.data().path("dirty").asBoolean()).isTrue();

            HttpResp resp = flowPushHttp(mvc, X_FLOW, null, includeFlag);

            require2xx(resp);
            assertThat(resp.data().path("success").asBoolean()).isTrue();
            assertThat(resp.data().path("pushed").asBoolean()).isTrue();
            assertThat(resp.data().path("afterSha").asText()).isEqualTo(remoteBefore);
            assertThat(resp.data().path("message").asText()).contains("已是最新");
            assertThat(resp.data().path("warning").isTextual() && !resp.data().path("warning").asText().isBlank())
                    .as("warning 应说明未提交项未推: %s", resp.rawBody()).isTrue();
            assertThat(resp.data().path("warning").asText()).contains("未提交");

            assertThat(git(b.repo(), "rev-parse", "HEAD")).isEqualTo(localHeadBefore);
            assertThat(git(b.repo(), "rev-list", "--count", "HEAD")).isEqualTo(commitCountBefore);
            assertThat(git(b.repo(), "ls-files", "--stage", "-z")).isEqualTo(indexBefore);
            assertThat(Files.readString(b.repo().resolve("scripts/alpha/n1.sql"))).isEqualTo("select 'uncommitted-dirty';\n");
            assertThat(Files.exists(b.repo().resolve("scripts/alpha/common.sql")))
                    .as("未提交删除保持原样，不被恢复也不被推上远端").isFalse();
            assertThat(git(b.remote(), "show", remoteBefore + ":scripts/alpha/n1.sql")).isEqualTo("select 'alpha-base';");
            assertThat(nulPaths(b.remote(), "ls-tree", "-r", "--name-only", "-z", remoteBefore))
                    .contains("scripts/alpha/common.sql");
        }
    }

    @Test
    void p1_11_committedAheadDirtyAheadAndPushShareSameCommittedScopeJudgement() throws Exception {
        String branch = "feature/ahead-shared";
        Base b = initBase(branch);
        GitCommandService svc = plainService(b);
        MockMvc mvc = mvcOf(b, svc);

        // 只有未提交脏改动：dirty=true, ahead=false
        write(b.repo(), "scripts/alpha/n1.sql", "select 'dirty-1';\n");
        assertThat(svc.hasFlowChanges(1L, X_FLOW)).isTrue();
        assertThat(svc.hasUnpushedFlowChanges(1L, X_FLOW)).isFalse();

        // 提交 X 后：ahead=true（dirty 也保持 true）
        git(b.repo(), "add", "scripts/alpha/n1.sql");
        git(b.repo(), "commit", "-m", "feat: commit x ahead");
        assertThat(svc.hasUnpushedFlowChanges(1L, X_FLOW)).isTrue();
        write(b.repo(), "scripts/alpha/n1.sql", "select 'dirty-on-top';\n");
        assertThat(svc.hasUnpushedFlowChanges(1L, X_FLOW)).isTrue();

        // 推已提交改动：远端只拿到已提交内容，本地脏字节不动，推后 ahead=false、dirty=true
        HttpResp p1 = flowPushHttp(mvc, X_FLOW, null, false);
        require2xx(p1);
        String remoteAfter = remoteBranchSha(b.remote(), branch);
        assertThat(git(b.remote(), "show", remoteAfter + ":scripts/alpha/n1.sql")).isEqualTo("select 'dirty-1';");
        assertThat(Files.readString(b.repo().resolve("scripts/alpha/n1.sql"))).isEqualTo("select 'dirty-on-top';\n");
        assertThat(svc.hasUnpushedFlowChanges(1L, X_FLOW)).isFalse();
        assertThat(svc.hasFlowChanges(1L, X_FLOW)).isTrue();

        // 已提交部分已到远端、只剩本地脏修改时再次 push/flow：同源判断 ahead=false 且接口返回 200 已是最新而非 400
        HttpResp p2 = flowPushHttp(mvc, X_FLOW, null, false);
        require2xx(p2);
        assertThat(p2.data().path("pushed").asBoolean()).isTrue();
        assertThat(p2.data().path("afterSha").asText()).isEqualTo(remoteAfter);
        assertThat(Files.readString(b.repo().resolve("scripts/alpha/n1.sql"))).isEqualTo("select 'dirty-on-top';\n");
        assertThat(svc.hasUnpushedFlowChanges(1L, X_FLOW)).isFalse();
    }

    @Test
    void p0_2_withoutCommitShaOwnCommittedDeletionsStillPushedWhileExtraDeletionsExcluded() throws Exception {
        for (boolean includeFlag : new boolean[]{false, true}) {
            String branch = "feature/own-del-" + includeFlag;
            Base b = initBase(branch);
            MockMvc mvc = mvcOf(b, plainService(b));

            // Z 的已提交删除（其他任务，不能推）
            git(b.repo(), "rm", "-q", "scripts/other/z_keep.sql");
            git(b.repo(), "commit", "-m", "chore: Z committed deletion");

            // 当前任务 X 自身的已提交删除 common.sql（未传 commitSha 也属当前任务范围）
            git(b.repo(), "rm", "-q", "scripts/alpha/common.sql");
            write(b.repo(), "scripts/alpha/n1.sql", "select 'x-with-own-delete';\n");
            commitAll(b.repo(), "feat: X own committed deletion");
            // 当前任务 X 的未提交删除 keep_uncommitted.sql（未提交，只提示不偷推）
            Files.delete(b.repo().resolve("scripts/alpha/keep_uncommitted.sql"));

            HttpResp resp = flowPushHttp(mvc, X_FLOW, null, includeFlag);
            require2xx(resp);
            assertThat(resp.data().path("pushed").asBoolean()).isTrue();

            String remoteAfter = remoteBranchSha(b.remote(), branch);
            List<String> remoteFiles = nulPaths(b.remote(), "ls-tree", "-r", "--name-only", "-z", remoteAfter);
            assertThat(remoteFiles).as("当前任务自身已提交删除在无 commitSha 时仍在范围").doesNotContain("scripts/alpha/common.sql");
            assertThat(remoteFiles).as("其他任务 Z 的已提交删除不在范围绝不偷推").contains("scripts/other/z_keep.sql");
            assertThat(remoteFiles).as("未提交删除绝不偷推").contains("scripts/alpha/keep_uncommitted.sql");
            assertThat(git(b.remote(), "show", remoteAfter + ":scripts/alpha/n1.sql")).isEqualTo("select 'x-with-own-delete';");
            assertThat(resp.data().path("warning").asText("")).contains("未提交删除");
        }
    }
}
