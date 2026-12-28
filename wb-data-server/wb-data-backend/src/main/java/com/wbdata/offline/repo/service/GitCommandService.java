package com.wbdata.offline.repo.service;

import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.repo.dto.BranchListResponse;
import com.wbdata.offline.repo.dto.SyncBranchResponse;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import com.wbdata.offline.service.OfflineFlowIndexService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 持有仓库锁的 Git 操作入口：负责任务级/仓库级提交、推送与历史文件读取，
 * 分支管理委托 {@link GitBranchOperations}（协作类自身不加锁）。
 */
@Slf4j
@Service
public class GitCommandService extends GitRepositoryOperations {

    private final OfflineGitRemotePort gitRemotePort;
    private final OfflineFlowDocumentService offlineFlowDocumentService;
    private final OfflinePublishHistoryPort publishHistoryPort;
    private final RepoLockManager repoLockManager;
    private final GitBranchOperations branchOperations;
    private final GitWorktreeManager worktreeManager;
    private ApplicationEventPublisher applicationEventPublisher = event -> {};
    @Nullable
    private OfflineFlowIndexService offlineFlowIndexService;

    public record PushResult(boolean success, String message, String remoteUrl, boolean remoteCreated, boolean remoteDeleted,
                             boolean pushed, String branch, String afterSha, boolean syncTriggered, String warning) {
        public PushResult(boolean success, String message, String remoteUrl, boolean remoteCreated, boolean remoteDeleted) {
            this(success, message, remoteUrl, remoteCreated, remoteDeleted, success, null, null, false, null);
        }
    }

    public record CommitResult(boolean success, String message, List<String> committedFiles, List<String> pendingDeletions,
                               String commitSha) {
        public CommitResult(boolean success, String message, List<String> committedFiles, List<String> pendingDeletions) {
            this(success, message, committedFiles, pendingDeletions, null);
        }

        public CommitResult(boolean success, String message) {
            this(success, message, List.of(), List.of(), null);
        }
    }

    private static final ObjectMapper TRANSFER_JSON = new ObjectMapper();
    private static final String ZERO_OID = "0000000000000000000000000000000000000000";
    private static final long REMOTE_WRITE_MIN_BUDGET_MS = 3_000L;
    private static final int MAX_DELIVERED_EVENT_KEYS = 1024;
    private final Set<String> deliveredEventKeys = Collections.synchronizedSet(
            Collections.newSetFromMap(new LinkedHashMap<>(128, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_DELIVERED_EVENT_KEYS;
                }
            }));

    public GitCommandService(OfflineProperties offlineProperties,
                             OfflineGitRemotePort gitRemotePort,
                             OfflineFlowDocumentService offlineFlowDocumentService,
                             OfflinePublishHistoryPort publishHistoryPort,
                             RepoLockManager repoLockManager) {
        this(
                offlineProperties,
                gitRemotePort,
                offlineFlowDocumentService,
                publishHistoryPort,
                repoLockManager,
                new GitWorktreeManager(offlineProperties, gitRemotePort, repoLockManager)
        );
    }

    @Autowired
    public GitCommandService(OfflineProperties offlineProperties,
                             OfflineGitRemotePort gitRemotePort,
                             OfflineFlowDocumentService offlineFlowDocumentService,
                             OfflinePublishHistoryPort publishHistoryPort,
                             RepoLockManager repoLockManager,
                             GitWorktreeManager worktreeManager) {
        super(offlineProperties);
        this.gitRemotePort = gitRemotePort;
        this.offlineFlowDocumentService = offlineFlowDocumentService;
        this.publishHistoryPort = publishHistoryPort;
        this.repoLockManager = repoLockManager;
        this.worktreeManager = worktreeManager != null
                ? worktreeManager
                : new GitWorktreeManager(offlineProperties, gitRemotePort, repoLockManager);
        this.branchOperations = new GitBranchOperations(offlineProperties, gitRemotePort, this.worktreeManager);
    }

    public BranchListResponse listBranches(Long groupId) {
        return repoLockManager.withBranchReadLock(groupId, () -> branchOperations.listBranches(groupId));
    }

    public List<String> listFlowFilesAtRevision(Long groupId, String revision) {
        validateRevision(revision);
        return repoLockManager.withBranchReadLock(groupId, () -> runGit(primaryRepoPath(groupId),
                        "ls-tree", "-r", "--name-only", revision, "--", ".wb-data/kestra-flows")
                .lines()
                .filter(path -> !path.isBlank())
                .toList());
    }

    public record FlowDiffResult(Map<String, String> upsertedFlows, Set<String> deletedFlowIds) {
    }

    /**
     * 单次批量读取指定 Git 提交下两个修订之间发生变更/删除的 Kestra 发布任务，避免全量 ls-tree + cat-file。
     */
    public FlowDiffResult diffFlowFilesBetween(Long groupId, String fromSha, String toSha) {
        validateRevision(fromSha);
        validateRevision(toSha);
        return repoLockManager.withBranchReadLock(
                groupId, () -> diffFlowFilesBetweenUnlocked(primaryRepoPath(groupId), fromSha, toSha));
    }

    private FlowDiffResult diffFlowFilesBetweenUnlocked(Path repoPath, String fromSha, String toSha) {
        byte[] rawDiff = runGitRawStdout(
                repoPath, "diff", "--raw", "-z", "--no-renames", fromSha, toSha, "--", ".wb-data/kestra-flows");
        List<GitBlobRef> upsertedRefs = new ArrayList<>();
        List<GitBlobRef> deletedRefs = new ArrayList<>();
        parseRawDiffNullSeparated(rawDiff, upsertedRefs, deletedRefs);

        Map<String, String> upsertedFlows = upsertedRefs.isEmpty() ? Map.of() : readBlobsBatch(repoPath, upsertedRefs);
        Map<String, String> deletedContents = deletedRefs.isEmpty() ? Map.of() : readBlobsBatch(repoPath, deletedRefs);
        Set<String> deletedIds = new LinkedHashSet<>();
        for (Map.Entry<String, String> entry : deletedContents.entrySet()) {
            String flowId = extractTopLevelFlowId(entry.getKey(), entry.getValue());
            if (flowId != null && !flowId.isBlank()) {
                deletedIds.add(flowId);
            }
        }
        return new FlowDiffResult(upsertedFlows, Collections.unmodifiableSet(deletedIds));
    }

    private void parseRawDiffNullSeparated(byte[] output,
                                           List<GitBlobRef> upsertedRefs,
                                           List<GitBlobRef> deletedRefs) {
        List<String> tokens = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= output.length; i++) {
            if (i < output.length && output[i] != 0) {
                continue;
            }
            if (i > start) {
                tokens.add(new String(output, start, i - start, StandardCharsets.UTF_8));
            }
            start = i + 1;
        }
        for (int i = 0; i + 1 < tokens.size(); i += 2) {
            String meta = tokens.get(i);
            String path = tokens.get(i + 1);
            if (!meta.startsWith(":") || !path.startsWith(".wb-data/kestra-flows/")) {
                continue;
            }
            String[] parts = meta.substring(1).trim().split("\\s+");
            if (parts.length < 5) {
                continue;
            }
            String srcSha = parts[2];
            String dstSha = parts[3];
            String status = parts[4];
            if (!status.isEmpty() && status.charAt(0) == 'D') {
                if (!isZeroSha(srcSha)) {
                    deletedRefs.add(new GitBlobRef(path, srcSha));
                }
            } else if (!isZeroSha(dstSha)) {
                upsertedRefs.add(new GitBlobRef(path, dstSha));
            }
        }
    }

    private boolean isZeroSha(String sha) {
        for (int i = 0; i < sha.length(); i++) {
            if (sha.charAt(i) != '0') {
                return false;
            }
        }
        return true;
    }

    private String extractTopLevelFlowId(String path, String source) {
        if (source != null) {
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("(?m)^id:\\s*[\"']?([^\\s\"'#]+)[\"']?\\s*$")
                    .matcher(source);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        String fileName = Path.of(path).getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    /**
     * 单次批量读取指定 Git 提交下的所有 Kestra 发布任务文件内容，避免按文件逐次 fork git 进程。
     */
    public Map<String, String> readFlowFilesAtRevision(Long groupId, String revision) {
        validateRevision(revision);
        return repoLockManager.withBranchReadLock(groupId, () -> readFlowFilesAtRevisionUnlocked(primaryRepoPath(groupId), revision));
    }

    private Map<String, String> readFlowFilesAtRevisionUnlocked(Path repoPath, String revision) {
        byte[] treeOutput = runGitRawStdout(repoPath, "ls-tree", "-r", "-z", revision, "--", ".wb-data/kestra-flows");
        List<GitBlobRef> blobs = parseLsTreeNullSeparated(treeOutput);
        if (blobs.isEmpty()) {
            return Map.of();
        }
        return readBlobsBatch(repoPath, blobs);
    }

    private List<GitBlobRef> parseLsTreeNullSeparated(byte[] output) {
        List<GitBlobRef> refs = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= output.length; i++) {
            if (i < output.length && output[i] != 0) {
                continue;
            }
            if (i > start) {
                String entry = new String(output, start, i - start, StandardCharsets.UTF_8);
                int tabIndex = entry.indexOf('\t');
                if (tabIndex > 0) {
                    String meta = entry.substring(0, tabIndex);
                    String path = entry.substring(tabIndex + 1);
                    String[] parts = meta.split("\\s+");
                    if (parts.length == 3 && "blob".equals(parts[1]) && path.startsWith(".wb-data/kestra-flows/")) {
                        refs.add(new GitBlobRef(path, parts[2]));
                    }
                }
            }
            start = i + 1;
        }
        return refs;
    }

    private Map<String, String> readBlobsBatch(Path repoPath, List<GitBlobRef> blobs) {
        List<GitBatchBlobReader.BlobRequest> requests = blobs.stream()
                .map(blob -> new GitBatchBlobReader.BlobRequest(blob.path(), blob.sha()))
                .toList();
        List<String> loaded = GitBatchBlobReader.readBlobs(repoPath, requests, 30, true);
        Map<String, String> contents = new LinkedHashMap<>(blobs.size());
        for (int i = 0; i < blobs.size(); i++) {
            contents.put(blobs.get(i).path(), loaded.get(i));
        }
        return Collections.unmodifiableMap(contents);
    }

    private byte[] runGitRawStdout(Path repoPath, String... args) {
        try {
            GitProcessRunner.ExecutionResult result =
                    GitProcessRunner.execute(repoPath, false, null, null, false, 30L, args);
            if (result.exitCode() != 0) {
                throw new GitException(sanitizeGitOutput(new String(result.stderr(), StandardCharsets.UTF_8).trim(), Map.of()));
            }
            return result.stdout();
        } catch (GitProcessRunner.ExecutionFailureException ex) {
            throw switch (ex.kind()) {
                case TIMEOUT -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令执行超时");
                case INTERRUPTED -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令被中断", ex.getCause());
                case IO_ERROR -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令执行失败: " + ex.getCause().getMessage(), ex.getCause());
            };
        }
    }

    private record GitBlobRef(String path, String sha) {
    }

    public String readFlowFileAtRevision(Long groupId, String revision, String path) {
        if (path == null || !path.startsWith(".wb-data/kestra-flows/")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务文件路径不合法");
        }
        return readFileAtRevision(groupId, revision, path);
    }

    public String readFileAtRevision(Long groupId, String revision, String path) {
        validateRevision(revision);
        Path normalized = path == null ? Path.of("") : Path.of(path).normalize();
        if (normalized.isAbsolute() || normalized.toString().contains("..") || normalized.toString().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "仓库文件路径不合法");
        }
        String relativePath = normalized.toString().replace('\\', '/');
        return repoLockManager.withBranchReadLock(groupId,
                () -> runGit(primaryRepoPath(groupId), "show", revision + ":" + relativePath));
    }

    private void validateRevision(String revision) {
        if (revision == null || !revision.matches("[0-9a-fA-F]{40,64}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 提交 SHA 不合法");
        }
    }

    public List<String> listRemoteBranchNames(Long groupId) {
        if (hasEmbeddedHttpCredentials(getCurrentRemote(primaryRepoPath(groupId)))) {
            repoLockManager.withLock(groupId, () -> {
                branchOperations.scrubLegacyHttpOriginIfNeeded(groupId);
                return null;
            });
        }
        return branchOperations.listRemoteBranchNames(groupId);
    }

    public String createBranch(Long groupId, String name, String baseBranch) {
        return repoLockManager.withLock(groupId, () -> {
            Path worktreePath = branchOperations.createBranch(groupId, name, baseBranch);
            OfflineBranchContext.withWorkspace(groupId, name, worktreePath, () -> reconcileIndex(groupId));
            return name;
        });
    }

    public String switchBranch(Long groupId, String branch) {
        return repoLockManager.withLock(groupId, () -> {
            Path worktreePath = branchOperations.switchBranch(groupId, branch);
            OfflineBranchContext.withWorkspace(groupId, branch, worktreePath, () -> reconcileIndex(groupId));
            return branch;
        });
    }

    public String mergeBranch(Long groupId, String source, String target) {
        return repoLockManager.withLock(groupId, () -> {
            GitBranchOperations.MergeResult merged = branchOperations.mergeBranch(groupId, source, target);
            OfflineBranchContext.withWorkspace(groupId, merged.targetBranch(), merged.worktreePath(),
                    () -> reconcileIndex(groupId));
            return merged.targetBranch();
        });
    }

    public SyncBranchResponse syncFromMain(Long groupId, String targetBranch) {
        return repoLockManager.withLock(groupId, () -> {
            GitBranchOperations.SyncResult synced = branchOperations.syncFromMain(groupId, targetBranch);
            if (!synced.upToDate()) {
                OfflineBranchContext.withWorkspace(groupId, synced.targetBranch(), synced.worktreePath(),
                        () -> reconcileIndex(groupId));
            }
            String message = synced.upToDate()
                    ? "当前分支已是最新，无需同步"
                    : "已将 main 分支最新改动同步到 " + synced.targetBranch();
            return new SyncBranchResponse(
                    OfflineBranchContext.MAIN_BRANCH,
                    synced.targetBranch(),
                    synced.upToDate(),
                    synced.headCommitId(),
                    message
            );
        });
    }

    public void deleteBranch(Long groupId, String branch, boolean force) {
        repoLockManager.withLock(groupId, () -> {
            branchOperations.deleteBranch(groupId, branch, force);
            if (offlineFlowIndexService != null) {
                offlineFlowIndexService.onBranchDeleted(groupId, branch);
            }
        });
    }

    public String getCurrentBranch(Long groupId) {
        String contextBranch = OfflineBranchContext.currentBranch(groupId);
        if (contextBranch != null && !contextBranch.isBlank()) {
            return contextBranch;
        }
        Path repoPath = repoPath(groupId);
        if (!OfflineProperties.isGitRepoInitialized(repoPath)) {
            return null;
        }
        return getCurrentBranch(repoPath);
    }

    /**
     * 提交当前任务关联文件的改动（临时索引构造 + commit-tree + CAS update-ref，
     * 只同步本次提交路径的真实 index 项；绝不触碰其他路径暂存项或工作区字节）。
     */
    public CommitResult commitCurrentFlow(Long groupId, String flowPath, String commitMessage) {
        return commitCurrentFlow(groupId, flowPath, commitMessage, false);
    }

    public CommitResult commitCurrentFlow(Long groupId, String flowPath, String commitMessage, boolean includePendingDeletions) {
        return repoLockManager.withBranchWriteLock(groupId,
                () -> commitCurrentFlowUnlocked(groupId, flowPath, commitMessage, includePendingDeletions));
    }

    private CommitResult commitCurrentFlowUnlocked(Long groupId, String flowPath, String commitMessage,
                                                   boolean includePendingDeletions) {
        Path repoPath = repoPath(groupId);
        ensureRepoExists(repoPath);
        String normalizedFlowPath = normalizeFlowYamlPath(flowPath);
        List<String> flowPathSpecs = resolveFlowPathSpecs(groupId, flowPath);

        List<GitPorcelainStatus.Entry> statusEntries = listStatusEntries(repoPath);
        ensureNoOutOfScopeStagedChanges(repoPath, statusEntries, normalizedFlowPath, flowPathSpecs, includePendingDeletions);

        Set<String> pathsToStage = new TreeSet<>();
        Set<String> skippedMixedPaths = new TreeSet<>();
        for (GitPorcelainStatus.Entry entry : statusEntries) {
            boolean inFlow = isPathInFlowScope(repoPath, null, entry.path(), normalizedFlowPath, flowPathSpecs);
            boolean origInFlow = entry.origPath() != null
                    && isPathInFlowScope(repoPath, null, entry.origPath(), normalizedFlowPath, flowPathSpecs);
            if (inFlow || origInFlow) {
                // MD / AD / RD 或冲突：索引里已有用户暂存内容而工作区被删，绝不按工作区删除提交，保留索引与工作区原状
                boolean mixedDeletion = entry.isUnmerged() || (entry.y() == 'D' && entry.x() != '.');
                if (mixedDeletion) {
                    skippedMixedPaths.add(entry.path());
                    if (entry.origPath() != null) {
                        skippedMixedPaths.add(entry.origPath());
                    }
                } else {
                    pathsToStage.add(entry.path());
                    if (entry.kind() == '2' && entry.origPath() != null) {
                        pathsToStage.add(entry.origPath());
                    }
                }
            } else if (includePendingDeletions && isTaskAssetPath(entry.path())
                    && isCommittableExtraDeletion(entry)) {
                pathsToStage.add(entry.path());
            }
        }
        pathsToStage.removeAll(skippedMixedPaths);

        String oldHeadSha = tryRevParse(repoPath, "HEAD");
        Path tempIndex = createTempIndexFile();
        Map<String, String> indexEnv = Map.of("GIT_INDEX_FILE", tempIndex.toString());
        try {
            if (oldHeadSha != null) {
                runGitWithEnv(repoPath, indexEnv, "read-tree", oldHeadSha);
            } else {
                runGitWithEnv(repoPath, indexEnv, "read-tree", "--empty");
            }

            for (List<String> batch : partitionPaths(new ArrayList<>(pathsToStage))) {
                if (batch.isEmpty()) {
                    continue;
                }
                String nulInput = String.join("\u0000", batch) + "\u0000";
                runGitWithEnvAndInput(repoPath, indexEnv, nulInput,
                        "add", "-A", "--pathspec-from-file=-", "--pathspec-file-nul");
            }

            restoreSkippedPathsInTempIndex(repoPath, indexEnv, skippedMixedPaths);

            String newTreeSha = runGitWithEnv(repoPath, indexEnv, "write-tree");
            String oldTreeSha = oldHeadSha != null ? tryRevParse(repoPath, oldHeadSha + "^{tree}") : null;
            List<String> remainingPending = listPendingTaskDeletions(repoPath);
            String skipNote = skippedMixedPaths.isEmpty()
                    ? ""
                    : "；部分混合状态路径未自动提交删除，已保留原暂存内容（如 "
                    + String.join("、", skippedMixedPaths.stream().limit(3).toList()) + "）";
            if (newTreeSha.equals(oldTreeSha)) {
                return new CommitResult(true, "当前任务暂无改动需提交" + skipNote,
                        List.of(), remainingPending, null);
            }

            ensureGitAuthorIdentity(repoPath);
            String gitMessage = normalizeCommitMessage(commitMessage);
            String newCommitSha = oldHeadSha != null
                    ? runGitWithEnvAndInput(repoPath, Map.of(), gitMessage + "\n",
                            "commit-tree", newTreeSha, "-p", oldHeadSha, "-F", "-")
                    : runGitWithEnvAndInput(repoPath, Map.of(), gitMessage + "\n",
                            "commit-tree", newTreeSha, "-F", "-");
            try {
                if (oldHeadSha != null) {
                    runGit(repoPath, "update-ref", "HEAD", newCommitSha, oldHeadSha);
                } else {
                    runGit(repoPath, "update-ref", "HEAD", newCommitSha);
                }
            } catch (RuntimeException ex) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "当前分支 HEAD 已并发变化，本次提交未写入分支，请刷新后重试", ex);
            }

            // 只把本次实际提交涉及的路径同步到用户真实 index（新增/修改写 blob 项、删除写 0 模式项），其余路径暂存项原封不动
            List<String> committedFiles = new ArrayList<>(listCommitChangedPaths(repoPath, newCommitSha));
            Collections.sort(committedFiles);
            syncRealIndexForCommittedPaths(repoPath, newCommitSha, committedFiles);

            List<String> afterPending = listPendingTaskDeletions(repoPath);
            return new CommitResult(true, "当前任务版本提交成功" + skipNote,
                    committedFiles, afterPending, newCommitSha);
        } finally {
            deleteTempIndexQuietly(tempIndex);
        }
    }

    private void restoreSkippedPathsInTempIndex(Path repoPath, Map<String, String> indexEnv, Set<String> skippedPaths) {
        if (skippedPaths.isEmpty()) {
            return;
        }
        String removeInput = skippedPaths.stream().map(p -> p + "\u0000").reduce("", String::concat);
        runGitWithEnvAndInput(repoPath, indexEnv, removeInput, "update-index", "-z", "--force-remove", "--stdin");
        String realStage = runGitRawUtf8(repoPath, "-c", "core.quotepath=false", "ls-files", "--stage", "-z");
        StringBuilder keep = new StringBuilder();
        for (String token : splitNullSeparated(realStage)) {
            int tab = token.indexOf('\t');
            if (tab <= 0) {
                continue;
            }
            String path = token.substring(tab + 1);
            if (skippedPaths.contains(path)) {
                keep.append(token).append('\u0000');
            }
        }
        if (keep.length() > 0) {
            runGitWithEnvAndInput(repoPath, indexEnv, keep.toString(), "update-index", "-z", "--index-info");
        }
    }

    private static boolean isCommittableExtraDeletion(GitPorcelainStatus.Entry entry) {
        if (entry.kind() != '1' || entry.isUnmerged()) {
            return false;
        }
        char x = entry.x();
        char y = entry.y();
        // 额外工作区删除候选严格限定纯未暂存 .D（X 非 D/A/冲突且 Y==D）；纯已暂存 D. 亦为用户已显式暂存的纯删除
        return (x == '.' && y == 'D') || (x == 'D' && y == '.');
    }

    /**
     * 本地尚未提交的任务资产删除路径（porcelain v2 -z 解析，含已暂存 D. 与纯工作树 .D 等），
     * 仅覆盖任务资产前缀并排除 .gitkeep。
     */
    private List<String> listPendingTaskDeletions(Path repoPath) {
        Set<String> deleted = new TreeSet<>();
        String raw = runGitRawUtf8(repoPath, "-c", "core.quotepath=false", "status", "--porcelain=v2", "-z");
        for (GitPorcelainStatus.Entry entry : GitPorcelainStatus.parse(raw)) {
            char x = entry.x();
            char y = entry.y();
            if (entry.kind() == '1' && (x == 'D' || y == 'D') && isTaskAssetPath(entry.path())) {
                deleted.add(entry.path());
            } else if (entry.kind() == '2' && (x == 'D' || y == 'D') && isTaskAssetPath(entry.path())) {
                deleted.add(entry.path());
            }
        }
        return List.copyOf(deleted);
    }

    private List<GitPorcelainStatus.Entry> listStatusEntries(Path repoPath) {
        String raw = runGitRawUtf8(repoPath, "-c", "core.quotepath=false",
                "status", "--porcelain=v2", "-z", "--untracked-files=all");
        return GitPorcelainStatus.parse(raw);
    }

    static boolean isTaskAssetPath(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String p = path.replace('\\', '/');
        if (p.endsWith("/.gitkeep") || p.equals(".gitkeep")) {
            return false;
        }
        if (p.startsWith("_flows/") && p.length() > "_flows/".length()) {
            return true;
        }
        if (p.startsWith("scripts/") && p.length() > "scripts/".length()) {
            return true;
        }
        if (p.startsWith("transfers/") && p.length() > "transfers/".length()) {
            return true;
        }
        return p.startsWith(".wb-data/kestra-flows/")
                && (p.endsWith(".yaml") || p.endsWith(".yml"));
    }

    private static List<String> splitNullSeparated(String raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < raw.length(); i++) {
            if (raw.charAt(i) == '\u0000') {
                if (i > start) {
                    result.add(raw.substring(start, i));
                }
                start = i + 1;
            }
        }
        if (start < raw.length()) {
            result.add(raw.substring(start));
        }
        return result;
    }

    private static List<List<String>> partitionPaths(List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return List.of();
        }
        List<List<String>> batches = new ArrayList<>();
        for (int i = 0; i < paths.size(); i += 200) {
            batches.add(paths.subList(i, Math.min(paths.size(), i + 200)));
        }
        return batches;
    }

    public boolean hasFlowChanges(Long groupId, String flowPath) {
        return repoLockManager.withBranchReadLock(groupId, () -> hasFlowChangesUnlocked(groupId, flowPath));
    }

    public boolean hasUnpushedFlowChanges(Long groupId, String flowPath) {
        return repoLockManager.withBranchReadLock(groupId, () -> hasUnpushedFlowChangesUnlocked(groupId, flowPath));
    }

    private boolean hasFlowChangesUnlocked(Long groupId, String flowPath) {
        Path repoPath = repoPath(groupId);
        ensureRepoExists(repoPath);
        String normalizedFlowPath = normalizeFlowYamlPath(flowPath);
        List<String> flowPathSpecs = resolveFlowPathSpecs(groupId, flowPath);
        for (GitPorcelainStatus.Entry entry : listStatusEntries(repoPath)) {
            if (isPathInFlowScope(repoPath, null, entry.path(), normalizedFlowPath, flowPathSpecs)
                    || (entry.origPath() != null
                        && isPathInFlowScope(repoPath, null, entry.origPath(), normalizedFlowPath, flowPathSpecs))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 与 push/flow 共用同一范围判断函数 flowScopeChangedPaths：只比较当前任务资产范围内的提交差异。
     */
    private boolean hasUnpushedFlowChangesUnlocked(Long groupId, String flowPath) {
        Path repoPath = repoPath(groupId);
        if (!OfflineProperties.isGitRepoInitialized(repoPath)) {
            return false;
        }
        String headSha = tryRevParse(repoPath, "HEAD");
        if (headSha == null) {
            return false;
        }
        String normalizedFlowPath = normalizeFlowYamlPath(flowPath);
        List<String> flowPathSpecs = resolveFlowPathSpecs(groupId, flowPath);
        String branch = getCurrentBranch(repoPath);
        String originRef = (branch == null || branch.isBlank()) ? null : tryRevParse(repoPath, "refs/remotes/origin/" + branch);
        if (originRef == null) {
            Map<String, String> treeBlobs = listTreeBlobEntries(repoPath, headSha);
            for (String path : treeBlobs.keySet()) {
                if (isPathInFlowScope(repoPath, headSha, path, normalizedFlowPath, flowPathSpecs)) {
                    return true;
                }
            }
            return false;
        }
        return !flowScopeChangedPaths(repoPath, originRef, headSha, normalizedFlowPath, flowPathSpecs).isEmpty();
    }

    /** push/flow 与状态 ahead 共用的当前任务范围差异计算（--no-renames -z，按流归属过滤 transfers）。 */
    private List<String> flowScopeChangedPaths(Path repoPath, String fromRev, String toRev,
                                               String normalizedFlowPath, List<String> flowPathSpecs) {
        String targetRev = toRev != null ? toRev : fromRev;
        List<String> result = new ArrayList<>();
        for (String path : listChangedPathsBetween(repoPath, fromRev, toRev, List.of())) {
            if (isPathInFlowScope(repoPath, targetRev, path, normalizedFlowPath, flowPathSpecs)) {
                result.add(path);
            }
        }
        return result;
    }

    private String normalizeFlowYamlPath(String flowPath) {
        Path normalized = Path.of(flowPath == null ? "" : flowPath).normalize();
        String normalizedValue = normalized.toString().replace('\\', '/');
        if (normalized.isAbsolute()
                || normalizedValue.contains("..")
                || !normalizedValue.startsWith("_flows/")
                || !normalizedValue.endsWith("/flow.yaml")
                || normalizedValue.length() <= "_flows/flow.yaml".length()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务路径不合法");
        }
        return normalizedValue;
    }

    private List<String> resolveFlowPathSpecs(Long groupId, String flowPath) {
        String normalizedValue = normalizeFlowYamlPath(flowPath);
        Path normalized = Path.of(normalizedValue);
        Path parent = normalized.getParent();
        String flowDir = parent.toString().replace('\\', '/');
        Path leafName = parent.getFileName();
        String leaf = leafName.toString();
        LinkedHashSet<String> specs = new LinkedHashSet<>();
        specs.add(flowDir);
        if (flowDir.startsWith("_flows/") && flowDir.length() > "_flows/".length()) {
            specs.add("scripts/" + flowDir.substring("_flows/".length()));
        }
        specs.add("transfers/" + leaf);
        specs.add(".wb-data/kestra-flows/" + leaf + ".yaml");
        return List.copyOf(specs);
    }

    private boolean isPathInFlowScope(Path repoPath, @Nullable String rev, String relativePath,
                                      String normalizedFlowPath, List<String> flowPathSpecs) {
        if (relativePath == null || relativePath.isEmpty()) {
            return false;
        }
        String path = relativePath.replace('\\', '/');
        if (!isTaskAssetPath(path) && !pathBelongsToFlowExact(path, flowPathSpecs)) {
            return false;
        }
        if (path.startsWith("transfers/")) {
            boolean leafPrefixMatched = flowPathSpecs.stream()
                    .filter(spec -> spec.startsWith("transfers/"))
                    .anyMatch(spec -> path.equals(spec) || path.startsWith(spec + "/"));
            if (!leafPrefixMatched) {
                return false;
            }
            String ownerFlowPath = readTransferOwnerFlowPath(repoPath, rev, path);
            // 无 flowPath 字段的旧格式按叶子目录匹配；有 flowPath 则必须精确等于当前任务 flow.yaml 相对路径
            return ownerFlowPath == null || ownerFlowPath.equals(normalizedFlowPath);
        }
        return pathBelongsToFlowExact(path, flowPathSpecs);
    }

    private boolean pathBelongsToFlowExact(String path, List<String> flowPathSpecs) {
        for (String spec : flowPathSpecs) {
            if (path.equals(spec) || path.startsWith(spec + "/")) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private String readTransferOwnerFlowPath(Path repoPath, @Nullable String rev, String relativePath) {
        String content = null;
        if (rev != null) {
            try {
                content = runGitRawUtf8(repoPath, "show", rev + ":" + relativePath);
            } catch (RuntimeException ignored) {
                // 该修订下文件不存在或已删除，尝试其他来源
            }
        }
        if (content == null) {
            try {
                Path worktreeFile = repoPath.resolve(relativePath).normalize();
                if (worktreeFile.startsWith(repoPath) && Files.isRegularFile(worktreeFile)) {
                    content = Files.readString(worktreeFile, StandardCharsets.UTF_8);
                }
            } catch (IOException | RuntimeException ignored) {
                // 读取失败时返回 null 回退叶子目录规则
            }
        }
        if (content == null) {
            return null;
        }
        try {
            JsonNode node = TRANSFER_JSON.readTree(content);
            JsonNode fp = node != null ? node.get("flowPath") : null;
            if (fp != null && fp.isTextual() && !fp.textValue().isBlank()) {
                return fp.textValue().replace('\\', '/');
            }
        } catch (IOException | RuntimeException ignored) {
            // 非标准 JSON 时按无 flowPath 处理，提交范围过滤保守以叶子匹配为准
        }
        return null;
    }

    private String normalizeCommitMessage(String commitMessage) {
        return (commitMessage == null || commitMessage.isBlank())
                ? "update: sync offline changes"
                : commitMessage;
    }

    private void ensureNoOutOfScopeStagedChanges(Path repoPath, List<GitPorcelainStatus.Entry> statusEntries,
                                                 String normalizedFlowPath, List<String> flowPathSpecs,
                                                 boolean includePendingDeletions) {
        for (GitPorcelainStatus.Entry entry : statusEntries) {
            // 混合状态（MD/AD/RD 工作树后删、未合并冲突）绝不按纯删除提交也绝不抹掉暂存内容：跳过保留并留在 pendingDeletions
            if (entry.kind() == 'u' || entry.isUnmerged() || entry.y() == 'D') {
                continue;
            }
            boolean staged = (entry.kind() == '1' || entry.kind() == '2') && entry.x() != '.';
            if (!staged) {
                continue;
            }
            boolean inFlow = isPathInFlowScope(repoPath, null, entry.path(), normalizedFlowPath, flowPathSpecs)
                    || (entry.origPath() != null
                        && isPathInFlowScope(repoPath, null, entry.origPath(), normalizedFlowPath, flowPathSpecs));
            boolean allowedStagedDeletion = includePendingDeletions && entry.kind() == '1'
                    && entry.x() == 'D' && entry.y() == '.' && isTaskAssetPath(entry.path());
            if (!inFlow && !allowedStagedDeletion) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "检测到当前任务之外的文件已暂存，请先完成仓库级提交");
            }
        }
    }

    /**
     * 提交仓库所有改动
     */
    public CommitResult commitRepo(Long groupId, String commitMessage) {
        return repoLockManager.withBranchWriteLock(groupId, () -> commitRepoUnlocked(groupId, commitMessage));
    }

    private CommitResult commitRepoUnlocked(Long groupId, String commitMessage) {
        Path repoPath = repoPath(groupId);
        ensureRepoExists(repoPath);

        String statusRaw = runGitRawUtf8(repoPath, "-c", "core.quotepath=false",
                "status", "--porcelain=v2", "-z", "--untracked-files=all");
        if (GitPorcelainStatus.parse(statusRaw).isEmpty()) {
            return new CommitResult(true, "暂无改动需提交", List.of(), listPendingTaskDeletions(repoPath), null);
        }

        try {
            OfflineKestraIgnoreSupport.ensureKestraIgnoreIfMissing(repoPath);
        } catch (IOException ex) {
            throw new IllegalStateException("生成 .kestraignore 失败", ex);
        }

        ensureGitAuthorIdentity(repoPath);
        runGit(repoPath, "add", "-A");

        String message = (commitMessage == null || commitMessage.isBlank())
                ? "update: sync offline changes"
                : commitMessage;
        runGit(repoPath, "commit", "-m", message);
        String commitSha = tryRevParse(repoPath, "HEAD");
        List<String> committedFiles = commitSha == null
                ? List.of()
                : new ArrayList<>(listCommitChangedPaths(repoPath, commitSha));
        Collections.sort(committedFiles);
        return new CommitResult(true, "仓库版本提交成功", committedFiles, listPendingTaskDeletions(repoPath), commitSha);
    }

    private record RemoteOriginSetup(String displayUrl, boolean remoteCreated, boolean remoteDeleted) {}

    /**
     * 推送仓库到远程：固定 HEAD SHA 显式 refspec 推送，预算内非快进可干净 rebase 后重新固定 SHA 再推。
     */
    public PushResult push(Long groupId, Long pushedBy) {
        long deadlineNanos = computePushDeadlineNanos();
        return withTimedGroupLock(groupId, deadlineNanos,
                () -> withRemoteDeadline(deadlineNanos, () -> pushUnlocked(groupId, pushedBy, deadlineNanos)));
    }

    public PushResult pushCurrentFlow(Long groupId, String flowPath, Long pushedBy) {
        return pushCurrentFlow(groupId, flowPath, pushedBy, null, false);
    }

    /**
     * 仅推送当前任务资产范围 + commitSha 指定确认提交中的非改名任务资产删除路径到远端。
     */
    public PushResult pushCurrentFlow(Long groupId, String flowPath, Long pushedBy,
                                      String commitSha, boolean includePendingDeletions) {
        long deadlineNanos = computePushDeadlineNanos();
        return withTimedGroupLock(groupId, deadlineNanos,
                () -> withRemoteDeadline(deadlineNanos,
                        () -> pushCurrentFlowUnlocked(groupId, flowPath, pushedBy, commitSha,
                                includePendingDeletions, deadlineNanos)));
    }

    private long computePushDeadlineNanos() {
        long budgetSeconds = offlineProperties.getGitPushBudgetSeconds() > 0
                ? offlineProperties.getGitPushBudgetSeconds() : 80L;
        long budgetNanos = budgetSeconds > Long.MAX_VALUE / 1_000_000_000L
                ? Long.MAX_VALUE : budgetSeconds * 1_000_000_000L;
        long now = System.nanoTime();
        return budgetNanos == Long.MAX_VALUE || now > Long.MAX_VALUE - budgetNanos ? Long.MAX_VALUE : now + budgetNanos;
    }

    private <T> T withTimedGroupLock(Long groupId, long deadlineNanos, Supplier<T> action) {
        long remainingMs = remainingPushBudgetMillis(deadlineNanos);
        Optional<T> result = repoLockManager.withLockTimed(groupId, remainingMs, action);
        if (result.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前有另一推送操作正在执行，请稍后重试");
        }
        return result.get();
    }

    private void requireReadBudget(long deadlineNanos, String stepLabel) {
        if (remainingPushBudgetMillis(deadlineNanos) <= 0) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT,
                    "推送总预算已耗尽（超时），已在" + stepLabel + "前中止操作，请稍后重试");
        }
    }

    private void requireWriteBudget(long deadlineNanos, String stepLabel) {
        if (remainingPushBudgetMillis(deadlineNanos) < REMOTE_WRITE_MIN_BUDGET_MS) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT,
                    "推送剩余时间预算不足（超时），已在" + stepLabel + "前中止远端写操作以保护历史，请稍后重试");
        }
    }

    private RemoteOriginSetup prepareRemoteOrigin(Path repoPath, Long groupId, String repoName) {
        String displayUrl = gitRemotePort.buildDisplayUrl(groupId, repoName);
        String currentRemote = getCurrentRemote(repoPath);
        currentRemote = clearStaleRemote(repoPath, currentRemote, groupId, repoName);

        boolean remoteCreated = false;
        if (currentRemote == null) {
            gitRemotePort.createRepository(groupId, repoName, true);
            runGit(repoPath, "remote", "add", "origin", displayUrl);
            remoteCreated = true;
        } else {
            if (!gitRemotePort.repositoryExists(groupId, repoName)) {
                return new RemoteOriginSetup(displayUrl, false, true);
            }
            if (hasEmbeddedHttpCredentials(currentRemote)) {
                runGit(repoPath, "remote", "set-url", "origin", displayUrl);
            }
        }
        return new RemoteOriginSetup(displayUrl, remoteCreated, false);
    }

    private PushResult pushUnlocked(Long groupId, Long pushedBy, long deadlineNanos) {
        Path repoPath = repoPath(groupId);
        ensureRepoExists(repoPath);

        String repoName = "wb-data-" + groupId;
        RemoteOriginSetup remote = prepareRemoteOrigin(repoPath, groupId, repoName);
        String branch = getCurrentBranch(repoPath);
        if (branch == null || branch.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前分支不能为空");
        }
        if (remote.remoteDeleted()) {
            return new PushResult(false, "远程仓库已不存在", remote.displayUrl(), false, true, false,
                    branch, tryRevParse(repoPath, "HEAD"), false, null);
        }

        String fixedHeadSha = tryRevParse(repoPath, "HEAD");
        if (fixedHeadSha == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前分支尚无提交，无法推送");
        }
        validateBranchName(repoPath, branch);
        String beforeSha = readOriginBranchSha(repoPath, groupId, branch);
        String fixedPushSha = fixedHeadSha;

        List<String> preDiff = safePrePushChangedPaths(repoPath, beforeSha, fixedPushSha);
        Map<String, String> preAttributed = precomputeAttributedFlows(repoPath, groupId, branch, preDiff, fixedPushSha);
        requireWriteBudget(deadlineNanos, "仓库推送");
        try {
            runRemoteGit(repoPath, gitRemotePort, groupId, "push", "origin",
                    fixedPushSha + ":refs/heads/" + branch);
        } catch (GitException ex) {
            if (!ex.isNonFastForward()) {
                throw toPushStatusException(ex);
            }
            requireWriteBudget(deadlineNanos, "非快进变基同步");
            try {
                ensureGitAuthorIdentity(repoPath);
                runRemoteGit(repoPath, gitRemotePort, groupId, "pull", "--rebase", "origin", branch);
            } catch (RuntimeException pullEx) {
                abortRebase(repoPath);
                reconcileIndexQuietly(groupId, null);
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "推送失败，已回滚拉取操作，请检查远程分支冲突或 Token 权限（" + briefGitDetail(pullEx.getMessage()) + "）",
                        pullEx);
            }
            // rebase 确实成功退出后才重新固定 HEAD SHA 再推；不盲目把认证/网络失败拿去 rebase
            String rebasedHeadSha = tryRevParse(repoPath, "HEAD");
            if (rebasedHeadSha == null) {
                abortRebase(repoPath);
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "推送失败：变基后无法读取本地提交，已中止");
            }
            fixedPushSha = rebasedHeadSha;
            requireWriteBudget(deadlineNanos, "变基后仓库推送");
            preDiff = safePrePushChangedPaths(repoPath, beforeSha, fixedPushSha);
            preAttributed = precomputeAttributedFlows(repoPath, groupId, branch, preDiff, fixedPushSha);
            try {
                runRemoteGit(repoPath, gitRemotePort, groupId, "push", "origin",
                        fixedPushSha + ":refs/heads/" + branch);
            } catch (GitException retryEx) {
                throw toPushStatusException(retryEx);
            }
        }

        return finalizeRepoPushResult(repoPath, groupId, pushedBy, branch, beforeSha, fixedPushSha,
                remote, preAttributed, deadlineNanos);
    }

    private List<String> safePrePushChangedPaths(Path repoPath, @Nullable String beforeSha, String fixedPushSha) {
        try {
            return prePushChangedPaths(repoPath, beforeSha, fixedPushSha);
        } catch (RuntimeException ex) {
            // 远端 beforeSha 对象尚未 fetch 到本地对象库时，退回本地提交自身变更路径做归属预计算（绝不阻塞推送）
            try {
                return listCommitChangedPaths(repoPath, fixedPushSha);
            } catch (RuntimeException fallbackError) {
                return List.of();
            }
        }
    }

    private PushResult finalizeRepoPushResult(Path repoPath, Long groupId, Long pushedBy, String branch,
                                              String beforeSha, String afterSha, RemoteOriginSetup remote,
                                              Map<String, String> preAttributed,
                                              long deadlineNanos) {
        PostPushOutcome outcome = finalizeAfterSuccessfulPush(
                repoPath, groupId, pushedBy, branch, beforeSha, afterSha,
                true, preAttributed, null, deadlineNanos);
        String warning = mergeWarnings(outcome.warning(), safePendingDeletionWarning(repoPath));
        return new PushResult(true, "推送成功", remote.displayUrl(), remote.remoteCreated(), false,
                true, branch, afterSha, outcome.syncTriggered(), warning);
    }

    private PushResult pushCurrentFlowUnlocked(Long groupId, String flowPath, Long pushedBy,
                                               String commitShaParam, boolean includePendingDeletions,
                                               long deadlineNanos) {
        Path repoPath = repoPath(groupId);
        ensureRepoExists(repoPath);

        String repoName = "wb-data-" + groupId;
        RemoteOriginSetup remote = prepareRemoteOrigin(repoPath, groupId, repoName);
        String branch = getCurrentBranch(repoPath);
        if (branch == null || branch.isBlank() || "HEAD".equals(branch)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前分支不能为空");
        }
        if (remote.remoteDeleted()) {
            return new PushResult(false, "远程仓库已不存在", remote.displayUrl(), false, true, false,
                    branch, tryRevParse(repoPath, "HEAD"), false, null);
        }

        String normalizedFlowPath = normalizeFlowYamlPath(flowPath);
        List<String> flowPathSpecs = resolveFlowPathSpecs(groupId, flowPath);
        String localHeadSha = tryRevParse(repoPath, "HEAD");
        if (localHeadSha == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前任务尚未提交，请先提交当前任务后再推送");
        }
        validateBranchName(repoPath, branch);

        String beforeSha = readOriginBranchSha(repoPath, groupId, branch);
        if (beforeSha != null) {
            requireReadBudget(deadlineNanos, "拉取远端分支");
            try {
                runRemoteGit(repoPath, gitRemotePort, groupId,
                        "fetch", "origin", "+refs/heads/" + branch + ":refs/remotes/origin/" + branch);
            } catch (GitException ex) {
                if (ex.isTimeout()) {
                    throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT,
                            "拉取失败：远端仓库连接超时或推送总预算已耗尽（超时），请检查网络后重试", ex);
                }
                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY, describeRemoteFailure(ex, "拉取"), ex);
            }
            String fetchedSha = tryRevParse(repoPath, "refs/remotes/origin/" + branch);
            if (fetchedSha != null) {
                beforeSha = fetchedSha;
            }
        }

        String baseForP = beforeSha != null ? beforeSha : resolveNewBranchBase(repoPath, branch, localHeadSha);
        if (baseForP == null || baseForP.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法确定推送基线提交，已中止选择性推送");
        }

        // 最终拍板：有合法且 HEAD 可达的 commitSha 时取其该提交中非改名的任务资产 D 路径；无 commitSha 额外删除集合恒为空
        Set<String> confirmedDeletionPaths = computeConfirmedDeletionPaths(repoPath, commitShaParam, localHeadSha);

        // 构造派生树 P_tree：以 B 的 tree 为基底，只替换当前任务资产范围为本地已提交 headSha 的 blob/tree，再移除确认删除路径
        String pTreeSha = buildDerivedFlowTree(repoPath, baseForP, localHeadSha, normalizedFlowPath,
                flowPathSpecs, confirmedDeletionPaths);
        List<String> pushedDiffPaths = assertPushScopeSelfCheck(
                repoPath, baseForP, pTreeSha, normalizedFlowPath, flowPathSpecs, confirmedDeletionPaths);
        boolean hasTreeDiff = !pushedDiffPaths.isEmpty();

        if (beforeSha != null && !hasTreeDiff) {
            boolean hasDirtyFlowChanges = hasFlowChangesUnlocked(groupId, flowPath);
            Map<String, String> healAttributed = precomputeAttributedFlows(
                    repoPath, groupId, branch, pushedDiffPaths, beforeSha);
            PostPushOutcome outcome = finalizeAfterSuccessfulPush(
                    repoPath, groupId, pushedBy, branch, beforeSha, beforeSha,
                    false, healAttributed, null, deadlineNanos);
            String dirtyWarning = hasDirtyFlowChanges
                    ? "当前任务存在未提交的本地修改，本次未包含在远端同步中，请提交后再推送"
                    : null;
            String warning = mergeWarnings(dirtyWarning, outcome.warning(), safePendingDeletionWarning(repoPath));
            return new PushResult(true, "当前任务在远端已是最新", remote.displayUrl(), remote.remoteCreated(), false,
                    true, branch, beforeSha, outcome.syncTriggered(), warning);
        }

        if (beforeSha != null) {
            resolvePushBase(repoPath, beforeSha, localHeadSha, normalizedFlowPath, flowPathSpecs);
        }

        String headTreeSha = tryRevParse(repoPath, localHeadSha + "^{tree}");
        String fixedPushSha;
        String sourceCommitForMeta = findRepresentativeFlowCommit(
                repoPath, baseForP, localHeadSha, normalizedFlowPath, flowPathSpecs, localHeadSha);
        if (isDirectPushEligible(repoPath, baseForP, localHeadSha, pTreeSha, headTreeSha,
                normalizedFlowPath, flowPathSpecs, confirmedDeletionPaths)) {
            fixedPushSha = localHeadSha;
        } else {
            ensureGitAuthorIdentity(repoPath);
            fixedPushSha = createCommitFromMetadata(repoPath, sourceCommitForMeta, pTreeSha, baseForP);
        }

        // 最终推送前机器自检（对实际 fixedPushSha 的 tree 再做一次，双保险）
        List<String> actualPushPaths = assertPushScopeSelfCheck(
                repoPath, baseForP, fixedPushSha, normalizedFlowPath, flowPathSpecs, confirmedDeletionPaths);
        Map<String, String> preAttributed = precomputeAttributedFlows(
                repoPath, groupId, branch, actualPushPaths, fixedPushSha);

        requireWriteBudget(deadlineNanos, "当前任务推送");
        try {
            runRemoteGit(repoPath, gitRemotePort, groupId, "push", "origin",
                    fixedPushSha + ":refs/heads/" + branch);
        } catch (GitException ex) {
            throw toPushStatusException(ex);
        }

        // git push 退出码 0 起进入纯成功收尾区：任何非关键异常只转中文 warning，绝不改写 pushed=false 或抛非 2xx
        PostPushOutcome outcome = finalizeAfterSuccessfulPush(
                repoPath, groupId, pushedBy, branch, beforeSha, fixedPushSha,
                true, preAttributed, localHeadSha, deadlineNanos);
        return new PushResult(true, "当前任务推送成功", remote.displayUrl(), remote.remoteCreated(), false,
                true, branch, fixedPushSha, outcome.syncTriggered(),
                mergeWarnings(outcome.warning(), safePendingDeletionWarning(repoPath)));
    }

    private ResponseStatusException toPushStatusException(GitException ex) {
        HttpStatus status = ex.isTimeout() ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.BAD_REQUEST;
        return new ResponseStatusException(status, describeRemoteFailure(ex, "推送"), ex);
    }

    private void resolvePushBase(Path repoPath, String beforeSha, String headSha,
                                 String normalizedFlowPath, List<String> flowPathSpecs) {
        if (isAncestor(repoPath, beforeSha, headSha)) {
            return;
        }
        String baseSha = tryMergeBase(repoPath, beforeSha, headSha);
        if (baseSha == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "远端分支与本地分支无共同祖先，请先同步仓库");
        }
        List<String> remoteChangedPaths = listChangedPathsBetween(repoPath, baseSha, beforeSha, List.of());
        if (!remoteChangedPaths.isEmpty()) {
            Set<String> localAndWorktree = new LinkedHashSet<>(listChangedPathsBetween(repoPath, baseSha, headSha, List.of()));
            localAndWorktree.addAll(listProtectedWorktreeAndIndexPaths(repoPath));
            for (String remotePath : remoteChangedPaths) {
                if (isPathInFlowScope(repoPath, headSha, remotePath, normalizedFlowPath, flowPathSpecs)) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "远端分支上当前任务已有新提交，请先同步后再推送");
                }
                if (localAndWorktree.contains(remotePath)) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "远端分支存在未同步的冲突改动，请先同步仓库后再推送");
                }
            }
        }
    }

    /**
     * 从指定的本次确认 commitSha 提取删除路径：仅取该提交相对父提交在 --no-renames 下 D 状态的任务资产路径，
     * 并排除 rename（-M 检出 R 状态）的旧路径，避免把其他任务改名推成“只删旧名、不加新名”的半边提交。
     */
    private Set<String> computeConfirmedDeletionPaths(Path repoPath, String commitShaParam, String localHeadSha) {
        if (commitShaParam == null || commitShaParam.isBlank()) {
            return Set.of();
        }
        String raw = commitShaParam.trim();
        if (!raw.matches("(?i)^(?:[0-9a-f]{40}|[0-9a-f]{64})$")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "commitSha 格式不合法，已中止推送");
        }
        String resolved = tryRevParse(repoPath, raw + "^{commit}");
        if (resolved == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "commitSha 对应的本地提交不存在，已中止推送");
        }
        if (!isAncestor(repoPath, resolved, localHeadSha)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "commitSha 不在当前分支 HEAD 历史中，已中止推送");
        }
        String parentSha = tryRevParse(repoPath, resolved + "^");
        if (parentSha == null) {
            return Set.of();
        }
        Set<String> deletions = new TreeSet<>();
        String dRaw = runGitRawUtf8(repoPath, "-c", "core.quotepath=false", "diff", "--no-renames",
                "--diff-filter=D", "--name-only", "-z", parentSha, resolved);
        for (String path : splitNullSeparated(dRaw)) {
            if (isTaskAssetPath(path)) {
                deletions.add(path);
            }
        }

        // 排除与改名新路径配对的旧路径（R 状态）：改名不是纯删除
        String nsRaw = runGitRawUtf8(repoPath, "-c", "core.quotepath=false",
                "diff", "--name-status", "-M", "-z", parentSha, resolved);
        List<String> tokens = splitNullSeparated(nsRaw);
        Set<String> renameOldPaths = new TreeSet<>();
        int i = 0;
        while (i < tokens.size()) {
            String status = tokens.get(i++);
            if (status.startsWith("R") || status.startsWith("C")) {
                if (i + 1 >= tokens.size()) {
                    break;
                }
                String oldPath = tokens.get(i++);
                i++; // newPath 跳过
                if (status.startsWith("R")) {
                    renameOldPaths.add(oldPath);
                }
            } else if (i < tokens.size()) {
                i++;
            }
        }
        deletions.removeAll(renameOldPaths);
        return Collections.unmodifiableSet(deletions);
    }

    /**
     * 派生 P 的 tree：以 baseRev（B 或新分支最优 merge-base 基线）为树基底，临时索引 read-tree <baseRev>（绝不 --empty），
     * 仅把当前任务资产范围替换为本地已提交 localHeadSha 中的 blob/tree，再移除 confirmedDeletionPaths。
     */
    private String buildDerivedFlowTree(Path repoPath, String baseRev, String localHeadSha,
                                        String normalizedFlowPath, List<String> flowPathSpecs,
                                        Set<String> confirmedDeletionPaths) {
        Path tempIndex = createTempIndexFile();
        Map<String, String> indexEnv = Map.of("GIT_INDEX_FILE", tempIndex.toString());
        try {
            runGitWithEnv(repoPath, indexEnv, "read-tree", baseRev);

            Map<String, String> baseBlobs = listTreeBlobEntries(repoPath, baseRev);
            Set<String> baseScopePaths = new TreeSet<>();
            for (String path : baseBlobs.keySet()) {
                if (isPathInFlowScope(repoPath, baseRev, path, normalizedFlowPath, flowPathSpecs)) {
                    baseScopePaths.add(path);
                }
            }
            if (!baseScopePaths.isEmpty()) {
                forceRemoveFromIndex(repoPath, indexEnv, baseScopePaths);
            }

            Map<String, String> headBlobs = listTreeBlobEntries(repoPath, localHeadSha);
            StringBuilder addInfo = new StringBuilder();
            for (Map.Entry<String, String> e : headBlobs.entrySet()) {
                String path = e.getKey();
                if (isPathInFlowScope(repoPath, localHeadSha, path, normalizedFlowPath, flowPathSpecs)) {
                    addInfo.append(e.getValue()).append('\t').append(path).append('\u0000');
                }
            }
            if (addInfo.length() > 0) {
                runGitWithEnvAndInput(repoPath, indexEnv, addInfo.toString(), "update-index", "-z", "--index-info");
            }

            if (!confirmedDeletionPaths.isEmpty()) {
                forceRemoveFromIndex(repoPath, indexEnv, confirmedDeletionPaths);
            }
            return runGitWithEnv(repoPath, indexEnv, "write-tree");
        } finally {
            deleteTempIndexQuietly(tempIndex);
        }
    }

    private void forceRemoveFromIndex(Path repoPath, Map<String, String> indexEnv, java.util.Collection<String> paths) {
        for (List<String> batch : partitionPaths(new ArrayList<>(paths))) {
            if (batch.isEmpty()) {
                continue;
            }
            String nul = String.join("\u0000", batch) + "\u0000";
            runGitWithEnvAndInput(repoPath, indexEnv, nul, "update-index", "-z", "--force-remove", "--stdin");
        }
    }

    /**
     * 强制机器自检：git diff --name-only -z --no-renames <baseRev> <target> 的每一条路径都必须在允许集合
     * （当前任务资产路径 ∪ confirmedDeletionPaths）内；越界直接抛异常中止，绝不执行 git push。
     */
    private List<String> assertPushScopeSelfCheck(Path repoPath, String baseRev, String targetRevOrTree,
                                                  String normalizedFlowPath, List<String> flowPathSpecs,
                                                  Set<String> confirmedDeletionPaths) {
        String raw = runGitRawUtf8(repoPath, "-c", "core.quotepath=false",
                "diff", "--name-only", "--no-renames", "-z", baseRev, targetRevOrTree);
        List<String> changed = splitNullSeparated(raw);
        for (String path : changed) {
            boolean allowed = confirmedDeletionPaths.contains(path)
                    || isPathInFlowScope(repoPath, targetRevOrTree, path, normalizedFlowPath, flowPathSpecs);
            if (!allowed) {
                log.error("选择性推送范围自检拦截越界路径: path={}, base={}, target={}", path, baseRev, targetRevOrTree);
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "推送范围自检未通过：检测到当前任务与本次确认删除之外的路径变更，已中止推送以保护远端分支");
            }
        }
        return changed;
    }

    private boolean isDirectPushEligible(Path repoPath, String baseForP, String headSha,
                                         String pTreeSha, String headTreeSha,
                                         String normalizedFlowPath, List<String> flowPathSpecs,
                                         Set<String> confirmedDeletionPaths) {
        if (!Objects.equals(pTreeSha, headTreeSha)) {
            return false;
        }
        if (!isAncestor(repoPath, baseForP, headSha)) {
            return false;
        }
        String merges = runGit(repoPath, "rev-list", "--min-parents=2", baseForP + ".." + headSha);
        if (!merges.isBlank()) {
            return false;
        }
        List<String> commits = runGit(repoPath, "rev-list", "--no-merges", baseForP + ".." + headSha).lines()
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        for (String commit : commits) {
            for (String changedPath : listCommitChangedPaths(repoPath, commit)) {
                boolean allowed = confirmedDeletionPaths.contains(changedPath)
                        || isPathInFlowScope(repoPath, headSha, changedPath, normalizedFlowPath, flowPathSpecs);
                if (!allowed) {
                    return false;
                }
            }
        }
        return true;
    }

    private String findRepresentativeFlowCommit(Path repoPath, String baseForP, String headSha,
                                                String normalizedFlowPath, List<String> flowPathSpecs,
                                                String fallbackCommit) {
        String picked = fallbackCommit;
        List<String> commits = runGit(repoPath, "rev-list", "--reverse", "--no-merges", baseForP + ".." + headSha)
                .lines().map(String::trim).filter(s -> !s.isEmpty()).toList();
        for (String commit : commits) {
            boolean touchesFlow = false;
            for (String p : listCommitChangedPaths(repoPath, commit)) {
                if (isPathInFlowScope(repoPath, commit, p, normalizedFlowPath, flowPathSpecs)) {
                    touchesFlow = true;
                    break;
                }
            }
            if (touchesFlow) {
                picked = commit;
            }
        }
        return picked;
    }

    /**
     * 新分支 B 基线：与 origin/main、origin/master、配置 upstream、本地 main/master、HEAD 的 merge-base 中取距 HEAD 最近者，
     * 最后回退本地 HEAD 的真实第一父提交（headSha^），绝不产出无父空树 commit-tree。
     */
    private String resolveNewBranchBase(Path repoPath, String branch, String headSha) {
        LinkedHashSet<String> candidateRefs = new LinkedHashSet<>();
        candidateRefs.add("refs/remotes/origin/main");
        candidateRefs.add("refs/remotes/origin/master");
        candidateRefs.add("@{upstream}");
        if (!OfflineBranchContext.MAIN_BRANCH.equals(branch)) {
            candidateRefs.add("refs/heads/main");
        }
        candidateRefs.add("refs/heads/master");
        candidateRefs.add("HEAD");

        List<String> mergeBases = new ArrayList<>();
        for (String ref : candidateRefs) {
            String refSha = tryRevParse(repoPath, ref);
            if (refSha == null) {
                continue;
            }
            String mb = tryMergeBase(repoPath, refSha, headSha);
            // HEAD 与自身的 merge-base 退化为 headSha 本身，不作为新分支派生基底（由真实父基线或 main merge-base 承担）
            if (mb != null && !mb.isBlank() && !mb.equals(headSha) && !mergeBases.contains(mb)) {
                mergeBases.add(mb);
            }
        }
        String best = null;
        long bestDistance = Long.MAX_VALUE;
        for (String mb : mergeBases) {
            try {
                String countStr = runGit(repoPath, "rev-list", "--count", mb + ".." + headSha).trim();
                long dist = Long.parseLong(countStr);
                if (dist < bestDistance) {
                    bestDistance = dist;
                    best = mb;
                }
            } catch (RuntimeException ignored) {
                // 尝试下一个候选 merge-base
            }
        }
        if (best != null) {
            return best;
        }
        String firstParent = tryRevParse(repoPath, headSha + "^");
        return firstParent != null ? firstParent : headSha;
    }

    private Path createTempIndexFile() {
        try {
            Path tempIndex = Files.createTempFile("wb-data-flow-idx-", ".index");
            Files.deleteIfExists(tempIndex);
            return tempIndex;
        } catch (IOException ex) {
            throw new IllegalStateException("创建临时 Git 索引失败", ex);
        }
    }

    private void deleteTempIndexQuietly(Path tempIndex) {
        if (tempIndex == null) {
            return;
        }
        try {
            Files.deleteIfExists(tempIndex);
        } catch (IOException ignored) {
            // 尽力清理
        }
        try {
            Files.deleteIfExists(tempIndex.resolveSibling(tempIndex.getFileName() + ".lock"));
        } catch (IOException ignored) {
            // 尽力清理锁残留
        }
    }

    /** 解析 git ls-tree -r -z 输出为 path -> "<mode> <blobSha>"（供 update-index --index-info 精确写入）。 */
    private Map<String, String> listTreeBlobEntries(Path repoPath, String treeRev) {
        String raw = runGitRawUtf8(repoPath, "-c", "core.quotepath=false", "ls-tree", "-r", "-z", treeRev);
        Map<String, String> result = new LinkedHashMap<>();
        for (String token : splitNullSeparated(raw)) {
            int tab = token.indexOf('\t');
            if (tab <= 0) {
                continue;
            }
            String meta = token.substring(0, tab);
            String path = token.substring(tab + 1);
            String[] parts = meta.trim().split("\\s+");
            if (parts.length >= 3 && "blob".equals(parts[1])) {
                result.put(path, parts[0] + " " + parts[2]);
            }
        }
        return result;
    }

    private void syncRealIndexForCommittedPaths(Path repoPath, String commitSha, List<String> committedFiles) {
        if (committedFiles == null || committedFiles.isEmpty()) {
            return;
        }
        Set<String> target = new LinkedHashSet<>(committedFiles);
        Map<String, String> treeBlobs = listTreeBlobEntries(repoPath, commitSha);
        StringBuilder info = new StringBuilder();
        for (String path : committedFiles) {
            String entry = treeBlobs.get(path);
            if (entry != null && target.contains(path)) {
                info.append(entry).append('\t').append(path).append('\u0000');
            } else {
                info.append("0 ").append(ZERO_OID).append('\t').append(path).append('\u0000');
            }
        }
        runGitWithEnvAndInput(repoPath, Map.of(), info.toString(), "update-index", "-z", "--index-info");
    }

    private String createCommitFromMetadata(Path repoPath, String sourceCommitSha, String treeSha, String parentCommitSha) {
        String meta = runGit(repoPath, "log", "-1", "--format=%an%x1f%ae%x1f%aI%x1f%cn%x1f%ce%x1f%cI", sourceCommitSha);
        String[] parts = meta.split("\u001f", 6);
        String message = runGit(repoPath, "log", "-1", "--format=%B", sourceCommitSha);
        if (message.isBlank()) {
            message = "update: sync offline changes";
        }
        Map<String, String> env = new java.util.LinkedHashMap<>();
        if (parts.length == 6) {
            env.put("GIT_AUTHOR_NAME", parts[0]);
            env.put("GIT_AUTHOR_EMAIL", parts[1]);
            env.put("GIT_AUTHOR_DATE", parts[2]);
            env.put("GIT_COMMITTER_NAME", parts[3]);
            env.put("GIT_COMMITTER_EMAIL", parts[4]);
            env.put("GIT_COMMITTER_DATE", parts[5]);
        }
        if (parentCommitSha == null || parentCommitSha.isBlank()) {
            throw new IllegalStateException("禁止创建无父提交的推送提交（缺少 parentCommitSha）");
        }
        return runGitWithEnvAndInput(repoPath, env, message + "\n", "commit-tree", treeSha, "-p", parentCommitSha, "-F", "-");
    }

    private String tryRevParse(Path repoPath, String ref) {
        try {
            String value = runGit(repoPath, "rev-parse", "--verify", ref);
            return value.isBlank() ? null : value;
        } catch (GitException ex) {
            return null;
        }
    }

    private boolean isAncestor(Path repoPath, String ancestor, String descendant) {
        try {
            runGit(repoPath, "merge-base", "--is-ancestor", ancestor, descendant);
            return true;
        } catch (GitException ex) {
            return false;
        }
    }

    private String tryMergeBase(Path repoPath, String left, String right) {
        try {
            String base = runGit(repoPath, "merge-base", left, right);
            return base.isBlank() ? null : base;
        } catch (GitException ex) {
            return null;
        }
    }

    /**
     * 重建远程仓库（远程仓库已被删除）并推送：固定 SHA 推送 + 与仓库推送共用的幂等/兜底收尾。
     */
    public PushResult rebuild(Long groupId, Long pushedBy) {
        long deadlineNanos = computePushDeadlineNanos();
        return withTimedGroupLock(groupId, deadlineNanos,
                () -> withRemoteDeadline(deadlineNanos, () -> rebuildUnlocked(groupId, pushedBy, deadlineNanos)));
    }

    private PushResult rebuildUnlocked(Long groupId, Long pushedBy, long deadlineNanos) {
        Path repoPath = repoPath(groupId);
        ensureRepoExists(repoPath);

        String repoName = "wb-data-" + groupId;
        String currentRemote = getCurrentRemote(repoPath);
        if (currentRemote != null) {
            runGit(repoPath, "remote", "remove", "origin");
        }

        gitRemotePort.createRepository(groupId, repoName, true);
        String displayUrl = gitRemotePort.buildDisplayUrl(groupId, repoName);
        runGit(repoPath, "remote", "add", "origin", displayUrl);

        String branch = getCurrentBranch(repoPath);
        String fixedPushSha = tryRevParse(repoPath, "HEAD");
        if (branch == null || branch.isBlank() || fixedPushSha == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前分支无可推送提交，无法重建推送");
        }
        validateBranchName(repoPath, branch);

        requireWriteBudget(deadlineNanos, "重建远程仓库后首次推送");
        List<String> preDiffPaths = listCommitChangedPaths(repoPath, fixedPushSha);
        Map<String, String> preAttributed = precomputeAttributedFlows(
                repoPath, groupId, branch, preDiffPaths, fixedPushSha);
        try {
            runRemoteGit(repoPath, gitRemotePort, groupId, "push", "origin",
                    fixedPushSha + ":refs/heads/" + branch);
        } catch (GitException ex) {
            throw toPushStatusException(ex);
        }

        PostPushOutcome outcome = finalizeAfterSuccessfulPush(
                repoPath, groupId, pushedBy, branch, null, fixedPushSha,
                true, preAttributed, null, deadlineNanos);
        String warning = mergeWarnings(outcome.warning(), safePendingDeletionWarning(repoPath));
        return new PushResult(true, "推送成功", displayUrl, true, false,
                true, branch, fixedPushSha, outcome.syncTriggered(), warning);
    }

    @Autowired
    public void setApplicationEventPublisher(ApplicationEventPublisher applicationEventPublisher) {
        this.applicationEventPublisher = applicationEventPublisher == null ? event -> {} : applicationEventPublisher;
    }

    @Autowired(required = false)
    public void setOfflineFlowIndexService(@Nullable OfflineFlowIndexService offlineFlowIndexService) {
        this.offlineFlowIndexService = offlineFlowIndexService;
    }

    private void reconcileIndex(Long groupId) {
        if (offlineFlowIndexService != null) {
            offlineFlowIndexService.reconcileGroup(groupId);
        }
    }

    public String readRemoteBranchSha(Long groupId, String branch) {
        return repoLockManager.withBranchReadLock(groupId, branch,
                () -> readOriginBranchSha(primaryRepoPath(groupId), groupId, branch));
    }

    /**
     * 读取远端分支 HEAD：仅在 ls-remote 退出码 0 且目标 ref 不存在时返回 null；
     * 超时、认证失败、5xx 等任何命令失败均抛出带中文原因的 ResponseStatusException，绝不冒充分支不存在。
     */
    String readOriginBranchSha(Path repoPath, Long groupId, String branch) {
        if (branch == null || branch.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前分支不能为空");
        }
        String normalizedBranch = branch.trim();
        validateBranchName(repoPath, normalizedBranch);
        String expectedRef = "refs/heads/" + normalizedBranch;
        String output;
        try {
            output = runRemoteGit(repoPath, gitRemotePort, groupId,
                    "ls-remote", "--exit-code", "--heads", "origin", expectedRef);
        } catch (GitException ex) {
            // 使用 --exit-code 时：退出码 2 且无 stdout/stderr 错误输出才是「远端分支确实不存在」
            if (ex.exitCode() == 2 && (ex.getMessage() == null || ex.getMessage().isBlank())) {
                return null;
            }
            if (ex.isTimeout()) {
                throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT,
                        "无法连接远端仓库或读取分支超时，请检查网络后重试", ex);
            }
            String detail = briefGitDetail(ex.getMessage());
            String reason = "无法读取远端分支状态（" + (ex.isAuthFailure() ? "认证失败或权限不足" : "远端连接或仓库错误")
                    + "），请检查网络与 Git Token 后重试" + (detail.isEmpty() ? "" : "：" + detail);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, reason, ex);
        }
        if (output == null) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "读取远端分支返回格式异常，已中止操作以保护提交历史");
        }
        String normalizedOut = output.replaceAll("[\\r\\n]+$", "");
        if (normalizedOut.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "读取远端分支返回格式异常，已中止操作以保护提交历史");
        }
        String[] lines = normalizedOut.split("\n", -1);
        if (lines.length != 1) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "读取远端分支返回格式异常，已中止操作以保护提交历史");
        }
        String line = lines[0].endsWith("\r") ? lines[0].substring(0, lines[0].length() - 1) : lines[0];
        Pattern strict = Pattern.compile("^([0-9a-f]{40}|[0-9a-f]{64})\\t" + Pattern.quote(expectedRef) + "$");
        Matcher matcher = strict.matcher(line);
        if (!matcher.matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "读取远端分支返回格式异常，已中止操作以保护提交历史");
        }
        return matcher.group(1);
    }

    private record PostPushOutcome(boolean syncTriggered, String warning) {}

    private static final class PushStepTimeoutException extends RuntimeException {
        PushStepTimeoutException(String label) {
            super(label);
        }
    }

    /**
     * 在独立守护线程上执行可能访问外部 HTTP / DB 的收尾步骤，并以剩余预算限时等待；
     * 超时不阻塞响应，Future.cancel(true) 中断工作线程，绝不把已成功的 git push 改写为失败。
     */
    private <T> T callWithBudget(long deadlineNanos, String label, Supplier<T> action) {
        long remainingMs = deadlineNanos == Long.MAX_VALUE ? Long.MAX_VALUE : remainingPushBudgetMillis(deadlineNanos);
        if (remainingMs <= 0) {
            throw new PushStepTimeoutException(label);
        }
        FutureTask<T> task = new FutureTask<>(action::get);
        Thread worker = new Thread(task, "wb-push-post-step");
        worker.setDaemon(true);
        worker.start();
        try {
            return task.get(remainingMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            task.cancel(true);
            throw new PushStepTimeoutException(label);
        } catch (InterruptedException ex) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw new RuntimeException("推送收尾步骤被中断: " + label, ex);
        } catch (CancellationException ex) {
            throw new PushStepTimeoutException(label);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(cause);
        }
    }

    private static void rethrowIfFatal(Throwable t) {
        if (t instanceof Error err) {
            throw err;
        }
    }

    private static String safeDetail(Throwable ex) {
        String msg = ex.getMessage();
        return msg == null ? "" : briefGitDetail(msg);
    }

    /**
     * 推送成功（或远端已是最新需要幂等自愈）后的统一收尾：
     * 更新远程跟踪引用与本地安全对齐、发布记录幂等查询/补写、事件发布、同步状态确认、残留删除提示；
     * 每一步独立 try/catch 非致命 Throwable + 限时预算，绝不抛出导致 HTTP 非 2xx 或把 pushed 改回 false。
     */
    private PostPushOutcome finalizeAfterSuccessfulPush(Path repoPath, Long groupId, Long pushedBy, String branch,
                                                        @Nullable String beforeSha, String afterSha,
                                                        boolean didGitPush,
                                                        Map<String, String> precomputedAttributedFlows,
                                                        @Nullable String localHeadShaBeforePush,
                                                        long deadlineNanos) {
        List<String> warnings = new ArrayList<>();

        // 1) 更新 refs/remotes/origin/<branch> 与分支 upstream 配置（独立 try/catch）
        try {
            runGit(repoPath, "update-ref", "refs/remotes/origin/" + branch, afterSha);
            runGit(repoPath, "config", "branch.\"" + branch + "\".remote", "origin");
            runGit(repoPath, "config", "branch.\"" + branch + "\".merge", "refs/heads/" + branch);
        } catch (Throwable t) {
            rethrowIfFatal(t);
            log.warn("推送成功后更新远程跟踪引用未完成: branch={}, afterSha={}", branch, afterSha, t);
            warnings.add("代码已推送成功到远端，但本地远程跟踪引用未更新成功，请稍后执行仓库同步");
        }

        // 2) 本地分支对齐（仅任务推送 didGitPush 时尝试安全非强制对齐；绝不覆盖脏工作区/索引/未跟踪/忽略文件）
        if (didGitPush && localHeadShaBeforePush != null) {
            try {
                String alignWarn = alignLocalBranchSafelyAfterPush(
                        repoPath, groupId, branch, localHeadShaBeforePush, afterSha);
                if (alignWarn != null && !alignWarn.isBlank()) {
                    warnings.add(alignWarn);
                }
            } catch (Throwable t) {
                rethrowIfFatal(t);
                log.warn("推送成功后本地分支对齐未完成: branch={}, afterSha={}", branch, afterSha, t);
                warnings.add("远端已推送成功，本地分支因工作区存在未提交或未跟踪内容未自动重写对齐，请在需要时使用仓库推送或手动同步");
            }
            reconcileIndexQuietly(groupId, warnings);
        } else {
            // 仓库推送 rebase 后工作区已由 git 自身安全更新，做索引数据库尽力同步
            reconcileIndexQuietly(groupId, warnings);
        }

        // 3) 发布记录与事件：幂等查询 (groupId, branch, afterSha)
        boolean lookupFailed = false;
        OfflinePublishHistoryPort.ExistingPublishRecord existing = null;
        try {
            existing = callWithBudget(deadlineNanos, "findPublishRecord",
                    () -> publishHistoryPort.findPublishRecord(groupId, branch, afterSha));
        } catch (Throwable t) {
            rethrowIfFatal(t);
            lookupFailed = true;
            log.warn("推送成功后查询发布记录失败: groupId={}, branch={}, afterSha={}", groupId, branch, afterSha, t);
            warnings.add("代码已推送成功到远端，但发布记录状态查询失败，为避免重复写入未重复记录，请稍后在同步设置中查看或手动触发同步");
        }

        String eventKey = deliveredEventKey(groupId, branch, afterSha);
        if (!lookupFailed && existing != null && existing.id() != null) {
            // 已有同 SHA 记录 → 绝不重复 insert
            Long recordId = existing.id();
            boolean recordSyncTriggered = false;
            OfflinePublishHistoryPort.PushSyncStatus earlyStatus = null;
            boolean earlyQueryFailed = false;
            try {
                earlyStatus = callWithBudget(deadlineNanos, "resolvePostPushSync(pre)",
                        () -> publishHistoryPort.resolvePostPushSync(groupId, branch, recordId, false, null));
            } catch (Throwable t) {
                rethrowIfFatal(t);
                earlyQueryFailed = true;
                log.warn("查询已有发布记录的同步状态失败: recordId={}", recordId, t);
            }

            if (earlyQueryFailed) {
                warnings.add("代码已推送成功，但自动同步触发结果未确认，请在同步设置中查看或手动触发同步");
                return new PostPushOutcome(false, mergeWarnings(warnings.toArray(String[]::new)));
            }
            boolean syncEnabled = earlyStatus != null && earlyStatus.syncEnabled();
            boolean alreadyTriggered = deliveredEventKeys.contains(eventKey)
                    || (earlyStatus != null
                    ? earlyStatus.syncTriggered() || existing.syncTriggered()
                    : existing.syncTriggered());
            if (earlyStatus != null && !syncEnabled) {
                // 同步未开启的正常情况：不补发事件，syncTriggered=false, warning 不含同步告警
                return new PostPushOutcome(false, mergeWarnings(warnings.toArray(String[]::new)));
            }
            if (alreadyTriggered) {
                recordSyncTriggered = true;
                return new PostPushOutcome(recordSyncTriggered, mergeWarnings(warnings.toArray(String[]::new)));
            }
            if (!syncEnabled && earlyStatus == null) {
                // Mockito 未桩默认 null 状态且未触发：保守不补发（避免无同步配置时误发事件）
                return new PostPushOutcome(false, mergeWarnings(warnings.toArray(String[]::new)));
            }

            // 记录存在且同步开启但尚未触发过同步执行 → 补发事件尝试自愈触发
            EventStepResult eventResult = publishEventBounded(groupId, branch, beforeSha, afterSha, recordId, deadlineNanos, warnings);
            if (eventResult.published()) {
                deliveredEventKeys.add(eventKey);
            }
            if (eventResult.timedOut()) {
                return new PostPushOutcome(false, mergeWarnings(warnings.toArray(String[]::new)));
            }
            OfflinePublishHistoryPort.PushSyncStatus syncStatus = resolveSyncStatusBounded(
                    groupId, branch, recordId, eventResult.published(), null, deadlineNanos, warnings);
            boolean syncTriggered = syncStatus != null && syncStatus.syncTriggered();
            appendSyncNotTriggeredWarning(syncStatus, warnings);
            return new PostPushOutcome(syncTriggered, mergeWarnings(warnings.toArray(String[]::new)));
        }

        if (lookupFailed) {
            return new PostPushOutcome(false, mergeWarnings(warnings.toArray(String[]::new)));
        }

        // 4) 无既有记录（新 SHA 或上次写记录失败）：写发布记录与发事件相互独立，互不阻塞；
        //    同一 (groupId, branch, afterSha) 已成功投递过事件时重试仅补写记录，不重复发事件
        Long publishRecordId = null;
        try {
            publishRecordId = callWithBudget(deadlineNanos, "recordPushWithFlows",
                    () -> publishHistoryPort.recordPushWithFlows(
                            groupId, pushedBy, branch, beforeSha, afterSha, precomputedAttributedFlows));
        } catch (Throwable t) {
            rethrowIfFatal(t);
            String detail = safeDetail(t);
            log.warn("推送已成功但写入发布记录失败: groupId={}, branch={}, afterSha={}", groupId, branch, afterSha, t);
            warnings.add("推送已成功到远端，但发布记录写入失败"
                    + (detail.isEmpty() ? "" : "（" + detail + "）")
                    + "，请稍后在同步设置中查看同步状态或手动触发同步");
        }

        if (deliveredEventKeys.contains(eventKey)) {
            OfflinePublishHistoryPort.PushSyncStatus syncStatus = resolveSyncStatusBounded(
                    groupId, branch, publishRecordId, true, null, deadlineNanos, warnings);
            boolean syncTriggered = syncStatus != null && syncStatus.syncTriggered();
            appendSyncNotTriggeredWarning(syncStatus, warnings);
            return new PostPushOutcome(syncTriggered, mergeWarnings(warnings.toArray(String[]::new)));
        }

        EventStepResult eventResult = publishEventBounded(groupId, branch, beforeSha, afterSha,
                publishRecordId, deadlineNanos, warnings);
        if (eventResult.published()) {
            deliveredEventKeys.add(eventKey);
        }
        if (!eventResult.timedOut()) {
            OfflinePublishHistoryPort.PushSyncStatus syncStatus = resolveSyncStatusBounded(
                    groupId, branch, publishRecordId, eventResult.published(), null, deadlineNanos, warnings);
            boolean syncTriggered = syncStatus != null && syncStatus.syncTriggered();
            appendSyncNotTriggeredWarning(syncStatus, warnings);
            return new PostPushOutcome(syncTriggered, mergeWarnings(warnings.toArray(String[]::new)));
        }
        return new PostPushOutcome(false, mergeWarnings(warnings.toArray(String[]::new)));
    }

    private static String deliveredEventKey(Long groupId, String branch, String afterSha) {
        return groupId + "\0" + branch + "\0" + afterSha;
    }

    private record EventStepResult(boolean published, boolean timedOut) {}

    private EventStepResult publishEventBounded(Long groupId, String branch, @Nullable String beforeSha, String afterSha,
                                                @Nullable Long publishRecordId, long deadlineNanos, List<String> warnings) {
        try {
            callWithBudget(deadlineNanos, "publishGitRepoPushedEvent",
                    () -> {
                        applicationEventPublisher.publishEvent(
                                new GitRepoPushedEvent(publishRecordId, groupId, branch, beforeSha, afterSha));
                        return Boolean.TRUE;
                    });
            return new EventStepResult(true, false);
        } catch (PushStepTimeoutException timeout) {
            log.warn("推送已成功但事件发布未在剩余预算内完成: groupId={}, branch={}, afterSha={}", groupId, branch, afterSha);
            warnings.add("代码已推送成功到远端，但同步触发结果未在时限内确认，请到同步设置查看（也可手动触发同步）");
            return new EventStepResult(false, true);
        } catch (Throwable t) {
            rethrowIfFatal(t);
            String detail = safeDetail(t);
            log.warn("推送已成功但发布 GitRepoPushedEvent 异常: groupId={}, branch={}, afterSha={}",
                    groupId, branch, afterSha, t);
            warnings.add("推送已成功到远端，但自动同步事件处理异常"
                    + (detail.isEmpty() ? "" : "（" + detail + "）") + "，请在同步设置中查看或手动触发同步");
            return new EventStepResult(false, false);
        }
    }

    @Nullable
    private OfflinePublishHistoryPort.PushSyncStatus resolveSyncStatusBounded(
            Long groupId, String branch, @Nullable Long publishRecordId, boolean eventPublished,
            @Nullable String listenerError, long deadlineNanos, List<String> warnings) {
        try {
            return callWithBudget(deadlineNanos, "resolvePostPushSync",
                    () -> publishHistoryPort.resolvePostPushSync(
                            groupId, branch, publishRecordId, eventPublished, listenerError));
        } catch (PushStepTimeoutException timeout) {
            log.warn("查询推送后同步状态超预算未完成: groupId={}, branch={}", groupId, branch);
            warnings.add("代码已推送成功到远端，但自动同步触发结果未在时限内确认，请到同步设置查看（也可手动触发同步）");
            return null;
        } catch (Throwable t) {
            rethrowIfFatal(t);
            log.warn("查询推送后自动同步状态失败: groupId={}, branch={}", groupId, branch, t);
            warnings.add("代码已推送成功，但自动同步触发结果未确认，请在同步设置中查看或手动触发同步");
            return null;
        }
    }

    private void appendSyncNotTriggeredWarning(@Nullable OfflinePublishHistoryPort.PushSyncStatus syncStatus,
                                               List<String> warnings) {
        if (syncStatus == null) {
            return;
        }
        if (syncStatus.syncEnabled() && !syncStatus.syncTriggered()) {
            String reason = syncStatus.failureReason() == null || syncStatus.failureReason().isBlank()
                    ? "" : "：" + syncStatus.failureReason();
            warnings.add("推送已成功到远端，但自动同步未完成触发" + reason + "，可在同步设置中查看或手动触发同步");
        }
    }

    /**
     * 在推送收尾阶段尝试安全快进对齐本地 HEAD 前的钩子（用于并发竞态回归测试）。
     */
    protected void beforeLocalBranchAlignRefUpdate(Path repoPath, String targetBranch) {
    }

    /**
     * 本地分支安全对齐（仅允许纯快进且 tree 完全一致时的无写入 CAS 更新）：
     * - 不执行 merge-tree / commit-tree / read-tree，不创建合成合并提交，不改写 index 或 worktree 字节；
     * - 仅当 L 仍为 HEAD 当前值、L 是 P 的祖先且 L^{tree} == P^{tree} 时，通过 CAS update-ref 直接快进到 P；
     * - 其余情况（不同 tree、分叉历史、并发 HEAD 变更）一律保留本地 HEAD/index/worktree 原状并返回中文 warning。
     */
    @Nullable
    private String alignLocalBranchSafelyAfterPush(Path repoPath, Long groupId, String branch,
                                                   String localHeadSha, String pushedSha) {
        try {
            String currentHead = tryRevParse(repoPath, "HEAD");
            if (currentHead == null || !currentHead.equals(localHeadSha)) {
                if (currentHead != null && currentHead.equals(pushedSha)) {
                    return null;
                }
                return "远端已推送成功，但本地分支 HEAD 在推送期间发生并发变化（CAS 保护未覆盖），本地分支与工作区保持原状";
            }
            if (localHeadSha.equals(pushedSha)) {
                return null;
            }

            beforeLocalBranchAlignRefUpdate(repoPath, branch);
            String headAfterHook = tryRevParse(repoPath, "HEAD");
            if (headAfterHook == null || !headAfterHook.equals(localHeadSha)) {
                if (headAfterHook != null && headAfterHook.equals(pushedSha)) {
                    return null;
                }
                return "远端已推送成功，但本地分支 HEAD 在推送期间发生并发变化（CAS 保护未覆盖），本地分支与工作区保持原状";
            }

            if (!isAncestor(repoPath, localHeadSha, pushedSha)) {
                return "远端已推送成功，本地分支与远端存在分叉或包含其他未推送提交，未重写本地分支与工作区，可通过仓库推送或手动同步处理";
            }

            String localTreeSha = tryRevParse(repoPath, localHeadSha + "^{tree}");
            String pushedTreeSha = tryRevParse(repoPath, pushedSha + "^{tree}");
            if (localTreeSha == null || pushedTreeSha == null || !localTreeSha.equals(pushedTreeSha)) {
                return "远端已推送成功，本地分支与已推送提交的文件树不同，未改写索引或工作区，可通过仓库推送或手动同步对齐";
            }

            // 纯快进且 tree 完全一致：只做 CAS ref 更新，绝不写入 index 或 worktree，也不创建双父合并提交
            runGit(repoPath, "update-ref", "HEAD", pushedSha, localHeadSha);
            return null;
        } catch (Throwable t) {
            rethrowIfFatal(t);
            log.warn("推送成功后本地分支对齐异常（保持现状不强制重试）: branch={}", branch, t);
            return "远端已推送成功，本地分支因工作区存在未提交或未跟踪内容或本地写入冲突未自动重写对齐，请在需要时使用仓库推送或手动同步";
        }
    }

    @Nullable
    private String unpushedOtherHistoryNote(Path repoPath, String pushedSha) {
        try {
            String headNow = tryRevParse(repoPath, "HEAD");
            if (headNow == null || headNow.equals(pushedSha)) {
                return null;
            }
            String revList = runGit(repoPath, "rev-list", pushedSha + ".." + headNow);
            if (revList.isBlank()) {
                return null;
            }
            List<String> diffPaths = listChangedPathsBetween(repoPath, pushedSha, headNow, List.of());
            boolean anyNonTaskPath = diffPaths.stream().anyMatch(p -> !isTaskAssetPath(p));
            if (anyNonTaskPath || !diffPaths.isEmpty()) {
                return "本地分支还有其他未推送历史变更未包含在本次单任务推送中，可通过仓库推送统一推送";
            }
        } catch (Throwable t) {
            rethrowIfFatal(t);
            // 仅提示性信息，探测失败不误报
        }
        return null;
    }

    private boolean overlapsProtectedPath(String planned, List<String> protectedPaths) {
        if (planned == null || planned.isEmpty()) {
            return false;
        }
        for (String rawProtected : protectedPaths) {
            if (rawProtected == null || rawProtected.isEmpty()) {
                continue;
            }
            String p = rawProtected.replace('\\', '/');
            while (p.endsWith("/")) {
                p = p.substring(0, p.length() - 1);
            }
            if (p.isEmpty()) {
                continue;
            }
            if (planned.equals(p) || planned.startsWith(p + "/") || p.startsWith(planned + "/")) {
                return true;
            }
        }
        return false;
    }

    private List<String> listProtectedWorktreeAndIndexPaths(Path repoPath) {
        Set<String> protectedPaths = new LinkedHashSet<>();
        String statusRaw = runGitRawUtf8(repoPath, "-c", "core.quotepath=false",
                "status", "--porcelain=v2", "-z", "--untracked-files=all");
        for (GitPorcelainStatus.Entry entry : GitPorcelainStatus.parse(statusRaw)) {
            if (entry.kind() != '#') {
                protectedPaths.add(entry.path());
                if (entry.origPath() != null) {
                    protectedPaths.add(entry.origPath());
                }
            }
        }
        String ignoredRaw = runGitRawUtf8(repoPath, "ls-files", "--others", "--ignored", "--exclude-standard", "-z");
        protectedPaths.addAll(splitNullSeparated(ignoredRaw));
        return List.copyOf(protectedPaths);
    }

    private List<String> listChangedPathsBetween(Path repoPath, String fromRev, String toRev, List<String> pathSpecs) {
        String raw = runGitRawUtf8(repoPath, "-c", "core.quotepath=false",
                "diff", "--name-only", "--no-renames", "-z", fromRev, toRev);
        List<String> paths = splitNullSeparated(raw);
        if (pathSpecs == null || pathSpecs.isEmpty()) {
            return paths;
        }
        List<String> filtered = new ArrayList<>();
        for (String p : paths) {
            if (pathBelongsToFlowExact(p, pathSpecs)) {
                filtered.add(p);
            }
        }
        return filtered;
    }

    private List<String> listCommitChangedPaths(Path repoPath, String commitSha) {
        String raw = runGitRawUtf8(repoPath, "-c", "core.quotepath=false",
                "diff-tree", "--root", "--no-renames", "--no-commit-id", "--name-only", "-z", "-r", commitSha);
        return splitNullSeparated(raw).stream().distinct().toList();
    }

    private List<String> prePushChangedPaths(Path repoPath, @Nullable String beforeSha, String afterSha) {
        return beforeSha == null
                ? listCommitChangedPaths(repoPath, afterSha)
                : listChangedPathsBetween(repoPath, beforeSha, afterSha, List.of());
    }

    private Map<String, String> precomputeAttributedFlows(Path repoPath, Long groupId, String branch,
                                                          List<String> changedPaths, String pushedSha) {
        if (changedPaths == null || changedPaths.isEmpty() || pushedSha == null) {
            return Map.of();
        }
        try {
            Map<String, String> flowToSha = new LinkedHashMap<>();
            Map<String, String> flowIdCache = new java.util.HashMap<>();
            for (String path : changedPaths) {
                String flowPath = resolveFlowPathForChangedFile(
                        path, repoPath, groupId, branch, offlineFlowIndexService, flowIdCache);
                if (flowPath != null) {
                    flowToSha.putIfAbsent(flowPath, pushedSha);
                }
            }
            return flowToSha;
        } catch (Throwable t) {
            rethrowIfFatal(t);
            log.warn("预计算推送任务归属索引失败（不影响推送）: {}", t.getMessage());
            return Map.of();
        }
    }

    private void reconcileIndexQuietly(Long groupId, @Nullable List<String> warnings) {
        try {
            reconcileIndex(groupId);
        } catch (Throwable t) {
            rethrowIfFatal(t);
            log.warn("推送后同步任务索引数据库失败: groupId={}", groupId, t);
            if (warnings != null) {
                warnings.add("代码已推送成功到远端，但本地任务索引刷新未完成，请稍后刷新仓库状态");
            }
        }
    }

    private String safePendingDeletionWarning(Path repoPath) {
        try {
            return pendingDeletionWarning(repoPath);
        } catch (Throwable t) {
            rethrowIfFatal(t);
            log.warn("查询本地未提交删除列表失败（不影响已成功推送结果）: {}", t.getMessage());
            return "代码已推送成功到远端，但查询本地未提交删除文件列表失败，请稍后检查仓库状态";
        }
    }

    private String pendingDeletionWarning(Path repoPath) {
        List<String> pending = listPendingTaskDeletions(repoPath);
        if (pending.isEmpty()) {
            return null;
        }
        return "本地有 " + pending.size() + " 个未提交删除文件（如 "
                + String.join("、", pending.subList(0, Math.min(3, pending.size())))
                + "），单任务推送未包含，如需远端删除请在提交弹窗勾选包含";
    }

    private static String mergeWarnings(String... parts) {
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        if (parts != null) {
            for (String part : parts) {
                if (part != null && !part.isBlank()) {
                    merged.add(part.trim());
                }
            }
        }
        return merged.isEmpty() ? null : String.join("；", merged);
    }

    static Map<String, String> mapLogOutputToFlowAttributions(String logOutput,
                                                              Path repoPath,
                                                              Long groupId,
                                                              @Nullable String branch,
                                                              @Nullable OfflineFlowIndexService indexService) {
        if (logOutput == null || logOutput.isBlank()) {
            return Map.of();
        }
        Map<String, String> flowToSha = new LinkedHashMap<>();
        Map<String, String> flowIdCache = new java.util.HashMap<>();
        String currentSha = null;
        for (String rawLine : logOutput.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("__COMMIT__:")) {
                currentSha = line.substring("__COMMIT__:".length()).trim();
                continue;
            }
            if (currentSha == null || currentSha.isEmpty()) {
                continue;
            }
            String flowPath = resolveFlowPathForChangedFile(line, repoPath, groupId, branch, indexService, flowIdCache);
            if (flowPath != null) {
                flowToSha.putIfAbsent(flowPath, currentSha);
            }
        }
        return flowToSha;
    }

    @Nullable
    private static String resolveFlowPathForChangedFile(String changedPath,
                                                        Path repoPath,
                                                        Long groupId,
                                                        @Nullable String branch,
                                                        @Nullable OfflineFlowIndexService indexService,
                                                        Map<String, String> flowIdCache) {
        String normalized = changedPath.replace('\\', '/');
        if (normalized.startsWith("_flows/")) {
            if (normalized.endsWith("/flow.yaml") && normalized.length() > "_flows//flow.yaml".length()) {
                return normalized;
            }
            int lastSlash = normalized.lastIndexOf('/');
            if (lastSlash > "_flows".length()) {
                String dir = normalized.substring(0, lastSlash);
                String candidate = dir + "/flow.yaml";
                if (Files.isRegularFile(repoPath.resolve(candidate))) {
                    return candidate;
                }
            }
            return null;
        }
        if (normalized.startsWith("scripts/")) {
            String rest = normalized.substring("scripts/".length());
            int end = rest.lastIndexOf('/');
            while (end > 0) {
                String sub = rest.substring(0, end);
                String candidate = "_flows/" + sub + "/flow.yaml";
                if (Files.isRegularFile(repoPath.resolve(candidate))) {
                    return candidate;
                }
                end = sub.lastIndexOf('/');
            }
            return null;
        }
        String flowId = null;
        if (normalized.startsWith("transfers/")) {
            String rest = normalized.substring("transfers/".length());
            int slash = rest.indexOf('/');
            flowId = slash > 0 ? rest.substring(0, slash) : rest;
        } else if (normalized.startsWith(".wb-data/kestra-flows/") && normalized.endsWith(".yaml")) {
            flowId = normalized.substring(".wb-data/kestra-flows/".length(), normalized.length() - ".yaml".length());
        }
        if (flowId == null || flowId.isBlank()) {
            return null;
        }
        if (flowIdCache.containsKey(flowId)) {
            return flowIdCache.get(flowId);
        }
        String resolved = null;
        if (indexService != null && indexService.isEnabled()) {
            resolved = indexService.findFlowPath(groupId, branch, flowId);
        }
        if (resolved == null) {
            Path direct = repoPath.resolve("_flows").resolve(flowId).resolve("flow.yaml");
            if (Files.isRegularFile(direct)) {
                resolved = "_flows/" + flowId + "/flow.yaml";
            }
        }
        flowIdCache.put(flowId, resolved);
        return resolved;
    }

    /** 获取当前 remote URL（不含 token） */
    public String getRemoteUrl(Long groupId) {
        if (!gitRemotePort.isConfigured(groupId)) {
            return null;
        }
        Path repoPath = primaryRepoPath(groupId);
        String remote = getCurrentRemote(repoPath);
        if (remote == null) {
            return null;
        }
        return gitRemotePort.buildDisplayUrl(groupId, "wb-data-" + groupId);
    }

    /** 是否已关联远程仓库 */
    public boolean hasRemote(Long groupId) {
        Path repoPath = primaryRepoPath(groupId);
        return getCurrentRemote(repoPath) != null;
    }

    /** 检测旧 remote 是否指向当前 provider/base_url/owner，错误则清理 */
    private String clearStaleRemote(Path repoPath, String currentRemote, Long groupId, String repoName) {
        if (currentRemote == null) {
            return null;
        }

        if (!isConfiguredRemote(currentRemote, groupId, repoName)) {
            runGit(repoPath, "remote", "remove", "origin");
            return null;
        }
        return currentRemote;
    }

    private boolean isConfiguredRemote(String currentRemote, Long groupId, String repoName) {
        String current = canonicalRemoteUrl(currentRemote);
        return !current.isBlank()
                && current.equals(canonicalRemoteUrl(gitRemotePort.buildDisplayUrl(groupId, repoName)));
    }

    private String canonicalRemoteUrl(String remoteUrl) {
        if (remoteUrl == null || remoteUrl.isBlank()) {
            return "";
        }
        try {
            java.net.URI uri = new java.net.URI(stripCredentials(remoteUrl.trim()));
            String scheme = uri.getScheme();
            if (scheme == null || scheme.isBlank()) {
                return remoteUrl.trim();
            }
            String path = uri.getPath() == null ? "" : uri.getPath().replaceAll("/+$", "");
            if (path.endsWith(".git")) {
                path = path.substring(0, path.length() - 4);
            }
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
            int port = uri.getPort();
            if ("file".equalsIgnoreCase(scheme)) {
                return "file:" + path;
            }
            return scheme.toLowerCase() + "://" + host + (port >= 0 ? ":" + port : "") + path;
        } catch (Exception ex) {
            return remoteUrl.trim();
        }
    }

    private void abortRebase(Path repoPath) {
        try {
            runGit(repoPath, "rebase", "--abort");
        } catch (RuntimeException ignored) {
            // Pull may fail before a rebase starts; in that case there is nothing to abort.
        }
    }
}
