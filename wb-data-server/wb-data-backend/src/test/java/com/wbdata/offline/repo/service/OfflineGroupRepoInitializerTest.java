package com.wbdata.offline.repo.service;

import com.wbdata.group.service.GroupCreatedEvent;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.service.OfflineFlowIndexService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

class OfflineGroupRepoInitializerTest {

    @TempDir
    Path tempDir;

    @Test
    void onGroupCreatedInitializesLocalGitRepoPlaceholdersKestraIgnoreAndIndex() throws Exception {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.toString());
        properties.setRepoDirPrefix("wb-data-");
        OfflineFlowIndexService indexService = Mockito.mock(OfflineFlowIndexService.class);
        OfflineGroupRepoInitializer initializer = new OfflineGroupRepoInitializer(properties, new RepoLockManager());
        initializer.setOfflineFlowIndexService(indexService);

        initializer.onGroupCreated(new GroupCreatedEvent(7L));

        Path repoPath = properties.resolveRepoPath(7L);
        assertThat(repoPath.resolve("_flows/.gitkeep")).isRegularFile();
        assertThat(repoPath.resolve("scripts/.gitkeep")).isRegularFile();
        assertThat(repoPath.resolve(OfflineKestraIgnoreSupport.KESTRA_IGNORE_FILENAME)).isRegularFile();
        assertThat(Files.readString(repoPath.resolve(OfflineKestraIgnoreSupport.KESTRA_IGNORE_FILENAME)))
                .contains("_flows/")
                .contains(".wb-data/")
                .contains(".git/")
                .contains("**/.gitkeep");
        assertThat(repoPath.resolve(".git")).isDirectory();

        Process process = new ProcessBuilder("git", "-C", repoPath.toString(), "symbolic-ref", "--short", "HEAD")
                .redirectErrorStream(true)
                .start();
        String branch = new String(process.getInputStream().readAllBytes()).trim();
        assertThat(process.waitFor()).isZero();
        assertThat(branch).isEqualTo("main");
        Process revParse = new ProcessBuilder("git", "-C", repoPath.toString(), "rev-parse", "--verify", "refs/heads/main")
                .redirectErrorStream(true)
                .start();
        assertThat(revParse.waitFor()).isZero();
        assertThat(new String(revParse.getInputStream().readAllBytes()).trim()).matches("[0-9a-f]{40,64}");
        verify(indexService).onGroupRepoInitialized(7L, "main");
    }

    @Test
    void createBranchWorktreeAutoInitializesLegacyUnbornMainRepo() throws Exception {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.toString());
        properties.setRepoDirPrefix("wb-data-");
        Path repoPath = properties.resolveRepoPath(9L);
        Files.createDirectories(repoPath);
        Process init = new ProcessBuilder("git", "-C", repoPath.toString(), "init", "--initial-branch=main")
                .redirectErrorStream(true)
                .start();
        assertThat(init.waitFor()).isZero();

        GitWorktreeManager worktreeManager = new GitWorktreeManager(
                properties, Mockito.mock(OfflineGitRemotePort.class), new RepoLockManager());
        Path worktreeDir = worktreeManager.createBranchWorktree(9L, "feature/first-task", "main");

        assertThat(worktreeDir).isDirectory();
        Process branchCheck = new ProcessBuilder("git", "-C", worktreeDir.toString(), "branch", "--show-current")
                .redirectErrorStream(true)
                .start();
        assertThat(branchCheck.waitFor()).isZero();
        assertThat(new String(branchCheck.getInputStream().readAllBytes()).trim()).isEqualTo("feature/first-task");
        Process mainCheck = new ProcessBuilder("git", "-C", repoPath.toString(), "rev-parse", "--verify", "refs/heads/main")
                .redirectErrorStream(true)
                .start();
        assertThat(mainCheck.waitFor()).isZero();
    }
}
