package com.wbdata.offline.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.group.entity.WbProjectGroup;
import com.wbdata.group.mapper.WbProjectGroupMapper;
import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.entity.WbOfflineFlowDatasourceRef;
import com.wbdata.offline.entity.WbOfflineFlowDependency;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.entity.WbOfflineFlowParameterRef;
import com.wbdata.offline.entity.WbOfflineFolderIndex;
import com.wbdata.offline.entity.WbOfflineRepoIndexState;
import com.wbdata.offline.enums.OfflineCrossGroupDependency;
import com.wbdata.offline.enums.OfflineFailurePolicy;
import com.wbdata.offline.enums.OfflineSchedulePeriod;
import com.wbdata.offline.mapper.WbOfflineFlowDatasourceRefMapper;
import com.wbdata.offline.mapper.WbOfflineFlowDependencyMapper;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import com.wbdata.offline.mapper.WbOfflineFlowParameterRefMapper;
import com.wbdata.offline.mapper.WbOfflineFolderIndexMapper;
import com.wbdata.offline.mapper.WbOfflineRepoIndexStateMapper;
import com.wbdata.offline.repo.service.GitHeadReader;
import com.wbdata.offline.repo.service.GitProcessRunner;
import com.wbdata.offline.repo.service.GitWorktreeManager;
import com.wbdata.offline.repo.service.RepoLockManager;
import com.wbdata.offline.schedule.dto.OfflineFlowDependencyRef;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shared state, optional dependencies, transaction helpers, and lightweight mappers
 * for {@link OfflineFlowIndexService} internal collaborators.
 */
@Slf4j
final class OfflineFlowIndexContext {

    static final String PARSE_STATUS_OK = OfflineFlowIndexService.PARSE_STATUS_OK;
    static final String PARSE_STATUS_INVALID = OfflineFlowIndexService.PARSE_STATUS_INVALID;
    static final long GIT_READ_TIMEOUT_SECONDS = 5L;
    static final int INDEX_BATCH_SIZE = 500;

    final OfflineProperties offlineProperties;
    final RepoLockManager repoLockManager;
    @Nullable
    final WbOfflineFlowIndexMapper indexMapper;
    @Nullable
    final WbOfflineFlowDependencyMapper dependencyMapper;
    @Nullable
    final WbOfflineRepoIndexStateMapper stateMapper;
    @Nullable
    final TransactionTemplate transactionTemplate;
    @Nullable
    final WbProjectGroupMapper projectGroupMapper;

    final OfflineFlowYamlSupport yamlSupport = new OfflineFlowYamlSupport();
    final Set<GroupBranchKey> indexedKeys = ConcurrentHashMap.newKeySet();
    final Set<GroupBranchKey> dirtyKeys = ConcurrentHashMap.newKeySet();
    final Set<GroupBranchKey> dirtyHealthKeys = ConcurrentHashMap.newKeySet();
    final Object startupMonitor = new Object();
    final AtomicBoolean graphHealthyCacheValid = new AtomicBoolean(false);
    volatile boolean startupReconciled = false;
    @Nullable
    volatile String cachedGraphHealthError = null;

    @Nullable
    private GitWorktreeManager gitWorktreeManager;
    @Nullable
    private WbOfflineFlowParameterRefMapper parameterRefMapper;
    @Nullable
    private WbOfflineFolderIndexMapper folderMapper;
    @Nullable
    private WbOfflineFlowDatasourceRefMapper datasourceRefMapper;
    private ObjectMapper objectMapper = new ObjectMapper();

    OfflineFlowIndexContext(OfflineProperties offlineProperties,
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

    @Nullable
    GitWorktreeManager getGitWorktreeManager() {
        return gitWorktreeManager;
    }

    void setGitWorktreeManager(@Nullable GitWorktreeManager gitWorktreeManager) {
        this.gitWorktreeManager = gitWorktreeManager;
    }

    @Nullable
    WbOfflineFlowParameterRefMapper getParameterRefMapper() {
        return parameterRefMapper;
    }

    void setParameterRefMapper(@Nullable WbOfflineFlowParameterRefMapper parameterRefMapper) {
        this.parameterRefMapper = parameterRefMapper;
    }

    @Nullable
    WbOfflineFolderIndexMapper getFolderMapper() {
        return folderMapper;
    }

    void setFolderMapper(@Nullable WbOfflineFolderIndexMapper folderMapper) {
        this.folderMapper = folderMapper;
    }

    @Nullable
    WbOfflineFlowDatasourceRefMapper getDatasourceRefMapper() {
        return datasourceRefMapper;
    }

    void setDatasourceRefMapper(@Nullable WbOfflineFlowDatasourceRefMapper datasourceRefMapper) {
        this.datasourceRefMapper = datasourceRefMapper;
    }

    ObjectMapper getObjectMapper() {
        return objectMapper;
    }

    void setObjectMapper(@Nullable ObjectMapper objectMapper) {
        if (objectMapper != null) {
            this.objectMapper = objectMapper;
        }
    }

    boolean isEnabled() {
        return indexMapper != null && dependencyMapper != null && stateMapper != null;
    }

    boolean isFolderIndexReady() {
        return isEnabled() && folderMapper != null;
    }

    void invalidateGraphHealth() {
        graphHealthyCacheValid.set(false);
        cachedGraphHealthError = null;
        dirtyHealthKeys.clear();
    }

    void invalidateGraphHealth(@Nullable Long groupId, @Nullable String branch) {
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

    Path resolveEffectiveRepoPath(Long groupId) {
        return offlineProperties.resolveRepoPath(groupId);
    }

    void adjustStateFlowCount(Long groupId, String branch, int delta) {
        stateMapper.adjustFlowCount(groupId, branch, delta, LocalDateTime.now());
    }

    void upsertRepoState(Long groupId,
                         String branchKey,
                         @Nullable String syncedBranch,
                         @Nullable String headSha,
                         int flowCount) {
        WbOfflineRepoIndexState state = new WbOfflineRepoIndexState();
        state.setGroupId(groupId);
        state.setBranch(branchKey);
        state.setSyncedBranch(syncedBranch);
        state.setSyncedHeadSha(headSha);
        state.setFlowCount(flowCount);
        state.setIndexedAt(LocalDateTime.now());
        stateMapper.upsertState(state);
    }

    void upsertRepoState(Long groupId, @Nullable String branch, @Nullable String headSha, int flowCount) {
        String normalized = normalizeBranchName(branch);
        upsertRepoState(groupId, normalized, branch, headSha, flowCount);
    }

    List<Long> collectKnownGroupIds() {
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

    boolean groupExistsInDb(Long groupId) {
        if (projectGroupMapper == null) {
            return true;
        }
        return projectGroupMapper.selectById(groupId) != null;
    }

    void markDirty(@Nullable Long groupId, @Nullable String branch) {
        if (groupId != null) {
            GroupBranchKey key = new GroupBranchKey(groupId, normalizeBranchName(branch));
            dirtyKeys.add(key);
            indexedKeys.remove(key);
        }
    }

    String resolveActiveBranch(Long groupId) {
        String contextBranch = OfflineBranchContext.currentBranch(groupId);
        if (contextBranch != null && !contextBranch.isBlank()) {
            return normalizeBranchName(contextBranch);
        }
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        String diskBranch = readGitBranch(repoPath);
        return normalizeBranchName(diskBranch);
    }

    static String normalizeBranchName(@Nullable String branch) {
        if (branch == null) {
            return OfflineBranchContext.MAIN_BRANCH;
        }
        String trimmed = branch.trim();
        if (trimmed.isEmpty()) {
            return OfflineBranchContext.MAIN_BRANCH;
        }
        return trimmed.length() > 191 ? trimmed.substring(0, 191) : trimmed;
    }

    void runInTransaction(Runnable action) {
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(ignored -> action.run());
        } else {
            action.run();
        }
    }

    boolean isParseOk(WbOfflineFlowIndex row) {
        return PARSE_STATUS_OK.equals(row.getParseStatus());
    }

    OfflineFlowIndexService.IndexedFlowSnapshot toSnapshot(WbOfflineFlowIndex row) {
        return new OfflineFlowIndexService.IndexedFlowSnapshot(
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

    static FileStat readFileStat(@Nullable Path flowFile) {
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
    static String readStringIfRegularFile(@Nullable Path flowFile) {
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
    String readGitBranch(Path repoPath) {
        String branch = GitHeadReader.readBranch(repoPath);
        if (branch != null) {
            return branch;
        }
        return tryRunReadOnlyGit(repoPath, "symbolic-ref", "--short", "HEAD");
    }

    @Nullable
    String readGitHead(Path repoPath) {
        String head = GitHeadReader.readHeadCommit(repoPath);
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
        try {
            GitProcessRunner.ExecutionResult result =
                    GitProcessRunner.execute(repoPath, true, null, null, true, GIT_READ_TIMEOUT_SECONDS, args);
            if (result.exitCode() != 0) {
                return null;
            }
            String output = new String(result.stdout(), StandardCharsets.UTF_8).trim();
            return output.isBlank() ? null : output;
        } catch (GitProcessRunner.ExecutionFailureException ex) {
            return null;
        }
    }

    record GroupBranchKey(Long groupId, String branch) {
    }

    record FileStat(long mtimeMs, long size) {
        static final FileStat EMPTY = new FileStat(0L, 0L);
    }

    record DiskFlowEntry(Path path, FileStat stat) {
    }

    record DiskScanResult(
            Map<String, DiskFlowEntry> flows,
            Map<String, WbOfflineFolderIndex> folders
    ) {
    }

    record PreparedFlowIndex(
            WbOfflineFlowIndex entity,
            List<WbOfflineFlowDependency> dependencies,
            List<WbOfflineFlowParameterRef> parameterRefs,
            List<WbOfflineFlowDatasourceRef> datasourceRefs
    ) {
    }

    record ParsedFlowProjection(
            String parseStatus,
            @Nullable String flowId,
            @Nullable Long ownerUserId,
            @Nullable OfflineFlowYamlSupport.ScheduleData schedule,
            OfflineCrossGroupDependency crossGroupDependency,
            OfflineFailurePolicy failurePolicy,
            List<OfflineFlowDependencyRef> dependencies
    ) {
        static ParsedFlowProjection invalid() {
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

        WbOfflineFlowIndex toEntity(Long groupId, String branch, String flowPath, FileStat stat) {
            WbOfflineFlowIndex entity = new WbOfflineFlowIndex();
            entity.setGroupId(groupId);
            entity.setBranch(branch);
            entity.setFlowPath(flowPath);
            entity.setParentDir(OfflineFlowIndexService.extractParentDir(flowPath));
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
