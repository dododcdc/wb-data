package com.wbdata.offline.repo.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class GitHeadReaderTest {

    private static final String COMMIT_MAIN = "0123456789abcdef0123456789abcdef01234567";
    private static final String COMMIT_FEAT = "fedcba9876543210fedcba9876543210fedcba98";

    @TempDir
    Path tempDir;

    @Test
    void readsBranchAndLooseHeadFromStandardGitRepo() throws Exception {
        Path repo = tempDir.resolve("repo");
        Path refsHeads = repo.resolve(".git/refs/heads/feature");
        Files.createDirectories(refsHeads);
        Files.writeString(repo.resolve(".git/HEAD"), "ref: refs/heads/feature/perf\n");
        Files.writeString(refsHeads.resolve("perf"), COMMIT_FEAT + "\n");

        assertThat(GitHeadReader.readBranch(repo)).isEqualTo("feature/perf");
        assertThat(GitHeadReader.readHeadCommit(repo)).isEqualTo(COMMIT_FEAT);
        assertThat(GitHeadReader.readBranchCommit(repo, "feature/perf")).isEqualTo(COMMIT_FEAT);
    }

    @Test
    void readsLinkedWorktreeViaGitdirPointerAndCommondirAndPackedRefs() throws Exception {
        Path mainGit = tempDir.resolve("main/.git");
        Path worktreeMeta = mainGit.resolve("worktrees/wt-feature");
        Path worktreeDir = tempDir.resolve("wt-feature");
        Files.createDirectories(mainGit.resolve("refs/heads"));
        Files.createDirectories(worktreeMeta);
        Files.createDirectories(worktreeDir);

        Files.writeString(worktreeDir.resolve(".git"), "gitdir: " + worktreeMeta + "\n");
        Files.writeString(worktreeMeta.resolve("commondir"), "../..\n");
        Files.writeString(worktreeMeta.resolve("HEAD"), "ref: refs/heads/release/1.0\n");
        Files.writeString(mainGit.resolve("packed-refs"), """
                # pack-refs with: peeled fully-peeled sorted
                %s refs/heads/main
                ^1111111111111111111111111111111111111111
                %s refs/heads/release/1.0
                """.formatted(COMMIT_MAIN, COMMIT_FEAT));

        assertThat(GitHeadReader.readBranch(worktreeDir)).isEqualTo("release/1.0");
        assertThat(GitHeadReader.readHeadCommit(worktreeDir)).isEqualTo(COMMIT_FEAT);
        assertThat(GitHeadReader.readBranchCommit(worktreeDir, "main")).isEqualTo(COMMIT_MAIN);
    }

    @Test
    void handlesDetachedHeadAndMissingRepoSafely() throws Exception {
        Path detachedRepo = tempDir.resolve("detached");
        Files.createDirectories(detachedRepo.resolve(".git"));
        Files.writeString(detachedRepo.resolve(".git/HEAD"), COMMIT_MAIN + "\n");

        assertThat(GitHeadReader.readBranch(detachedRepo)).isNull();
        assertThat(GitHeadReader.readHeadCommit(detachedRepo)).isEqualTo(COMMIT_MAIN);
        assertThat(GitHeadReader.readBranch(tempDir.resolve("missing"))).isNull();
        assertThat(GitHeadReader.readHeadCommit(tempDir.resolve("missing"))).isNull();
    }
}
