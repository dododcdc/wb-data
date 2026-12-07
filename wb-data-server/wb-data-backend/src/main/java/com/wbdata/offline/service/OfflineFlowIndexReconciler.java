package com.wbdata.offline.service;

import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.entity.WbOfflineFolderIndex;
import com.wbdata.offline.repo.service.GitWorktreeManager;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Handles startup reconciliation, per-group/branch disk-to-index reconciliation,
 * branch initialization/deletion cleanup, and lazy index warm-up.
 */
@Slf4j
final class OfflineFlowIndexReconciler {

    private final OfflineFlowIndexContext ctx;
    private final OfflineFlowIndexProjector projector;

    OfflineFlowIndexReconciler(OfflineFlowIndexContext ctx, OfflineFlowIndexProjector projector) {
        this.ctx = ctx;
        this.projector = projector;
    }

    void reconcileAllExistingGroupsAtStartup() {
        if (!ctx.isEnabled()) {
            ctx.startupReconciled = true;
            return;
        }
        synchronized (ctx.startupMonitor) {
            if (ctx.startupReconciled) {
                return;
            }
            List<Long> groupIds = ctx.collectKnownGroupIds();
            GitWorktreeManager gitWorktreeManager = ctx.getGitWorktreeManager();
            for (Long groupId : groupIds) {
                try {
                    List<GitWorktreeManager.WorktreeInfo> worktrees = gitWorktreeManager != null
                            ? gitWorktreeManager.listActiveWorktrees(groupId)
                            : List.of();
                    if (worktrees.isEmpty()) {
                        reconcileGroup(groupId);
                        continue;
                    }
                    for (GitWorktreeManager.WorktreeInfo worktree : worktrees) {
                        if (worktree.branch() == null || worktree.branch().isBlank()) {
                            continue;
                        }
                        OfflineBranchContext.withWorkspace(groupId, worktree.branch(), worktree.path(),
                                () -> reconcileGroup(groupId));
                    }
                } catch (RuntimeException ex) {
                    log.warn("启动对账项目组离线任务索引失败，已标记待自愈: groupId={}, reason={}", groupId, ex.getMessage(), ex);
                    ctx.markDirty(groupId, ctx.resolveActiveBranch(groupId));
                }
            }
            ctx.startupReconciled = true;
        }
    }

    void reconcileGroup(Long groupId) {
        if (!ctx.isEnabled() || groupId == null) {
            return;
        }
        String branch = ctx.resolveActiveBranch(groupId);
        ctx.repoLockManager.withBranchWriteLock(groupId, branch, () -> {
            reconcileGroupUnlocked(groupId, branch);
            return null;
        });
    }

    void onGroupRepoInitialized(Long groupId, String branch) {
        if (!ctx.isEnabled() || groupId == null) {
            return;
        }
        String normalizedBranch = OfflineFlowIndexContext.normalizeBranchName(branch);
        try {
            if (!ctx.groupExistsInDb(groupId)) {
                return;
            }
            ctx.runInTransaction(() -> ctx.upsertRepoState(groupId, normalizedBranch, null, 0));
            OfflineFlowIndexContext.GroupBranchKey key =
                    new OfflineFlowIndexContext.GroupBranchKey(groupId, normalizedBranch);
            ctx.dirtyKeys.remove(key);
            ctx.indexedKeys.add(key);
        } catch (RuntimeException ex) {
            log.error("初始化离线仓库索引状态失败: groupId={}, branch={}", groupId, normalizedBranch, ex);
            ctx.markDirty(groupId, normalizedBranch);
        }
    }

    void onBranchDeleted(Long groupId, String branch) {
        if (!ctx.isEnabled() || groupId == null || branch == null || branch.isBlank()) {
            return;
        }
        String normalizedBranch = OfflineFlowIndexContext.normalizeBranchName(branch);
        OfflineFlowIndexContext.GroupBranchKey key =
                new OfflineFlowIndexContext.GroupBranchKey(groupId, normalizedBranch);
        var folderMapper = ctx.getFolderMapper();
        try {
            ctx.runInTransaction(() -> {
                ctx.indexMapper.deleteByGroupAndBranch(groupId, normalizedBranch);
                if (folderMapper != null) {
                    folderMapper.deleteByGroupAndBranch(groupId, normalizedBranch);
                }
                ctx.stateMapper.deleteByGroupAndBranch(groupId, normalizedBranch);
            });
            if (ctx.cachedGraphHealthError != null) {
                ctx.invalidateGraphHealth();
            } else {
                ctx.dirtyHealthKeys.remove(key);
            }
            ctx.dirtyKeys.remove(key);
            ctx.indexedKeys.remove(key);
        } catch (RuntimeException ex) {
            log.warn("清理已删除分支索引失败: groupId={}, branch={}", groupId, normalizedBranch, ex);
            ctx.markDirty(groupId, normalizedBranch);
        }
    }

    boolean isGroupBranchIndexed(Long groupId) {
        if (!ctx.isEnabled() || groupId == null) {
            return false;
        }
        String branch = ctx.resolveActiveBranch(groupId);
        OfflineFlowIndexContext.GroupBranchKey key = new OfflineFlowIndexContext.GroupBranchKey(groupId, branch);
        return ctx.indexedKeys.contains(key) && !ctx.dirtyKeys.contains(key);
    }

    void ensureGroupIndexed(Long groupId) {
        if (!ctx.isEnabled() || groupId == null) {
            return;
        }
        String branch = ctx.resolveActiveBranch(groupId);
        ensureGroupBranchIndexed(groupId, branch);
    }

    void ensureGroupBranchIndexed(Long groupId, String branch) {
        OfflineFlowIndexContext.GroupBranchKey key = new OfflineFlowIndexContext.GroupBranchKey(groupId, branch);
        if (ctx.indexedKeys.contains(key) && !ctx.dirtyKeys.contains(key)) {
            return;
        }
        ctx.repoLockManager.withBranchWriteLock(groupId, branch, () -> {
            if (ctx.indexedKeys.contains(key) && !ctx.dirtyKeys.contains(key)) {
                return null;
            }
            if (ctx.startupReconciled
                    && !ctx.dirtyKeys.contains(key)
                    && ctx.stateMapper.findByGroupAndBranch(groupId, branch) != null) {
                ctx.indexedKeys.add(key);
                return null;
            }
            reconcileGroupUnlocked(groupId, branch);
            return null;
        });
    }

    void ensureGlobalIndexReady() {
        if (!ctx.isEnabled()) {
            return;
        }
        if (!ctx.startupReconciled) {
            reconcileAllExistingGroupsAtStartup();
        }
        if (!ctx.dirtyKeys.isEmpty()) {
            GitWorktreeManager gitWorktreeManager = ctx.getGitWorktreeManager();
            for (OfflineFlowIndexContext.GroupBranchKey dirty : List.copyOf(ctx.dirtyKeys)) {
                Optional<Path> worktree = gitWorktreeManager != null
                        ? gitWorktreeManager.findExistingWorktree(dirty.groupId(), dirty.branch())
                        : Optional.empty();
                if (worktree.isPresent()) {
                    OfflineBranchContext.withWorkspace(dirty.groupId(), dirty.branch(), worktree.get(),
                            () -> reconcileGroup(dirty.groupId()));
                } else {
                    reconcileGroup(dirty.groupId());
                }
            }
        }
    }

    private void reconcileGroupUnlocked(Long groupId, String targetBranch) {
        String normalizedBranch = OfflineFlowIndexContext.normalizeBranchName(targetBranch);
        OfflineFlowIndexContext.GroupBranchKey key =
                new OfflineFlowIndexContext.GroupBranchKey(groupId, normalizedBranch);
        if (!ctx.groupExistsInDb(groupId)) {
            ctx.dirtyKeys.remove(key);
            return;
        }
        Path repoPath = ctx.offlineProperties.resolveRepoPath(groupId);
        Path flowsDir = repoPath.resolve("_flows");
        OfflineFlowIndexContext.DiskScanResult scan = scanDiskRepo(repoPath, flowsDir);
        Map<String, OfflineFlowIndexContext.DiskFlowEntry> diskFlows = scan.flows();
        List<WbOfflineFlowIndex> existingRows = ctx.indexMapper.findByGroupAndBranch(groupId, normalizedBranch);
        Map<String, WbOfflineFlowIndex> dbByPath = new HashMap<>(existingRows.size());
        for (WbOfflineFlowIndex row : existingRows) {
            if (row.getFlowPath() != null) {
                dbByPath.put(OfflineFlowIndexService.normalizeFlowPath(row.getFlowPath()), row);
            }
        }

        List<Long> toDeleteIds = new ArrayList<>();
        for (WbOfflineFlowIndex row : existingRows) {
            String normalizedPath = row.getFlowPath() == null
                    ? ""
                    : OfflineFlowIndexService.normalizeFlowPath(row.getFlowPath());
            if (!diskFlows.containsKey(normalizedPath) && row.getId() != null) {
                toDeleteIds.add(row.getId());
            }
        }

        List<OfflineFlowIndexContext.PreparedFlowIndex> toInsert = new ArrayList<>();
        List<OfflineFlowIndexContext.PreparedFlowIndex> toUpdate = new ArrayList<>();
        for (Map.Entry<String, OfflineFlowIndexContext.DiskFlowEntry> entry : diskFlows.entrySet()) {
            String flowPath = entry.getKey();
            OfflineFlowIndexContext.DiskFlowEntry diskEntry = entry.getValue();
            Path flowFile = diskEntry.path();
            OfflineFlowIndexContext.FileStat stat = diskEntry.stat();
            WbOfflineFlowIndex existing = dbByPath.get(flowPath);
            if (existing != null
                    && OfflineFlowIndexContext.PARSE_STATUS_OK.equals(existing.getParseStatus())
                    && Objects.equals(existing.getFileMtimeMs(), stat.mtimeMs())
                    && Objects.equals(existing.getFileSize(), stat.size())) {
                continue;
            }
            String content = OfflineFlowIndexContext.readStringIfRegularFile(flowFile);
            OfflineFlowIndexContext.PreparedFlowIndex prepared = projector.prepareFlowForPersistence(
                    groupId, normalizedBranch, flowPath, repoPath, content, stat, existing);
            if (existing != null && existing.getId() != null) {
                toUpdate.add(prepared);
            } else {
                toInsert.add(prepared);
            }
        }

        var folderMapper = ctx.getFolderMapper();
        List<WbOfflineFolderIndex> existingFolders = folderMapper != null
                ? folderMapper.findByGroupAndBranch(groupId, normalizedBranch)
                : List.of();
        Map<String, WbOfflineFolderIndex> diskFolders = scan.folders();
        List<Long> folderIdsToDelete = new ArrayList<>();
        Set<String> existingFolderPaths = new HashSet<>(existingFolders.size());
        for (WbOfflineFolderIndex folder : existingFolders) {
            if (folder.getFolderPath() == null || !diskFolders.containsKey(folder.getFolderPath())) {
                if (folder.getId() != null) {
                    folderIdsToDelete.add(folder.getId());
                }
            } else {
                existingFolderPaths.add(folder.getFolderPath());
            }
        }
        List<WbOfflineFolderIndex> foldersToInsert = new ArrayList<>();
        for (Map.Entry<String, WbOfflineFolderIndex> entry : diskFolders.entrySet()) {
            if (!existingFolderPaths.contains(entry.getKey())) {
                WbOfflineFolderIndex folder = entry.getValue();
                folder.setGroupId(groupId);
                folder.setBranch(normalizedBranch);
                foldersToInsert.add(folder);
            }
        }

        String gitBranch = ctx.readGitBranch(repoPath);
        String effectiveBranch = gitBranch != null
                ? OfflineFlowIndexContext.normalizeBranchName(gitBranch)
                : normalizedBranch;
        String headSha = ctx.readGitHead(repoPath);
        int flowCount = diskFlows.size();

        int batchSize = OfflineFlowIndexContext.INDEX_BATCH_SIZE;
        for (int start = 0; start < toDeleteIds.size(); start += batchSize) {
            List<Long> slice = toDeleteIds.subList(start, Math.min(start + batchSize, toDeleteIds.size()));
            ctx.runInTransaction(() -> projector.deleteFlowIndicesBatch(slice));
        }
        for (int start = 0; start < toInsert.size(); start += batchSize) {
            List<OfflineFlowIndexContext.PreparedFlowIndex> slice =
                    toInsert.subList(start, Math.min(start + batchSize, toInsert.size()));
            ctx.runInTransaction(() -> projector.insertFlowsBatch(slice));
        }
        for (int start = 0; start < toUpdate.size(); start += batchSize) {
            List<OfflineFlowIndexContext.PreparedFlowIndex> slice =
                    toUpdate.subList(start, Math.min(start + batchSize, toUpdate.size()));
            ctx.runInTransaction(() -> projector.updateFlowsBatch(slice));
        }
        if (folderMapper != null) {
            for (int start = 0; start < folderIdsToDelete.size(); start += batchSize) {
                List<Long> slice = folderIdsToDelete.subList(
                        start, Math.min(start + batchSize, folderIdsToDelete.size()));
                ctx.runInTransaction(() -> projector.deleteFoldersBatch(slice));
            }
            for (int start = 0; start < foldersToInsert.size(); start += batchSize) {
                List<WbOfflineFolderIndex> slice = foldersToInsert.subList(
                        start, Math.min(start + batchSize, foldersToInsert.size()));
                ctx.runInTransaction(() -> projector.insertFolderEntitiesInBatches(slice));
            }
        }
        ctx.runInTransaction(() -> ctx.upsertRepoState(groupId, normalizedBranch, effectiveBranch, headSha, flowCount));

        ctx.invalidateGraphHealth(groupId, normalizedBranch);
        ctx.dirtyKeys.remove(key);
        ctx.indexedKeys.add(key);
    }

    private OfflineFlowIndexContext.DiskScanResult scanDiskRepo(Path repoPath, Path flowsDir) {
        if (!Files.isDirectory(flowsDir)) {
            return new OfflineFlowIndexContext.DiskScanResult(Map.of(), Map.of());
        }
        Map<String, OfflineFlowIndexContext.DiskFlowEntry> flows = new LinkedHashMap<>();
        Set<Path> allDirs = new LinkedHashSet<>();
        Set<Path> dirsWithSubdirs = new HashSet<>();
        Set<Path> dirsWithFlowYaml = new HashSet<>();
        Map<Path, Integer> nonHiddenFileCount = new HashMap<>();
        try {
            Files.walkFileTree(flowsDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(flowsDir)) {
                        String name = dir.getFileName().toString();
                        if (name.startsWith(".")) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        allDirs.add(dir);
                        Path parent = dir.getParent();
                        if (parent != null && !parent.equals(flowsDir)) {
                            dirsWithSubdirs.add(parent);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String fileName = file.getFileName().toString();
                    if (fileName.startsWith(".")) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path parent = file.getParent();
                    if (parent != null) {
                        nonHiddenFileCount.merge(parent, 1, Integer::sum);
                    }
                    if ("flow.yaml".equals(fileName)) {
                        if (parent != null) {
                            dirsWithFlowYaml.add(parent);
                        }
                        String relative = OfflineFlowIndexService.normalizeFlowPath(repoPath.relativize(file).toString());
                        OfflineFlowIndexContext.FileStat stat =
                                new OfflineFlowIndexContext.FileStat(attrs.lastModifiedTime().toMillis(), attrs.size());
                        flows.put(relative, new OfflineFlowIndexContext.DiskFlowEntry(file, stat));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | UncheckedIOException ex) {
            throw new IllegalStateException("扫描项目组离线任务目录失败: groupRepo=" + repoPath, ex);
        }

        Map<String, WbOfflineFolderIndex> folders = new LinkedHashMap<>();
        for (Path dir : allDirs) {
            boolean isLeafFlowDir = dirsWithFlowYaml.contains(dir)
                    && !dirsWithSubdirs.contains(dir)
                    && nonHiddenFileCount.getOrDefault(dir, 0) == 1;
            if (isLeafFlowDir) {
                continue;
            }
            String folderPath = OfflineFlowIndexService.normalizeFolderPath(repoPath.relativize(dir).toString());
            if (folderPath.isEmpty() || "_flows".equals(folderPath)) {
                continue;
            }
            WbOfflineFolderIndex folder = new WbOfflineFolderIndex();
            folder.setFolderPath(folderPath);
            folder.setParentDir(OfflineFlowIndexService.extractFolderParentDir(folderPath));
            folder.setName(OfflineFlowIndexService.extractFolderName(folderPath));
            folders.put(folderPath, folder);
        }
        return new OfflineFlowIndexContext.DiskScanResult(flows, folders);
    }
}
