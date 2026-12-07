package com.wbdata.offline.service;

import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.entity.WbOfflineFolderIndex;
import com.wbdata.offline.entity.WbOfflineRepoIndexState;
import com.wbdata.offline.mapper.WbOfflineFlowDatasourceRefMapper;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import com.wbdata.offline.schedule.dto.OfflineFlowDependencyRef;
import org.springframework.lang.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Read/query support over the offline flow and folder index tables:
 * tree browsing, dependency candidate search, owner lookups, schedule stats, and datasource ref counts.
 */
final class OfflineFlowIndexQuerySupport {

    private final OfflineFlowIndexContext ctx;
    private final OfflineFlowIndexReconciler reconciler;

    OfflineFlowIndexQuerySupport(OfflineFlowIndexContext ctx, OfflineFlowIndexReconciler reconciler) {
        this.ctx = ctx;
        this.reconciler = reconciler;
    }

    Map<String, WbOfflineFlowIndex> listGroupFlowMap(Long groupId) {
        if (!ctx.isEnabled() || groupId == null) {
            return Map.of();
        }
        String branch = ctx.resolveActiveBranch(groupId);
        reconciler.ensureGroupBranchIndexed(groupId, branch);
        return listGroupFlowMapPreIndexed(groupId);
    }

    Map<String, WbOfflineFlowIndex> listGroupFlowMapPreIndexed(Long groupId) {
        if (!ctx.isEnabled() || groupId == null) {
            return Map.of();
        }
        String branch = ctx.resolveActiveBranch(groupId);
        List<WbOfflineFlowIndex> rows = ctx.indexMapper.findByGroupAndBranch(groupId, branch);
        Map<String, WbOfflineFlowIndex> result = new LinkedHashMap<>(rows.size());
        for (WbOfflineFlowIndex row : rows) {
            if (row.getFlowPath() != null) {
                result.put(OfflineFlowIndexService.normalizeFlowPath(row.getFlowPath()), row);
            }
        }
        return result;
    }

    List<String> findFlowPathsByFlowIds(Long groupId, Collection<String> flowIds) {
        if (!ctx.isEnabled() || groupId == null || flowIds == null || flowIds.isEmpty()) {
            return List.of();
        }
        String branch = ctx.resolveActiveBranch(groupId);
        List<String> distinctIds = flowIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (distinctIds.isEmpty()) {
            return List.of();
        }
        List<String> paths = new ArrayList<>();
        int batchSize = OfflineFlowIndexContext.INDEX_BATCH_SIZE;
        for (int start = 0; start < distinctIds.size(); start += batchSize) {
            int end = Math.min(start + batchSize, distinctIds.size());
            List<WbOfflineFlowIndex> rows = ctx.indexMapper.findByGroupAndBranchAndFlowIds(
                    groupId, branch, distinctIds.subList(start, end));
            if (rows != null) {
                for (WbOfflineFlowIndex row : rows) {
                    if (row != null && row.getFlowPath() != null) {
                        paths.add(OfflineFlowIndexService.normalizeFlowPath(row.getFlowPath()));
                    }
                }
            }
        }
        return paths;
    }

    List<OfflineFlowIndexService.IndexedFlowSnapshot> searchDependencyCandidates(Collection<Long> groupIds,
                                                                                 Map<Long, String> groupNames,
                                                                                 @Nullable String keyword,
                                                                                 @Nullable Long excludeGroupId,
                                                                                 @Nullable String excludeFlowId,
                                                                                 int limit) {
        if (!ctx.isEnabled() || groupIds == null || groupIds.isEmpty() || limit <= 0) {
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
            String branch = ctx.resolveActiveBranch(gid);
            reconciler.ensureGroupBranchIndexed(gid, branch);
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
        List<WbOfflineFlowIndex> rows = ctx.indexMapper.searchDependencyCandidates(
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
                .filter(ctx::isParseOk)
                .map(ctx::toSnapshot)
                .toList();
    }

    Map<Long, Long> countFlowsByOwnerInCurrentBranch(Long groupId) {
        if (!ctx.isEnabled() || groupId == null) {
            return Map.of();
        }
        String branch = ctx.resolveActiveBranch(groupId);
        reconciler.ensureGroupBranchIndexed(groupId, branch);
        List<WbOfflineFlowIndexMapper.OwnerFlowCount> rows =
                ctx.indexMapper.countByGroupAndBranchGroupByOwner(groupId, branch);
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

    WbOfflineFlowIndexMapper.GroupBranchStats summarizeWorkingTreeStats(Long groupId) {
        if (!ctx.isEnabled() || groupId == null) {
            return new WbOfflineFlowIndexMapper.GroupBranchStats(0L, 0L);
        }
        String branch = ctx.resolveActiveBranch(groupId);
        reconciler.ensureGroupBranchIndexed(groupId, branch);
        WbOfflineFlowIndexMapper.GroupBranchStats stats = ctx.indexMapper.summarizeGroupBranchStats(groupId, branch);
        return stats != null ? stats : new WbOfflineFlowIndexMapper.GroupBranchStats(0L, 0L);
    }

    List<WbOfflineFlowIndex> listFlowsByPaths(Long groupId, Collection<String> paths) {
        if (!ctx.isEnabled() || groupId == null || paths == null || paths.isEmpty()) {
            return List.of();
        }
        String branch = ctx.resolveActiveBranch(groupId);
        reconciler.ensureGroupBranchIndexed(groupId, branch);
        return queryFlowsByPaths(groupId, branch, paths);
    }

    List<WbOfflineFlowIndex> listFirstFlows(Long groupId, int limit) {
        if (!ctx.isEnabled() || groupId == null || limit <= 0) {
            return List.of();
        }
        String branch = ctx.resolveActiveBranch(groupId);
        reconciler.ensureGroupBranchIndexed(groupId, branch);
        List<WbOfflineFlowIndex> rows = ctx.indexMapper.searchFlowsForTree(groupId, branch, null, null, false, limit);
        return rows == null ? List.of() : rows;
    }

    List<WbOfflineFlowIndexMapper.ScheduleDistRow> summarizeScheduleDistribution(Long groupId) {
        if (!ctx.isEnabled() || groupId == null) {
            return List.of();
        }
        String branch = ctx.resolveActiveBranch(groupId);
        reconciler.ensureGroupBranchIndexed(groupId, branch);
        List<WbOfflineFlowIndexMapper.ScheduleDistRow> rows =
                ctx.indexMapper.summarizeScheduleDistribution(groupId, branch);
        return rows == null ? List.of() : rows;
    }

    boolean isBranchIndexedAtCommit(Long groupId, String branch, @Nullable String expectedHeadCommitId) {
        if (!ctx.isEnabled() || ctx.stateMapper == null || groupId == null
                || branch == null || branch.isBlank()
                || expectedHeadCommitId == null || expectedHeadCommitId.isBlank()) {
            return false;
        }
        String normalizedBranch = OfflineFlowIndexContext.normalizeBranchName(branch);
        OfflineFlowIndexContext.GroupBranchKey key =
                new OfflineFlowIndexContext.GroupBranchKey(groupId, normalizedBranch);
        if (ctx.dirtyKeys.contains(key)) {
            return false;
        }
        WbOfflineRepoIndexState state = ctx.stateMapper.findByGroupAndBranch(groupId, normalizedBranch);
        return state != null && expectedHeadCommitId.equals(state.getSyncedHeadSha());
    }

    List<WbOfflineFlowIndexMapper.ScheduleDistRow> summarizeScheduleDistributionForBranch(Long groupId, String branch) {
        if (!ctx.isEnabled() || groupId == null || branch == null || branch.isBlank()) {
            return List.of();
        }
        List<WbOfflineFlowIndexMapper.ScheduleDistRow> rows = ctx.indexMapper.summarizeScheduleDistribution(
                groupId, OfflineFlowIndexContext.normalizeBranchName(branch));
        return rows == null ? List.of() : rows;
    }

    @Nullable
    Map<Long, Integer> summarizeWorkingTreeDataSourceRefs(Long groupId) {
        if (!ctx.isEnabled() || ctx.getDatasourceRefMapper() == null || groupId == null) {
            return null;
        }
        String branch = ctx.resolveActiveBranch(groupId);
        reconciler.ensureGroupBranchIndexed(groupId, branch);
        return queryDataSourceRefCounts(groupId, branch);
    }

    @Nullable
    Map<Long, Integer> summarizeDataSourceRefsForBranch(Long groupId, String branch) {
        if (!ctx.isEnabled() || ctx.getDatasourceRefMapper() == null
                || groupId == null || branch == null || branch.isBlank()) {
            return null;
        }
        return queryDataSourceRefCounts(groupId, OfflineFlowIndexContext.normalizeBranchName(branch));
    }

    private Map<Long, Integer> queryDataSourceRefCounts(Long groupId, String branch) {
        List<WbOfflineFlowDatasourceRefMapper.DatasourceRefCount> rows =
                ctx.getDatasourceRefMapper().countByGroupAndBranchGroupByDatasource(groupId, branch);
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

    List<WbOfflineFolderIndex> listAllFoldersPreIndexed(Long groupId) {
        if (!ctx.isFolderIndexReady() || groupId == null) {
            return List.of();
        }
        List<WbOfflineFolderIndex> rows =
                ctx.getFolderMapper().findByGroupAndBranch(groupId, ctx.resolveActiveBranch(groupId));
        return rows == null ? List.of() : rows;
    }

    List<WbOfflineFolderIndex> listFoldersByParentDirPreIndexed(Long groupId, String parentDir) {
        if (!ctx.isFolderIndexReady() || groupId == null) {
            return List.of();
        }
        List<WbOfflineFolderIndex> rows = ctx.getFolderMapper().findByGroupAndBranchAndParentDir(
                groupId, ctx.resolveActiveBranch(groupId), OfflineFlowIndexService.normalizeFolderPath(parentDir));
        return rows == null ? List.of() : rows;
    }

    List<WbOfflineFlowIndex> listFlowsByParentDirPreIndexed(Long groupId, String parentDir) {
        if (!ctx.isEnabled() || groupId == null) {
            return List.of();
        }
        List<WbOfflineFlowIndex> rows = ctx.indexMapper.findByGroupAndBranchAndParentDir(
                groupId, ctx.resolveActiveBranch(groupId), OfflineFlowIndexService.normalizeFolderPath(parentDir));
        return rows == null ? List.of() : rows;
    }

    Set<String> findNonEmptyFolderParentsPreIndexed(Long groupId, List<String> dirPaths) {
        if (!ctx.isEnabled() || groupId == null || dirPaths == null || dirPaths.isEmpty()) {
            return Set.of();
        }
        String branch = ctx.resolveActiveBranch(groupId);
        var folderMapper = ctx.getFolderMapper();
        Set<String> nonEmpty = new HashSet<>();
        int batchSize = OfflineFlowIndexContext.INDEX_BATCH_SIZE;
        for (int start = 0; start < dirPaths.size(); start += batchSize) {
            int end = Math.min(start + batchSize, dirPaths.size());
            List<String> slice = dirPaths.subList(start, end);
            List<String> flowParents = ctx.indexMapper.findNonEmptyParentDirs(groupId, branch, slice);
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

    Set<String> findNonEmptySubfolderParentsPreIndexed(Long groupId, List<String> dirPaths) {
        if (!ctx.isFolderIndexReady() || groupId == null || dirPaths == null || dirPaths.isEmpty()) {
            return Set.of();
        }
        String branch = ctx.resolveActiveBranch(groupId);
        var folderMapper = ctx.getFolderMapper();
        Set<String> nonEmpty = new HashSet<>();
        int batchSize = OfflineFlowIndexContext.INDEX_BATCH_SIZE;
        for (int start = 0; start < dirPaths.size(); start += batchSize) {
            int end = Math.min(start + batchSize, dirPaths.size());
            List<String> slice = dirPaths.subList(start, end);
            List<String> folderParents = folderMapper.findNonEmptyParentDirs(groupId, branch, slice);
            if (folderParents != null) {
                nonEmpty.addAll(folderParents);
            }
        }
        return nonEmpty;
    }

    List<WbOfflineFlowIndex> listFlowsByPathsPreIndexed(Long groupId, Collection<String> paths) {
        if (!ctx.isEnabled() || groupId == null || paths == null || paths.isEmpty()) {
            return List.of();
        }
        return queryFlowsByPaths(groupId, ctx.resolveActiveBranch(groupId), paths);
    }

    private List<WbOfflineFlowIndex> queryFlowsByPaths(Long groupId, String branch, Collection<String> paths) {
        List<String> normalized = paths.stream()
                .filter(p -> p != null && !p.isBlank())
                .map(OfflineFlowIndexService::normalizeFlowPath)
                .distinct()
                .toList();
        if (normalized.isEmpty()) {
            return List.of();
        }
        List<WbOfflineFlowIndex> rows = ctx.indexMapper.findByGroupAndBranchAndPaths(groupId, branch, normalized);
        return rows == null ? List.of() : rows;
    }

    List<WbOfflineFlowIndex> searchFlowsForTreePreIndexed(Long groupId,
                                                          @Nullable String keyword,
                                                          @Nullable Long ownerUserId,
                                                          boolean unassignedOnly,
                                                          int limit) {
        if (!ctx.isEnabled() || groupId == null || limit <= 0) {
            return List.of();
        }
        String keywordLike = toLowerContainsLike(keyword);
        List<WbOfflineFlowIndex> rows = ctx.indexMapper.searchFlowsForTree(
                groupId, ctx.resolveActiveBranch(groupId), keywordLike, ownerUserId, unassignedOnly, limit);
        return rows == null ? List.of() : rows;
    }

    List<WbOfflineFolderIndex> searchFoldersForTreePreIndexed(Long groupId,
                                                              @Nullable String keyword,
                                                              int limit) {
        if (!ctx.isFolderIndexReady() || groupId == null || limit <= 0) {
            return List.of();
        }
        String keywordLike = toLowerContainsLike(keyword);
        List<WbOfflineFolderIndex> rows = ctx.getFolderMapper().searchByKeyword(
                groupId, ctx.resolveActiveBranch(groupId), keywordLike, limit);
        return rows == null ? List.of() : rows;
    }

    @Nullable
    private static String toLowerContainsLike(@Nullable String keyword) {
        String normalizedKeyword = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        return normalizedKeyword.isEmpty()
                ? null
                : "%" + WbOfflineFlowIndexMapper.escapeLikeValue(normalizedKeyword) + "%";
    }

    List<WbOfflineFlowIndex> listFlowsByGroupAndOwner(Long groupId, Long ownerUserId) {
        if (!ctx.isEnabled() || groupId == null || ownerUserId == null) {
            return List.of();
        }
        return listFlowsByGroupAndBranchAndOwner(groupId, ctx.resolveActiveBranch(groupId), ownerUserId);
    }

    List<WbOfflineFlowIndex> listFlowsByGroupAndBranchAndOwner(Long groupId, String branch, Long ownerUserId) {
        if (!ctx.isEnabled() || groupId == null || ownerUserId == null) {
            return List.of();
        }
        String normalizedBranch = OfflineFlowIndexContext.normalizeBranchName(branch);
        reconciler.ensureGroupBranchIndexed(groupId, normalizedBranch);
        List<WbOfflineFlowIndex> rows =
                ctx.indexMapper.findByGroupAndBranchAndOwnerUserId(groupId, normalizedBranch, ownerUserId);
        return rows == null ? List.of() : rows;
    }

    List<WbOfflineFlowIndex> listFlowsByGroupAndOwnerAllBranches(Long groupId, Long ownerUserId) {
        if (!ctx.isEnabled() || groupId == null || ownerUserId == null) {
            return List.of();
        }
        reconciler.ensureGroupIndexed(groupId);
        List<WbOfflineFlowIndex> rows = ctx.indexMapper.findByGroupAndOwnerUserId(groupId, ownerUserId);
        return rows == null ? List.of() : rows;
    }

    Map<String, Long> findFlowOwnersByGroupAndBranches(Long groupId, Map<String, Set<String>> flowIdsByBranch) {
        if (!ctx.isEnabled() || groupId == null || flowIdsByBranch == null || flowIdsByBranch.isEmpty()) {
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
                    : OfflineFlowIndexContext.normalizeBranchName(entry.getKey());
            reconciler.ensureGroupBranchIndexed(groupId, branchKey);
            List<WbOfflineFlowIndex> rows = ctx.indexMapper.findByGroupAndBranchAndFlowIds(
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
            List<WbOfflineFlowIndex> fallbackRows =
                    ctx.indexMapper.findByGroupAndFlowIds(groupId, List.copyOf(unresolved));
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

    long countFlowsByGroupAndOwner(Long groupId, Long ownerUserId) {
        if (!ctx.isEnabled() || groupId == null || ownerUserId == null) {
            return 0L;
        }
        reconciler.ensureGroupIndexed(groupId);
        return ctx.indexMapper.countByGroupAndOwnerUserId(groupId, ownerUserId);
    }

    Map<Long, Long> countFlowsByOwnerAcrossGroups(Long ownerUserId) {
        if (!ctx.isEnabled() || ownerUserId == null) {
            return Map.of();
        }
        reconciler.ensureGlobalIndexReady();
        List<Map<String, Object>> rows = ctx.indexMapper.countByOwnerUserIdGroupByGroup(ownerUserId);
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

    List<OfflineFlowIndexService.IndexedFlowSnapshot> findFlowsByGroupIds(Collection<Long> groupIds) {
        if (!ctx.isEnabled() || groupIds == null || groupIds.isEmpty()) {
            return List.of();
        }
        List<Long> distinctGroupIds = groupIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (distinctGroupIds.isEmpty()) {
            return List.of();
        }
        List<OfflineFlowIndexService.IndexedFlowSnapshot> snapshots = new ArrayList<>();
        for (Long groupId : distinctGroupIds) {
            String branch = ctx.resolveActiveBranch(groupId);
            reconciler.ensureGroupBranchIndexed(groupId, branch);
            ctx.indexMapper.findByGroupAndBranch(groupId, branch).stream()
                    .filter(ctx::isParseOk)
                    .map(ctx::toSnapshot)
                    .forEach(snapshots::add);
        }
        return snapshots;
    }

    Map<OfflineFlowDependencyRef, OfflineFlowIndexService.IndexedFlowSnapshot> findFlowsByRefs(
            Collection<OfflineFlowDependencyRef> refs) {
        if (!ctx.isEnabled() || refs == null || refs.isEmpty()) {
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
        Map<OfflineFlowDependencyRef, OfflineFlowIndexService.IndexedFlowSnapshot> result = new LinkedHashMap<>();
        for (Map.Entry<Long, Set<String>> entry : flowIdsByGroup.entrySet()) {
            Long targetGroupId = entry.getKey();
            String targetBranch = ctx.resolveActiveBranch(targetGroupId);
            reconciler.ensureGroupBranchIndexed(targetGroupId, targetBranch);
            List<WbOfflineFlowIndex> rows = ctx.indexMapper.findByGroupAndBranchAndFlowIds(
                    targetGroupId, targetBranch, List.copyOf(entry.getValue()));
            for (WbOfflineFlowIndex row : rows) {
                if (ctx.isParseOk(row) && row.getFlowId() != null) {
                    result.putIfAbsent(
                            new OfflineFlowDependencyRef(row.getGroupId(), row.getFlowId()),
                            ctx.toSnapshot(row));
                }
            }
        }
        return result;
    }

    @Nullable
    OfflineFlowIndexService.IndexedFlowSnapshot findByGroupAndFlowId(Long groupId, String flowId) {
        if (!ctx.isEnabled() || groupId == null || flowId == null || flowId.isBlank()) {
            return null;
        }
        String branch = ctx.resolveActiveBranch(groupId);
        reconciler.ensureGroupBranchIndexed(groupId, branch);
        List<WbOfflineFlowIndex> rows = ctx.indexMapper.findByGroupAndBranchAndFlowId(groupId, branch, flowId);
        return rows.stream()
                .filter(ctx::isParseOk)
                .findFirst()
                .map(ctx::toSnapshot)
                .orElse(null);
    }

    @Nullable
    String findFlowPath(Long groupId, @Nullable String branch, String flowId) {
        if (!ctx.isEnabled() || groupId == null || flowId == null || flowId.isBlank()) {
            return null;
        }
        String normalizedFlowId = flowId.trim();
        if (branch != null && !branch.isBlank()) {
            List<WbOfflineFlowIndex> branchRows = ctx.indexMapper.findByGroupAndBranchAndFlowId(
                    groupId, branch.trim(), normalizedFlowId);
            String branchMatch = pickFlowPath(branchRows);
            if (branchMatch != null) {
                return branchMatch;
            }
        }
        return pickFlowPath(ctx.indexMapper.findByGroupAndFlowId(groupId, normalizedFlowId));
    }

    @Nullable
    private String pickFlowPath(@Nullable List<WbOfflineFlowIndex> rows) {
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        return rows.stream()
                .filter(row -> row != null && row.getFlowPath() != null && !row.getFlowPath().isBlank())
                .sorted((left, right) -> Boolean.compare(ctx.isParseOk(right), ctx.isParseOk(left)))
                .map(WbOfflineFlowIndex::getFlowPath)
                .findFirst()
                .orElse(null);
    }
}
