package com.wbdata.offline.repo.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.wbdata.offline.repo.service.OfflineGitTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * 包 A 第 1 轮审查返工：P0-1~3、P1-4/5/9/11、P2 真实 git + 本地裸库 + MockMvc 回归测试。
 * 测试仅调用 b91c51a 已有的 Java 签名，新契约字段通过 JSON / HTTP 响应断言，保证可先在 b91c51a 跑出行为红灯。
 */
class GitCommandServiceP0ScopeAndSafetyTest {

    private static final String X_FLOW = "_flows/alpha/flow.yaml";
    private static final List<String> X_PREFIXES = List.of("_flows/alpha", "scripts/alpha");
    private static final String X_MIRROR = ".wb-data/kestra-flows/alpha.yaml";

    @TempDir
    Path tempDir;

    private int worldSeq = 0;

    @AfterEach
    void tearDown() {
        OfflineBranchContext.clear();
    }

    private record World(OfflineProperties properties,
                         OfflineGitRemotePort remotePort,
                         OfflineFlowDocumentService flowDoc,
                         OfflinePublishHistoryPort historyPort,
                         GitCommandService service,
                         MockMvc mvc,
                         Path repo,
                         Path remote,
                         String mainSha) {}

    private World newWorld(String branch) throws Exception {
        return newWorld(branch, null);
    }

    private World newWorld(String branch, GitCommandService customService) throws Exception {
        int seq = ++worldSeq;
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.resolve("repos-" + seq).toString());
        properties.setRepoDirPrefix("wb-data-");
        Path remote = tempDir.resolve("remote-" + seq + ".git");
        git(tempDir, "init", "--bare", "-b", "main", remote.toString());
        Path repo = properties.resolveRepoPath(1L);
        Files.createDirectories(repo);
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.name", "WB Test");
        git(repo, "config", "user.email", "wb@example.com");

        write(repo, ".kestraignore", "_flows/\nscripts/\n.wb-data/\n");
        write(repo, ".gitignore", "*.log\nbuild/\n");
        write(repo, "_flows/.gitkeep", "");
        write(repo, "scripts/.gitkeep", "");
        write(repo, X_FLOW, "id: alpha\nnamespace: pg-1\ntasks: []\n");
        write(repo, X_MIRROR, "id: alpha\nnamespace: pg-1\ntasks: []\n");
        write(repo, "scripts/alpha/n1.sql", "select 'alpha-base';\n");
        write(repo, "scripts/alpha/common.sql", "select 'common-base';\n");
        write(repo, "transfers/alpha/ta.transfer.json", "{\"flowPath\":\"_flows/alpha/flow.yaml\"}\n");
        write(repo, "_flows/other/flow.yaml", "id: other\nnamespace: pg-1\ntasks: []\n");
        write(repo, ".wb-data/kestra-flows/other.yaml", "id: other\nnamespace: pg-1\ntasks: []\n");
        write(repo, "scripts/other/o1.sh", "echo other-base\n");
        write(repo, "scripts/other/del.sql", "select 'z-del';\n");
        write(repo, "scripts/other/md.sql", "select 'md-base';\n");
        write(repo, "scripts/other/staged_del.sql", "select 'staged-del-base';\n");
        write(repo, "scripts/other/rename_me.sh", "echo rename-base\n");
        write(repo, "transfers/other/t1.transfer.json", "{\"flowPath\":\"_flows/other/flow.yaml\"}\n");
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
        Mockito.when(historyPort.recordPushWithFlows(Mockito.anyLong(), Mockito.nullable(Long.class), anyString(),
                Mockito.nullable(String.class), anyString(), anyMap())).thenCallRealMethod();
        Mockito.when(historyPort.resolvePostPushSync(Mockito.anyLong(), anyString(),
                Mockito.nullable(Long.class), Mockito.anyBoolean(), Mockito.nullable(String.class)))
                .thenReturn(new OfflinePublishHistoryPort.PushSyncStatus(false, false, null));

        GitCommandService service = customService != null
                ? customService
                : new GitCommandService(properties, remotePort, flowDoc, historyPort, new RepoLockManager());
        MockMvc mvc = newMockMvc(service, new OfflineRepoStatusService(properties));
        return new World(properties, remotePort, flowDoc, historyPort, service, mvc, repo, remote, mainSha);
    }

    private static void commitXChange(World w, String tag) throws Exception {
        write(w.repo(), "scripts/alpha/n1.sql", "select '" + tag + "';\n");
        git(w.repo(), "add", "-A", "--", "scripts/alpha/n1.sql", X_FLOW);
        git(w.repo(), "commit", "-m", "feat: alpha " + tag);
    }

    private static Set<String> pathsInXScope(String path) {
        if (path.equals(X_MIRROR) || path.equals("transfers/alpha/ta.transfer.json")) {
            return Set.of(path);
        }
        for (String prefix : X_PREFIXES) {
            if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                return Set.of(path);
            }
        }
        return Set.of();
    }

    private static boolean isXScopePath(String path) {
        return !pathsInXScope(path).isEmpty();
    }

    private static List<String> jsonStrings(JsonNode node) {
        List<String> list = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(n -> list.add(n.asText()));
        }
        return list;
    }

    @Test
    void p0_1_pushSuccessNeverOverwritesDirtyStagedUntrackedOrIgnoredFilesAndDoesNotRewriteBranchWithOtherHistory() throws Exception {
        World w = newWorld("feature/p01");
        // 本地未推的其他任务 Z 提交
        write(w.repo(), "scripts/other/o1.sh", "echo other-z-committed-local\n");
        git(w.repo(), "add", "scripts/other/o1.sh");
        git(w.repo(), "commit", "-m", "feat: Z local unpushed");
        String zCommit = git(w.repo(), "rev-parse", "HEAD");
        commitXChange(w, "x-committed-v2");
        String localHeadBefore = git(w.repo(), "rev-parse", "HEAD");

        // 脏工作区：X 未暂存修改、Z 暂存+未暂存混合、未跟踪文件、被忽略文件
        write(w.repo(), "scripts/alpha/n1.sql", "select 'user-dirty-uncommitted';\n");
        write(w.repo(), "scripts/other/staged_keep.txt", "index-staged-v1\n");
        git(w.repo(), "add", "scripts/other/staged_keep.txt");
        write(w.repo(), "scripts/other/staged_keep.txt", "worktree-after-stage-v2\n");
        write(w.repo(), "scripts/other/untracked_keep.txt", "untracked-exact-bytes\n");
        write(w.repo(), "scripts/other/keep.log", "ignored-exact-bytes\n");

        String indexBefore = git(w.repo(), "ls-files", "--stage", "-z");
        String cachedDiffBefore = git(w.repo(), "diff", "--cached", "--binary");

        HttpResp resp = flowPushHttp(w.mvc(), X_FLOW, null, null);

        require2xx(resp);
        assertThat(resp.data().path("pushed").asBoolean()).isTrue();
        assertThat(OfflineGitTestSupport.isAncestor(w.repo(), localHeadBefore, git(w.repo(), "rev-parse", "HEAD")))
                .as("本地含 Z 未推历史时原本地 HEAD 提交链必须完整保留为本地分支祖先，不得被派生 P 覆盖丢弃")
                .isTrue();
        assertThat(OfflineGitTestSupport.isAncestor(w.repo(), zCommit, git(w.repo(), "rev-parse", "HEAD"))).isTrue();
        assertThat(git(w.repo(), "ls-files", "--stage", "-z")).isEqualTo(indexBefore);
        assertThat(git(w.repo(), "diff", "--cached", "--binary")).isEqualTo(cachedDiffBefore);
        assertThat(Files.readString(w.repo().resolve("scripts/alpha/n1.sql"))).isEqualTo("select 'user-dirty-uncommitted';\n");
        assertThat(Files.readString(w.repo().resolve("scripts/other/staged_keep.txt"))).isEqualTo("worktree-after-stage-v2\n");
        assertThat(Files.readString(w.repo().resolve("scripts/other/untracked_keep.txt"))).isEqualTo("untracked-exact-bytes\n");
        assertThat(Files.readString(w.repo().resolve("scripts/other/keep.log"))).isEqualTo("ignored-exact-bytes\n");

        String remoteSha = remoteBranchSha(w.remote(), "feature/p01");
        assertThat(resp.data().path("afterSha").asText()).isEqualTo(remoteSha);
        assertThat(git(w.repo(), "show", remoteSha + ":scripts/alpha/n1.sql")).isEqualTo("select 'x-committed-v2';");
        assertThat(git(w.repo(), "show", remoteSha + ":scripts/other/o1.sh")).isEqualTo("echo other-base");
        assertThat(resp.data().path("warning").asText("")).isNotBlank();
        assertThat(w.service().hasUnpushedFlowChanges(1L, X_FLOW)).isFalse();
        assertThat(w.service().hasUnpushedFlowChanges(1L, "_flows/other/flow.yaml")).isTrue();
    }

    @Test
    void p0_2_pushWithoutCommitShaNeverPushesCommittedOtherTaskDeletionsOrOtherEdits() throws Exception {
        for (Boolean includeFlag : Arrays.asList((Boolean) null, Boolean.TRUE)) {
            String branch = "feature/no-sha-" + (includeFlag == null ? "omit" : "true");
            World w = newWorld(branch);
            List<String> zFiles = List.of(
                    "_flows/other/flow.yaml", ".wb-data/kestra-flows/other.yaml",
                    "scripts/other/o1.sh", "transfers/other/t1.transfer.json", "scripts/other/del.sql");
            List<String> committedZDelete = List.of(
                    "_flows/other/flow.yaml", ".wb-data/kestra-flows/other.yaml",
                    "scripts/other/o1.sh", "transfers/other/t1.transfer.json");
            for (String p : committedZDelete) {
                Files.delete(w.repo().resolve(p));
            }
            git(w.repo(), "add", "-A", "--", "scripts/other", "_flows/other", ".wb-data/kestra-flows/other.yaml", "transfers/other");
            git(w.repo(), "commit", "-m", "chore: Z deletion not confirmed for push");
            // 另留一个未提交工作树删除 scripts/other/del.sql，验证未提交删除也只给 warning 不偷推
            Files.delete(w.repo().resolve("scripts/other/del.sql"));
            commitXChange(w, "alpha-v2");

            HttpResp resp = flowPushHttp(w.mvc(), X_FLOW, null, includeFlag);

            require2xx(resp);
            assertThat(resp.data().path("pushed").asBoolean()).isTrue();
            String remoteSha = remoteBranchSha(w.remote(), branch);
            String remoteTree = git(w.repo(), "ls-tree", "-r", "--name-only", remoteSha);
            for (String p : zFiles) {
                assertThat(remoteTree).as("未传 commitSha 时其他任务 Z 的本地历史删除绝不能被推上远端: %s", p).contains(p);
            }
            assertThat(git(w.repo(), "show", remoteSha + ":docs/readme.txt")).isEqualTo("readme-base");
            assertThat(git(w.repo(), "show", remoteSha + ":scripts/alpha/n1.sql")).isEqualTo("select 'alpha-v2';");
            assertThat(resp.data().path("warning").asText("")).contains("删除");
        }
    }

    @Test
    void p0_2_pushWithCommitShaTakesOnlyNonRenameDeletionPathsFromThatCommitAndNeverMixedModifications() throws Exception {
        World w = newWorld("feature/commit-sha-del");
        // C1：混合提交——其他任务 M 修改 + 纯删除 + 其他任务改名（rename 含旧 D 与新 A）
        write(w.repo(), "scripts/other/rename_me.sh", "echo rename-base\n");
        Files.delete(w.repo().resolve("scripts/other/del.sql"));
        write(w.repo(), "scripts/other/rename_me.sh.bak", "temp\n");
        Files.delete(w.repo().resolve("scripts/other/rename_me.sh.bak"));
        git(w.repo(), "mv", "scripts/other/rename_me.sh", "scripts/other/renamed_new.sh");
        write(w.repo(), "scripts/other/o1.sh", "echo other-m-modified-in-c1\n");
        git(w.repo(), "add", "-A", "--", "scripts/other");
        git(w.repo(), "commit", "-m", "mixed: M o1, D del.sql, rename rename_me");
        String c1 = git(w.repo(), "rev-parse", "HEAD");

        // C2：当前任务后续提交
        commitXChange(w, "alpha-after-c1");
        String headBefore = git(w.repo(), "rev-parse", "HEAD");

        HttpResp resp = flowPushHttp(w.mvc(), X_FLOW, c1, true);

        require2xx(resp);
        assertThat(resp.data().path("pushed").asBoolean()).isTrue();
        String remoteSha = remoteBranchSha(w.remote(), "feature/commit-sha-del");
        assertThat(resp.data().path("afterSha").asText()).isEqualTo(remoteSha);

        Set<String> diffPaths = new HashSet<>(nulPaths(w.repo(), "diff", "--name-only", "--no-renames", "-z",
                w.mainSha(), remoteSha));
        assertThat(diffPaths).contains("scripts/other/del.sql").contains("scripts/alpha/n1.sql");
        assertThat(diffPaths)
                .as("只取指定 commitSha 中确认的非改名删除路径；M 修改与改名（含新路径的非删除变更）绝不整提交推走")
                .doesNotContain("scripts/other/o1.sh", "scripts/other/rename_me.sh", "scripts/other/renamed_new.sh");
        assertThat(git(w.repo(), "show", remoteSha + ":scripts/other/o1.sh")).isEqualTo("echo other-base");
        assertThat(git(w.repo(), "show", remoteSha + ":scripts/other/rename_me.sh")).isEqualTo("echo rename-base");
        assertThat(git(w.repo(), "ls-tree", remoteSha, "--", "scripts/other/renamed_new.sh")).isBlank();
        String localHeadAfter = git(w.repo(), "rev-parse", "HEAD");
        assertThat(OfflineGitTestSupport.isAncestor(w.repo(), headBefore, localHeadAfter))
                .as("本地原提交 headBefore 必须仍在本地分支历史中").isTrue();
        assertThat(git(w.repo(), "show", "HEAD:scripts/other/o1.sh")).isEqualTo("echo other-m-modified-in-c1");

        // 非法/不存在的 commitSha：拒绝推送且不改变远端 SHA
        HttpResp bad = flowPushHttp(w.mvc(), X_FLOW, "1".repeat(40), true);
        assertThat(bad.is2xx()).as("不存在的 commitSha 不得当空集合静默处理: %s", bad.rawBody()).isFalse();
        assertThat(remoteBranchSha(w.remote(), "feature/commit-sha-del")).isEqualTo(remoteSha);
    }

    @Test
    void p0_2_machineSelfCheckAbortsBeforeGitPushWhenDerivedTreeContainsOutOfScopePath() throws Exception {
        AtomicBoolean inject = new AtomicBoolean(true);
        OfflineProperties probe = new OfflineProperties();
        // 先准备 world，再用子类覆盖 write-tree 往派生临时索引塞入一个 Z 新文件
        World base = newWorld("feature/self-check");
        GitCommandService sneaky = new GitCommandService(
                base.properties(), base.remotePort(), base.flowDoc(), base.historyPort(), new RepoLockManager()) {
            @Override
            protected String runGitWithEnv(Path repoPath, Map<String, String> env, String... args) {
                if (inject.get() && env.containsKey("GIT_INDEX_FILE")
                        && args.length > 0 && "write-tree".equals(args[args.length - 1])) {
                    inject.set(false);
                    try {
                        String blob;
                        Path objFile = Files.createTempFile("wb-z-blob-a-", ".txt");
                        Files.writeString(objFile, "injected-z-content\n");
                        blob = git(repoPath, "hash-object", "-w", objFile.toString());
                        Files.deleteIfExists(objFile);
                        super.runGitWithEnv(repoPath, env, "update-index", "--add", "--cacheinfo",
                                "100644," + blob + ",scripts/other/injected_z_from_tree.txt");
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
                return super.runGitWithEnv(repoPath, env, args);
            }
        };
        World w = new World(base.properties(), base.remotePort(), base.flowDoc(), base.historyPort(),
                sneaky, newMockMvc(sneaky, new OfflineRepoStatusService(base.properties())),
                base.repo(), base.remote(), base.mainSha());
        // 先放一个本地未推 Z 提交使直推条件不成立，强制走派生 write-tree 路径（b91c51a 与修复后均命中注入点）
        write(w.repo(), "scripts/other/o1.sh", "echo force-derived-path\n");
        git(w.repo(), "add", "scripts/other/o1.sh");
        git(w.repo(), "commit", "-m", "z local commit forces derived push");
        commitXChange(w, "alpha-self-check");
        String remoteBefore = remoteBranchSha(w.remote(), "feature/self-check");

        HttpResp resp = flowPushHttp(w.mvc(), X_FLOW, null, false);

        assertThat(inject.get()).as("自检拦截测试必须确实命中派生 write-tree 注入点").isFalse();
        assertThat(resp.is2xx()).as("派生 tree 混入当前任务与确认删除之外的路径时必须在 push 前中止: %s", resp.rawBody()).isFalse();
        assertThat(remoteBranchSha(w.remote(), "feature/self-check")).isEqualTo(remoteBefore);
        assertThat(git(w.repo(), "ls-tree", remoteBefore, "--", "scripts/other/injected_z_from_tree.txt")).isBlank();
        assertThat(resp.message()).isNotBlank().doesNotStartWith("{");
    }

    @Test
    void p0_3_commitFlowSkipsMDAndStagedAddDeletedMixedPathsPreservesRealIndexAndCommitsPureDeletions() throws Exception {
        World w = newWorld("feature/p03");
        // MD：已暂存修改，工作区后删
        write(w.repo(), "scripts/other/md.sql", "select 'user-staged-new-content';\n");
        git(w.repo(), "add", "scripts/other/md.sql");
        Files.delete(w.repo().resolve("scripts/other/md.sql"));
        // D.：纯已暂存删除（允许随 includePendingDeletions=true 提交）
        git(w.repo(), "rm", "-q", "scripts/other/staged_del.sql");
        // 纯工作区 .D 删除
        Files.delete(w.repo().resolve("scripts/other/del.sql"));
        // 当前任务修改
        write(w.repo(), "scripts/alpha/n1.sql", "select 'alpha-current-change';\n");

        HttpResp commit = flowCommitHttp(w.mvc(), X_FLOW, "chore: safe commit", true);

        require2xx(commit);
        JsonNode data = commit.data();
        String commitSha = data.path("commitSha").isTextual() ? data.path("commitSha").asText() : null;
        assertNotNull(commitSha, "commit/flow 响应必须包含非空 commitSha，实际 body=" + commit.rawBody());
        assertThat(commitSha).matches("[0-9a-f]{40}");

        List<String> committed = jsonStrings(data.path("committedFiles"));
        Set<String> actualCommitDiff = new TreeSet<>(nulPaths(w.repo(),
                "diff", "--name-only", "--no-renames", "-z", commitSha + "^", commitSha));
        assertThat(new TreeSet<>(committed))
                .as("committedFiles 必须等于本次提交实际 diff（--no-renames）路径集合")
                .isEqualTo(actualCommitDiff);
        assertThat(committed).contains("scripts/alpha/n1.sql", "scripts/other/del.sql", "scripts/other/staged_del.sql")
                .doesNotContain("scripts/other/md.sql");

        assertThat(git(w.repo(), "show", ":scripts/other/md.sql")).isEqualTo("select 'user-staged-new-content';");
        assertThat(Files.notExists(w.repo().resolve("scripts/other/md.sql"))).isTrue();
        List<String> pending = jsonStrings(data.path("pendingDeletions"));
        assertThat(pending).contains("scripts/other/md.sql");
        assertThat(git(w.repo(), "rev-parse", "HEAD")).isEqualTo(commitSha);
    }

    @Test
    void p2_commitFlowMessageHasNoExtraSpaceAndNoopCommitReturnsNullCommitSha() throws Exception {
        World w = newWorld("feature/p2-msg");
        commitXChange(w, "noop");
        // 已提交无改动 → 不新建提交，commitSha 为 null，committedFiles 为 []
        HttpResp noop = flowCommitHttp(w.mvc(), X_FLOW, "noop", false);
        require2xx(noop);
        assertThat(noop.data().path("commitSha").isNull() || noop.data().path("commitSha").asText().isEmpty()).isTrue();
        assertThat(jsonStrings(noop.data().path("committedFiles"))).isEmpty();

        write(w.repo(), "scripts/alpha/n1.sql", "select 'changed-once';\n");
        HttpResp committed = flowCommitHttp(w.mvc(), X_FLOW, "feat: x", false);
        require2xx(committed);
        assertThat(committed.data().path("message").asText()).isEqualTo("当前任务版本提交成功");
    }

    @Test
    void p1_4_pushWhenRemoteAlreadyLatestDoesNotRewriteLocalBranchHistoryOrPushOtherTaskY() throws Exception {
        World w = newWorld("feature/already-latest");
        // 远端分支通过另一克隆推进非 X 文件（使 beforeSha 不是本地 HEAD 祖先），当前任务 X 在远端已是最新
        Path otherClone = tempDir.resolve("other-clone-for-p14");
        git(tempDir, "clone", "--branch", "feature/already-latest", w.remote().toUri().toString(), otherClone.toString());
        git(otherClone, "config", "user.name", "Remote");
        git(otherClone, "config", "user.email", "remote@example.com");
        write(otherClone, "docs/remote-other.txt", "remote other change\n");
        git(otherClone, "add", "docs/remote-other.txt");
        git(otherClone, "commit", "-m", "remote advances non-flow doc");
        git(otherClone, "push", "origin", "feature/already-latest");
        String remoteBefore = git(otherClone, "rev-parse", "HEAD");

        write(w.repo(), "scripts/other/local_only_z.txt", "local other unpushed\n");
        git(w.repo(), "add", "scripts/other/local_only_z.txt");
        git(w.repo(), "commit", "-m", "local other task commit diverging from remote");
        String localHeadBefore = git(w.repo(), "rev-parse", "HEAD");

        HttpResp resp = flowPushHttp(w.mvc(), X_FLOW, null, false);

        require2xx(resp);
        assertThat(resp.data().path("pushed").asBoolean()).isTrue();
        assertThat(resp.data().path("afterSha").asText()).isEqualTo(remoteBefore);
        assertThat(resp.data().path("message").asText()).contains("最新");
        assertThat(remoteBranchSha(w.remote(), "feature/already-latest")).isEqualTo(remoteBefore);
        assertThat(git(w.repo(), "rev-parse", "HEAD"))
                .as("当前任务已是最新时不得改写本地分支历史、不造本地对齐提交、不把本地其他任务提交推上去")
                .isEqualTo(localHeadBefore);
        assertThat(git(w.repo(), "ls-tree", remoteBefore, "--", "scripts/other/local_only_z.txt")).isBlank();
    }

    @Test
    void p1_11_newBranchWithOnlyBaselineOrOnlyOtherTaskCommitsStillCreatesRemoteBranchWithParent() throws Exception {
        // 场景 1：新分支上只有 Z 的提交，X 与 main 基线无 diff → 仍应创建远端分支而不是 400「暂无可推送文件」
        World w1 = newWorld(null);
        git(w1.repo(), "switch", "-c", "feature/only-z-on-new");
        write(w1.repo(), "scripts/other/o1.sh", "echo z-only-on-new-branch\n");
        git(w1.repo(), "add", "scripts/other/o1.sh");
        git(w1.repo(), "commit", "-m", "feat: z only");
        String localHead1 = git(w1.repo(), "rev-parse", "HEAD");

        HttpResp r1 = flowPushHttp(w1.mvc(), X_FLOW, null, false);
        require2xx(r1);
        String remote1 = remoteBranchSha(w1.remote(), "feature/only-z-on-new");
        assertThat(remote1).isNotBlank().isEqualTo(r1.data().path("afterSha").asText());
        assertThat(git(w1.repo(), "show", "-s", "--format=%P", remote1)).isNotBlank();
        assertThat(OfflineGitTestSupport.isAncestor(w1.repo(), w1.mainSha(), remote1)).isTrue();
        assertThat(git(w1.repo(), "show", remote1 + ":scripts/other/o1.sh")).isEqualTo("echo other-base");
        String localHead1After = git(w1.repo(), "rev-parse", "HEAD");
        assertThat(OfflineGitTestSupport.isAncestor(w1.repo(), localHead1, localHead1After)).isTrue();
        assertThat(git(w1.repo(), "show", "HEAD:scripts/other/o1.sh")).isEqualTo("echo z-only-on-new-branch");

        // 场景 2：新分支 HEAD 直接等于 main 基线（X 文件已在基线提交中）→ 也不报 400、不造无父根提交
        World w2 = newWorld(null);
        git(w2.repo(), "switch", "-c", "feature/head-equals-base");
        HttpResp r2 = flowPushHttp(w2.mvc(), X_FLOW, null, false);
        require2xx(r2);
        String remote2 = remoteBranchSha(w2.remote(), "feature/head-equals-base");
        assertThat(remote2).isNotBlank().isEqualTo(r2.data().path("afterSha").asText());
        assertThat(git(w2.repo(), "cat-file", "-t", remote2)).isEqualTo("commit");
    }

    @Test
    void p1_11_commitFlowStatusAheadSharesScopeWithPushAndNewBranchAheadPushesSuccessfully() throws Exception {
        World w = newWorld("feature/ahead-scope");
        write(w.repo(), "scripts/other/o1.sh", "echo z-commit-for-ahead\n");
        git(w.repo(), "add", "scripts/other/o1.sh");
        git(w.repo(), "commit", "-m", "feat: z commit only");
        assertThat(w.service().hasUnpushedFlowChanges(1L, X_FLOW)).isFalse();
        assertThat(w.service().hasUnpushedFlowChanges(1L, "_flows/other/flow.yaml")).isTrue();

        // X 有新提交未推时 ahead=true，且点击推送成功、推后 ahead=false
        commitXChange(w, "x-for-ahead");
        assertThat(w.service().hasUnpushedFlowChanges(1L, X_FLOW)).isTrue();
        HttpResp push = flowPushHttp(w.mvc(), X_FLOW, null, false);
        require2xx(push);
        assertThat(w.service().hasUnpushedFlowChanges(1L, X_FLOW)).isFalse();

        // 新分支场景：本地 X 有已提交内容、远端分支尚不存在 → ahead=true 且推送必成功
        World w2 = newWorld(null);
        git(w2.repo(), "switch", "-c", "feature/new-ahead");
        commitXChange(w2, "new-branch-x");
        assertThat(w2.service().hasUnpushedFlowChanges(1L, X_FLOW)).isTrue();
        HttpResp newBranchPush = flowPushHttp(w2.mvc(), X_FLOW, null, false);
        require2xx(newBranchPush);
        assertThat(newBranchPush.data().path("pushed").asBoolean()).isTrue();
        assertThat(w2.service().hasUnpushedFlowChanges(1L, X_FLOW)).isFalse();
    }

    @Test
    void p1_5_directPushRejectedWhenHistoricalCommitTouchedOtherTaskEvenIfNetDiffOnlyFlow() throws Exception {
        World w = newWorld("feature/draft-history");
        write(w.repo(), "scripts/other/o1.sh", "echo draft-z-edit\n");
        git(w.repo(), "add", "scripts/other/o1.sh");
        git(w.repo(), "commit", "-m", "draft: touch Z");
        commitXChange(w, "draft-x");
        write(w.repo(), "scripts/other/o1.sh", "echo other-base\n");
        git(w.repo(), "add", "scripts/other/o1.sh");
        git(w.repo(), "commit", "-m", "revert Z draft");
        String localHead = git(w.repo(), "rev-parse", "HEAD");
        String netDiff = git(w.repo(), "diff", "--name-only", w.mainSha(), localHead);
        assertThat(netDiff.lines().toList()).allMatch(this::isXScopeName);

        HttpResp resp = flowPushHttp(w.mvc(), X_FLOW, null, false);

        require2xx(resp);
        String remoteSha = remoteBranchSha(w.remote(), "feature/draft-history");
        assertThat(remoteSha).isEqualTo(resp.data().path("afterSha").asText());
        assertThat(remoteSha)
                .as("B..HEAD 中间提交曾改 Z（哪怕净 diff 只剩 X）也绝不能直推本地草稿提交链，必须派生干净单提交")
                .isNotEqualTo(localHead);
        assertThat(git(w.repo(), "show", "-s", "--format=%P", remoteSha)).isEqualTo(w.mainSha());
        assertThat(git(w.repo(), "rev-list", "--count", w.mainSha() + ".." + remoteSha)).isEqualTo("1");
        assertThat(git(w.repo(), "show", remoteSha + ":scripts/other/o1.sh")).isEqualTo("echo other-base");
        assertThat(git(w.repo(), "show", remoteSha + ":scripts/alpha/n1.sql")).isEqualTo("select 'draft-x';");
        assertThat(OfflineGitTestSupport.isAncestor(w.repo(), localHead, git(w.repo(), "rev-parse", "HEAD")))
                .as("本地草稿提交链保留在本地分支历史中不被改写丢失").isTrue();
    }

    private boolean isXScopeName(String p) {
        return isXScopePath(p);
    }

    @Test
    void p1_5_flowPushUsesFixedShaRefSpecWhenLocalHeadMovesConcurrentlyAndKeepsExternalCommit() throws Exception {
        AtomicInteger pushCalls = new AtomicInteger();
        World base = newWorld("feature/fixed-sha");
        String[] externalHead = new String[1];
        GitCommandService movingHeadService = new GitCommandService(
                base.properties(), base.remotePort(), base.flowDoc(), base.historyPort(), new RepoLockManager()) {
            @Override
            protected String runRemoteGit(Path repoPath, OfflineGitRemotePort rp, Long groupId, String... args) {
                if (args.length > 0 && "push".equals(args[0]) && pushCalls.incrementAndGet() == 1) {
                    try {
                        git(repoPath, "commit", "--allow-empty", "-m", "external concurrent commit");
                        externalHead[0] = git(repoPath, "rev-parse", "HEAD");
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
                return super.runRemoteGit(repoPath, rp, groupId, args);
            }
        };
        World w = new World(base.properties(), base.remotePort(), base.flowDoc(), base.historyPort(),
                movingHeadService, newMockMvc(movingHeadService, new OfflineRepoStatusService(base.properties())),
                base.repo(), base.remote(), base.mainSha());
        commitXChange(w, "fixed-h1");
        String h1 = git(w.repo(), "rev-parse", "HEAD");

        HttpResp resp = flowPushHttp(w.mvc(), X_FLOW, null, false);

        require2xx(resp);
        assertThat(externalHead[0]).isNotNull().isNotEqualTo(h1);
        String remoteSha = remoteBranchSha(w.remote(), "feature/fixed-sha");
        assertThat(remoteSha).as("远端分支必须精确等于推送的固定 SHA，绝不能解析移动后的 HEAD").isEqualTo(h1);
        assertThat(resp.data().path("afterSha").asText()).isEqualTo(h1);
        assertThat(git(w.repo(), "rev-parse", "HEAD")).isEqualTo(externalHead[0]);
    }

    @Test
    void p1_5_repoPushUsesFixedFullShaRefSpecNeverBareHead() throws Exception {
        List<List<String>> pushArgsSeen = new ArrayList<>();
        World base = newWorld("feature/repo-fixed-sha");
        GitCommandService captureService = new GitCommandService(
                base.properties(), base.remotePort(), base.flowDoc(), base.historyPort(), new RepoLockManager()) {
            @Override
            protected String runRemoteGit(Path repoPath, OfflineGitRemotePort rp, Long groupId, String... args) {
                if (args.length > 0 && "push".equals(args[0])) {
                    pushArgsSeen.add(Arrays.asList(args).stream().map(String::valueOf).toList());
                }
                return super.runRemoteGit(repoPath, rp, groupId, args);
            }
        };
        World w = new World(base.properties(), base.remotePort(), base.flowDoc(), base.historyPort(),
                captureService, newMockMvc(captureService, new OfflineRepoStatusService(base.properties())),
                base.repo(), base.remote(), base.mainSha());
        commitXChange(w, "repo-push-fixed");

        HttpResp resp = postJson(w.mvc(), "/api/v1/groups/1/offline/repo/push", Map.of("groupId", 1));

        require2xx(resp);
        assertThat(pushArgsSeen).isNotEmpty();
        for (List<String> args : pushArgsSeen) {
            assertThat(args).as("禁止裸 HEAD refspec，必须 <fixedSha>:refs/heads/<branch>").doesNotContain("HEAD");
            boolean hasFixedRefSpec = args.stream().anyMatch(a -> a.matches("[0-9a-f]{40,64}:refs/heads/feature/repo-fixed-sha"));
            assertThat(hasFixedRefSpec).as("push argv 应包含固定完整 SHA 显式 refspec，实际=%s", args).isTrue();
        }
        assertThat(resp.data().path("afterSha").asText()).isEqualTo(remoteBranchSha(w.remote(), "feature/repo-fixed-sha"));
    }

    @Test
    void p1_9_committedFilesMatchesNoRenamesCommitDiffIncludingRenameOldAndNewPaths() throws Exception {
        World w = newWorld("feature/rename-files");
        String oldRel = "scripts/alpha/旧 名字.sql";
        String newRel = "scripts/alpha/新 \"名字\".sql";
        String delSpecial = "_flows/alpha/del \"旧\".sql";
        write(w.repo(), oldRel, "select 'before rename';\n");
        write(w.repo(), delSpecial, "id: temp\n");
        git(w.repo(), "add", "-A");
        git(w.repo(), "commit", "-m", "add special files");
        git(w.repo(), "push", "origin", "feature/rename-files");

        git(w.repo(), "mv", oldRel, newRel);
        Files.delete(w.repo().resolve(delSpecial));
        write(w.repo(), X_FLOW, "id: alpha\nnamespace: pg-1\n# updated\n");

        HttpResp commit = flowCommitHttp(w.mvc(), X_FLOW, "rename special", false);

        require2xx(commit);
        String commitSha = commit.data().path("commitSha").asText("");
        assertThat(commitSha).matches("[0-9a-f]{40}");
        List<String> committed = jsonStrings(commit.data().path("committedFiles"));
        Set<String> expectedDiff = new TreeSet<>(nulPaths(w.repo(),
                "diff", "--name-only", "--no-renames", "-z", commitSha + "^", commitSha));
        assertThat(new TreeSet<>(committed)).isEqualTo(expectedDiff);
        assertThat(committed).contains(oldRel, newRel, delSpecial, X_FLOW);
        assertThat(jsonStrings(commit.data().path("pendingDeletions"))).isEmpty();
    }

    @Test
    void p1_9_statusPendingDeletionsParseRawQuotesSpacesChineseNewlineAndStagedDWithoutLineSplit() throws Exception {
        World w = newWorld("feature/special-status");
        String pQuote = "_flows/alpha/含 \"双引号\" 空格.yaml";
        String pNewline = "scripts/alpha/line\nbreak.sql";
        String pStagedDel = "scripts/alpha/staged_删除.sql";
        write(w.repo(), pQuote, "q\n");
        write(w.repo(), pNewline, "n\n");
        write(w.repo(), pStagedDel, "s\n");
        git(w.repo(), "add", "-A");
        git(w.repo(), "commit", "-m", "special names");
        git(w.repo(), "push", "origin", "feature/special-status");

        Files.delete(w.repo().resolve(pQuote));
        Files.delete(w.repo().resolve(pNewline));
        git(w.repo(), "rm", "-q", pStagedDel);

        HttpResp status = getJson(w.mvc(), "/api/v1/groups/1/offline/repo/status");

        require2xx(status);
        List<String> pending = jsonStrings(status.data().path("pendingDeletions"));
        assertThat(pending)
                .as("-z 下必须拿到未转义原始路径（含双引号、空格、中文、换行与已暂存 D.）")
                .contains(pQuote, pNewline, pStagedDel);
        assertThat(pending).noneMatch(p -> p.contains("\\\"") || p.matches(".*\\\\[0-7]{3}.*"));
        assertThat(status.data().path("dirty").asBoolean()).isTrue();
    }
}
