package com.wbdata.offline.repo.service;

import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.repo.dto.OfflineRepoStatusResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OfflineRepoStatusServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void reportsUpstreamAheadDirtyAndChineseCommitMessageWhenTrackingRemote() throws Exception {
        OfflineProperties properties = properties();
        Path repo = properties.resolveRepoPath(1L);
        Path remote = tempDir.resolve("remote.git");
        git(tempDir, "init", "--bare", remote.toString());
        initRepo(repo);
        write(repo, "_flows/example/flow.yaml", "id: example\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "init");
        git(repo, "remote", "add", "origin", remote.toString());
        git(repo, "push", "-u", "origin", "HEAD");

        write(repo, "_flows/example/flow.yaml", "id: example\n# v2\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "feat: 中文提交信息");
        write(repo, "_flows/untracked/flow.yaml", "id: untracked\n");

        OfflineRepoStatusService service = new OfflineRepoStatusService(properties);
        OfflineRepoStatusResponse status = service.getRepoStatus(1L);

        assertThat(status.exists()).isTrue();
        assertThat(status.gitInitialized()).isTrue();
        assertThat(status.hasUpstream()).isTrue();
        assertThat(status.hasRemote()).isTrue();
        assertThat(status.ahead()).isTrue();
        assertThat(status.dirty()).isTrue();
        assertThat(status.branch()).isEqualTo("main");
        assertThat(status.headCommitId()).isNotBlank();
        assertThat(status.headCommitMessage()).isEqualTo("feat: 中文提交信息");
        assertThat(status.headCommitAt()).isNotNull();
    }

    @Test
    void reportsNoUpstreamForUnpushedLocalBranch() throws Exception {
        OfflineProperties properties = properties();
        Path repo = properties.resolveRepoPath(1L);
        initRepo(repo);
        write(repo, "_flows/example/flow.yaml", "id: example\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "init");
        git(repo, "switch", "-c", "feature/local-only");

        OfflineRepoStatusService service = new OfflineRepoStatusService(properties);
        OfflineRepoStatusResponse status = service.getRepoStatus(1L);

        assertThat(status.hasUpstream()).isFalse();
        assertThat(status.hasRemote()).isFalse();
        assertThat(status.ahead()).isFalse();
        assertThat(status.dirty()).isFalse();
        assertThat(status.branch()).isEqualTo("feature/local-only");
    }

    @Test
    void reportsEmptyRepoAndDetachedHeadAccurately() throws Exception {
        OfflineProperties properties = properties();
        OfflineRepoStatusService service = new OfflineRepoStatusService(properties);

        assertThat(service.getRepoStatus(99L).exists()).isFalse();

        Path repo = properties.resolveRepoPath(2L);
        initRepo(repo);
        write(repo, "_flows/.gitkeep", "");
        OfflineRepoStatusResponse unborn = service.getRepoStatus(2L);
        assertThat(unborn.exists()).isTrue();
        assertThat(unborn.gitInitialized()).isTrue();
        assertThat(unborn.headCommitId()).isNull();
        assertThat(unborn.headCommitAt()).isNull();
        assertThat(unborn.branch()).isEqualTo("main");
        assertThat(unborn.dirty()).isTrue();

        git(repo, "add", "-A");
        git(repo, "commit", "-m", "initial");
        String sha = git(repo, "rev-parse", "HEAD");
        git(repo, "checkout", "--detach", sha);

        OfflineRepoStatusResponse detached = service.getRepoStatus(2L);
        assertThat(detached.branch()).isEqualTo("HEAD");
        assertThat(detached.headCommitId()).isEqualTo(sha);
        assertThat(detached.hasUpstream()).isFalse();
    }

    @Test
    void handlesLargePorcelainOutputWithoutPipeDeadlock() throws Exception {
        OfflineProperties properties = properties();
        Path repo = properties.resolveRepoPath(3L);
        initRepo(repo);
        write(repo, "_flows/base/flow.yaml", "id: base\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "init");

        // Create >160KB of untracked path entries in git status output (exceeds typical 64KB OS pipe buffer)
        for (int i = 0; i < 2500; i++) {
            write(repo, String.format("_flows/bulk_dir_%04d_with_a_reasonably_long_segment_name/flow.yaml", i), "id: f" + i + "\n");
        }

        OfflineRepoStatusService service = new OfflineRepoStatusService(properties);
        OfflineRepoStatusResponse status = service.getRepoStatus(3L);

        assertThat(status.dirty()).isTrue();
        assertThat(service.listDirtyFlowPaths(3L)).hasSize(2500);
    }

    @Test
    void repoStatusReportsPendingTaskDeletionsWithoutListingNonTaskOrModifiedFiles() throws Exception {
        OfflineProperties properties = properties();
        Path repo = properties.resolveRepoPath(4L);
        initRepo(repo);
        write(repo, ".kestraignore", "_flows/\n");
        write(repo, "_flows/keep/flow.yaml", "id: keep\n");
        write(repo, "_flows/删除旧任务/flow.yaml", "id: 删除旧任务\n");
        write(repo, "_flows/删除旧任务/.layout.json", "{}\n");
        write(repo, ".wb-data/kestra-flows/删除旧任务.yaml", "id: 删除旧任务\n");
        write(repo, "scripts/删除旧任务/node_1.sql", "select 1;\n");
        write(repo, "transfers/删除旧任务/node_1.transfer.json", "{}\n");
        write(repo, "scripts/keep/stage_del.sql", "select 2;\n");
        write(repo, "docs/readme.txt", "doc\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "init");

        // 1) 工作树未暂存删除（含中文路径）
        Files.delete(repo.resolve("_flows/删除旧任务/flow.yaml"));
        Files.delete(repo.resolve("_flows/删除旧任务/.layout.json"));
        Files.delete(repo.resolve(".wb-data/kestra-flows/删除旧任务.yaml"));
        Files.delete(repo.resolve("scripts/删除旧任务/node_1.sql"));
        Files.delete(repo.resolve("transfers/删除旧任务/node_1.transfer.json"));
        // 2) git rm 已暂存删除
        git(repo, "rm", "-q", "scripts/keep/stage_del.sql");
        // 3) 非任务资产路径删除不应进入 pendingDeletions
        Files.delete(repo.resolve("docs/readme.txt"));
        // 4) 仅修改未删除的任务文件不应进入 pendingDeletions
        write(repo, "_flows/keep/flow.yaml", "id: keep\n# changed\n");

        OfflineRepoStatusService service = new OfflineRepoStatusService(properties);
        OfflineRepoStatusResponse status = service.getRepoStatus(4L);

        assertThat(status.dirty()).isTrue();
        assertThat(status.pendingDeletions()).containsExactlyInAnyOrder(
                "_flows/删除旧任务/flow.yaml",
                "_flows/删除旧任务/.layout.json",
                ".wb-data/kestra-flows/删除旧任务.yaml",
                "scripts/删除旧任务/node_1.sql",
                "transfers/删除旧任务/node_1.transfer.json",
                "scripts/keep/stage_del.sql"
        );
        assertThat(status.pendingDeletions()).noneMatch(p -> p.equals(".gitkeep") || p.startsWith("docs/"));

        // 解析器直接验证 porcelain v2 -z 重命名记录（两个 NUL 字段：newPath 在前、origPath 在后）与非任务路径过滤
        List<String> parsedRename = service.parsePendingTaskDeletions(String.join("\u0000",
                "# branch.oid abc",
                "1 .D N... 100644 000000 100644 111 222 _flows/a/flow.yaml",
                "1 .M N... 100644 100644 100644 111 222 _flows/b/flow.yaml",
                "2 R. N... 100644 100644 100644 111 222 R100 _flows/new name/flow.yaml",
                "_flows/old name/flow.yaml",
                "2 .R N... 100644 100644 100644 111 222 R100 _flows/renamed/flow.yaml",
                "_flows/原目录/flow.yaml",
                "? _flows/untracked/flow.yaml",
                "1 .D N... 100644 000000 100644 111 222 docs/guide.md"
        ) + "\u0000");
        assertThat(parsedRename).contains("_flows/a/flow.yaml", "_flows/原目录/flow.yaml")
                .doesNotContain("_flows/b/flow.yaml", "_flows/new name/flow.yaml", "docs/guide.md");

        // 清理删除后 pendingDeletions 恢复 []
        git(repo, "checkout", "--", ".");
        git(repo, "restore", "--staged", ".");
        git(repo, "checkout", "--", ".");
        // git rm 的文件需要显式恢复
        git(repo, "reset", "--hard", "HEAD");
        OfflineRepoStatusResponse clean = service.getRepoStatus(4L);
        assertThat(clean.pendingDeletions()).isEmpty();
    }

    private OfflineProperties properties() {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.toString());
        properties.setRepoDirPrefix("wb-data-");
        return properties;
    }

    private static void initRepo(Path repo) throws Exception {
        Files.createDirectories(repo);
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.name", "WB Test");
        git(repo, "config", "user.email", "wb@example.com");
    }

    private static void write(Path repo, String relative, String content) throws Exception {
        Path file = repo.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static String git(Path repo, String... args) throws Exception {
        Process process = new ProcessBuilder(build(repo, args)).redirectErrorStream(true).start();
        int exitCode = process.waitFor();
        String output = new String(process.getInputStream().readAllBytes());
        if (exitCode != 0) {
            throw new IllegalStateException(output);
        }
        return output.trim();
    }

    private static List<String> build(Path repo, String... args) {
        java.util.ArrayList<String> command = new java.util.ArrayList<>();
        command.add("git");
        command.add("-C");
        command.add(repo.toString());
        command.addAll(List.of(args));
        return command;
    }
}
