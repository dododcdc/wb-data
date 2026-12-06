package com.wbdata.offline.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.wbdata.group.entity.WbProjectGroup;
import com.wbdata.group.mapper.WbProjectGroupMapper;
import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.entity.WbOfflineFlowDatasourceRef;
import com.wbdata.offline.entity.WbOfflineFlowDependency;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.entity.WbOfflineFolderIndex;
import com.wbdata.offline.entity.WbOfflineRepoIndexState;
import com.wbdata.offline.enums.OfflineCrossGroupDependency;
import com.wbdata.offline.enums.OfflineFailurePolicy;
import com.wbdata.offline.enums.OfflineSchedulePeriod;
import com.wbdata.offline.mapper.WbOfflineFlowDatasourceRefMapper;
import com.wbdata.offline.mapper.WbOfflineFlowDependencyMapper;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import com.wbdata.offline.mapper.WbOfflineFolderIndexMapper;
import com.wbdata.offline.mapper.WbOfflineRepoIndexStateMapper;
import com.wbdata.offline.repo.service.GitWorktreeManager;
import com.wbdata.offline.repo.service.RepoLockManager;
import com.wbdata.offline.schedule.dto.OfflineFlowDependencyRef;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Optional;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 离线任务与依赖边投影索引服务：
 * - 磁盘 _flows/star/flow.yaml 与 Git 工作区始终为唯一事实来源；
 * - MySQL 索引表用于加速依赖校验、下游反查、环检测、目录树构建与文件夹删除校验；
 * - 单次写盘后按组锁内增量写通；Git 切分支/合并/rebase 后按文件 mtime+size 增量对账。
 */
@Slf4j
@Service
public class OfflineFlowIndexService {

    public static final String PARSE_STATUS_OK = "OK";
    public static final String PARSE_STATUS_INVALID = "INVALID";

    private static final long GIT_READ_TIMEOUT_SECONDS = 5L;
    private static final int INDEX_BATCH_SIZE = 500;

    private final OfflineProperties offlineProperties;
    private final RepoLockManager repoLockManager;
    @Nullable
    private final WbOfflineFlowIndexMapper indexMapper;
    @Nullable
    private final WbOfflineFlowDependencyMapper dependencyMapper;
    @Nullable
    private final WbOfflineRepoIndexStateMapper stateMapper;
    @Nullable
    private final TransactionTemplate transactionTemplate;
    @Nullable
    private final WbProjectGroupMapper projectGroupMapper;

    private final OfflineFlowYamlSupport yamlSupport = new OfflineFlowYamlSupport();
    private final Set<GroupBranchKey> indexedKeys = ConcurrentHashMap.newKeySet();
    private final Set<GroupBranchKey> dirtyKeys = ConcurrentHashMap.newKeySet();
    private final Set<GroupBranchKey> dirtyHealthKeys = ConcurrentHashMap.newKeySet();
    private final Object startupMonitor = new Object();
    private volatile boolean startupReconciled = false;
    private final AtomicBoolean graphHealthyCacheValid = new AtomicBoolean(false);
    @Nullable
    private volatile String cachedGraphHealthError = null;
    @Nullable
    private GitWorktreeManager gitWorktreeManager;
    @Nullable
    private com.wbdata.offline.mapper.WbOfflineFlowParameterRefMapper parameterRefMapper;
    @Nullable
    private WbOfflineFolderIndexMapper folderMapper;
    @Nullable
    private WbOfflineFlowDatasourceRefMapper datasourceRefMapper;
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();

    @Autowired(required = false)
    public void setFolderMapper(@Nullable WbOfflineFolderIndexMapper folderMapper) {
        this.folderMapper = folderMapper;
    }

    @Autowired(required = false)
    public void setDatasourceRefMapper(@Nullable WbOfflineFlowDatasourceRefMapper datasourceRefMapper) {
        this.datasourceRefMapper = datasourceRefMapper;
    }

    @Autowired(required = false)
    public void setGitWorktreeManager(@Nullable GitWorktreeManager gitWorktreeManager) {
        this.gitWorktreeManager = gitWorktreeManager;
    }

    @Autowired(required = false)
    public void setParameterRefMapper(
            @Nullable com.wbdata.offline.mapper.WbOfflineFlowParameterRefMapper parameterRefMapper) {
        this.parameterRefMapper = parameterRefMapper;
    }

    @Autowired(required = false)
    public void setObjectMapper(@Nullable com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        if (objectMapper != null) {
            this.objectMapper = objectMapper;
        }
    }

    public OfflineFlowIndexService(OfflineProperties offlineProperties,
                                   RepoLockManager repoLockManager,
                                   @Nullable WbOfflineFlowIndexMapper indexMapper,
                                   @Nullable WbOfflineFlowDependencyMapper dependencyMapper,
                                   @Nullable WbOfflineRepoIndexStateMapper stateMapper) {
        this(offlineProperties, repoLockManager, indexMapper, dependencyMapper, stateMapper, null, null);
    }

    @Autowired
    public OfflineFlowIndexService(OfflineProperties offlineProperties,
                                   RepoLockManager repoLockManager,
                                   @Nullable WbOfflineFlowIndexMapper indexMapper,
                                   @Nullable WbOfflineFlowDependencyMapper dependencyMapper,
                                   @Nullable WbOfflineRepoIndexStateMapper stateMapper,
                                   @Nullable TransactionTemplate transactionTemplate,
                                   @Nullable WbProjectGroupMapper projectGroupMapper) {
        this.offlineProperties = offlineProperties;
        this.repoLockManager = repoLockManager;
        this.indexMapper = indexMapper;
        this.dependencyMapper = dependencyMapper;
        this.stateMapper = stateMapper;
        this.transactionTemplate = transactionTemplate;
        this.projectGroupMapper = projectGroupMapper;
    }

    public boolean isEnabled() {
        return indexMapper != null && dependencyMapper != null && stateMapper != null;
    }

    public record IndexedFlowSnapshot(
            Long flowIndexId,
            Long groupId,
            String path,
            String flowId,
            boolean parseOk,
            boolean hasSchedule,
            OfflineSchedulePeriod period,
            OfflineCrossGroupDependency crossGroupDependency,
            OfflineFailurePolicy failurePolicy,
            String cron,
            String timezone,
            boolean enabled
    ) {
    }

    public void reconcileAllExistingGroupsAtStartup() {
        if (!isEnabled()) {
            startupReconciled = true;
            return;
        }
        synchronized (startupMonitor) {
            if (startupReconciled) {
                return;
            }
            List<Long> groupIds = collectKnownGroupIds();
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
                    markDirty(groupId, resolveActiveBranch(groupId));
                }
            }
            startupReconciled = true;
        }
    }

    public void reconcileGroup(Long groupId) {
        if (!isEnabled() || groupId == null) {
            return;
        }
        String branch = resolveActiveBranch(groupId);
        repoLockManager.withBranchWriteLock(groupId, branch, () -> {
            reconcileGroupUnlocked(groupId, branch);
            return null;
        });
    }

    public void onGroupRepoInitialized(Long groupId, String branch) {
        if (!isEnabled() || groupId == null) {
            return;
        }
        String normalizedBranch = normalizeBranchName(branch);
        try {
            if (!groupExistsInDb(groupId)) {
                return;
            }
            runInTransaction(() -> upsertRepoState(groupId, normalizedBranch, null, 0));
            GroupBranchKey key = new GroupBranchKey(groupId, normalizedBranch);
            dirtyKeys.remove(key);
            indexedKeys.add(key);
        } catch (RuntimeException ex) {
            log.error("初始化离线仓库索引状态失败: groupId={}, branch={}", groupId, normalizedBranch, ex);
            markDirty(groupId, normalizedBranch);
        }
    }

    public void onBranchDeleted(Long groupId, String branch) {
        if (!isEnabled() || groupId == null || branch == null || branch.isBlank()) {
            return;
        }
        String normalizedBranch = normalizeBranchName(branch);
        GroupBranchKey key = new GroupBranchKey(groupId, normalizedBranch);
        try {
            runInTransaction(() -> {
                indexMapper.deleteByGroupAndBranch(groupId, normalizedBranch);
                if (folderMapper != null) {
                    folderMapper.deleteByGroupAndBranch(groupId, normalizedBranch);
                }
                stateMapper.deleteByGroupAndBranch(groupId, normalizedBranch);
            });
            if (cachedGraphHealthError != null) {
                invalidateGraphHealth();
            } else {
                dirtyHealthKeys.remove(key);
            }
            dirtyKeys.remove(key);
            indexedKeys.remove(key);
        } catch (RuntimeException ex) {
            log.warn("清理已删除分支索引失败: groupId={}, branch={}", groupId, normalizedBranch, ex);
            markDirty(groupId, normalizedBranch);
        }
    }

    public void onFlowSaved(Long groupId, String flowPath, String yamlContent, @Nullable Path flowFile) {
        if (!isEnabled() || groupId == null || flowPath == null || flowPath.isBlank()) {
            return;
        }
        String normalizedPath = normalizeFlowPath(flowPath);
        if (normalizedPath.isEmpty()) {
            return;
        }
        String branch = resolveActiveBranch(groupId);
        try {
            FileStat stat = readFileStat(flowFile);
            runInTransaction(() -> {
                upsertFlowUnlocked(groupId, branch, normalizedPath, yamlContent, stat);
                ensureAncestorFoldersIndexed(groupId, branch, extractParentDir(normalizedPath));
            });
            invalidateGraphHealth(groupId, branch);
        } catch (RuntimeException ex) {
            log.error("写通更新离线任务索引失败，已标记待自愈: groupId={}, branch={}, path={}", groupId, branch, normalizedPath, ex);
            markDirty(groupId, branch);
        }
    }

    public int batchUpdateOwner(Long groupId, Collection<String> flowPaths, @Nullable Long ownerUserId) {
        if (!isEnabled() || groupId == null || flowPaths == null || flowPaths.isEmpty()) {
            return 0;
        }
        List<String> normalized = flowPaths.stream()
                .filter(p -> p != null && !p.isBlank())
                .map(OfflineFlowIndexService::normalizeFlowPath)
                .distinct()
                .toList();
        if (normalized.isEmpty()) {
            return 0;
        }
        String branch = resolveActiveBranch(groupId);
        LocalDateTime now = LocalDateTime.now();
        int[] totalUpdated = {0};
        runInTransaction(() -> {
            for (int start = 0; start < normalized.size(); start += INDEX_BATCH_SIZE) {
                List<String> slice = normalized.subList(start, Math.min(start + INDEX_BATCH_SIZE, normalized.size()));
                totalUpdated[0] += indexMapper.batchUpdateOwnerByPaths(groupId, branch, ownerUserId, slice, now);
            }
        });
        if (totalUpdated[0] > 0) {
            invalidateGraphHealth(groupId, branch);
        }
        return totalUpdated[0];
    }

    public void onFlowDeleted(Long groupId, String flowPath) {
        if (!isEnabled() || groupId == null || flowPath == null || flowPath.isBlank()) {
            return;
        }
        String normalizedPath = normalizeFlowPath(flowPath);
        if (normalizedPath.isEmpty()) {
            return;
        }
        String branch = resolveActiveBranch(groupId);
        try {
            runInTransaction(() -> {
                int removed = indexMapper.deleteByGroupAndBranchAndPath(groupId, branch, normalizedPath);
                if (removed > 0) {
                    adjustStateFlowCount(groupId, branch, -removed);
                }
            });
            invalidateGraphHealth(groupId, branch);
        } catch (RuntimeException ex) {
            log.error("删除离线任务索引失败，已标记待自愈: groupId={}, branch={}, path={}", groupId, branch, normalizedPath, ex);
            markDirty(groupId, branch);
        }
    }

    public void onFlowMoved(Long groupId, String oldPath, String newPath, @Nullable Path newFlowFile) {
        if (!isEnabled() || groupId == null || oldPath == null || oldPath.isBlank()
                || newPath == null || newPath.isBlank()) {
            return;
        }
        String oldNormalized = normalizeFlowPath(oldPath);
        String newNormalized = normalizeFlowPath(newPath);
        if (oldNormalized.equals(newNormalized)) {
            return;
        }
        String branch = resolveActiveBranch(groupId);
        try {
            FileStat stat = readFileStat(newFlowFile);
            String diskContent = readStringIfRegularFile(newFlowFile);
            String newParentDir = extractParentDir(newNormalized);
            runInTransaction(() -> {
                WbOfflineFlowIndex targetExisting = indexMapper.findByGroupAndBranchAndPath(groupId, branch, newNormalized);
                if (targetExisting != null && targetExisting.getId() != null) {
                    indexMapper.deleteById(targetExisting.getId());
                }
                WbOfflineFlowIndex existing = indexMapper.findByGroupAndBranchAndPath(groupId, branch, oldNormalized);
                if (existing != null) {
                    existing.setBranch(branch);
                    existing.setFlowPath(newNormalized);
                    existing.setParentDir(newParentDir);
                    existing.setFileMtimeMs(stat.mtimeMs());
                    existing.setFileSize(stat.size());
                    existing.setUpdatedAt(LocalDateTime.now());
                    indexMapper.updateById(existing);
                    if (parameterRefMapper != null && existing.getId() != null) {
                        parameterRefMapper.updateFlowPathAndBranch(existing.getId(), newNormalized, branch);
                    }
                    ensureAncestorFoldersIndexed(groupId, branch, newParentDir);
                    return;
                }
                if (diskContent != null) {
                    upsertFlowUnlocked(groupId, branch, newNormalized, diskContent, stat);
                    ensureAncestorFoldersIndexed(groupId, branch, newParentDir);
                }
            });
            invalidateGraphHealth(groupId, branch);
        } catch (RuntimeException ex) {
            log.error("移动离线任务索引失败，已标记待自愈: groupId={}, branch={}, oldPath={}, newPath={}",
                    groupId, branch, oldNormalized, newNormalized, ex);
            markDirty(groupId, branch);
        }
    }

    public void onFolderCreated(Long groupId, String folderPath) {
        if (!isEnabled() || folderMapper == null || groupId == null || folderPath == null || folderPath.isBlank()) {
            return;
        }
        String normalizedFolder = normalizeFolderPath(folderPath);
        if (normalizedFolder.isEmpty() || "_flows".equals(normalizedFolder) || !normalizedFolder.startsWith("_flows/")) {
            return;
        }
        String branch = resolveActiveBranch(groupId);
        try {
            runInTransaction(() -> ensureAncestorFoldersIndexed(groupId, branch, normalizedFolder));
        } catch (RuntimeException ex) {
            log.warn("写入离线目录索引失败，已标记待自愈: groupId={}, branch={}, folderPath={}", groupId, branch, normalizedFolder, ex);
            markDirty(groupId, branch);
        }
    }

    public void onFolderDeleted(Long groupId, String folderPath) {
        if (!isEnabled() || groupId == null || folderPath == null || folderPath.isBlank()) {
            return;
        }
        String prefix = normalizeFolderPrefix(folderPath);
        if (prefix.isEmpty()) {
            return;
        }
        String exactFolder = normalizeFolderPath(folderPath);
        String branch = resolveActiveBranch(groupId);
        try {
            runInTransaction(() -> {
                int removed = indexMapper.deleteByGroupAndBranchAndPathPrefix(groupId, branch, prefix);
                if (removed > 0) {
                    adjustStateFlowCount(groupId, branch, -removed);
                }
                if (folderMapper != null && !exactFolder.isEmpty()) {
                    folderMapper.deleteByGroupAndBranchAndPathPrefixLike(
                            groupId, branch, exactFolder, WbOfflineFlowIndexMapper.escapeLikeValue(prefix) + "%");
                }
            });
            invalidateGraphHealth(groupId, branch);
        } catch (RuntimeException ex) {
            log.error("删除文件夹离线任务索引失败，已标记待自愈: groupId={}, branch={}, folderPath={}", groupId, branch, folderPath, ex);
            markDirty(groupId, branch);
        }
    }

    public void onFolderMoved(Long groupId, String oldFolderPath, String newFolderPath, Path repoPath) {
        if (!isEnabled() || groupId == null || oldFolderPath == null || oldFolderPath.isBlank()
                || newFolderPath == null || newFolderPath.isBlank()) {
            return;
        }
        String oldPrefix = normalizeFolderPrefix(oldFolderPath);
        String newPrefix = normalizeFolderPrefix(newFolderPath);
        String oldExact = normalizeFolderPath(oldFolderPath);
        String newExact = normalizeFolderPath(newFolderPath);
        if (oldPrefix.isEmpty() || newPrefix.isEmpty() || oldPrefix.equals(newPrefix)) {
            return;
        }
        String branch = resolveActiveBranch(groupId);
        try {
            List<WbOfflineFlowIndex> movingRows = indexMapper.findByGroupAndBranchAndPathPrefix(groupId, branch, oldPrefix);
            List<WbOfflineFolderIndex> movingFolders = folderMapper != null && !oldExact.isEmpty()
                    ? collectMovedFolderEntities(groupId, branch, oldExact, newExact, oldPrefix, newPrefix)
                    : List.of();
            if (movingRows.isEmpty() && movingFolders.isEmpty()) {
                if (folderMapper != null && !newExact.isEmpty()) {
                    runInTransaction(() -> ensureAncestorFoldersIndexed(groupId, branch, newExact));
                }
                return;
            }
            runInTransaction(() -> {
                indexMapper.deleteByGroupAndBranchAndPathPrefix(groupId, branch, newPrefix);
                int movedFlows = indexMapper.batchMoveFolderFlows(
                        groupId,
                        branch,
                        oldPrefix,
                        WbOfflineFlowIndexMapper.escapeLikeValue(oldPrefix) + "%",
                        newPrefix,
                        LocalDateTime.now());
                if (movedFlows > 0) {
                    if (parameterRefMapper != null) {
                        parameterRefMapper.batchMoveFolderFlowPaths(
                                groupId,
                                branch,
                                oldPrefix,
                                WbOfflineFlowIndexMapper.escapeLikeValue(oldPrefix) + "%",
                                newPrefix);
                    }
                } else if (!movingRows.isEmpty()) {
                    Map<String, FileStat> statsByNewPath = new HashMap<>(movingRows.size());
                    for (WbOfflineFlowIndex row : movingRows) {
                        String currentPath = row.getFlowPath();
                        if (currentPath == null || !currentPath.startsWith(oldPrefix)) {
                            continue;
                        }
                        String nextPath = newPrefix + currentPath.substring(oldPrefix.length());
                        Path nextFile = repoPath == null ? null : repoPath.resolve(nextPath);
                        statsByNewPath.put(nextPath, readFileStat(nextFile));
                    }
                    for (WbOfflineFlowIndex row : movingRows) {
                        String currentPath = row.getFlowPath();
                        if (currentPath == null || !currentPath.startsWith(oldPrefix)) {
                            continue;
                        }
                        String nextPath = newPrefix + currentPath.substring(oldPrefix.length());
                        FileStat stat = statsByNewPath.getOrDefault(nextPath, FileStat.EMPTY);
                        row.setBranch(branch);
                        row.setFlowPath(nextPath);
                        row.setParentDir(extractParentDir(nextPath));
                        row.setFileMtimeMs(stat.mtimeMs());
                        row.setFileSize(stat.size());
                        row.setUpdatedAt(LocalDateTime.now());
                        indexMapper.updateById(row);
                        if (parameterRefMapper != null && row.getId() != null) {
                            parameterRefMapper.updateFlowPathAndBranch(row.getId(), nextPath, branch);
                        }
                    }
                }
                if (folderMapper != null && !oldExact.isEmpty() && !newExact.isEmpty()) {
                    folderMapper.deleteByGroupAndBranchAndPathPrefixLike(
                            groupId, branch, oldExact, WbOfflineFlowIndexMapper.escapeLikeValue(oldPrefix) + "%");
                    folderMapper.deleteByGroupAndBranchAndPathPrefixLike(
                            groupId, branch, newExact, WbOfflineFlowIndexMapper.escapeLikeValue(newPrefix) + "%");
                    ensureAncestorFoldersIndexed(groupId, branch, newExact);
                    insertFolderEntitiesInBatches(movingFolders);
                }
            });
            invalidateGraphHealth(groupId, branch);
        } catch (RuntimeException ex) {
            log.error("移动文件夹离线任务索引失败，已标记待自愈: groupId={}, branch={}, old={}, new={}",
                    groupId, branch, oldPrefix, newPrefix, ex);
            markDirty(groupId, branch);
        }
    }

    public boolean isGroupBranchIndexed(Long groupId) {
        if (!isEnabled() || groupId == null) {
            return false;
        }
        String branch = resolveActiveBranch(groupId);
        GroupBranchKey key = new GroupBranchKey(groupId, branch);
        return indexedKeys.contains(key) && !dirtyKeys.contains(key);
    }

    public void ensureGroupIndexed(Long groupId) {
        if (!isEnabled() || groupId == null) {
            return;
        }
        String branch = resolveActiveBranch(groupId);
        ensureGroupBranchIndexed(groupId, branch);
    }

    private void ensureGroupBranchIndexed(Long groupId, String branch) {
        GroupBranchKey key = new GroupBranchKey(groupId, branch);
        if (indexedKeys.contains(key) && !dirtyKeys.contains(key)) {
            return;
        }
        repoLockManager.withBranchWriteLock(groupId, branch, () -> {
            if (indexedKeys.contains(key) && !dirtyKeys.contains(key)) {
                return null;
            }
            if (startupReconciled && !dirtyKeys.contains(key) && stateMapper.findByGroupAndBranch(groupId, branch) != null) {
                indexedKeys.add(key);
                return null;
            }
            reconcileGroupUnlocked(groupId, branch);
            return null;
        });
    }

    public void ensureGlobalIndexReady() {
        if (!isEnabled()) {
            return;
        }
        if (!startupReconciled) {
            reconcileAllExistingGroupsAtStartup();
        }
        if (!dirtyKeys.isEmpty()) {
            for (GroupBranchKey dirty : List.copyOf(dirtyKeys)) {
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

    public void assertGraphHealthy() {
        ensureGlobalIndexReady();
        if (graphHealthyCacheValid.get()) {
            String cachedError = cachedGraphHealthError;
            if (cachedError != null) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, cachedError);
            }
            if (!dirtyHealthKeys.isEmpty()) {
                for (GroupBranchKey key : List.copyOf(dirtyHealthKeys)) {
                    if (indexMapper.countInvalidFlowsInGroupBranch(key.groupId(), key.branch()) > 0) {
                        String msg = "无法读取完整任务依赖图，请联系管理员检查";
                        cachedGraphHealthError = msg;
                        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, msg);
                    }
                    if (indexMapper.countDuplicateFlowIdsInGroupBranch(key.groupId(), key.branch()) > 0) {
                        String msg = "任务依赖图存在重复标识，请联系管理员修复";
                        cachedGraphHealthError = msg;
                        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, msg);
                    }
                    dirtyHealthKeys.remove(key);
                }
            }
            return;
        }
        if (indexMapper.countInvalidFlows() > 0) {
            String msg = "无法读取完整任务依赖图，请联系管理员检查";
            cachedGraphHealthError = msg;
            graphHealthyCacheValid.set(true);
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, msg);
        }
        if (indexMapper.countDuplicateFlowIds() > 0) {
            String msg = "任务依赖图存在重复标识，请联系管理员修复";
            cachedGraphHealthError = msg;
            graphHealthyCacheValid.set(true);
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, msg);
        }
        dirtyHealthKeys.clear();
        cachedGraphHealthError = null;
        graphHealthyCacheValid.set(true);
    }

    private void invalidateGraphHealth() {
        graphHealthyCacheValid.set(false);
        cachedGraphHealthError = null;
        dirtyHealthKeys.clear();
    }

    private void invalidateGraphHealth(Long groupId, String branch) {
        if (groupId == null || branch == null) {
            invalidateGraphHealth();
            return;
        }
        if (cachedGraphHealthError != null) {
            invalidateGraphHealth();
            return;
        }
        dirtyHealthKeys.add(new GroupBranchKey(groupId, normalizeBranchName(branch)));
    }

    public Map<String, WbOfflineFlowIndex> listGroupFlowMap(Long groupId) {
        if (!isEnabled() || groupId == null) {
            return Map.of();
        }
        String branch = resolveActiveBranch(groupId);
        ensureGroupBranchIndexed(groupId, branch);
        return listGroupFlowMapPreIndexed(groupId);
    }

    public Map<String, WbOfflineFlowIndex> listGroupFlowMapPreIndexed(Long groupId) {
        if (!isEnabled() || groupId == null) {
            return Map.of();
        }
        String branch = resolveActiveBranch(groupId);
        List<WbOfflineFlowIndex> rows = indexMapper.findByGroupAndBranch(groupId, branch);
        Map<String, WbOfflineFlowIndex> result = new LinkedHashMap<>(rows.size());
        for (WbOfflineFlowIndex row : rows) {
            if (row.getFlowPath() != null) {
                result.put(normalizeFlowPath(row.getFlowPath()), row);
            }
        }
        return result;
    }

    public List<String> findFlowPathsByFlowIds(Long groupId, Collection<String> flowIds) {
        if (!isEnabled() || groupId == null || flowIds == null || flowIds.isEmpty()) {
            return List.of();
        }
        String branch = resolveActiveBranch(groupId);
        List<String> distinctIds = flowIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (distinctIds.isEmpty()) {
            return List.of();
        }
        List<String> paths = new ArrayList<>();
        for (int start = 0; start < distinctIds.size(); start += INDEX_BATCH_SIZE) {
            int end = Math.min(start + INDEX_BATCH_SIZE, distinctIds.size());
            List<WbOfflineFlowIndex> rows = indexMapper.findByGroupAndBranchAndFlowIds(
                    groupId, branch, distinctIds.subList(start, end));
            if (rows != null) {
                for (WbOfflineFlowIndex row : rows) {
                    if (row != null && row.getFlowPath() != null) {
                        paths.add(normalizeFlowPath(row.getFlowPath()));
                    }
                }
            }
        }
        return paths;
    }

    public List<IndexedFlowSnapshot> searchDependencyCandidates(Collection<Long> groupIds,
                                                                Map<Long, String> groupNames,
                                                                @Nullable String keyword,
                                                                @Nullable Long excludeGroupId,
                                                                @Nullable String excludeFlowId,
                                                                int limit) {
        if (!isEnabled() || groupIds == null || groupIds.isEmpty() || limit <= 0) {
            return List.of();
        }
        String normalizedKeyword = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        List<Long> orderedGroupIds = groupIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .sorted(Comparator.comparing(
                        gid -> groupNames == null ? "" : groupNames.getOrDefault(gid, ""),
                        String.CASE_INSENSITIVE_ORDER))
                .toList();
        if (orderedGroupIds.isEmpty()) {
            return List.of();
        }
        List<WbOfflineFlowIndexMapper.GroupBranchRef> matchedGroupBranches = new ArrayList<>();
        List<WbOfflineFlowIndexMapper.GroupBranchRef> keywordGroupBranches = new ArrayList<>();
        for (Long gid : orderedGroupIds) {
            String branch = resolveActiveBranch(gid);
            ensureGroupBranchIndexed(gid, branch);
            WbOfflineFlowIndexMapper.GroupBranchRef ref = new WbOfflineFlowIndexMapper.GroupBranchRef(gid, branch);
            if (normalizedKeyword.isEmpty()) {
                matchedGroupBranches.add(ref);
            } else {
                String gname = groupNames == null ? "" : groupNames.getOrDefault(gid, "");
                if (gname.toLowerCase(Locale.ROOT).contains(normalizedKeyword)) {
                    matchedGroupBranches.add(ref);
                } else {
                    keywordGroupBranches.add(ref);
                }
            }
        }
        String keywordLike = normalizedKeyword.isEmpty()
                ? null
                : "%" + WbOfflineFlowIndexMapper.escapeLikeValue(normalizedKeyword) + "%";
        List<WbOfflineFlowIndex> rows = indexMapper.searchDependencyCandidates(
                matchedGroupBranches,
                keywordGroupBranches,
                orderedGroupIds,
                keywordLike,
                excludeGroupId,
                excludeFlowId,
                limit
        );
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        return rows.stream()
                .filter(this::isParseOk)
                .map(this::toSnapshot)
                .toList();
    }

    public Map<Long, Long> countFlowsByOwnerInCurrentBranch(Long groupId) {
        if (!isEnabled() || groupId == null) {
            return Map.of();
        }
        String branch = resolveActiveBranch(groupId);
        ensureGroupBranchIndexed(groupId, branch);
        List<WbOfflineFlowIndexMapper.OwnerFlowCount> rows =
                indexMapper.countByGroupAndBranchGroupByOwner(groupId, branch);
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        Map<Long, Long> counts = new LinkedHashMap<>();
        for (WbOfflineFlowIndexMapper.OwnerFlowCount row : rows) {
            if (row != null && row.ownerUserId() != null && row.flowCount() != null && row.flowCount() > 0) {
                counts.put(row.ownerUserId(), row.flowCount());
            }
        }
        return counts;
    }

    public WbOfflineFlowIndexMapper.GroupBranchStats summarizeWorkingTreeStats(Long groupId) {
        if (!isEnabled() || groupId == null) {
            return new WbOfflineFlowIndexMapper.GroupBranchStats(0L, 0L);
        }
        String branch = resolveActiveBranch(groupId);
        ensureGroupBranchIndexed(groupId, branch);
        WbOfflineFlowIndexMapper.GroupBranchStats stats = indexMapper.summarizeGroupBranchStats(groupId, branch);
        return stats != null ? stats : new WbOfflineFlowIndexMapper.GroupBranchStats(0L, 0L);
    }

    public List<WbOfflineFlowIndex> listFlowsByPaths(Long groupId, Collection<String> paths) {
        if (!isEnabled() || groupId == null || paths == null || paths.isEmpty()) {
            return List.of();
        }
        String branch = resolveActiveBranch(groupId);
        ensureGroupBranchIndexed(groupId, branch);
        List<String> normalized = paths.stream()
                .filter(p -> p != null && !p.isBlank())
                .map(OfflineFlowIndexService::normalizeFlowPath)
                .distinct()
                .toList();
        if (normalized.isEmpty()) {
            return List.of();
        }
        List<WbOfflineFlowIndex> rows = indexMapper.findByGroupAndBranchAndPaths(groupId, branch, normalized);
        return rows == null ? List.of() : rows;
    }

    public List<WbOfflineFlowIndex> listFirstFlows(Long groupId, int limit) {
        if (!isEnabled() || groupId == null || limit <= 0) {
            return List.of();
        }
        String branch = resolveActiveBranch(groupId);
        ensureGroupBranchIndexed(groupId, branch);
        List<WbOfflineFlowIndex> rows = indexMapper.searchFlowsForTree(groupId, branch, null, null, false, limit);
        return rows == null ? List.of() : rows;
    }

    public List<WbOfflineFlowIndexMapper.ScheduleDistRow> summarizeScheduleDistribution(Long groupId) {
        if (!isEnabled() || groupId == null) {
            return List.of();
        }
        String branch = resolveActiveBranch(groupId);
        ensureGroupBranchIndexed(groupId, branch);
        List<WbOfflineFlowIndexMapper.ScheduleDistRow> rows = indexMapper.summarizeScheduleDistribution(groupId, branch);
        return rows == null ? List.of() : rows;
    }

    public boolean isBranchIndexedAtCommit(Long groupId, String branch, @Nullable String expectedHeadCommitId) {
        if (!isEnabled() || stateMapper == null || groupId == null
                || branch == null || branch.isBlank()
                || expectedHeadCommitId == null || expectedHeadCommitId.isBlank()) {
            return false;
        }
        String normalizedBranch = normalizeBranchName(branch);
        GroupBranchKey key = new GroupBranchKey(groupId, normalizedBranch);
        if (dirtyKeys.contains(key)) {
            return false;
        }
        WbOfflineRepoIndexState state = stateMapper.findByGroupAndBranch(groupId, normalizedBranch);
        return state != null && expectedHeadCommitId.equals(state.getSyncedHeadSha());
    }

    public List<WbOfflineFlowIndexMapper.ScheduleDistRow> summarizeScheduleDistributionForBranch(Long groupId, String branch) {
        if (!isEnabled() || groupId == null || branch == null || branch.isBlank()) {
            return List.of();
        }
        List<WbOfflineFlowIndexMapper.ScheduleDistRow> rows =
                indexMapper.summarizeScheduleDistribution(groupId, normalizeBranchName(branch));
        return rows == null ? List.of() : rows;
    }

    @Nullable
    public Map<Long, Integer> summarizeWorkingTreeDataSourceRefs(Long groupId) {
        if (!isEnabled() || datasourceRefMapper == null || groupId == null) {
            return null;
        }
        String branch = resolveActiveBranch(groupId);
        ensureGroupBranchIndexed(groupId, branch);
        return queryDataSourceRefCounts(groupId, branch);
    }

    @Nullable
    public Map<Long, Integer> summarizeDataSourceRefsForBranch(Long groupId, String branch) {
        if (!isEnabled() || datasourceRefMapper == null || groupId == null || branch == null || branch.isBlank()) {
            return null;
        }
        return queryDataSourceRefCounts(groupId, normalizeBranchName(branch));
    }

    private Map<Long, Integer> queryDataSourceRefCounts(Long groupId, String branch) {
        List<WbOfflineFlowDatasourceRefMapper.DatasourceRefCount> rows =
                datasourceRefMapper.countByGroupAndBranchGroupByDatasource(groupId, branch);
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        Map<Long, Integer> counts = new LinkedHashMap<>();
        for (var row : rows) {
            if (row != null && row.datasourceId() != null && row.flowCount() != null && row.flowCount() > 0) {
                counts.put(row.datasourceId(), row.flowCount().intValue());
            }
        }
        return Map.copyOf(counts);
    }

    public boolean isFolderIndexReady() {
        return isEnabled() && folderMapper != null;
    }

    public List<WbOfflineFolderIndex> listAllFoldersPreIndexed(Long groupId) {
        if (!isFolderIndexReady() || groupId == null) {
            return List.of();
        }
        List<WbOfflineFolderIndex> rows = folderMapper.findByGroupAndBranch(groupId, resolveActiveBranch(groupId));
        return rows == null ? List.of() : rows;
    }

    public List<WbOfflineFolderIndex> listFoldersByParentDirPreIndexed(Long groupId, String parentDir) {
        if (!isFolderIndexReady() || groupId == null) {
            return List.of();
        }
        List<WbOfflineFolderIndex> rows = folderMapper.findByGroupAndBranchAndParentDir(
                groupId, resolveActiveBranch(groupId), normalizeFolderPath(parentDir));
        return rows == null ? List.of() : rows;
    }

    public List<WbOfflineFlowIndex> listFlowsByParentDirPreIndexed(Long groupId, String parentDir) {
        if (!isEnabled() || groupId == null) {
            return List.of();
        }
        List<WbOfflineFlowIndex> rows = indexMapper.findByGroupAndBranchAndParentDir(
                groupId, resolveActiveBranch(groupId), normalizeFolderPath(parentDir));
        return rows == null ? List.of() : rows;
    }

    public Set<String> findNonEmptyFolderParentsPreIndexed(Long groupId, List<String> dirPaths) {
        if (!isEnabled() || groupId == null || dirPaths == null || dirPaths.isEmpty()) {
            return Set.of();
        }
        String branch = resolveActiveBranch(groupId);
        Set<String> nonEmpty = new HashSet<>();
        for (int start = 0; start < dirPaths.size(); start += INDEX_BATCH_SIZE) {
            int end = Math.min(start + INDEX_BATCH_SIZE, dirPaths.size());
            List<String> slice = dirPaths.subList(start, end);
            List<String> flowParents = indexMapper.findNonEmptyParentDirs(groupId, branch, slice);
            if (flowParents != null) {
                nonEmpty.addAll(flowParents);
            }
            if (folderMapper != null) {
                List<String> folderParents = folderMapper.findNonEmptyParentDirs(groupId, branch, slice);
                if (folderParents != null) {
                    nonEmpty.addAll(folderParents);
                }
            }
        }
        return nonEmpty;
    }

    public Set<String> findNonEmptySubfolderParentsPreIndexed(Long groupId, List<String> dirPaths) {
        if (!isFolderIndexReady() || groupId == null || dirPaths == null || dirPaths.isEmpty()) {
            return Set.of();
        }
        String branch = resolveActiveBranch(groupId);
        Set<String> nonEmpty = new HashSet<>();
        for (int start = 0; start < dirPaths.size(); start += INDEX_BATCH_SIZE) {
            int end = Math.min(start + INDEX_BATCH_SIZE, dirPaths.size());
            List<String> slice = dirPaths.subList(start, end);
            List<String> folderParents = folderMapper.findNonEmptyParentDirs(groupId, branch, slice);
            if (folderParents != null) {
                nonEmpty.addAll(folderParents);
            }
        }
        return nonEmpty;
    }

    public List<WbOfflineFlowIndex> listFlowsByPathsPreIndexed(Long groupId, Collection<String> paths) {
        if (!isEnabled() || groupId == null || paths == null || paths.isEmpty()) {
            return List.of();
        }
        List<String> normalized = paths.stream()
                .filter(p -> p != null && !p.isBlank())
                .map(OfflineFlowIndexService::normalizeFlowPath)
                .distinct()
                .toList();
        if (normalized.isEmpty()) {
            return List.of();
        }
        List<WbOfflineFlowIndex> rows = indexMapper.findByGroupAndBranchAndPaths(
                groupId, resolveActiveBranch(groupId), normalized);
        return rows == null ? List.of() : rows;
    }

    public List<WbOfflineFlowIndex> searchFlowsForTreePreIndexed(Long groupId,
                                                                 @Nullable String keyword,
                                                                 @Nullable Long ownerUserId,
                                                                 boolean unassignedOnly,
                                                                 int limit) {
        if (!isEnabled() || groupId == null || limit <= 0) {
            return List.of();
        }
        String normalizedKeyword = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        String keywordLike = normalizedKeyword.isEmpty()
                ? null
                : "%" + WbOfflineFlowIndexMapper.escapeLikeValue(normalizedKeyword) + "%";
        List<WbOfflineFlowIndex> rows = indexMapper.searchFlowsForTree(
                groupId, resolveActiveBranch(groupId), keywordLike, ownerUserId, unassignedOnly, limit);
        return rows == null ? List.of() : rows;
    }

    public List<WbOfflineFolderIndex> searchFoldersForTreePreIndexed(Long groupId,
                                                                     @Nullable String keyword,
                                                                     int limit) {
        if (!isFolderIndexReady() || groupId == null || limit <= 0) {
            return List.of();
        }
        String normalizedKeyword = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        String keywordLike = normalizedKeyword.isEmpty()
                ? null
                : "%" + WbOfflineFlowIndexMapper.escapeLikeValue(normalizedKeyword) + "%";
        List<WbOfflineFolderIndex> rows = folderMapper.searchByKeyword(
                groupId, resolveActiveBranch(groupId), keywordLike, limit);
        return rows == null ? List.of() : rows;
    }

    public List<WbOfflineFlowIndex> listFlowsByGroupAndOwner(Long groupId, Long ownerUserId) {
        if (!isEnabled() || groupId == null || ownerUserId == null) {
            return List.of();
        }
        String branch = resolveActiveBranch(groupId);
        return listFlowsByGroupAndBranchAndOwner(groupId, branch, ownerUserId);
    }

    public List<WbOfflineFlowIndex> listFlowsByGroupAndBranchAndOwner(Long groupId, String branch, Long ownerUserId) {
        if (!isEnabled() || groupId == null || ownerUserId == null) {
            return List.of();
        }
        String normalizedBranch = normalizeBranchName(branch);
        ensureGroupBranchIndexed(groupId, normalizedBranch);
        List<WbOfflineFlowIndex> rows = indexMapper.findByGroupAndBranchAndOwnerUserId(groupId, normalizedBranch, ownerUserId);
        return rows == null ? List.of() : rows;
    }

    public List<WbOfflineFlowIndex> listFlowsByGroupAndOwnerAllBranches(Long groupId, Long ownerUserId) {
        if (!isEnabled() || groupId == null || ownerUserId == null) {
            return List.of();
        }
        ensureGroupIndexed(groupId);
        List<WbOfflineFlowIndex> rows = indexMapper.findByGroupAndOwnerUserId(groupId, ownerUserId);
        return rows == null ? List.of() : rows;
    }

    public Map<String, Long> findFlowOwnersByGroupAndBranches(Long groupId, Map<String, Set<String>> flowIdsByBranch) {
        if (!isEnabled() || groupId == null || flowIdsByBranch == null || flowIdsByBranch.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> result = new LinkedHashMap<>();
        Set<String> unresolved = new LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> entry : flowIdsByBranch.entrySet()) {
            Set<String> flowIds = entry.getValue();
            if (flowIds == null || flowIds.isEmpty()) {
                continue;
            }
            String branchKey = entry.getKey() == null || entry.getKey().isBlank()
                    ? OfflineBranchContext.MAIN_BRANCH
                    : normalizeBranchName(entry.getKey());
            ensureGroupBranchIndexed(groupId, branchKey);
            List<WbOfflineFlowIndex> rows = indexMapper.findByGroupAndBranchAndFlowIds(
                    groupId, branchKey, List.copyOf(flowIds));
            if (rows != null) {
                for (WbOfflineFlowIndex row : rows) {
                    if (row != null && row.getFlowId() != null && row.getOwnerUserId() != null) {
                        result.putIfAbsent(branchKey + "::" + row.getFlowId(), row.getOwnerUserId());
                        result.putIfAbsent(row.getFlowId(), row.getOwnerUserId());
                    }
                }
            }
            for (String flowId : flowIds) {
                if (!result.containsKey(branchKey + "::" + flowId)) {
                    unresolved.add(flowId);
                }
            }
        }
        if (!unresolved.isEmpty()) {
            List<WbOfflineFlowIndex> fallbackRows = indexMapper.findByGroupAndFlowIds(groupId, List.copyOf(unresolved));
            if (fallbackRows != null) {
                for (WbOfflineFlowIndex row : fallbackRows) {
                    if (row != null && row.getFlowId() != null && row.getOwnerUserId() != null) {
                        result.putIfAbsent(row.getFlowId(), row.getOwnerUserId());
                    }
                }
            }
        }
        return result;
    }

    public long countFlowsByGroupAndOwner(Long groupId, Long ownerUserId) {
        if (!isEnabled() || groupId == null || ownerUserId == null) {
            return 0L;
        }
        ensureGroupIndexed(groupId);
        return indexMapper.countByGroupAndOwnerUserId(groupId, ownerUserId);
    }

    public Map<Long, Long> countFlowsByOwnerAcrossGroups(Long ownerUserId) {
        if (!isEnabled() || ownerUserId == null) {
            return Map.of();
        }
        ensureGlobalIndexReady();
        List<Map<String, Object>> rows = indexMapper.countByOwnerUserIdGroupByGroup(ownerUserId);
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        Map<Long, Long> counts = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Object rawGroupId = row.get("groupId");
            Object rawCnt = row.get("cnt");
            if (rawGroupId instanceof Number gid && rawCnt instanceof Number cnt) {
                long value = cnt.longValue();
                if (value > 0) {
                    counts.put(gid.longValue(), value);
                }
            }
        }
        return counts;
    }

    public List<IndexedFlowSnapshot> findFlowsByGroupIds(Collection<Long> groupIds) {
        if (!isEnabled() || groupIds == null || groupIds.isEmpty()) {
            return List.of();
        }
        List<Long> distinctGroupIds = groupIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (distinctGroupIds.isEmpty()) {
            return List.of();
        }
        List<IndexedFlowSnapshot> snapshots = new ArrayList<>();
        for (Long groupId : distinctGroupIds) {
            String branch = resolveActiveBranch(groupId);
            ensureGroupBranchIndexed(groupId, branch);
            indexMapper.findByGroupAndBranch(groupId, branch).stream()
                    .filter(this::isParseOk)
                    .map(this::toSnapshot)
                    .forEach(snapshots::add);
        }
        return snapshots;
    }

    public Map<OfflineFlowDependencyRef, IndexedFlowSnapshot> findFlowsByRefs(Collection<OfflineFlowDependencyRef> refs) {
        if (!isEnabled() || refs == null || refs.isEmpty()) {
            return Map.of();
        }
        Map<Long, Set<String>> flowIdsByGroup = new LinkedHashMap<>();
        for (OfflineFlowDependencyRef ref : refs) {
            if (ref == null || ref.groupId() == null || ref.flowId() == null || ref.flowId().isBlank()) {
                continue;
            }
            flowIdsByGroup.computeIfAbsent(ref.groupId(), ignored -> new LinkedHashSet<>()).add(ref.flowId());
        }
        if (flowIdsByGroup.isEmpty()) {
            return Map.of();
        }
        Map<OfflineFlowDependencyRef, IndexedFlowSnapshot> result = new LinkedHashMap<>();
        for (Map.Entry<Long, Set<String>> entry : flowIdsByGroup.entrySet()) {
            Long targetGroupId = entry.getKey();
            String targetBranch = resolveActiveBranch(targetGroupId);
            ensureGroupBranchIndexed(targetGroupId, targetBranch);
            List<WbOfflineFlowIndex> rows = indexMapper.findByGroupAndBranchAndFlowIds(
                    targetGroupId, targetBranch, List.copyOf(entry.getValue()));
            for (WbOfflineFlowIndex row : rows) {
                if (isParseOk(row) && row.getFlowId() != null) {
                    result.putIfAbsent(new OfflineFlowDependencyRef(row.getGroupId(), row.getFlowId()), toSnapshot(row));
                }
            }
        }
        return result;
    }

    @Nullable
    public IndexedFlowSnapshot findByGroupAndFlowId(Long groupId, String flowId) {
        if (!isEnabled() || groupId == null || flowId == null || flowId.isBlank()) {
            return null;
        }
        String branch = resolveActiveBranch(groupId);
        ensureGroupBranchIndexed(groupId, branch);
        List<WbOfflineFlowIndex> rows = indexMapper.findByGroupAndBranchAndFlowId(groupId, branch, flowId);
        return rows.stream()
                .filter(this::isParseOk)
                .findFirst()
                .map(this::toSnapshot)
                .orElse(null);
    }

    @Nullable
    public String findFlowPath(Long groupId, @Nullable String branch, String flowId) {
        if (!isEnabled() || groupId == null || flowId == null || flowId.isBlank()) {
            return null;
        }
        String normalizedFlowId = flowId.trim();
        if (branch != null && !branch.isBlank()) {
            List<WbOfflineFlowIndex> branchRows = indexMapper.findByGroupAndBranchAndFlowId(
                    groupId, branch.trim(), normalizedFlowId);
            String branchMatch = pickFlowPath(branchRows);
            if (branchMatch != null) {
                return branchMatch;
            }
        }
        return pickFlowPath(indexMapper.findByGroupAndFlowId(groupId, normalizedFlowId));
    }

    @Nullable
    private String pickFlowPath(@Nullable List<WbOfflineFlowIndex> rows) {
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        return rows.stream()
                .filter(row -> row != null && row.getFlowPath() != null && !row.getFlowPath().isBlank())
                .sorted((left, right) -> Boolean.compare(isParseOk(right), isParseOk(left)))
                .map(WbOfflineFlowIndex::getFlowPath)
                .findFirst()
                .orElse(null);
    }

    public List<IndexedFlowSnapshot> findDirectDependents(OfflineFlowDependencyRef upstream) {
        if (!isEnabled() || upstream == null || upstream.groupId() == null
                || upstream.flowId() == null || upstream.flowId().isBlank()) {
            return List.of();
        }
        ensureGlobalIndexReady();
        List<WbOfflineFlowDependency> edges = dependencyMapper.findByUpstream(upstream.groupId(), upstream.flowId());
        if (edges.isEmpty()) {
            return List.of();
        }
        List<Long> indexIds = edges.stream()
                .map(WbOfflineFlowDependency::getFlowIndexId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (indexIds.isEmpty()) {
            return List.of();
        }
        return indexMapper.findByIds(indexIds).stream()
                .filter(this::isParseOk)
                .map(this::toSnapshot)
                .toList();
    }

    public List<IndexedFlowSnapshot> findExternalDependentsOfFolder(Long groupId, String folderPath) {
        if (!isEnabled() || groupId == null || folderPath == null || folderPath.isBlank()) {
            return List.of();
        }
        String prefix = normalizeFolderPrefix(folderPath);
        if (prefix.isEmpty()) {
            return List.of();
        }
        String branch = resolveActiveBranch(groupId);
        ensureGlobalIndexReady();
        List<WbOfflineFlowIndex> folderFlows = indexMapper.findByGroupAndBranchAndPathPrefix(groupId, branch, prefix);
        if (folderFlows.isEmpty()) {
            return List.of();
        }
        Set<Long> deletedIndexIds = new HashSet<>();
        List<String> targetFlowIds = new ArrayList<>();
        for (WbOfflineFlowIndex row : folderFlows) {
            if (row.getId() != null) {
                deletedIndexIds.add(row.getId());
            }
            if (row.getFlowId() != null && !row.getFlowId().isBlank()) {
                targetFlowIds.add(row.getFlowId());
            }
        }
        List<String> distinctFlowIds = targetFlowIds.stream().distinct().toList();
        if (distinctFlowIds.isEmpty()) {
            return List.of();
        }
        List<WbOfflineFlowDependency> incomingEdges =
                dependencyMapper.findByUpstreamGroupAndFlowIds(groupId, distinctFlowIds);
        List<Long> externalIndexIds = incomingEdges.stream()
                .map(WbOfflineFlowDependency::getFlowIndexId)
                .filter(id -> id != null && !deletedIndexIds.contains(id))
                .distinct()
                .toList();
        if (externalIndexIds.isEmpty()) {
            return List.of();
        }
        return indexMapper.findByIds(externalIndexIds).stream()
                .filter(this::isParseOk)
                .filter(row -> !Objects.equals(row.getGroupId(), groupId)
                        || Objects.equals(normalizeBranchName(row.getBranch()), branch))
                .map(this::toSnapshot)
                .toList();
    }

    public boolean createsCycle(OfflineFlowDependencyRef self, List<OfflineFlowDependencyRef> newDependencies) {
        if (!isEnabled() || self == null || newDependencies == null || newDependencies.isEmpty()) {
            return false;
        }
        ensureGlobalIndexReady();
        Set<OfflineFlowDependencyRef> visited = new HashSet<>();
        List<OfflineFlowDependencyRef> frontier = new ArrayList<>(newDependencies);
        while (!frontier.isEmpty()) {
            Map<Long, Set<String>> nextByGroup = new LinkedHashMap<>();
            for (OfflineFlowDependencyRef node : frontier) {
                if (node == null || node.groupId() == null || node.flowId() == null || node.flowId().isBlank()) {
                    continue;
                }
                if (node.equals(self)) {
                    return true;
                }
                if (visited.add(node)) {
                    nextByGroup.computeIfAbsent(node.groupId(), ignored -> new LinkedHashSet<>()).add(node.flowId());
                }
            }
            if (nextByGroup.isEmpty()) {
                break;
            }
            List<OfflineFlowDependencyRef> nextFrontier = new ArrayList<>();
            for (Map.Entry<Long, Set<String>> entry : nextByGroup.entrySet()) {
                List<WbOfflineFlowDependency> edges = dependencyMapper.findByDownstreamGroupAndFlowIds(
                        entry.getKey(), List.copyOf(entry.getValue()));
                for (WbOfflineFlowDependency edge : edges) {
                    if (edge.getUpstreamGroupId() != null
                            && edge.getUpstreamFlowId() != null
                            && !edge.getUpstreamFlowId().isBlank()) {
                        nextFrontier.add(new OfflineFlowDependencyRef(
                                edge.getUpstreamGroupId(), edge.getUpstreamFlowId()));
                    }
                }
            }
            frontier = nextFrontier;
        }
        return false;
    }

    private void reconcileGroupUnlocked(Long groupId, String targetBranch) {
        String normalizedBranch = normalizeBranchName(targetBranch);
        GroupBranchKey key = new GroupBranchKey(groupId, normalizedBranch);
        if (!groupExistsInDb(groupId)) {
            dirtyKeys.remove(key);
            return;
        }
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        Path flowsDir = repoPath.resolve("_flows");
        DiskScanResult scan = scanDiskRepo(repoPath, flowsDir);
        Map<String, DiskFlowEntry> diskFlows = scan.flows();
        List<WbOfflineFlowIndex> existingRows = indexMapper.findByGroupAndBranch(groupId, normalizedBranch);
        Map<String, WbOfflineFlowIndex> dbByPath = new HashMap<>(existingRows.size());
        for (WbOfflineFlowIndex row : existingRows) {
            if (row.getFlowPath() != null) {
                dbByPath.put(normalizeFlowPath(row.getFlowPath()), row);
            }
        }

        List<Long> toDeleteIds = new ArrayList<>();
        for (WbOfflineFlowIndex row : existingRows) {
            String normalizedPath = row.getFlowPath() == null ? "" : normalizeFlowPath(row.getFlowPath());
            if (!diskFlows.containsKey(normalizedPath) && row.getId() != null) {
                toDeleteIds.add(row.getId());
            }
        }

        List<PreparedFlowIndex> toInsert = new ArrayList<>();
        List<PreparedFlowIndex> toUpdate = new ArrayList<>();
        for (Map.Entry<String, DiskFlowEntry> entry : diskFlows.entrySet()) {
            String flowPath = entry.getKey();
            DiskFlowEntry diskEntry = entry.getValue();
            Path flowFile = diskEntry.path();
            FileStat stat = diskEntry.stat();
            WbOfflineFlowIndex existing = dbByPath.get(flowPath);
            if (existing != null
                    && PARSE_STATUS_OK.equals(existing.getParseStatus())
                    && Objects.equals(existing.getFileMtimeMs(), stat.mtimeMs())
                    && Objects.equals(existing.getFileSize(), stat.size())) {
                continue;
            }
            String content = readStringIfRegularFile(flowFile);
            PreparedFlowIndex prepared = prepareFlowForPersistence(groupId, normalizedBranch, flowPath, repoPath, content, stat, existing);
            if (existing != null && existing.getId() != null) {
                toUpdate.add(prepared);
            } else {
                toInsert.add(prepared);
            }
        }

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

        String gitBranch = readGitBranch(repoPath);
        String effectiveBranch = gitBranch != null ? normalizeBranchName(gitBranch) : normalizedBranch;
        String headSha = readGitHead(repoPath);
        int flowCount = diskFlows.size();

        for (int start = 0; start < toDeleteIds.size(); start += INDEX_BATCH_SIZE) {
            List<Long> slice = toDeleteIds.subList(start, Math.min(start + INDEX_BATCH_SIZE, toDeleteIds.size()));
            runInTransaction(() -> deleteFlowIndicesBatch(slice));
        }
        for (int start = 0; start < toInsert.size(); start += INDEX_BATCH_SIZE) {
            List<PreparedFlowIndex> slice = toInsert.subList(start, Math.min(start + INDEX_BATCH_SIZE, toInsert.size()));
            runInTransaction(() -> insertFlowsBatch(slice));
        }
        for (int start = 0; start < toUpdate.size(); start += INDEX_BATCH_SIZE) {
            List<PreparedFlowIndex> slice = toUpdate.subList(start, Math.min(start + INDEX_BATCH_SIZE, toUpdate.size()));
            runInTransaction(() -> updateFlowsBatch(slice));
        }
        if (folderMapper != null) {
            for (int start = 0; start < folderIdsToDelete.size(); start += INDEX_BATCH_SIZE) {
                List<Long> slice = folderIdsToDelete.subList(start, Math.min(start + INDEX_BATCH_SIZE, folderIdsToDelete.size()));
                runInTransaction(() -> deleteFoldersBatch(slice));
            }
            for (int start = 0; start < foldersToInsert.size(); start += INDEX_BATCH_SIZE) {
                List<WbOfflineFolderIndex> slice = foldersToInsert.subList(start, Math.min(start + INDEX_BATCH_SIZE, foldersToInsert.size()));
                runInTransaction(() -> insertFolderEntitiesInBatches(slice));
            }
        }
        runInTransaction(() -> upsertRepoState(groupId, normalizedBranch, effectiveBranch, headSha, flowCount));

        invalidateGraphHealth(groupId, normalizedBranch);
        dirtyKeys.remove(key);
        indexedKeys.add(key);
    }

    private DiskScanResult scanDiskRepo(Path repoPath, Path flowsDir) {
        if (!Files.isDirectory(flowsDir)) {
            return new DiskScanResult(Map.of(), Map.of());
        }
        Map<String, DiskFlowEntry> flows = new LinkedHashMap<>();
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
                        String relative = normalizeFlowPath(repoPath.relativize(file).toString());
                        FileStat stat = new FileStat(attrs.lastModifiedTime().toMillis(), attrs.size());
                        flows.put(relative, new DiskFlowEntry(file, stat));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | java.io.UncheckedIOException ex) {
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
            String folderPath = normalizeFolderPath(repoPath.relativize(dir).toString());
            if (folderPath.isEmpty() || "_flows".equals(folderPath)) {
                continue;
            }
            WbOfflineFolderIndex folder = new WbOfflineFolderIndex();
            folder.setFolderPath(folderPath);
            folder.setParentDir(extractFolderParentDir(folderPath));
            folder.setName(extractFolderName(folderPath));
            folders.put(folderPath, folder);
        }
        return new DiskScanResult(flows, folders);
    }

    private void deleteFlowIndicesBatch(List<Long> ids) {
        if (ids.isEmpty()) {
            return;
        }
        int deletedDeps = dependencyMapper.deleteByFlowIndexIds(ids);
        if (deletedDeps == 0) {
            for (Long id : ids) {
                dependencyMapper.deleteByFlowIndexId(id);
            }
        }
        if (parameterRefMapper != null) {
            parameterRefMapper.deleteByFlowIndexIds(ids);
        }
        if (datasourceRefMapper != null) {
            datasourceRefMapper.deleteByFlowIndexIds(ids);
        }
        int deleted = indexMapper.deleteByIds(ids);
        if (deleted == 0) {
            for (Long id : ids) {
                indexMapper.deleteById(id);
            }
        }
    }

    private void insertFlowsBatch(List<PreparedFlowIndex> items) {
        if (items.isEmpty()) {
            return;
        }
        List<WbOfflineFlowIndex> entities = items.stream().map(PreparedFlowIndex::entity).toList();
        int inserted = indexMapper.insertBatch(entities);
        boolean needSingleInsert = inserted == 0 || entities.stream().anyMatch(e -> e.getId() == null);
        if (needSingleInsert) {
            for (WbOfflineFlowIndex entity : entities) {
                if (entity.getId() == null) {
                    indexMapper.insert(entity);
                }
            }
        }
        persistRelatedRowsBatch(items);
    }

    private void updateFlowsBatch(List<PreparedFlowIndex> items) {
        if (items.isEmpty()) {
            return;
        }
        List<Long> ids = items.stream()
                .map(p -> p.entity().getId())
                .filter(Objects::nonNull)
                .toList();
        if (!ids.isEmpty()) {
            int deletedDeps = dependencyMapper.deleteByFlowIndexIds(ids);
            if (deletedDeps == 0) {
                for (Long id : ids) {
                    dependencyMapper.deleteByFlowIndexId(id);
                }
            }
            if (parameterRefMapper != null) {
                parameterRefMapper.deleteByFlowIndexIds(ids);
            }
            if (datasourceRefMapper != null) {
                datasourceRefMapper.deleteByFlowIndexIds(ids);
            }
        }
        List<WbOfflineFlowIndex> entities = items.stream().map(PreparedFlowIndex::entity).toList();
        int updated = indexMapper.upsertBatch(entities);
        if (updated == 0) {
            for (PreparedFlowIndex item : items) {
                indexMapper.updateById(item.entity());
            }
        }
        persistRelatedRowsBatch(items);
    }

    private void persistRelatedRowsBatch(List<PreparedFlowIndex> items) {
        List<WbOfflineFlowDependency> allDeps = new ArrayList<>();
        List<com.wbdata.offline.entity.WbOfflineFlowParameterRef> allParamRefs = new ArrayList<>();
        List<WbOfflineFlowDatasourceRef> allDsRefs = new ArrayList<>();
        for (PreparedFlowIndex item : items) {
            Long flowIndexId = item.entity().getId();
            if (flowIndexId == null) {
                continue;
            }
            for (WbOfflineFlowDependency dep : item.dependencies()) {
                dep.setFlowIndexId(flowIndexId);
                allDeps.add(dep);
            }
            for (var ref : item.parameterRefs()) {
                ref.setFlowIndexId(flowIndexId);
                allParamRefs.add(ref);
            }
            for (WbOfflineFlowDatasourceRef dsRef : item.datasourceRefs()) {
                dsRef.setFlowIndexId(flowIndexId);
                allDsRefs.add(dsRef);
            }
        }
        if (!allDeps.isEmpty()) {
            int inserted = dependencyMapper.insertBatch(allDeps);
            if (inserted == 0) {
                for (WbOfflineFlowDependency dep : allDeps) {
                    dependencyMapper.insert(dep);
                }
            }
        }
        if (parameterRefMapper != null && !allParamRefs.isEmpty()) {
            int inserted = parameterRefMapper.insertBatch(allParamRefs);
            if (inserted == 0) {
                for (var ref : allParamRefs) {
                    parameterRefMapper.insert(ref);
                }
            }
        }
        if (datasourceRefMapper != null && !allDsRefs.isEmpty()) {
            datasourceRefMapper.insertBatchIgnore(allDsRefs);
        }
    }

    private void deleteFoldersBatch(List<Long> ids) {
        if (folderMapper == null || ids.isEmpty()) {
            return;
        }
        int deleted = folderMapper.deleteByIds(ids);
        if (deleted == 0) {
            for (Long id : ids) {
                folderMapper.deleteById(id);
            }
        }
    }

    private void upsertFlowUnlocked(Long groupId, String branch, String normalizedPath, String yamlContent, FileStat stat) {
        WbOfflineFlowIndex existing = indexMapper.findByGroupAndBranchAndPath(groupId, branch, normalizedPath);
        persistParsedFlow(groupId, branch, normalizedPath, yamlContent, stat, existing);
        if (existing == null) {
            adjustStateFlowCount(groupId, branch, 1);
        }
    }

    private void persistParsedFlow(Long groupId,
                                   String branch,
                                   String normalizedPath,
                                   @Nullable String yamlContent,
                                   FileStat stat,
                                   @Nullable WbOfflineFlowIndex existing) {
        Path repoPath = resolveEffectiveRepoPath(groupId);
        PreparedFlowIndex prepared = prepareFlowForPersistence(
                groupId, branch, normalizedPath, repoPath, yamlContent, stat, existing);
        WbOfflineFlowIndex entity = prepared.entity();
        if (existing != null && existing.getId() != null) {
            entity.setId(existing.getId());
            indexMapper.updateById(entity);
            dependencyMapper.deleteByFlowIndexId(existing.getId());
            if (parameterRefMapper != null) {
                parameterRefMapper.deleteByFlowIndexId(existing.getId());
            }
            if (datasourceRefMapper != null) {
                datasourceRefMapper.deleteByFlowIndexId(existing.getId());
            }
        } else {
            indexMapper.insert(entity);
        }
        persistRelatedRowsBatch(List.of(prepared));
    }

    private PreparedFlowIndex prepareFlowForPersistence(Long groupId,
                                                        String branch,
                                                        String normalizedPath,
                                                        Path repoPath,
                                                        @Nullable String yamlContent,
                                                        FileStat stat,
                                                        @Nullable WbOfflineFlowIndex existing) {
        ParsedFlowProjection parsed = parseForProjection(yamlContent);
        WbOfflineFlowIndex entity = parsed.toEntity(groupId, branch, normalizedPath, stat);
        if (existing != null && existing.getId() != null) {
            entity.setId(existing.getId());
        }
        List<WbOfflineFlowDependency> deps = new ArrayList<>();
        if (PARSE_STATUS_OK.equals(entity.getParseStatus())
                && entity.getFlowId() != null
                && !parsed.dependencies().isEmpty()) {
            Set<String> seenEdges = new HashSet<>();
            for (OfflineFlowDependencyRef ref : parsed.dependencies()) {
                if (ref == null || ref.groupId() == null || ref.flowId() == null || ref.flowId().isBlank()) {
                    continue;
                }
                String dedupKey = ref.groupId() + ":" + ref.flowId();
                if (!seenEdges.add(dedupKey)) {
                    continue;
                }
                WbOfflineFlowDependency edge = new WbOfflineFlowDependency();
                edge.setFlowIndexId(entity.getId());
                edge.setDownstreamGroupId(groupId);
                edge.setDownstreamFlowId(entity.getFlowId());
                edge.setUpstreamGroupId(ref.groupId());
                edge.setUpstreamFlowId(ref.flowId());
                deps.add(edge);
            }
        }
        List<com.wbdata.offline.entity.WbOfflineFlowParameterRef> paramRefs =
                collectParameterRefs(groupId, branch, normalizedPath, repoPath, entity.getId());
        List<WbOfflineFlowDatasourceRef> dsRefs =
                collectDatasourceRefs(groupId, branch, repoPath, yamlContent, entity.getId());
        return new PreparedFlowIndex(entity, deps, paramRefs, dsRefs);
    }

    private List<com.wbdata.offline.entity.WbOfflineFlowParameterRef> collectParameterRefs(Long groupId,
                                                                                            String branch,
                                                                                            String normalizedFlowPath,
                                                                                            Path repoPath,
                                                                                            @Nullable Long flowIndexId) {
        if (parameterRefMapper == null) {
            return List.of();
        }
        Path flowFile = repoPath.resolve(normalizedFlowPath).normalize();
        Path parent = flowFile.getParent();
        if (parent == null || !parent.startsWith(repoPath)) {
            return List.of();
        }
        Path paramFile = parent.resolve(".parameters.json");
        if (!Files.isRegularFile(paramFile)) {
            return List.of();
        }
        List<com.wbdata.offline.entity.WbOfflineFlowParameterRef> refs = new ArrayList<>();
        try {
            String json = Files.readString(paramFile, StandardCharsets.UTF_8);
            com.wbdata.offline.parameter.dto.FlowParameterSnapshot snapshot =
                    com.wbdata.offline.parameter.service.FlowParameterSnapshotCodec.read(objectMapper, json);
            if (snapshot.groups() != null && !snapshot.groups().isEmpty()) {
                for (var bound : snapshot.groups()) {
                    if (bound == null || bound.groupCode() == null || bound.groupCode().isBlank()) {
                        continue;
                    }
                    String scope = bound.scope() == null || bound.scope().isBlank() ? "GROUP" : bound.scope();
                    Long sourceGroupId = "GLOBAL".equals(scope)
                            ? null
                            : (bound.sourceGroupId() != null ? bound.sourceGroupId() : groupId);
                    refs.add(buildParameterRef(flowIndexId, groupId, normalizedFlowPath, branch,
                            scope, sourceGroupId, bound.groupCode(), bound.groupVersion()));
                }
            } else if (snapshot.groupCode() != null && !snapshot.groupCode().isBlank()) {
                refs.add(buildParameterRef(flowIndexId, groupId, normalizedFlowPath, branch,
                        "GROUP", groupId, snapshot.groupCode(), snapshot.groupVersion()));
            }
        } catch (IOException | RuntimeException ex) {
            log.warn("解析任务参数快照失败，跳过引用索引写入: groupId={}, path={}", groupId, normalizedFlowPath, ex);
        }
        return refs;
    }

    private List<WbOfflineFlowDatasourceRef> collectDatasourceRefs(Long groupId,
                                                                     String branch,
                                                                     Path repoPath,
                                                                     @Nullable String yamlContent,
                                                                     @Nullable Long flowIndexId) {
        if (datasourceRefMapper == null || yamlContent == null || yamlContent.isBlank()) {
            return List.of();
        }
        Set<Long> dsIds = new LinkedHashSet<>(OfflineDataSourceRefParser.extractDataSourceIdsFromFlowYaml(yamlContent));
        for (String transferRel : OfflineDataSourceRefParser.extractTransferConfigPathsFromFlowYaml(yamlContent)) {
            Path transferFile = repoPath.resolve(transferRel).normalize();
            if (!transferFile.startsWith(repoPath) || !Files.isRegularFile(transferFile)) {
                continue;
            }
            try {
                String json = Files.readString(transferFile, StandardCharsets.UTF_8);
                dsIds.addAll(OfflineDataSourceRefParser.extractDataSourceIdsFromTransferJson(json));
            } catch (IOException ignored) {
                // Ignore unreadable transfer file.
            }
        }
        if (dsIds.isEmpty()) {
            return List.of();
        }
        List<WbOfflineFlowDatasourceRef> refs = new ArrayList<>(dsIds.size());
        for (Long dsId : dsIds) {
            WbOfflineFlowDatasourceRef ref = new WbOfflineFlowDatasourceRef();
            ref.setFlowIndexId(flowIndexId);
            ref.setGroupId(groupId);
            ref.setBranch(branch);
            ref.setDatasourceId(dsId);
            refs.add(ref);
        }
        return refs;
    }

    private com.wbdata.offline.entity.WbOfflineFlowParameterRef buildParameterRef(@Nullable Long flowIndexId,
                                                                                  Long flowGroupId,
                                                                                  String flowPath,
                                                                                  String branch,
                                                                                  String scope,
                                                                                  @Nullable Long sourceGroupId,
                                                                                  String code,
                                                                                  int boundVersion) {
        var ref = new com.wbdata.offline.entity.WbOfflineFlowParameterRef();
        ref.setFlowIndexId(flowIndexId);
        ref.setFlowGroupId(flowGroupId);
        ref.setFlowPath(flowPath);
        ref.setBranch(branch);
        ref.setParamScope(scope);
        ref.setSourceGroupId(sourceGroupId);
        ref.setParamGroupCode(code);
        ref.setBoundVersion(boundVersion);
        return ref;
    }

    private void ensureAncestorFoldersIndexed(Long groupId, String branch, String folderPath) {
        if (folderMapper == null || folderPath == null || folderPath.isBlank()) {
            return;
        }
        String normalized = normalizeFolderPath(folderPath);
        if (normalized.isEmpty() || "_flows".equals(normalized) || !normalized.startsWith("_flows/")) {
            return;
        }
        String[] parts = normalized.substring("_flows/".length()).split("/");
        List<WbOfflineFolderIndex> ancestors = new ArrayList<>(parts.length);
        StringBuilder current = new StringBuilder("_flows");
        for (String part : parts) {
            if (part.isBlank()) {
                continue;
            }
            String parentDir = current.toString();
            current.append('/').append(part);
            WbOfflineFolderIndex folder = new WbOfflineFolderIndex();
            folder.setGroupId(groupId);
            folder.setBranch(branch);
            folder.setFolderPath(current.toString());
            folder.setParentDir(parentDir);
            folder.setName(part);
            ancestors.add(folder);
        }
        insertFolderEntitiesInBatches(ancestors);
    }

    private List<WbOfflineFolderIndex> collectMovedFolderEntities(Long groupId,
                                                                  String branch,
                                                                  String oldExact,
                                                                  String newExact,
                                                                  String oldPrefix,
                                                                  String newPrefix) {
        if (folderMapper == null) {
            return List.of();
        }
        List<WbOfflineFolderIndex> existingSubFolders = folderMapper.findByGroupAndBranchAndPathPrefixLike(
                groupId, branch, WbOfflineFlowIndexMapper.escapeLikeValue(oldPrefix) + "%");
        List<WbOfflineFolderIndex> moved = new ArrayList<>();
        WbOfflineFolderIndex rootMoved = new WbOfflineFolderIndex();
        rootMoved.setGroupId(groupId);
        rootMoved.setBranch(branch);
        rootMoved.setFolderPath(newExact);
        rootMoved.setParentDir(extractFolderParentDir(newExact));
        rootMoved.setName(extractFolderName(newExact));
        moved.add(rootMoved);
        if (existingSubFolders != null) {
            for (WbOfflineFolderIndex sub : existingSubFolders) {
                if (sub.getFolderPath() == null || !sub.getFolderPath().startsWith(oldPrefix)) {
                    continue;
                }
                String nextFolderPath = newPrefix + sub.getFolderPath().substring(oldPrefix.length());
                WbOfflineFolderIndex copy = new WbOfflineFolderIndex();
                copy.setGroupId(groupId);
                copy.setBranch(branch);
                copy.setFolderPath(nextFolderPath);
                copy.setParentDir(extractFolderParentDir(nextFolderPath));
                copy.setName(extractFolderName(nextFolderPath));
                moved.add(copy);
            }
        }
        return moved;
    }

    private void insertFolderEntitiesInBatches(List<WbOfflineFolderIndex> folders) {
        if (folderMapper == null || folders.isEmpty()) {
            return;
        }
        for (int start = 0; start < folders.size(); start += INDEX_BATCH_SIZE) {
            List<WbOfflineFolderIndex> slice = folders.subList(start, Math.min(start + INDEX_BATCH_SIZE, folders.size()));
            folderMapper.insertBatchIgnore(slice);
        }
    }

    private Path resolveEffectiveRepoPath(Long groupId) {
        return offlineProperties.resolveRepoPath(groupId);
    }

    private ParsedFlowProjection parseForProjection(@Nullable String yamlContent) {
        if (yamlContent == null) {
            return ParsedFlowProjection.invalid();
        }
        try {
            OfflineFlowYamlSupport.FlowIndexMetadata meta = yamlSupport.parseIndexMetadata(yamlContent);
            return new ParsedFlowProjection(
                    PARSE_STATUS_OK,
                    meta.flowId(),
                    meta.ownerUserId(),
                    meta.schedule(),
                    meta.crossGroupDependency(),
                    meta.failurePolicy(),
                    meta.dependencies()
            );
        } catch (RuntimeException ex) {
            return ParsedFlowProjection.invalid();
        }
    }

    private void adjustStateFlowCount(Long groupId, String branch, int delta) {
        stateMapper.adjustFlowCount(groupId, branch, delta, LocalDateTime.now());
    }

    private void upsertRepoState(Long groupId, String branchKey, @Nullable String syncedBranch, @Nullable String headSha, int flowCount) {
        WbOfflineRepoIndexState state = new WbOfflineRepoIndexState();
        state.setGroupId(groupId);
        state.setBranch(branchKey);
        state.setSyncedBranch(syncedBranch);
        state.setSyncedHeadSha(headSha);
        state.setFlowCount(flowCount);
        state.setIndexedAt(LocalDateTime.now());
        stateMapper.upsertState(state);
    }

    private void upsertRepoState(Long groupId, @Nullable String branch, @Nullable String headSha, int flowCount) {
        String normalized = normalizeBranchName(branch);
        upsertRepoState(groupId, normalized, branch, headSha, flowCount);
    }

    private List<Long> collectKnownGroupIds() {
        if (projectGroupMapper != null) {
            List<WbProjectGroup> groups = projectGroupMapper.selectList(Wrappers.emptyWrapper());
            return groups == null ? List.of() : groups.stream()
                    .map(WbProjectGroup::getId)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();
        }
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        List<Long> stateIds = stateMapper.findAllGroupIds();
        if (stateIds != null) {
            ids.addAll(stateIds);
        }
        Path base = Path.of(offlineProperties.getRepoBaseDir());
        String prefix = offlineProperties.getRepoDirPrefix();
        if (Files.isDirectory(base)) {
            try (var directories = Files.list(base)) {
                for (Path directory : directories.filter(Files::isDirectory).toList()) {
                    String name = directory.getFileName().toString();
                    if (!name.startsWith(prefix) || name.endsWith("-worktrees")) {
                        continue;
                    }
                    try {
                        ids.add(Long.valueOf(name.substring(prefix.length())));
                    } catch (NumberFormatException ignored) {
                        // 忽略非标准目录名
                    }
                }
            } catch (IOException ex) {
                log.warn("列举本地离线仓库目录失败: base={}", base, ex);
            }
        }
        return List.copyOf(ids);
    }

    private boolean groupExistsInDb(Long groupId) {
        if (projectGroupMapper == null) {
            return true;
        }
        return projectGroupMapper.selectById(groupId) != null;
    }

    private void markDirty(@Nullable Long groupId, @Nullable String branch) {
        if (groupId != null) {
            GroupBranchKey key = new GroupBranchKey(groupId, normalizeBranchName(branch));
            dirtyKeys.add(key);
            indexedKeys.remove(key);
        }
    }

    private String resolveActiveBranch(Long groupId) {
        String contextBranch = OfflineBranchContext.currentBranch(groupId);
        if (contextBranch != null && !contextBranch.isBlank()) {
            return normalizeBranchName(contextBranch);
        }
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        String diskBranch = readGitBranch(repoPath);
        return normalizeBranchName(diskBranch);
    }

    private static String normalizeBranchName(@Nullable String branch) {
        if (branch == null) {
            return OfflineBranchContext.MAIN_BRANCH;
        }
        String trimmed = branch.trim();
        if (trimmed.isEmpty()) {
            return OfflineBranchContext.MAIN_BRANCH;
        }
        return trimmed.length() > 191 ? trimmed.substring(0, 191) : trimmed;
    }

    private record GroupBranchKey(Long groupId, String branch) {
    }

    private void runInTransaction(Runnable action) {
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(ignored -> action.run());
        } else {
            action.run();
        }
    }

    private boolean isParseOk(WbOfflineFlowIndex row) {
        return PARSE_STATUS_OK.equals(row.getParseStatus());
    }

    private IndexedFlowSnapshot toSnapshot(WbOfflineFlowIndex row) {
        return new IndexedFlowSnapshot(
                row.getId(),
                row.getGroupId(),
                row.getFlowPath(),
                row.getFlowId(),
                isParseOk(row),
                Boolean.TRUE.equals(row.getHasSchedule()),
                parseSchedulePeriod(row.getSchedulePeriod()),
                parseCrossGroupDependency(row.getCrossGroupDependency()),
                parseFailurePolicy(row.getFailurePolicy()),
                row.getScheduleCron(),
                row.getScheduleTimezone(),
                Boolean.TRUE.equals(row.getScheduleEnabled())
        );
    }

    @Nullable
    private OfflineSchedulePeriod parseSchedulePeriod(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OfflineSchedulePeriod.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private OfflineCrossGroupDependency parseCrossGroupDependency(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return OfflineCrossGroupDependency.ALLOW;
        }
        try {
            return OfflineCrossGroupDependency.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return OfflineCrossGroupDependency.ALLOW;
        }
    }

    private OfflineFailurePolicy parseFailurePolicy(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return OfflineFailurePolicy.CONTINUE;
        }
        try {
            return OfflineFailurePolicy.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return OfflineFailurePolicy.CONTINUE;
        }
    }

    private static FileStat readFileStat(@Nullable Path flowFile) {
        if (flowFile == null || !Files.isRegularFile(flowFile)) {
            return FileStat.EMPTY;
        }
        try {
            return new FileStat(Files.getLastModifiedTime(flowFile).toMillis(), Files.size(flowFile));
        } catch (IOException ex) {
            return FileStat.EMPTY;
        }
    }

    @Nullable
    private static String readStringIfRegularFile(@Nullable Path flowFile) {
        if (flowFile == null || !Files.isRegularFile(flowFile)) {
            return null;
        }
        try {
            return Files.readString(flowFile, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            return null;
        }
    }

    @Nullable
    private String readGitBranch(Path repoPath) {
        String branch = com.wbdata.offline.repo.service.GitHeadReader.readBranch(repoPath);
        if (branch != null) {
            return branch;
        }
        return tryRunReadOnlyGit(repoPath, "symbolic-ref", "--short", "HEAD");
    }

    @Nullable
    private String readGitHead(Path repoPath) {
        String head = com.wbdata.offline.repo.service.GitHeadReader.readHeadCommit(repoPath);
        if (head != null) {
            return head;
        }
        return tryRunReadOnlyGit(repoPath, "rev-parse", "HEAD");
    }

    @Nullable
    private String tryRunReadOnlyGit(Path repoPath, String... args) {
        if (!OfflineProperties.isGitRepoInitialized(repoPath)) {
            return null;
        }
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("--no-optional-locks");
        command.add("-C");
        command.add(repoPath.toString());
        command.addAll(List.of(args));
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            CompletableFuture<byte[]> stdoutFuture = CompletableFuture.supplyAsync(() -> {
                try (var in = process.getInputStream()) {
                    return in.readAllBytes();
                } catch (IOException ex) {
                    return new byte[0];
                }
            });
            if (!process.waitFor(GIT_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            if (process.exitValue() != 0) {
                return null;
            }
            String output = new String(stdoutFuture.join(), StandardCharsets.UTF_8).trim();
            return output.isBlank() ? null : output;
        } catch (IOException ex) {
            return null;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    static String normalizeFlowPath(String path) {
        return path.trim().replace('\\', '/').replaceAll("^/+", "");
    }

    static String normalizeFolderPath(String folderPath) {
        return normalizeFlowPath(folderPath).replaceAll("/+$", "");
    }

    static String normalizeFolderPrefix(String folderPath) {
        String normalized = normalizeFolderPath(folderPath);
        return normalized.isEmpty() ? "" : normalized + "/";
    }

    public static String extractParentDir(String flowPath) {
        String normalized = normalizeFlowPath(flowPath);
        if (normalized.endsWith("/flow.yaml")) {
            normalized = normalized.substring(0, normalized.length() - "/flow.yaml".length());
        }
        int lastSlash = normalized.lastIndexOf('/');
        if (lastSlash <= 0) {
            return "_flows";
        }
        String parent = normalized.substring(0, lastSlash);
        return parent.isEmpty() ? "_flows" : parent;
    }

    public static String extractFolderParentDir(String folderPath) {
        String normalized = normalizeFolderPath(folderPath);
        int lastSlash = normalized.lastIndexOf('/');
        if (lastSlash <= 0) {
            return "_flows";
        }
        String parent = normalized.substring(0, lastSlash);
        return parent.isEmpty() ? "_flows" : parent;
    }

    public static String extractFolderName(String folderPath) {
        String normalized = normalizeFolderPath(folderPath);
        int lastSlash = normalized.lastIndexOf('/');
        return lastSlash >= 0 ? normalized.substring(lastSlash + 1) : normalized;
    }

    private record FileStat(long mtimeMs, long size) {
        private static final FileStat EMPTY = new FileStat(0L, 0L);
    }

    private record DiskFlowEntry(Path path, FileStat stat) {
    }

    private record DiskScanResult(
            Map<String, DiskFlowEntry> flows,
            Map<String, WbOfflineFolderIndex> folders
    ) {
    }

    private record PreparedFlowIndex(
            WbOfflineFlowIndex entity,
            List<WbOfflineFlowDependency> dependencies,
            List<com.wbdata.offline.entity.WbOfflineFlowParameterRef> parameterRefs,
            List<WbOfflineFlowDatasourceRef> datasourceRefs
    ) {
    }

    private record ParsedFlowProjection(
            String parseStatus,
            @Nullable String flowId,
            @Nullable Long ownerUserId,
            @Nullable OfflineFlowYamlSupport.ScheduleData schedule,
            OfflineCrossGroupDependency crossGroupDependency,
            OfflineFailurePolicy failurePolicy,
            List<OfflineFlowDependencyRef> dependencies
    ) {
        private static ParsedFlowProjection invalid() {
            return new ParsedFlowProjection(
                    PARSE_STATUS_INVALID,
                    null,
                    null,
                    null,
                    OfflineCrossGroupDependency.ALLOW,
                    OfflineFailurePolicy.CONTINUE,
                    List.of()
            );
        }

        private WbOfflineFlowIndex toEntity(Long groupId, String branch, String flowPath, FileStat stat) {
            WbOfflineFlowIndex entity = new WbOfflineFlowIndex();
            entity.setGroupId(groupId);
            entity.setBranch(branch);
            entity.setFlowPath(flowPath);
            entity.setParentDir(extractParentDir(flowPath));
            entity.setFlowId(flowId);
            entity.setOwnerUserId(ownerUserId);
            entity.setParseStatus(parseStatus);
            entity.setHasSchedule(schedule != null);
            entity.setScheduleEnabled(schedule != null && schedule.enabled());
            entity.setSchedulePeriod(schedule != null && schedule.period() != null ? schedule.period().name() : null);
            entity.setScheduleCron(schedule != null ? schedule.cron() : null);
            entity.setScheduleTimezone(schedule != null ? schedule.timezone() : null);
            entity.setCrossGroupDependency(crossGroupDependency.name());
            entity.setFailurePolicy(failurePolicy.name());
            entity.setDependencyCount(dependencies.size());
            entity.setFileMtimeMs(stat.mtimeMs());
            entity.setFileSize(stat.size());
            entity.setUpdatedAt(LocalDateTime.now());
            return entity;
        }
    }
}
