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
import java.util.Set;
import java.util.TreeSet;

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

    public record CommitResult(boolean success, String message, List<String> committedFiles, List<String> pendingDeletions) {
        public CommitResult(boolean success, String message) {
            this(success, message, List.of(), List.of());
        }
    }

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
     * 提交当前任务 关联文件的改动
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
        List<String> trackedFiles = resolveFlowTrackedFiles(repoPath, groupId, flowPath);

        List<String> pendingDeletionsBefore = includePendingDeletions ? listPendingTaskDeletions(repoPath) : List.of();
        ensureNoOutOfScopeStagedChanges(repoPath, trackedFiles, pendingDeletionsBefore);

        String scopedStatus = trackedFiles.isEmpty()
                ? ""
                : runGitWithPaths(repoPath, List.of("status", "--porcelain"), trackedFiles).trim();
        if (scopedStatus.isEmpty() && pendingDeletionsBefore.isEmpty()) {
            return new CommitResult(true, "当前任务 暂无改动需提交", List.of(), listPendingTaskDeletions(repoPath));
        }

        ensureGitAuthorIdentity(repoPath);
        for (List<String> batch : partitionPaths(trackedFiles)) {
            runGitWithPaths(repoPath, List.of("add", "-A"), batch);
        }
        List<String> worktreeDeletionsToStage = pendingDeletionsBefore.stream()
                .filter(path -> !Files.exists(repoPath.resolve(path)))
                .toList();
        for (List<String> batch : partitionPaths(worktreeDeletionsToStage)) {
            // 仅按已确认删除的精确文件路径暂存删除，绝不使用目录级 git add -u 波及其他任务修改
            runGitWithPaths(repoPath, List.of("add", "-A"), batch);
        }

        String staged = runGit(repoPath, "-c", "core.quotepath=false", "diff", "--cached", "--name-only", "-z");
        if (staged.isBlank()) {
            return new CommitResult(true, "当前任务 暂无改动需提交", List.of(), listPendingTaskDeletions(repoPath));
        }
        List<String> committedFiles = new ArrayList<>(splitNullSeparated(staged));
        Collections.sort(committedFiles);
        runGit(repoPath, "commit", "-m", normalizeCommitMessage(commitMessage));
        return new CommitResult(true, "当前任务 版本提交成功", committedFiles, listPendingTaskDeletions(repoPath));
    }

    /**
     * 本地尚未提交的任务资产删除路径（工作树删除 ∪ 已暂存删除），仅覆盖任务目录、脚本、传输与 .wb-data 镜像 YAML。
     */
    private List<String> listPendingTaskDeletions(Path repoPath) {
        Set<String> deleted = new TreeSet<>();
        String worktreeDeleted = runGit(repoPath, "-c", "core.quotepath=false", "ls-files", "-z", "--deleted");
        for (String path : splitNullSeparated(worktreeDeleted)) {
            if (isTaskAssetPath(path)) {
                deleted.add(path);
            }
        }
        String stagedDeleted = runGit(repoPath,
                "-c", "core.quotepath=false", "diff", "--cached", "--diff-filter=D", "--name-only", "-z");
        for (String path : splitNullSeparated(stagedDeleted)) {
            if (isTaskAssetPath(path)) {
                deleted.add(path);
            }
        }
        return List.copyOf(deleted);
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
        for (String part : raw.split("\u0000")) {
            if (!part.isEmpty()) {
                result.add(part);
            }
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
        List<String> trackedFiles = resolveFlowTrackedFiles(repoPath, groupId, flowPath);
        return !runGitWithPaths(repoPath, List.of("status", "--porcelain"), trackedFiles).isBlank();
    }

    private boolean hasUnpushedFlowChangesUnlocked(Long groupId, String flowPath) {
        Path repoPath = repoPath(groupId);
        if (!OfflineProperties.isGitRepoInitialized(repoPath)) {
            return false;
        }
        String headSha = tryRevParse(repoPath, "HEAD");
        if (headSha == null) {
            return false;
        }
        List<String> flowPathSpecs = resolveFlowPathSpecs(groupId, flowPath);
        String branch = getCurrentBranch(repoPath);
        String originRef = (branch == null || branch.isBlank()) ? null : tryRevParse(repoPath, "refs/remotes/origin/" + branch);
        if (originRef == null) {
            return !runGitWithPaths(
                    repoPath,
                    List.of("-c", "core.quotepath=false", "ls-tree", "-r", "--name-only", "HEAD"),
                    flowPathSpecs
            ).isBlank();
        }
        return !runGitWithPaths(
                repoPath,
                List.of("-c", "core.quotepath=false", "diff", "--no-renames", "--name-only", originRef, headSha),
                flowPathSpecs
        ).isBlank();
    }

    private List<String> resolveFlowPathSpecs(Long groupId, String flowPath) {
        Path normalized = Path.of(flowPath == null ? "" : flowPath).normalize();
        String normalizedValue = normalized.toString().replace('\\', '/');
        if (normalized.isAbsolute()
                || normalizedValue.contains("..")
                || !normalizedValue.startsWith("_flows/")
                || !normalizedValue.endsWith("/flow.yaml")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务路径不合法");
        }
        LinkedHashSet<String> specs = new LinkedHashSet<>();
        Path parent = normalized.getParent();
        if (parent != null) {
            String flowDir = parent.toString().replace('\\', '/');
            specs.add(flowDir);
            if (flowDir.length() > "_flows/".length()) {
                specs.add("scripts/" + flowDir.substring("_flows/".length()));
            }
            Path leafName = parent.getFileName();
            if (leafName != null && !leafName.toString().isBlank()) {
                specs.add("transfers/" + leafName);
                specs.add(".wb-data/kestra-flows/" + leafName + ".yaml");
            }
        }
        try {
            specs.addAll(offlineFlowDocumentService.resolveManagedFiles(groupId, flowPath));
        } catch (RuntimeException ignored) {
            // Flow file may not exist on disk if deleted or only present in historical commit.
        }
        return List.copyOf(specs);
    }

    private boolean pathBelongsToFlow(String relativePath, List<String> flowPathSpecs) {
        String normalized = relativePath == null ? "" : relativePath.replace('\\', '/').trim();
        if (normalized.isEmpty()) {
            return false;
        }
        return flowPathSpecs.stream().anyMatch(spec -> normalized.equals(spec) || normalized.startsWith(spec + "/"));
    }

    private List<String> resolveFlowTrackedFiles(Path repoPath, Long groupId, String flowPath) {
        LinkedHashSet<String> tracked = new LinkedHashSet<>();
        try {
            tracked.addAll(offlineFlowDocumentService.resolveManagedFiles(groupId, flowPath));
        } catch (RuntimeException ignored) {
            // 任务文件已删除或不在磁盘时仍可通过 git ls-files 找到已跟踪路径。
        }
        Path parent = Path.of(flowPath).normalize().getParent();
        if (parent != null) {
            String flowDir = parent.toString().replace('\\', '/');
            List<String> lsFilesArgs = new java.util.ArrayList<>(List.of("-c", "core.quotepath=false", "ls-files", "-z", "--", flowDir));
            if (flowDir.startsWith("_flows/") && flowDir.length() > "_flows/".length()) {
                lsFilesArgs.add("scripts/" + flowDir.substring("_flows/".length()));
            }
            Path leafName = parent.getFileName();
            if (leafName != null && !leafName.toString().isBlank()) {
                lsFilesArgs.add("transfers/" + leafName);
                lsFilesArgs.add(".wb-data/kestra-flows/" + leafName + ".yaml");
            }
            String trackedFiles = runGit(repoPath, lsFilesArgs.toArray(String[]::new));
            tracked.addAll(splitNullSeparated(trackedFiles));
        }
        return List.copyOf(tracked);
    }

    private String normalizeCommitMessage(String commitMessage) {
        return (commitMessage == null || commitMessage.isBlank())
                ? "update: sync offline changes"
                : commitMessage;
    }

    private void ensureNoOutOfScopeStagedChanges(Path repoPath, List<String> trackedFiles, List<String> allowedDeletions) {
        Set<String> allowed = new LinkedHashSet<>(trackedFiles);
        allowed.addAll(allowedDeletions);
        String staged = runGit(repoPath, "-c", "core.quotepath=false", "diff", "--cached", "--name-only", "-z");
        for (String entry : splitNullSeparated(staged)) {
            if (!allowed.contains(entry)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "检测到当前任务 之外的文件已暂存，请先完成仓库级提交");
            }
        }
    }

    private String runGitWithPaths(Path repoPath, List<String> args, List<String> trackedFiles) {
        if (trackedFiles == null || trackedFiles.isEmpty()) {
            return "";
        }
        java.util.ArrayList<String> command = new java.util.ArrayList<>(args);
        command.add("--");
        command.addAll(trackedFiles);
        return runGit(repoPath, command.toArray(String[]::new));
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

        String status = runGit(repoPath, "status", "--porcelain").trim();
        if (status.isEmpty()) {
            return new CommitResult(true, "暂无改动需提交");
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
        String staged = runGit(repoPath, "-c", "core.quotepath=false", "diff", "--cached", "--name-only", "-z");
        List<String> committedFiles = new ArrayList<>(splitNullSeparated(staged));
        Collections.sort(committedFiles);
        runGit(repoPath, "commit", "-m", message);

        return new CommitResult(true, "仓库版本提交成功", committedFiles, listPendingTaskDeletions(repoPath));
    }

    private record RemoteOriginSetup(String displayUrl, boolean remoteCreated, boolean remoteDeleted) {}

    /**
     * 推送仓库到远程
     * - 检测配置是否切换，切换时清理旧 remote
     * - 自动检测是否需要创建远程仓库
     * - 执行 git push
     */
    public PushResult push(Long groupId, Long pushedBy) {
        return repoLockManager.withLock(groupId, () -> pushUnlocked(groupId, pushedBy));
    }

    /**
     * 仅推送当前任务已提交的改动到远程分支，不带入其他任务尚未推送的提交
     */
    public PushResult pushCurrentFlow(Long groupId, String flowPath, Long pushedBy) {
        return repoLockManager.withLock(groupId, () -> pushCurrentFlowUnlocked(groupId, flowPath, pushedBy));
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
                return new RemoteOriginSetup(null, false, true);
            }
            if (hasEmbeddedHttpCredentials(currentRemote)) {
                runGit(repoPath, "remote", "set-url", "origin", displayUrl);
            }
        }
        return new RemoteOriginSetup(displayUrl, remoteCreated, false);
    }

    private PushResult pushUnlocked(Long groupId, Long pushedBy) {
        Path repoPath = repoPath(groupId);
        ensureRepoExists(repoPath);

        String repoName = "wb-data-" + groupId;
        RemoteOriginSetup remote = prepareRemoteOrigin(repoPath, groupId, repoName);
        if (remote.remoteDeleted()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "远程仓库已不存在，无法推送");
        }

        String branch = getCurrentBranch(repoPath);
        String beforeSha = readOriginBranchSha(repoPath, groupId, branch);
        try {
            runRemoteGit(repoPath, gitRemotePort, groupId, "push", "-u", "origin", "HEAD");
        } catch (GitException ex) {
            if (!ex.isNonFastForward()) {
                throw toPushStatusException(ex);
            }
            boolean rebased = false;
            try {
                rebased = true;
                ensureGitAuthorIdentity(repoPath);
                runRemoteGit(repoPath, gitRemotePort, groupId, "pull", "--rebase");
                runRemoteGit(repoPath, gitRemotePort, groupId, "push", "-u", "origin", "HEAD");
            } catch (GitException pullEx) {
                abortRebase(repoPath);
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "推送失败，已回滚拉取操作，请检查远程分支冲突或 Token 权限（" + briefGitDetail(pullEx.getMessage()) + "）",
                        pullEx);
            } finally {
                if (rebased) {
                    reconcileIndex(groupId);
                }
            }
        }

        String afterSha = tryRevParse(repoPath, "HEAD");
        if (afterSha == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "推送后读取本地提交失败");
        }
        PostPushOutcome outcome = publishPushedEvent(groupId, pushedBy, repoPath, branch, beforeSha, afterSha);
        String warning = mergeWarnings(outcome.warning(), pendingDeletionWarning(repoPath));
        return new PushResult(true, "推送成功", remote.displayUrl(), remote.remoteCreated(), false,
                true, branch, afterSha, outcome.syncTriggered(), warning);
    }

    private PushResult pushCurrentFlowUnlocked(Long groupId, String flowPath, Long pushedBy) {
        Path repoPath = repoPath(groupId);
        ensureRepoExists(repoPath);
        List<String> flowPathSpecs = resolveFlowPathSpecs(groupId, flowPath);

        String headSha = tryRevParse(repoPath, "HEAD");
        if (headSha == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前任务尚未提交，请先提交当前任务后再推送");
        }

        String repoName = "wb-data-" + groupId;
        RemoteOriginSetup remote = prepareRemoteOrigin(repoPath, groupId, repoName);
        if (remote.remoteDeleted()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "远程仓库已不存在，无法推送");
        }

        String branch = getCurrentBranch(repoPath);
        String beforeSha = readOriginBranchSha(repoPath, groupId, branch);
        if (beforeSha != null) {
            try {
                runRemoteGit(repoPath, gitRemotePort, groupId,
                        "fetch", "origin", "+refs/heads/" + branch + ":refs/remotes/origin/" + branch);
            } catch (GitException ex) {
                throw new ResponseStatusException(
                        ex.isTimeout() ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.BAD_GATEWAY,
                        describeRemoteFailure(ex, "拉取"),
                        ex);
            }
            String fetchedSha = tryRevParse(repoPath, "refs/remotes/origin/" + branch);
            if (fetchedSha != null) {
                beforeSha = fetchedSha;
            }
        }

        String newBranchBaseSha = null;
        if (beforeSha == null) {
            newBranchBaseSha = resolveLocalUpstreamBase(repoPath, branch, headSha);
        }
        String changeBaseSha = beforeSha != null ? beforeSha : newBranchBaseSha;
        // 已提交进本地历史的任务资产删除一并纳入推送范围（承接 includePendingDeletions=true 的提交结果）；
        // 未提交到工作树的删除不在 diff 内，绝不随 push 偷跑。
        List<String> committedDeletedTaskPaths = listDeletedPathsBetween(repoPath, changeBaseSha, headSha).stream()
                .filter(GitCommandService::isTaskAssetPath)
                .toList();
        List<String> pushScopeSpecs = new ArrayList<>(flowPathSpecs);
        for (String deletedPath : committedDeletedTaskPaths) {
            if (!pathBelongsToFlow(deletedPath, pushScopeSpecs)) {
                pushScopeSpecs.add(deletedPath);
            }
        }

        List<String> unpushedFlowPaths = listChangedPathsBetween(repoPath, changeBaseSha, headSha, pushScopeSpecs);
        if (unpushedFlowPaths.isEmpty()) {
            if (hasFlowChangesUnlocked(groupId, flowPath)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前任务有未提交的修改，请先提交当前任务后再推送");
            }
            if (beforeSha == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前任务在当前分支暂无可推送的已提交文件");
            }
            String alignWarning = isAncestor(repoPath, beforeSha, headSha)
                    ? null
                    : reconcileLocalOnlyWithRemote(repoPath, groupId, branch, beforeSha, headSha, flowPathSpecs);
            return new PushResult(true, "当前任务已是最新线上状态，无需重复推送", remote.displayUrl(), remote.remoteCreated(), false,
                    true, branch, beforeSha, false, mergeWarnings(alignWarning, pendingDeletionWarning(repoPath)));
        }

        boolean fastForwardDirect = beforeSha != null
                && isAncestor(repoPath, beforeSha, headSha)
                && listChangedPathsBetween(repoPath, beforeSha, headSha, List.of()).stream()
                        .allMatch(path -> pathBelongsToFlow(path, pushScopeSpecs));
        if (fastForwardDirect) {
            try {
                runRemoteGit(repoPath, gitRemotePort, groupId, "push", "-u", "origin", "HEAD");
            } catch (GitException ex) {
                throw toPushStatusException(ex);
            }
            PostPushOutcome outcome = publishPushedEvent(groupId, pushedBy, repoPath, branch, beforeSha, headSha);
            String warning = mergeWarnings(outcome.warning(), pendingDeletionWarning(repoPath));
            return new PushResult(true, "当前任务推送成功", remote.displayUrl(), remote.remoteCreated(), false,
                    true, branch, headSha, outcome.syncTriggered(), warning);
        }

        String baseSha = beforeSha != null
                ? resolvePushBase(repoPath, beforeSha, headSha, flowPathSpecs)
                : newBranchBaseSha;
        if (baseSha == null || baseSha.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法确定推送基线提交，已中止选择性推送");
        }

        SelectivePushOutcome selective;
        try {
            selective = replayFlowCommitsOntoRemoteHead(
                    repoPath, groupId, branch, beforeSha, baseSha, headSha, pushScopeSpecs);
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (GitException ex) {
            throw toPushStatusException(ex);
        }
        if (!selective.newCommitPushed()) {
            return new PushResult(true, "当前任务已是最新线上状态，无需重复推送", remote.displayUrl(), remote.remoteCreated(), false,
                    true, branch, selective.afterSha(), false,
                    mergeWarnings(selective.alignmentWarning(), pendingDeletionWarning(repoPath)));
        }

        PostPushOutcome outcome = publishPushedEvent(
                groupId, pushedBy, repoPath, branch, beforeSha, selective.afterSha());
        return new PushResult(true, "当前任务推送成功", remote.displayUrl(), remote.remoteCreated(), false,
                true, branch, selective.afterSha(), outcome.syncTriggered(),
                mergeWarnings(outcome.warning(), selective.alignmentWarning(), pendingDeletionWarning(repoPath)));
    }

    private ResponseStatusException toPushStatusException(GitException ex) {
        HttpStatus status = ex.isTimeout() ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.BAD_REQUEST;
        return new ResponseStatusException(status, describeRemoteFailure(ex, "推送"), ex);
    }

    private String resolvePushBase(Path repoPath, String beforeSha, String headSha, List<String> flowPathSpecs) {
        if (beforeSha == null || beforeSha.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "远端分支基线缺失，已中止选择性推送");
        }
        if (isAncestor(repoPath, beforeSha, headSha)) {
            return beforeSha;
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
                if (pathBelongsToFlow(remotePath, flowPathSpecs)) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "远端分支上当前任务已有新提交，请先同步后再推送");
                }
                if (localAndWorktree.contains(remotePath)) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "远端分支存在未同步的冲突改动，请先同步仓库后再推送");
                }
            }
        }
        return baseSha;
    }

    private record SelectivePushOutcome(String afterSha, boolean newCommitPushed, String alignmentWarning) {}

    /**
     * 选择性推送：远端提交严格以远端原 HEAD（远端分支不存在时为本地分支相对 main 的上游基线 baseSha）为父派生，
     * 临时索引始终基于真实基线树 read-tree（绝不 --empty），commit-tree 始终携带 -p。
     * 推送成功后本地 HEAD 对齐为「pushedCommit + 其他任务未推送净变更」，保持本地 HEAD 为远端后代的干净线性关系。
     */
    private SelectivePushOutcome replayFlowCommitsOntoRemoteHead(Path repoPath,
                                                                 Long groupId,
                                                                 String branch,
                                                                 @Nullable String beforeSha,
                                                                 String baseSha,
                                                                 String headSha,
                                                                 List<String> flowPathSpecs) {
        String startParent = beforeSha != null ? beforeSha : baseSha;
        if (startParent == null || startParent.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法确定远端推送父提交，已中止推送");
        }
        Path tempIndex;
        try {
            tempIndex = Files.createTempFile("wb-data-flow-push-", ".index");
            Files.deleteIfExists(tempIndex);
        } catch (IOException ex) {
            throw new IllegalStateException("创建临时 Git 索引失败", ex);
        }

        try {
            Map<String, String> indexEnv = Map.of("GIT_INDEX_FILE", tempIndex.toString());
            runGitWithEnv(repoPath, indexEnv, "read-tree", startParent);

            String currentCommit = startParent;
            String currentTree = runGit(repoPath, "rev-parse", startParent + "^{tree}");
            String range = baseSha + ".." + headSha;
            List<String> commits = runGit(repoPath, "rev-list", "--reverse", range).lines()
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();

            for (String commitSha : commits) {
                List<String> matchingPaths = listCommitChangedPaths(repoPath, commitSha).stream()
                        .filter(path -> pathBelongsToFlow(path, flowPathSpecs))
                        .toList();
                if (matchingPaths.isEmpty()) {
                    continue;
                }
                applyPathsFromCommitToIndex(repoPath, indexEnv, commitSha, matchingPaths);
                String nextTree = runGitWithEnv(repoPath, indexEnv, "write-tree");
                if (!nextTree.equals(currentTree)) {
                    currentCommit = createCommitFromMetadata(repoPath, commitSha, nextTree, currentCommit);
                    currentTree = nextTree;
                }
            }

            String pushedCommit = currentCommit;
            if (beforeSha != null && pushedCommit.equals(beforeSha)) {
                String alignmentWarning = reconcileLocalOnlyWithRemote(
                        repoPath, groupId, branch, beforeSha, headSha, flowPathSpecs);
                return new SelectivePushOutcome(beforeSha, false, alignmentWarning);
            }

            // push 退出码 0 即代表远端 ref 更新成功；绝不在本地对齐前把已推送事实改写为失败
            runRemoteGit(repoPath, gitRemotePort, groupId, "push", "origin", pushedCommit + ":refs/heads/" + branch);

            List<String> nonFlowChangedPaths = listChangedPathsBetween(repoPath, baseSha, headSha, List.of()).stream()
                    .filter(path -> !pathBelongsToFlow(path, flowPathSpecs))
                    .toList();
            String alignmentWarning = alignLocalBranchToPushedCommit(
                    repoPath, groupId, branch, pushedCommit, headSha, nonFlowChangedPaths, indexEnv);
            return new SelectivePushOutcome(pushedCommit, true, alignmentWarning);
        } finally {
            try {
                Files.deleteIfExists(tempIndex);
            } catch (IOException ignored) {
                // Best-effort temp index cleanup.
            }
        }
    }

    /**
     * 远端分支首次不存在时解析本地分支的真实上游基线（与 main 的 merge-base），确保首推提交有父且与 main 有共同祖先。
     */
    private String resolveLocalUpstreamBase(Path repoPath, String branch, String headSha) {
        LinkedHashSet<String> candidateRefs = new LinkedHashSet<>();
        String upstreamSha = tryRevParse(repoPath, "@{upstream}");
        if (upstreamSha != null) {
            candidateRefs.add("@{upstream}");
        }
        candidateRefs.add("refs/remotes/origin/main");
        if (!OfflineBranchContext.MAIN_BRANCH.equals(branch)) {
            candidateRefs.add("refs/heads/main");
        }
        for (String ref : candidateRefs) {
            String refSha = tryRevParse(repoPath, ref);
            if (refSha == null) {
                continue;
            }
            String mergeBase = tryMergeBase(repoPath, refSha, headSha);
            if (mergeBase != null && !mergeBase.isBlank() && !mergeBase.equals(headSha)) {
                return mergeBase;
            }
        }
        String roots = runGit(repoPath, "rev-list", "--max-parents=0", headSha);
        for (String line : roots.lines().toList()) {
            String rootSha = line.trim();
            if (!rootSha.isEmpty()) {
                return rootSha;
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "本地分支尚无可用基线提交，无法安全首推");
    }

    private String alignLocalBranchToPushedCommit(Path repoPath, Long groupId, String branch, String pushedCommit,
                                                  String oldHeadSha, List<String> nonFlowChangedPaths,
                                                  Map<String, String> indexEnv) {
        try {
            runGit(repoPath, "update-ref", "refs/remotes/origin/" + branch, pushedCommit);
            runGit(repoPath, "config", "branch." + branch + ".remote", "origin");
            runGit(repoPath, "config", "branch." + branch + ".merge", "refs/heads/" + branch);

            String targetHead = pushedCommit;
            if (!nonFlowChangedPaths.isEmpty()) {
                runGitWithEnv(repoPath, indexEnv, "read-tree", pushedCommit);
                applyPathsFromCommitToIndex(repoPath, indexEnv, oldHeadSha, nonFlowChangedPaths);
                String localTree = runGitWithEnv(repoPath, indexEnv, "write-tree");
                String pushedTree = runGit(repoPath, "rev-parse", pushedCommit + "^{tree}");
                if (!localTree.equals(pushedTree)) {
                    targetHead = createLocalAlignmentCommit(repoPath, localTree, pushedCommit);
                }
            }
            return alignLocalHead(repoPath, groupId, oldHeadSha, targetHead);
        } catch (RuntimeException ex) {
            log.warn("推送成功但本地分支对齐未完成: branch={}, pushedCommit={}", branch, pushedCommit, ex);
            return "代码已推送成功到远端，但本地分支状态同步未完成，请稍后检查本地提交记录";
        }
    }

    private String reconcileLocalOnlyWithRemote(Path repoPath, Long groupId, String branch, String beforeSha,
                                                String headSha, List<String> flowPathSpecs) {
        try {
            String baseSha = tryMergeBase(repoPath, beforeSha, headSha);
            if (baseSha == null || baseSha.isBlank()) {
                return "远端当前任务已是最新，但本地与远端分支历史无共同祖先，请先同步分支";
            }
            List<String> nonFlowChangedPaths = listChangedPathsBetween(repoPath, baseSha, headSha, List.of()).stream()
                    .filter(path -> !pathBelongsToFlow(path, flowPathSpecs))
                    .toList();
            Path tempIndex = Files.createTempFile("wb-data-flow-align-", ".index");
            Files.deleteIfExists(tempIndex);
            try {
                Map<String, String> indexEnv = Map.of("GIT_INDEX_FILE", tempIndex.toString());
                runGitWithEnv(repoPath, indexEnv, "read-tree", beforeSha);
                if (!nonFlowChangedPaths.isEmpty()) {
                    applyPathsFromCommitToIndex(repoPath, indexEnv, headSha, nonFlowChangedPaths);
                }
                String localTree = runGitWithEnv(repoPath, indexEnv, "write-tree");
                String remoteTree = runGit(repoPath, "rev-parse", beforeSha + "^{tree}");
                String targetHead = localTree.equals(remoteTree)
                        ? beforeSha
                        : createLocalAlignmentCommit(repoPath, localTree, beforeSha);
                runGit(repoPath, "update-ref", "refs/remotes/origin/" + branch, beforeSha);
                return alignLocalHead(repoPath, groupId, headSha, targetHead);
            } finally {
                Files.deleteIfExists(tempIndex);
            }
        } catch (Exception ex) {
            log.warn("本地分支对齐远端失败: branch={}, beforeSha={}", branch, beforeSha, ex);
            return "远端当前任务已是最新，但本地分支与远端存在历史分叉，请先同步分支";
        }
    }

    private String alignLocalHead(Path repoPath, Long groupId, String oldHeadSha, String newLocalHead) {
        List<String> differingPaths = listChangedPathsBetween(repoPath, oldHeadSha, newLocalHead, List.of());
        Set<String> protectedPaths = new LinkedHashSet<>(listProtectedWorktreeAndIndexPaths(repoPath));
        runGit(repoPath, "update-ref", "HEAD", newLocalHead, oldHeadSha);
        if (differingPaths.isEmpty()) {
            return null;
        }
        List<String> safePaths = differingPaths.stream().filter(p -> !protectedPaths.contains(p)).toList();
        for (List<String> batch : partitionPaths(safePaths)) {
            runGitWithPaths(repoPath, List.of("restore", "--source", newLocalHead, "--staged", "--worktree"), batch);
        }
        reconcileIndex(groupId);
        if (safePaths.size() < differingPaths.size()) {
            return "代码已推送成功到远端，部分本地已修改文件保留原状未覆盖";
        }
        return null;
    }

    private List<String> listProtectedWorktreeAndIndexPaths(Path repoPath) {
        LinkedHashSet<String> protectedPaths = new LinkedHashSet<>();
        protectedPaths.addAll(splitNullSeparated(runGit(repoPath, "-c", "core.quotepath=false", "ls-files", "-m", "-z")));
        protectedPaths.addAll(splitNullSeparated(runGit(repoPath, "-c", "core.quotepath=false", "ls-files", "--deleted", "-z")));
        protectedPaths.addAll(splitNullSeparated(runGit(repoPath,
                "-c", "core.quotepath=false", "diff", "--cached", "--name-only", "-z")));
        protectedPaths.addAll(splitNullSeparated(runGit(repoPath,
                "-c", "core.quotepath=false", "ls-files", "--others", "--exclude-standard", "-z")));
        return List.copyOf(protectedPaths);
    }

    private String createLocalAlignmentCommit(Path repoPath, String treeSha, String parentCommitSha) {
        ensureGitAuthorIdentity(repoPath);
        return runGitWithEnvAndInput(repoPath, Map.of(), "chore: preserve local unpushed changes\n",
                "commit-tree", treeSha, "-p", parentCommitSha, "-F", "-");
    }

    private List<String> listChangedPathsBetween(Path repoPath, String fromRev, String toRev, List<String> pathSpecs) {
        List<String> args = List.of("-c", "core.quotepath=false", "diff", "--no-renames", "--name-only", "-z", fromRev, toRev);
        String output = pathSpecs.isEmpty()
                ? runGit(repoPath, args.toArray(String[]::new))
                : runGitWithPaths(repoPath, args, pathSpecs);
        return splitNullSeparated(output);
    }

    private List<String> listDeletedPathsBetween(Path repoPath, String fromRev, String toRev) {
        String output = runGit(repoPath, "-c", "core.quotepath=false",
                "diff", "--no-renames", "--diff-filter=D", "--name-only", "-z", fromRev, toRev);
        return splitNullSeparated(output);
    }

    private List<String> listCommitChangedPaths(Path repoPath, String commitSha) {
        String output = runGit(
                repoPath,
                "-c", "core.quotepath=false",
                "diff-tree", "-m", "--first-parent", "--no-renames", "--no-commit-id", "--name-only", "-z", "-r", "--root",
                commitSha
        );
        return splitNullSeparated(output).stream().distinct().toList();
    }

    private void applyPathsFromCommitToIndex(Path repoPath,
                                             Map<String, String> indexEnv,
                                             String commitSha,
                                             List<String> paths) {
        if (paths.isEmpty()) {
            return;
        }
        String treeOutput = runGitWithPaths(
                repoPath,
                List.of("-c", "core.quotepath=false", "ls-tree", "-r", commitSha),
                paths
        );
        Set<String> presentPaths = new LinkedHashSet<>();
        StringBuilder indexInfo = new StringBuilder();
        for (String line : treeOutput.lines().toList()) {
            if (line.isBlank()) {
                continue;
            }
            int tabIdx = line.indexOf('\t');
            if (tabIdx < 0) {
                continue;
            }
            String meta = line.substring(0, tabIdx);
            String filePath = line.substring(tabIdx + 1);
            String[] parts = meta.trim().split("\\s+");
            if (parts.length < 3 || !"blob".equals(parts[1])) {
                continue;
            }
            presentPaths.add(filePath);
            indexInfo.append(parts[0]).append(' ').append(parts[1]).append(' ').append(parts[2])
                    .append('\t').append(filePath).append('\n');
        }
        if (indexInfo.length() > 0) {
            runGitWithEnvAndInput(repoPath, indexEnv, indexInfo.toString(), "update-index", "--index-info");
        }
        List<String> deletedPaths = paths.stream()
                .filter(path -> !presentPaths.contains(path))
                .toList();
        if (!deletedPaths.isEmpty()) {
            List<String> rmCmd = new ArrayList<>(List.of("update-index", "--force-remove", "--"));
            rmCmd.addAll(deletedPaths);
            runGitWithEnv(repoPath, indexEnv, rmCmd.toArray(String[]::new));
        }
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
     * 重建远程仓库（远程仓库已被删除）并推送
     */
    public PushResult rebuild(Long groupId, Long pushedBy) {
        return repoLockManager.withLock(groupId, () -> rebuildUnlocked(groupId, pushedBy));
    }

    private PushResult rebuildUnlocked(Long groupId, Long pushedBy) {
        Path repoPath = repoPath(groupId);
        ensureRepoExists(repoPath);

        String repoName = "wb-data-" + groupId;

        // 清理旧 remote
        String currentRemote = getCurrentRemote(repoPath);
        if (currentRemote != null) {
            runGit(repoPath, "remote", "remove", "origin");
        }

        // 重建远程仓库
        gitRemotePort.createRepository(groupId, repoName, true);
        String displayUrl = gitRemotePort.buildDisplayUrl(groupId, repoName);
        runGit(repoPath, "remote", "add", "origin", displayUrl);

        // git push
        try {
            runRemoteGit(repoPath, gitRemotePort, groupId, "push", "-u", "origin", "HEAD");
        } catch (GitException ex) {
            throw toPushStatusException(ex);
        }

        String branch = getCurrentBranch(repoPath);
        String afterSha = tryRevParse(repoPath, "HEAD");
        PostPushOutcome outcome = publishPushedEvent(groupId, pushedBy, repoPath, branch, null, afterSha);
        String warning = mergeWarnings(outcome.warning(), pendingDeletionWarning(repoPath));
        return new PushResult(true, "推送成功", displayUrl, true, false,
                true, branch, afterSha, outcome.syncTriggered(), warning);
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
        String output;
        try {
            output = runRemoteGit(repoPath, gitRemotePort, groupId,
                    "ls-remote", "--heads", "origin", "refs/heads/" + normalizedBranch);
        } catch (GitException ex) {
            HttpStatus status = ex.isTimeout() ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.BAD_GATEWAY;
            String reason;
            if (ex.isTimeout()) {
                reason = "无法连接远端仓库或读取分支超时，请检查网络后重试";
            } else {
                String detail = briefGitDetail(ex.getMessage());
                reason = "无法读取远端分支状态（" + (ex.isAuthFailure() ? "认证失败或权限不足" : "远端连接或仓库错误")
                        + "），请检查网络与 Git Token 后重试" + (detail.isEmpty() ? "" : "：" + detail);
            }
            throw new ResponseStatusException(status, reason, ex);
        }
        if (output == null || output.isBlank()) {
            return null;
        }
        String expectedRef = "refs/heads/" + normalizedBranch;
        for (String line : output.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("\\s+");
            if (parts.length >= 2 && expectedRef.equals(parts[1]) && parts[0].matches("[0-9a-fA-F]{40,64}")) {
                return parts[0];
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "读取远端分支返回格式异常，已中止操作以保护提交历史");
    }

    private record PostPushOutcome(boolean syncTriggered, String warning) {}

    /**
     * 推送成功（git push 退出码 0）后的可靠收尾：不做二次 ls-remote 网络校验，
     * 同一可靠路径执行发布记录落库与 GitRepoPushedEvent 发布；任一步异常均兜底记录并如实返回 pushed=true + warning。
     */
    private PostPushOutcome publishPushedEvent(Long groupId, Long pushedBy, Path repoPath, String branch,
                                               String beforeSha, String afterSha) {
        Map<String, String> attributedFlows = extractAttributedFlowPaths(repoPath, groupId, branch, beforeSha, afterSha);
        Long publishRecordId = null;
        String recordError = null;
        try {
            publishRecordId = publishHistoryPort.recordPushWithFlows(
                    groupId, pushedBy, branch, beforeSha, afterSha, attributedFlows);
        } catch (RuntimeException ex) {
            recordError = briefGitDetail(ex.getMessage());
            log.warn("推送已成功但写入发布记录失败: groupId={}, branch={}, afterSha={}", groupId, branch, afterSha, ex);
        }

        boolean eventPublished = false;
        String listenerError = null;
        try {
            applicationEventPublisher.publishEvent(
                    new GitRepoPushedEvent(publishRecordId, groupId, branch, beforeSha, afterSha));
            eventPublished = true;
        } catch (RuntimeException ex) {
            listenerError = briefGitDetail(ex.getMessage());
            log.warn("推送已成功但发布 GitRepoPushedEvent 异常: groupId={}, branch={}, afterSha={}",
                    groupId, branch, afterSha, ex);
        }

        OfflinePublishHistoryPort.PushSyncStatus syncStatus = null;
        try {
            syncStatus = publishHistoryPort.resolvePostPushSync(
                    groupId, branch, publishRecordId, eventPublished, listenerError);
        } catch (RuntimeException ex) {
            log.warn("查询推送后自动同步状态失败: groupId={}, branch={}", groupId, branch, ex);
        }

        boolean syncTriggered = syncStatus != null && syncStatus.syncTriggered();
        List<String> warnings = new ArrayList<>();
        if (recordError != null) {
            warnings.add("推送已成功到远端，但发布记录写入失败"
                    + (recordError.isEmpty() ? "" : "（" + recordError + "）")
                    + "，请稍后在同步设置中确认同步状态");
        }
        if (listenerError != null) {
            warnings.add("推送已成功到远端，但自动同步事件处理异常"
                    + (listenerError.isEmpty() ? "" : "（" + listenerError + "）") + "，请手动触发同步");
        } else if (syncStatus != null && syncStatus.syncEnabled() && !syncTriggered) {
            String reason = syncStatus.failureReason() == null || syncStatus.failureReason().isBlank()
                    ? "" : "：" + syncStatus.failureReason();
            warnings.add("推送已成功到远端，但自动同步未完成触发" + reason + "，可在同步设置中手动触发同步");
        }
        return new PostPushOutcome(syncTriggered, mergeWarnings(warnings.toArray(String[]::new)));
    }

    private String pendingDeletionWarning(Path repoPath) {
        List<String> pending = listPendingTaskDeletions(repoPath);
        if (pending.isEmpty()) {
            return null;
        }
        String sample = String.join("、", pending.subList(0, Math.min(3, pending.size())));
        return "仓库仍有 " + pending.size() + " 个未提交的已删除任务文件（如 " + sample
                + "），本次推送未包含它们，远端可能仍保留已删任务；如需远端一并删除，请提交时包含这些删除项或使用仓库提交清理";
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

    private Map<String, String> extractAttributedFlowPaths(Path repoPath,
                                                             Long groupId,
                                                             String branch,
                                                             @Nullable String beforeSha,
                                                             String afterSha) {
        try {
            String revision = (beforeSha == null || beforeSha.isBlank())
                    ? afterSha
                    : beforeSha + ".." + afterSha;
            String output = runGitLong(
                    repoPath,
                    "-c", "core.quotepath=false",
                    "log", "--full-history", "--topo-order", "-m", "--first-parent", "--name-only",
                    "--format=__COMMIT__:%H",
                    revision
            );
            return mapLogOutputToFlowAttributions(output, repoPath, groupId, branch, offlineFlowIndexService);
        } catch (RuntimeException ex) {
            return Map.of();
        }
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
        } catch (GitException ignored) {
            // Pull may fail before a rebase starts; in that case there is nothing to abort.
        }
    }
}
