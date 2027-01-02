package com.wbdata.offline.repo.service;

import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.config.OfflineProperties;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * git 进程执行与仓库级原语（存在性检查、当前分支/remote 读取、分支名校验、GIT_ASKPASS 远端认证），
 * 供 GitCommandService（提交/推送）、GitBranchOperations（分支管理）与 OfflineFlowVersionService（版本历史查询）共用。
 */
abstract class GitRepositoryOperations {

    static final String GIT_USERNAME_ENV = "WB_DATA_GIT_USERNAME";
    static final String GIT_PASSWORD_ENV = "WB_DATA_GIT_PASSWORD";

    private static final Pattern URL_CREDENTIAL_PATTERN =
            Pattern.compile("([a-zA-Z][a-zA-Z0-9+.-]*://)([^/\\s]+)@");

    private static final String ASKPASS_SCRIPT_BODY = """
            #!/bin/sh
            case "$1" in
              *[Uu]sername*) printf '%s\\n' "$WB_DATA_GIT_USERNAME" ;;
              *[Pp]assword*) printf '%s\\n' "$WB_DATA_GIT_PASSWORD" ;;
              *) printf '\\n' ;;
            esac
            """;

    /** 当前线程正在执行的推送请求绝对预算截止时间（nanoTime），用于把每次远端子命令超时压缩到剩余预算内。 */
    private static final ThreadLocal<Long> REMOTE_DEADLINE_NANOS = new ThreadLocal<>();

    private static final FileAttribute<Set<PosixFilePermission>> OWNER_RWX_ATTR =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));

    protected final OfflineProperties offlineProperties;

    protected GitRepositoryOperations(OfflineProperties offlineProperties) {
        this.offlineProperties = offlineProperties;
    }

    protected Path repoPath(Long groupId) {
        return offlineProperties.resolveRepoPath(groupId);
    }

    protected Path primaryRepoPath(Long groupId) {
        return offlineProperties.resolvePrimaryRepoPath(groupId);
    }

    protected void ensureRepoExists(Path repoPath) {
        if (!Files.exists(repoPath)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "本地仓库不存在，请先创建项目组");
        }
    }

    protected String getCurrentRemote(Path repoPath) {
        try {
            String output = runGit(repoPath, "remote", "get-url", "origin");
            return (output == null || output.isBlank()) ? null : output.trim();
        } catch (GitException ex) {
            return null;
        }
    }

    protected String getCurrentBranch(Path repoPath) {
        try {
            return runGit(repoPath, "branch", "--show-current").trim();
        } catch (GitException ex) {
            return null;
        }
    }

    protected boolean hasAnyCommit(Path repoPath) {
        try {
            runGit(repoPath, "rev-parse", "--verify", "HEAD");
            return true;
        } catch (GitException ex) {
            return false;
        }
    }

    /**
     * 为空容器环境补齐仓库级默认 Git 提交身份，避免首次提交因缺少 user.name/user.email 失败。
     */
    protected void ensureGitAuthorIdentity(Path repoPath) {
        if (!hasGitConfig(repoPath, "user.name")) {
            runGit(repoPath, "config", "--local", "user.name", "WB Data");
        }
        if (!hasGitConfig(repoPath, "user.email")) {
            runGit(repoPath, "config", "--local", "user.email", "wb-data@local");
        }
    }

    private boolean hasGitConfig(Path repoPath, String key) {
        try {
            String value = runGit(repoPath, "config", "--get", key);
            return value != null && !value.isBlank();
        } catch (GitException ex) {
            return false;
        }
    }

    /**
     * 当新项目组仓库仍处于无任何提交的 unborn main 状态时，补做一次初始提交，
     * 避免因 main 只读且无法拉出首个开发分支造成死锁。
     */
    protected boolean ensureInitialMainCommit(Path repoPath) {
        if (hasRef(repoPath, "refs/heads/" + OfflineBranchContext.MAIN_BRANCH) || hasAnyCommit(repoPath)) {
            return false;
        }
        if (!OfflineBranchContext.MAIN_BRANCH.equals(getCurrentBranch(repoPath))) {
            return false;
        }
        ensureGitAuthorIdentity(repoPath);
        runGit(repoPath, "add", "-A");
        runGit(repoPath, "commit", "--allow-empty", "-m", "chore: initialize offline repository");
        return true;
    }

    private boolean hasRef(Path repoPath, String ref) {
        try {
            runGit(repoPath, "show-ref", "--verify", "--quiet", ref);
            return true;
        } catch (GitException ex) {
            return false;
        }
    }

    protected void validateBranchName(Path repoPath, String branch) {
        if (branch == null || branch.isBlank() || branch.startsWith("-") || branch.startsWith("origin/")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分支名称不合法");
        }
        try {
            runGit(repoPath, "check-ref-format", "--branch", branch);
        } catch (GitException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分支名称不合法");
        }
    }

    protected static String stripCredentials(String remoteUrl) {
        if (remoteUrl == null) {
            return null;
        }
        int schemeIndex = remoteUrl.indexOf("://");
        if (schemeIndex < 0) {
            return remoteUrl;
        }
        int authorityStart = schemeIndex + 3;
        int pathStart = remoteUrl.indexOf('/', authorityStart);
        int authorityEnd = pathStart < 0 ? remoteUrl.length() : pathStart;
        if (authorityEnd <= authorityStart) {
            return remoteUrl;
        }
        int credentialEnd = remoteUrl.lastIndexOf('@', authorityEnd - 1);
        if (credentialEnd < authorityStart) {
            return remoteUrl;
        }
        return remoteUrl.substring(0, authorityStart) + remoteUrl.substring(credentialEnd + 1);
    }

    protected static boolean isHttpRemoteUrl(String remoteUrl) {
        if (remoteUrl == null) {
            return false;
        }
        String normalized = remoteUrl.trim().toLowerCase(Locale.ROOT);
        return normalized.startsWith("http://") || normalized.startsWith("https://");
    }

    protected static boolean hasEmbeddedHttpCredentials(String remoteUrl) {
        return isHttpRemoteUrl(remoteUrl) && !remoteUrl.equals(stripCredentials(remoteUrl));
    }

    /**
     * 执行需要访问远端仓库的 git 命令：自动清洗历史含凭据的 HTTP origin，并通过临时 0700 GIT_ASKPASS 脚本注入凭据。
     */
    protected String runRemoteGit(Path repoPath, OfflineGitRemotePort remotePort, Long groupId, String... args) {
        String currentRemote = getCurrentRemote(repoPath);
        if (hasEmbeddedHttpCredentials(currentRemote)) {
            String sanitizedUrl = stripCredentials(currentRemote);
            runGit(repoPath, "remote", "set-url", "origin", sanitizedUrl);
            currentRemote = sanitizedUrl;
        }

        Optional<OfflineGitRemotePort.GitRemoteCredentials> credentials =
                (isHttpRemoteUrl(currentRemote) && remotePort != null && groupId != null)
                        ? Optional.ofNullable(remotePort.resolveCredentials(groupId)).flatMap(opt -> opt)
                        : Optional.empty();

        Map<String, String> env = new LinkedHashMap<>();
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GCM_INTERACTIVE", "never");

        long timeoutMillis = resolveRemoteTimeoutMillis();

        if (credentials.isEmpty()) {
            return executeRemoteGit(repoPath, env, timeoutMillis, args);
        }

        Path askPassScript = createAskPassScript();
        try {
            env.put("GIT_ASKPASS", askPassScript.toAbsolutePath().toString());
            env.put(GIT_USERNAME_ENV, Objects.requireNonNullElse(credentials.get().username(), "oauth2"));
            env.put(GIT_PASSWORD_ENV, credentials.get().token());

            String[] commandArgs = new String[args.length + 2];
            commandArgs[0] = "-c";
            commandArgs[1] = "credential.helper=";
            System.arraycopy(args, 0, commandArgs, 2, args.length);
            return executeRemoteGit(repoPath, env, timeoutMillis, commandArgs);
        } finally {
            try {
                Files.deleteIfExists(askPassScript);
            } catch (IOException ignored) {
                // Best-effort temp askpass script cleanup.
            }
        }
    }

    /** 在指定绝对预算内执行 action，期间所有 runRemoteGit 子进程超时自动收敛到剩余毫秒预算。 */
    protected <T> T withRemoteDeadline(long deadlineNanos, java.util.function.Supplier<T> action) {
        Long previous = REMOTE_DEADLINE_NANOS.get();
        REMOTE_DEADLINE_NANOS.set(deadlineNanos);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                REMOTE_DEADLINE_NANOS.remove();
            } else {
                REMOTE_DEADLINE_NANOS.set(previous);
            }
        }
    }

    protected long remainingPushBudgetMillis(long deadlineNanos) {
        long diff = deadlineNanos - System.nanoTime();
        if (diff <= 0) {
            return 0L;
        }
        return diff / 1_000_000L + (diff % 1_000_000L == 0 ? 0L : 1L);
    }

    @org.springframework.lang.Nullable
    protected String tryRevParse(Path repoPath, String ref) {
        try {
            String value = runGit(repoPath, "rev-parse", "--verify", ref);
            return value.isBlank() ? null : value;
        } catch (GitException ex) {
            return null;
        }
    }

    protected boolean isAncestor(Path repoPath, String ancestor, String descendant) {
        try {
            runGit(repoPath, "merge-base", "--is-ancestor", ancestor, descendant);
            return true;
        } catch (GitException ex) {
            return false;
        }
    }

    private long resolveRemoteTimeoutMillis() {
        long singleLimitMs = offlineProperties.getGitRemoteTimeoutSeconds() * 1_000L;
        Long deadline = REMOTE_DEADLINE_NANOS.get();
        if (deadline == null) {
            return Math.max(1L, singleLimitMs);
        }
        long remainingMs = remainingPushBudgetMillis(deadline);
        if (remainingMs <= 0) {
            throw new GitException("推送总预算已耗尽（远端操作超时）", -1L, true, false, false, null);
        }
        return Math.max(1L, Math.min(singleLimitMs, remainingMs));
    }

    private String executeRemoteGit(Path repoPath, Map<String, String> env, long timeoutMillis, String... args) {
        try {
            GitProcessRunner.ExecutionResult result =
                    GitProcessRunner.executeWithinMillis(repoPath, false, env, null, false, timeoutMillis, args);
            String stdout = new String(result.stdout(), StandardCharsets.UTF_8).trim();
            if (result.exitCode() == 0) {
                return stdout;
            }
            String stderr = new String(result.stderr(), StandardCharsets.UTF_8);
            String combined = sanitizeGitOutput((stdout + "\n" + stderr).trim(), env);
            throw GitException.fromExit(combined, result.exitCode());
        } catch (GitProcessRunner.ExecutionFailureException ex) {
            throw switch (ex.kind()) {
                case TIMEOUT -> new GitException("远端 Git 操作超时", -1L, true, false, false, ex);
                case INTERRUPTED -> new GitException("远端 Git 操作被中断", -1L, false, false, false, ex);
                case IO_ERROR -> new GitException("远端 Git 命令读写流失败或启动失败", -1L, false, false, false, ex);
            };
        }
    }

    protected static String briefGitDetail(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String picked = "";
        for (String line : raw.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("hint:") || t.startsWith("remote: Counting")
                    || t.startsWith("remote: Compressing") || t.startsWith("remote: Enumerating")) {
                continue;
            }
            if (t.startsWith("fatal:")) {
                t = t.substring("fatal:".length()).trim();
            } else if (t.startsWith("error:")) {
                t = t.substring("error:".length()).trim();
            }
            if (!t.isEmpty()) {
                picked = t;
                if (!t.startsWith("remote:")) {
                    break;
                }
            }
        }
        if (picked.startsWith("{") || picked.startsWith("[")) {
            return "";
        }
        String singleLine = picked.replaceAll("\\s+", " ").trim();
        return singleLine.length() > 160 ? singleLine.substring(0, 160) + "..." : singleLine;
    }

    protected static String describeRemoteFailure(GitException ex, String operationLabel) {
        if (ex.isTimeout()) {
            return "读取分支".equals(operationLabel)
                    ? "无法连接远端仓库或读取分支超时，请检查网络后重试"
                    : operationLabel + "失败：远端仓库连接超时（超过单次操作时限），请检查网络后重试";
        }
        if (ex.isAuthFailure()) {
            return operationLabel + "失败：远端仓库认证失败或权限不足，请检查 Git Token 与仓库权限";
        }
        if (ex.isNonFastForward()) {
            return operationLabel + "失败：远端分支已有新提交（non-fast-forward），请同步后重试";
        }
        String detail = briefGitDetail(ex.getMessage());
        return operationLabel + "失败：" + (detail.isEmpty() ? "无法连接远端仓库，请检查网络与仓库地址" : detail);
    }

    private Path createAskPassScript() {
        try {
            Path script;
            try {
                script = Files.createTempFile("wb-data-git-askpass-", ".sh", OWNER_RWX_ATTR);
            } catch (UnsupportedOperationException ex) {
                script = Files.createTempFile("wb-data-git-askpass-", ".sh");
                if (!script.toFile().setReadable(false, false)
                        || !script.toFile().setReadable(true, true)
                        || !script.toFile().setWritable(true, true)
                        || !script.toFile().setExecutable(true, true)) {
                    throw new IOException("无法设置临时 GIT_ASKPASS 脚本权限: " + script);
                }
            }
            Files.writeString(script, ASKPASS_SCRIPT_BODY, StandardCharsets.UTF_8);
            return script;
        } catch (IOException ex) {
            throw new IllegalStateException("创建临时 GIT_ASKPASS 脚本失败", ex);
        }
    }

    protected static String sanitizeGitOutput(String output, Map<String, String> env) {
        if (output == null || output.isEmpty()) {
            return output;
        }
        String sanitized = URL_CREDENTIAL_PATTERN.matcher(output).replaceAll("$1***@");
        if (env != null) {
            String secret = env.get(GIT_PASSWORD_ENV);
            if (secret != null && !secret.isBlank()) {
                sanitized = sanitized.replace(secret, "***");
            }
        }
        return sanitized;
    }

    protected String runGit(Path repoPath, String... args) {
        return runGitWithEnv(repoPath, Map.of(), args);
    }

    protected String runGitLong(Path repoPath, String... args) {
        return runGitWithEnvAndInput(repoPath, Map.of(), null, 120L, args);
    }

    protected String runGitWithEnv(Path repoPath, Map<String, String> env, String... args) {
        return runGitWithEnvAndInput(repoPath, env, null, args);
    }

    protected String runGitWithEnvAndInput(Path repoPath, Map<String, String> env, String stdinInput, String... args) {
        return runGitWithEnvAndInput(repoPath, env, stdinInput, 30L, args);
    }

    protected String runGitWithEnvAndInput(Path repoPath, Map<String, String> env, String stdinInput, long timeoutSeconds, String... args) {
        try {
            GitProcessRunner.ExecutionResult result =
                    GitProcessRunner.execute(repoPath, false, env, stdinInput, true, timeoutSeconds, args);
            String output = new String(result.stdout(), StandardCharsets.UTF_8).trim();
            if (result.exitCode() != 0) {
                throw new GitException(sanitizeGitOutput(output, env));
            }
            return output;
        } catch (GitProcessRunner.ExecutionFailureException ex) {
            String detail = ex.getCause() != null && ex.getCause().getMessage() != null
                    ? ex.getCause().getMessage() : ex.getMessage();
            throw switch (ex.kind()) {
                case TIMEOUT -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令执行超时");
                case INTERRUPTED -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令被中断", ex.getCause());
                case IO_ERROR -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令执行失败: " + detail, ex.getCause());
            };
        }
    }

    /**
     * 读取原始 NUL 分隔等机器可读 git 输出的专用入口：mergeStderr=false（stderr 绝不混入 stdout），
     * 且绝不 trim 首尾空白（保留最后一个路径末尾字符与 NUL 结构）。
     */
    protected String runGitRawUtf8(Path repoPath, String... args) {
        return runGitRawUtf8(repoPath, Map.of(), args);
    }

    protected String runGitRawUtf8(Path repoPath, Map<String, String> env, String... args) {
        try {
            GitProcessRunner.ExecutionResult result =
                    GitProcessRunner.execute(repoPath, false, env, null, false, 30L, args);
            if (result.exitCode() != 0) {
                String stderr = new String(result.stderr(), StandardCharsets.UTF_8).trim();
                throw new GitException(sanitizeGitOutput(stderr, env));
            }
            return new String(result.stdout(), StandardCharsets.UTF_8);
        } catch (GitProcessRunner.ExecutionFailureException ex) {
            String detail = ex.getCause() != null && ex.getCause().getMessage() != null
                    ? ex.getCause().getMessage() : ex.getMessage();
            throw switch (ex.kind()) {
                case TIMEOUT -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令执行超时");
                case INTERRUPTED -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令被中断", ex.getCause());
                case IO_ERROR -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令执行失败: " + detail, ex.getCause());
            };
        }
    }

    static class GitException extends RuntimeException {
        private final boolean timeout;
        private final boolean nonFastForward;
        private final boolean authFailure;
        private final long exitCode;

        GitException(String message) {
            this(message, -1L, detectTimeout(message), detectNonFastForward(message), detectAuthFailure(message), null);
        }

        GitException(String message, boolean timeout, boolean nonFastForward, boolean authFailure) {
            this(message, -1L, timeout, nonFastForward, authFailure, null);
        }

        GitException(String message, long exitCode, boolean timeout, boolean nonFastForward, boolean authFailure, Throwable cause) {
            super(message, cause);
            this.exitCode = exitCode;
            this.timeout = timeout;
            this.nonFastForward = nonFastForward;
            this.authFailure = authFailure;
        }

        static GitException fromExit(String combined, long exitCode) {
            return new GitException(combined, exitCode, detectTimeout(combined), detectNonFastForward(combined),
                    detectAuthFailure(combined), null);
        }

        private static boolean detectTimeout(String message) {
            String lower = message == null ? "" : message.toLowerCase(Locale.ROOT);
            return lower.contains("timeout") || lower.contains("timed out") || lower.contains("超时");
        }

        private static boolean detectNonFastForward(String message) {
            String lower = message == null ? "" : message.toLowerCase(Locale.ROOT);
            return lower.contains("non-fast-forward") || lower.contains("fetch first")
                    || lower.contains("tip of your current branch is behind") || lower.contains("stale info");
        }

        private static boolean detectAuthFailure(String message) {
            String lower = message == null ? "" : message.toLowerCase(Locale.ROOT);
            return lower.contains("authentication failed")
                    || lower.contains("invalid username or password")
                    || lower.contains("could not read username")
                    || lower.contains("could not read password")
                    || lower.contains("http basic: access denied")
                    || lower.contains("returned error: 401")
                    || lower.contains("returned error: 403")
                    || lower.contains("permission denied")
                    || lower.contains("access denied");
        }

        boolean isTimeout() {
            return timeout;
        }

        boolean isNonFastForward() {
            return nonFastForward;
        }

        boolean isAuthFailure() {
            return authFailure;
        }

        long exitCode() {
            return exitCode;
        }
    }
}
