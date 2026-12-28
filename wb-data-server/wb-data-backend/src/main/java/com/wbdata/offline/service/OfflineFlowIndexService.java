package com.wbdata.offline.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.group.mapper.WbProjectGroupMapper;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.entity.WbOfflineFolderIndex;
import com.wbdata.offline.enums.OfflineCrossGroupDependency;
import com.wbdata.offline.enums.OfflineFailurePolicy;
import com.wbdata.offline.enums.OfflineSchedulePeriod;
import com.wbdata.offline.mapper.WbOfflineFlowDatasourceRefMapper;
import com.wbdata.offline.mapper.WbOfflineFlowDependencyMapper;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import com.wbdata.offline.mapper.WbOfflineFlowParameterRefMapper;
import com.wbdata.offline.mapper.WbOfflineFolderIndexMapper;
import com.wbdata.offline.mapper.WbOfflineRepoIndexStateMapper;
import com.wbdata.offline.repo.service.GitWorktreeManager;
import com.wbdata.offline.repo.service.RepoLockManager;
import com.wbdata.offline.schedule.dto.OfflineFlowDependencyRef;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 离线任务与依赖边投影索引服务：
 * - 磁盘 _flows/star/flow.yaml 与 Git 工作区始终为唯一事实来源；
 * - MySQL 索引表用于加速依赖校验、下游反查、环检测、目录树构建与文件夹删除校验；
 * - 单次写盘后按组锁内增量写通；Git 切分支/合并/rebase 后按文件 mtime+size 增量对账。
 */
@Service
public class OfflineFlowIndexService {

    public static final String PARSE_STATUS_OK = "OK";
    public static final String PARSE_STATUS_INVALID = "INVALID";

    private final OfflineFlowIndexContext context;
    private final OfflineFlowIndexProjector projector;
    private final OfflineFlowIndexReconciler reconciler;
    private final OfflineFlowIndexQuerySupport querySupport;
    private final OfflineFlowDependencyGraphIndex graphIndex;

    @Autowired(required = false)
    public void setFolderMapper(@Nullable WbOfflineFolderIndexMapper folderMapper) {
        context.setFolderMapper(folderMapper);
    }

    @Autowired(required = false)
    public void setDatasourceRefMapper(@Nullable WbOfflineFlowDatasourceRefMapper datasourceRefMapper) {
        context.setDatasourceRefMapper(datasourceRefMapper);
    }

    @Autowired(required = false)
    public void setGitWorktreeManager(@Nullable GitWorktreeManager gitWorktreeManager) {
        context.setGitWorktreeManager(gitWorktreeManager);
    }

    @Autowired(required = false)
    public void setParameterRefMapper(@Nullable WbOfflineFlowParameterRefMapper parameterRefMapper) {
        context.setParameterRefMapper(parameterRefMapper);
    }

    @Autowired(required = false)
    public void setObjectMapper(@Nullable ObjectMapper objectMapper) {
        context.setObjectMapper(objectMapper);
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
        this.context = new OfflineFlowIndexContext(
                offlineProperties,
                repoLockManager,
                indexMapper,
                dependencyMapper,
                stateMapper,
                transactionTemplate,
                projectGroupMapper
        );
        this.projector = new OfflineFlowIndexProjector(context);
        this.reconciler = new OfflineFlowIndexReconciler(context, projector);
        this.querySupport = new OfflineFlowIndexQuerySupport(context, reconciler);
        this.graphIndex = new OfflineFlowDependencyGraphIndex(context, reconciler);
    }

    public boolean isEnabled() {
        return context.isEnabled();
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
        reconciler.reconcileAllExistingGroupsAtStartup();
    }

    public void reconcileGroup(Long groupId) {
        reconciler.reconcileGroup(groupId);
    }

    public void onGroupRepoInitialized(Long groupId, String branch) {
        reconciler.onGroupRepoInitialized(groupId, branch);
    }

    public void onBranchDeleted(Long groupId, String branch) {
        reconciler.onBranchDeleted(groupId, branch);
    }

    public void onFlowSaved(Long groupId, String flowPath, String yamlContent, @Nullable Path flowFile) {
        projector.onFlowSaved(groupId, flowPath, yamlContent, flowFile);
    }

    public int batchUpdateOwner(Long groupId, Collection<String> flowPaths, @Nullable Long ownerUserId) {
        return projector.batchUpdateOwner(groupId, flowPaths, ownerUserId);
    }

    public void onFlowDeleted(Long groupId, String flowPath) {
        projector.onFlowDeleted(groupId, flowPath);
    }

    public void onFlowMoved(Long groupId, String oldPath, String newPath, @Nullable Path newFlowFile) {
        projector.onFlowMoved(groupId, oldPath, newPath, newFlowFile);
    }

    public void onFolderCreated(Long groupId, String folderPath) {
        projector.onFolderCreated(groupId, folderPath);
    }

    public void onFolderDeleted(Long groupId, String folderPath) {
        projector.onFolderDeleted(groupId, folderPath);
    }

    public void onFolderMoved(Long groupId, String oldFolderPath, String newFolderPath, Path repoPath) {
        projector.onFolderMoved(groupId, oldFolderPath, newFolderPath, repoPath);
    }

    public boolean isGroupBranchIndexed(Long groupId) {
        return reconciler.isGroupBranchIndexed(groupId);
    }

    public void ensureGroupIndexed(Long groupId) {
        reconciler.ensureGroupIndexed(groupId);
    }

    public void ensureGlobalIndexReady() {
        reconciler.ensureGlobalIndexReady();
    }

    public void assertGraphHealthy() {
        graphIndex.assertGraphHealthy();
    }

    public Map<String, WbOfflineFlowIndex> listGroupFlowMap(Long groupId) {
        return querySupport.listGroupFlowMap(groupId);
    }

    public Map<String, WbOfflineFlowIndex> listGroupFlowMapPreIndexed(Long groupId) {
        return querySupport.listGroupFlowMapPreIndexed(groupId);
    }

    public List<String> findFlowPathsByFlowIds(Long groupId, Collection<String> flowIds) {
        return querySupport.findFlowPathsByFlowIds(groupId, flowIds);
    }

    public List<IndexedFlowSnapshot> searchDependencyCandidates(Collection<Long> groupIds,
                                                                Map<Long, String> groupNames,
                                                                @Nullable String keyword,
                                                                @Nullable Long excludeGroupId,
                                                                @Nullable String excludeFlowId,
                                                                int limit) {
        return querySupport.searchDependencyCandidates(
                groupIds, groupNames, keyword, excludeGroupId, excludeFlowId, limit);
    }

    public Map<Long, Long> countFlowsByOwnerInCurrentBranch(Long groupId) {
        return querySupport.countFlowsByOwnerInCurrentBranch(groupId);
    }

    public int countFlowsAcrossAllBranches(Long groupId) {
        if (groupId == null || context.indexMapper == null) {
            return 0;
        }
        List<WbOfflineFlowIndex> rows = context.indexMapper.findByGroup(groupId);
        return rows == null ? 0 : rows.size();
    }

    public WbOfflineFlowIndexMapper.GroupBranchStats summarizeWorkingTreeStats(Long groupId) {
        return querySupport.summarizeWorkingTreeStats(groupId);
    }

    public List<WbOfflineFlowIndex> listFlowsByPaths(Long groupId, Collection<String> paths) {
        return querySupport.listFlowsByPaths(groupId, paths);
    }

    public List<WbOfflineFlowIndex> listFirstFlows(Long groupId, int limit) {
        return querySupport.listFirstFlows(groupId, limit);
    }

    public List<WbOfflineFlowIndexMapper.ScheduleDistRow> summarizeScheduleDistribution(Long groupId) {
        return querySupport.summarizeScheduleDistribution(groupId);
    }

    public boolean isBranchIndexedAtCommit(Long groupId, String branch, @Nullable String expectedHeadCommitId) {
        return querySupport.isBranchIndexedAtCommit(groupId, branch, expectedHeadCommitId);
    }

    public List<WbOfflineFlowIndexMapper.ScheduleDistRow> summarizeScheduleDistributionForBranch(Long groupId, String branch) {
        return querySupport.summarizeScheduleDistributionForBranch(groupId, branch);
    }

    @Nullable
    public Map<Long, Integer> summarizeWorkingTreeDataSourceRefs(Long groupId) {
        return querySupport.summarizeWorkingTreeDataSourceRefs(groupId);
    }

    @Nullable
    public Map<Long, Integer> summarizeDataSourceRefsForBranch(Long groupId, String branch) {
        return querySupport.summarizeDataSourceRefsForBranch(groupId, branch);
    }

    public boolean isFolderIndexReady() {
        return context.isFolderIndexReady();
    }

    public List<WbOfflineFolderIndex> listAllFoldersPreIndexed(Long groupId) {
        return querySupport.listAllFoldersPreIndexed(groupId);
    }

    public List<WbOfflineFolderIndex> listFoldersByParentDirPreIndexed(Long groupId, String parentDir) {
        return querySupport.listFoldersByParentDirPreIndexed(groupId, parentDir);
    }

    public List<WbOfflineFlowIndex> listFlowsByParentDirPreIndexed(Long groupId, String parentDir) {
        return querySupport.listFlowsByParentDirPreIndexed(groupId, parentDir);
    }

    public Set<String> findNonEmptyFolderParentsPreIndexed(Long groupId, List<String> dirPaths) {
        return querySupport.findNonEmptyFolderParentsPreIndexed(groupId, dirPaths);
    }

    public Set<String> findNonEmptySubfolderParentsPreIndexed(Long groupId, List<String> dirPaths) {
        return querySupport.findNonEmptySubfolderParentsPreIndexed(groupId, dirPaths);
    }

    public List<WbOfflineFlowIndex> listFlowsByPathsPreIndexed(Long groupId, Collection<String> paths) {
        return querySupport.listFlowsByPathsPreIndexed(groupId, paths);
    }

    public List<WbOfflineFlowIndex> searchFlowsForTreePreIndexed(Long groupId,
                                                                 @Nullable String keyword,
                                                                 @Nullable Long ownerUserId,
                                                                 boolean unassignedOnly,
                                                                 int limit) {
        return querySupport.searchFlowsForTreePreIndexed(groupId, keyword, ownerUserId, unassignedOnly, limit);
    }

    public List<WbOfflineFolderIndex> searchFoldersForTreePreIndexed(Long groupId,
                                                                     @Nullable String keyword,
                                                                     int limit) {
        return querySupport.searchFoldersForTreePreIndexed(groupId, keyword, limit);
    }

    public List<WbOfflineFlowIndex> listFlowsByGroupAndOwner(Long groupId, Long ownerUserId) {
        return querySupport.listFlowsByGroupAndOwner(groupId, ownerUserId);
    }

    public List<WbOfflineFlowIndex> listFlowsByGroupAndBranchAndOwner(Long groupId, String branch, Long ownerUserId) {
        return querySupport.listFlowsByGroupAndBranchAndOwner(groupId, branch, ownerUserId);
    }

    public List<WbOfflineFlowIndex> listFlowsByGroupAndOwnerAllBranches(Long groupId, Long ownerUserId) {
        return querySupport.listFlowsByGroupAndOwnerAllBranches(groupId, ownerUserId);
    }

    public Map<String, Long> findFlowOwnersByGroupAndBranches(Long groupId, Map<String, Set<String>> flowIdsByBranch) {
        return querySupport.findFlowOwnersByGroupAndBranches(groupId, flowIdsByBranch);
    }

    public long countFlowsByGroupAndOwner(Long groupId, Long ownerUserId) {
        return querySupport.countFlowsByGroupAndOwner(groupId, ownerUserId);
    }

    public Map<Long, Long> countFlowsByOwnerAcrossGroups(Long ownerUserId) {
        return querySupport.countFlowsByOwnerAcrossGroups(ownerUserId);
    }

    public List<IndexedFlowSnapshot> findFlowsByGroupIds(Collection<Long> groupIds) {
        return querySupport.findFlowsByGroupIds(groupIds);
    }

    public Map<OfflineFlowDependencyRef, IndexedFlowSnapshot> findFlowsByRefs(Collection<OfflineFlowDependencyRef> refs) {
        return querySupport.findFlowsByRefs(refs);
    }

    @Nullable
    public IndexedFlowSnapshot findByGroupAndFlowId(Long groupId, String flowId) {
        return querySupport.findByGroupAndFlowId(groupId, flowId);
    }

    @Nullable
    public String findFlowPath(Long groupId, @Nullable String branch, String flowId) {
        return querySupport.findFlowPath(groupId, branch, flowId);
    }

    public List<IndexedFlowSnapshot> findDirectDependents(OfflineFlowDependencyRef upstream) {
        return graphIndex.findDirectDependents(upstream);
    }

    public List<IndexedFlowSnapshot> findExternalDependentsOfFolder(Long groupId, String folderPath) {
        return graphIndex.findExternalDependentsOfFolder(groupId, folderPath);
    }

    public boolean createsCycle(OfflineFlowDependencyRef self, List<OfflineFlowDependencyRef> newDependencies) {
        return graphIndex.createsCycle(self, newDependencies);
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
}
