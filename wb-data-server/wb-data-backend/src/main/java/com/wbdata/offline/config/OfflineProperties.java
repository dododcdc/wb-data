package com.wbdata.offline.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;

@Component
@ConfigurationProperties(prefix = "wbdata.offline")
public class OfflineProperties {

    private String repoBaseDir = "/data/repos";
    private String repoDirPrefix = "wb-data-";
    /**
     * 单次 Git 远端子命令超时上限（非整个接口总时限），默认 60 秒；
     * 作用于 ls-remote / fetch / push / pull 单个子进程，仓库推送总时长另受 gitPushBudgetSeconds 约束。
     */
    private long gitRemoteTimeoutSeconds = 60L;

    /**
     * 推送接口总预算（含锁等待、探测、fetch/push 与推送后触发收尾），默认 80 秒（小于前端 axios 90s 超时）；
     * 非正数配置回退 80 秒。
     */
    private long gitPushBudgetSeconds = 80L;

    public String getRepoBaseDir() {
        return repoBaseDir;
    }

    public void setRepoBaseDir(String repoBaseDir) {
        this.repoBaseDir = repoBaseDir;
    }

    public String getRepoDirPrefix() {
        return repoDirPrefix;
    }

    public void setRepoDirPrefix(String repoDirPrefix) {
        this.repoDirPrefix = repoDirPrefix;
    }

    public long getGitRemoteTimeoutSeconds() {
        return gitRemoteTimeoutSeconds > 0 ? gitRemoteTimeoutSeconds : 60L;
    }

    public void setGitRemoteTimeoutSeconds(long gitRemoteTimeoutSeconds) {
        this.gitRemoteTimeoutSeconds = gitRemoteTimeoutSeconds;
    }

    public long getGitPushBudgetSeconds() {
        return gitPushBudgetSeconds > 0 ? gitPushBudgetSeconds : 80L;
    }

    public void setGitPushBudgetSeconds(long gitPushBudgetSeconds) {
        this.gitPushBudgetSeconds = gitPushBudgetSeconds;
    }

    public Path resolveRepoPath(Long groupId) {
        Path contextPath = OfflineBranchContext.currentWorktreePath(groupId);
        if (contextPath != null) {
            return contextPath.toAbsolutePath().normalize();
        }
        return resolvePrimaryRepoPath(groupId);
    }

    public Path resolvePrimaryRepoPath(Long groupId) {
        return Path.of(repoBaseDir, repoDirPrefix + groupId).toAbsolutePath().normalize();
    }

    public Path resolveWorktreesBaseDir(Long groupId) {
        return Path.of(repoBaseDir, repoDirPrefix + groupId + "-worktrees").toAbsolutePath().normalize();
    }

    /**
     * 主仓中 `.git` 为目录，worktree 中 `.git` 为指向主仓 gitdir 的文件；二者均代表已初始化的 Git 工作区。
     */
    public static boolean isGitRepoInitialized(Path repoPath) {
        return repoPath != null && Files.exists(repoPath.resolve(".git"));
    }
}
