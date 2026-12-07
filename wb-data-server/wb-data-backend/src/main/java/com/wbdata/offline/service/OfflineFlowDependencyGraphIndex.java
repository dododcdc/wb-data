package com.wbdata.offline.service;

import com.wbdata.offline.entity.WbOfflineFlowDependency;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.schedule.dto.OfflineFlowDependencyRef;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Dependency graph health validation, reverse dependent resolution, folder deletion
 * impact checks, and cycle detection backed by the indexed dependency edge table.
 */
final class OfflineFlowDependencyGraphIndex {

    private final OfflineFlowIndexContext ctx;
    private final OfflineFlowIndexReconciler reconciler;

    OfflineFlowDependencyGraphIndex(OfflineFlowIndexContext ctx, OfflineFlowIndexReconciler reconciler) {
        this.ctx = ctx;
        this.reconciler = reconciler;
    }

    void assertGraphHealthy() {
        reconciler.ensureGlobalIndexReady();
        if (ctx.graphHealthyCacheValid.get()) {
            String cachedError = ctx.cachedGraphHealthError;
            if (cachedError != null) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, cachedError);
            }
            if (!ctx.dirtyHealthKeys.isEmpty()) {
                for (OfflineFlowIndexContext.GroupBranchKey key : List.copyOf(ctx.dirtyHealthKeys)) {
                    if (ctx.indexMapper.countInvalidFlowsInGroupBranch(key.groupId(), key.branch()) > 0) {
                        String msg = "无法读取完整任务依赖图，请联系管理员检查";
                        ctx.cachedGraphHealthError = msg;
                        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, msg);
                    }
                    if (ctx.indexMapper.countDuplicateFlowIdsInGroupBranch(key.groupId(), key.branch()) > 0) {
                        String msg = "任务依赖图存在重复标识，请联系管理员修复";
                        ctx.cachedGraphHealthError = msg;
                        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, msg);
                    }
                    ctx.dirtyHealthKeys.remove(key);
                }
            }
            return;
        }
        if (ctx.indexMapper.countInvalidFlows() > 0) {
            String msg = "无法读取完整任务依赖图，请联系管理员检查";
            ctx.cachedGraphHealthError = msg;
            ctx.graphHealthyCacheValid.set(true);
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, msg);
        }
        if (ctx.indexMapper.countDuplicateFlowIds() > 0) {
            String msg = "任务依赖图存在重复标识，请联系管理员修复";
            ctx.cachedGraphHealthError = msg;
            ctx.graphHealthyCacheValid.set(true);
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, msg);
        }
        ctx.dirtyHealthKeys.clear();
        ctx.cachedGraphHealthError = null;
        ctx.graphHealthyCacheValid.set(true);
    }

    List<OfflineFlowIndexService.IndexedFlowSnapshot> findDirectDependents(OfflineFlowDependencyRef upstream) {
        if (!ctx.isEnabled() || upstream == null || upstream.groupId() == null
                || upstream.flowId() == null || upstream.flowId().isBlank()) {
            return List.of();
        }
        reconciler.ensureGlobalIndexReady();
        List<WbOfflineFlowDependency> edges =
                ctx.dependencyMapper.findByUpstream(upstream.groupId(), upstream.flowId());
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
        return ctx.indexMapper.findByIds(indexIds).stream()
                .filter(ctx::isParseOk)
                .map(ctx::toSnapshot)
                .toList();
    }

    List<OfflineFlowIndexService.IndexedFlowSnapshot> findExternalDependentsOfFolder(Long groupId, String folderPath) {
        if (!ctx.isEnabled() || groupId == null || folderPath == null || folderPath.isBlank()) {
            return List.of();
        }
        String prefix = OfflineFlowIndexService.normalizeFolderPrefix(folderPath);
        if (prefix.isEmpty()) {
            return List.of();
        }
        String branch = ctx.resolveActiveBranch(groupId);
        reconciler.ensureGlobalIndexReady();
        List<WbOfflineFlowIndex> folderFlows =
                ctx.indexMapper.findByGroupAndBranchAndPathPrefix(groupId, branch, prefix);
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
                ctx.dependencyMapper.findByUpstreamGroupAndFlowIds(groupId, distinctFlowIds);
        List<Long> externalIndexIds = incomingEdges.stream()
                .map(WbOfflineFlowDependency::getFlowIndexId)
                .filter(id -> id != null && !deletedIndexIds.contains(id))
                .distinct()
                .toList();
        if (externalIndexIds.isEmpty()) {
            return List.of();
        }
        return ctx.indexMapper.findByIds(externalIndexIds).stream()
                .filter(ctx::isParseOk)
                .filter(row -> !Objects.equals(row.getGroupId(), groupId)
                        || Objects.equals(OfflineFlowIndexContext.normalizeBranchName(row.getBranch()), branch))
                .map(ctx::toSnapshot)
                .toList();
    }

    boolean createsCycle(OfflineFlowDependencyRef self, List<OfflineFlowDependencyRef> newDependencies) {
        if (!ctx.isEnabled() || self == null || newDependencies == null || newDependencies.isEmpty()) {
            return false;
        }
        reconciler.ensureGlobalIndexReady();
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
                List<WbOfflineFlowDependency> edges = ctx.dependencyMapper.findByDownstreamGroupAndFlowIds(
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
}
