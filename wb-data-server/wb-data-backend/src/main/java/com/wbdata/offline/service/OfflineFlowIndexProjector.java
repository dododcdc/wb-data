package com.wbdata.offline.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.wbdata.offline.yaml.FlowYamlMapper;
import com.wbdata.offline.entity.WbOfflineFlowDatasourceRef;
import com.wbdata.offline.entity.WbOfflineFlowDependency;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.entity.WbOfflineFlowParameterRef;
import com.wbdata.offline.entity.WbOfflineFolderIndex;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import com.wbdata.offline.parameter.dto.FlowParameterSnapshot;
import com.wbdata.offline.parameter.service.FlowParameterSnapshotCodec;
import com.wbdata.offline.schedule.dto.OfflineFlowDependencyRef;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Handles incremental write-through mutations and batch index persistence for flows,
 * folders, dependencies, parameter references, and datasource references.
 */
@Slf4j
final class OfflineFlowIndexProjector {

    private final OfflineFlowIndexContext ctx;

    OfflineFlowIndexProjector(OfflineFlowIndexContext ctx) {
        this.ctx = ctx;
    }

    void onFlowSaved(Long groupId, String flowPath, String yamlContent, @Nullable Path flowFile) {
        if (!ctx.isEnabled() || groupId == null || flowPath == null || flowPath.isBlank()) {
            return;
        }
        String normalizedPath = OfflineFlowIndexService.normalizeFlowPath(flowPath);
        if (normalizedPath.isEmpty()) {
            return;
        }
        String branch = ctx.resolveActiveBranch(groupId);
        try {
            OfflineFlowIndexContext.FileStat stat = OfflineFlowIndexContext.readFileStat(flowFile);
            ctx.runInTransaction(() -> {
                upsertFlowUnlocked(groupId, branch, normalizedPath, yamlContent, stat);
                ensureAncestorFoldersIndexed(groupId, branch, OfflineFlowIndexService.extractParentDir(normalizedPath));
            });
            ctx.invalidateGraphHealth(groupId, branch);
        } catch (RuntimeException ex) {
            log.error("写通更新离线任务索引失败，已标记待自愈: groupId={}, branch={}, path={}", groupId, branch, normalizedPath, ex);
            ctx.markDirty(groupId, branch);
        }
    }

    int batchUpdateOwner(Long groupId, Collection<String> flowPaths, @Nullable Long ownerUserId) {
        if (!ctx.isEnabled() || groupId == null || flowPaths == null || flowPaths.isEmpty()) {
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
        String branch = ctx.resolveActiveBranch(groupId);
        LocalDateTime now = LocalDateTime.now();
        int[] totalUpdated = {0};
        ctx.runInTransaction(() -> {
            for (int start = 0; start < normalized.size(); start += OfflineFlowIndexContext.INDEX_BATCH_SIZE) {
                List<String> slice = normalized.subList(
                        start, Math.min(start + OfflineFlowIndexContext.INDEX_BATCH_SIZE, normalized.size()));
                totalUpdated[0] += ctx.indexMapper.batchUpdateOwnerByPaths(groupId, branch, ownerUserId, slice, now);
            }
        });
        if (totalUpdated[0] > 0) {
            ctx.invalidateGraphHealth(groupId, branch);
        }
        return totalUpdated[0];
    }

    void onFlowDeleted(Long groupId, String flowPath) {
        if (!ctx.isEnabled() || groupId == null || flowPath == null || flowPath.isBlank()) {
            return;
        }
        String normalizedPath = OfflineFlowIndexService.normalizeFlowPath(flowPath);
        if (normalizedPath.isEmpty()) {
            return;
        }
        String branch = ctx.resolveActiveBranch(groupId);
        try {
            ctx.runInTransaction(() -> {
                int removed = ctx.indexMapper.deleteByGroupAndBranchAndPath(groupId, branch, normalizedPath);
                if (removed > 0) {
                    ctx.adjustStateFlowCount(groupId, branch, -removed);
                }
            });
            ctx.invalidateGraphHealth(groupId, branch);
        } catch (RuntimeException ex) {
            log.error("删除离线任务索引失败，已标记待自愈: groupId={}, branch={}, path={}", groupId, branch, normalizedPath, ex);
            ctx.markDirty(groupId, branch);
        }
    }

    void onFlowMoved(Long groupId, String oldPath, String newPath, @Nullable Path newFlowFile) {
        if (!ctx.isEnabled() || groupId == null || oldPath == null || oldPath.isBlank()
                || newPath == null || newPath.isBlank()) {
            return;
        }
        String oldNormalized = OfflineFlowIndexService.normalizeFlowPath(oldPath);
        String newNormalized = OfflineFlowIndexService.normalizeFlowPath(newPath);
        if (oldNormalized.equals(newNormalized)) {
            return;
        }
        String branch = ctx.resolveActiveBranch(groupId);
        try {
            OfflineFlowIndexContext.FileStat stat = OfflineFlowIndexContext.readFileStat(newFlowFile);
            String diskContent = OfflineFlowIndexContext.readStringIfRegularFile(newFlowFile);
            if (diskContent != null) {
                assertMovedYamlParseable(diskContent);
            }
            String newParentDir = OfflineFlowIndexService.extractParentDir(newNormalized);
            var parameterRefMapper = ctx.getParameterRefMapper();
            ctx.runInTransaction(() -> {
                WbOfflineFlowIndex targetExisting =
                        ctx.indexMapper.findByGroupAndBranchAndPath(groupId, branch, newNormalized);
                if (targetExisting != null && targetExisting.getId() != null) {
                    ctx.indexMapper.deleteById(targetExisting.getId());
                }
                WbOfflineFlowIndex existing =
                        ctx.indexMapper.findByGroupAndBranchAndPath(groupId, branch, oldNormalized);
                if (existing != null) {
                    if (diskContent != null) {
                        // 同步刷新 flow_id 及依赖/参数/数据源关联行，避免重命名后索引残留旧内部 id
                        persistParsedFlow(groupId, branch, newNormalized, diskContent, stat, existing);
                    } else {
                        existing.setBranch(branch);
                        existing.setFlowPath(newNormalized);
                        existing.setParentDir(newParentDir);
                        existing.setFileMtimeMs(stat.mtimeMs());
                        existing.setFileSize(stat.size());
                        existing.setUpdatedAt(LocalDateTime.now());
                        ctx.indexMapper.updateById(existing);
                        if (parameterRefMapper != null && existing.getId() != null) {
                            parameterRefMapper.updateFlowPathAndBranch(existing.getId(), newNormalized, branch);
                        }
                    }
                    ensureAncestorFoldersIndexed(groupId, branch, newParentDir);
                    return;
                }
                if (diskContent != null) {
                    upsertFlowUnlocked(groupId, branch, newNormalized, diskContent, stat);
                    ensureAncestorFoldersIndexed(groupId, branch, newParentDir);
                }
            });
            ctx.invalidateGraphHealth(groupId, branch);
        } catch (RuntimeException ex) {
            log.error("移动离线任务索引失败，已标记待自愈: groupId={}, branch={}, oldPath={}, newPath={}",
                    groupId, branch, oldNormalized, newNormalized, ex);
            ctx.markDirty(groupId, branch);
            throw ex;
        }
    }

    private static void assertMovedYamlParseable(String yamlContent) {
        try {
            FlowYamlMapper.parse(yamlContent);
            JsonNode root = FlowYamlMapper.parseTree(yamlContent);
            JsonNode idNode = root.get("id");
            if (idNode == null || !idNode.isTextual() || idNode.asText().isBlank()) {
                throw new IllegalStateException("移动后任务顶层 id 不是有效字符串");
            }
        } catch (RuntimeException ex) {
            throw new IllegalStateException("移动后任务 YAML 解析失败，拒绝投影为无效任务", ex);
        }
    }

    void onFolderCreated(Long groupId, String folderPath) {
        var folderMapper = ctx.getFolderMapper();
        if (!ctx.isEnabled() || folderMapper == null || groupId == null || folderPath == null || folderPath.isBlank()) {
            return;
        }
        String normalizedFolder = OfflineFlowIndexService.normalizeFolderPath(folderPath);
        if (normalizedFolder.isEmpty() || "_flows".equals(normalizedFolder) || !normalizedFolder.startsWith("_flows/")) {
            return;
        }
        String branch = ctx.resolveActiveBranch(groupId);
        try {
            ctx.runInTransaction(() -> ensureAncestorFoldersIndexed(groupId, branch, normalizedFolder));
        } catch (RuntimeException ex) {
            log.warn("写入离线目录索引失败，已标记待自愈: groupId={}, branch={}, folderPath={}", groupId, branch, normalizedFolder, ex);
            ctx.markDirty(groupId, branch);
        }
    }

    void onFolderDeleted(Long groupId, String folderPath) {
        if (!ctx.isEnabled() || groupId == null || folderPath == null || folderPath.isBlank()) {
            return;
        }
        String prefix = OfflineFlowIndexService.normalizeFolderPrefix(folderPath);
        if (prefix.isEmpty()) {
            return;
        }
        String exactFolder = OfflineFlowIndexService.normalizeFolderPath(folderPath);
        String branch = ctx.resolveActiveBranch(groupId);
        var folderMapper = ctx.getFolderMapper();
        try {
            ctx.runInTransaction(() -> {
                int removed = ctx.indexMapper.deleteByGroupAndBranchAndPathPrefix(groupId, branch, prefix);
                if (removed > 0) {
                    ctx.adjustStateFlowCount(groupId, branch, -removed);
                }
                if (folderMapper != null && !exactFolder.isEmpty()) {
                    folderMapper.deleteByGroupAndBranchAndPathPrefixLike(
                            groupId, branch, exactFolder, WbOfflineFlowIndexMapper.escapeLikeValue(prefix) + "%");
                }
            });
            ctx.invalidateGraphHealth(groupId, branch);
        } catch (RuntimeException ex) {
            log.error("删除文件夹离线任务索引失败，已标记待自愈: groupId={}, branch={}, folderPath={}", groupId, branch, folderPath, ex);
            ctx.markDirty(groupId, branch);
        }
    }

    void onFolderMoved(Long groupId, String oldFolderPath, String newFolderPath, Path repoPath) {
        if (!ctx.isEnabled() || groupId == null || oldFolderPath == null || oldFolderPath.isBlank()
                || newFolderPath == null || newFolderPath.isBlank()) {
            return;
        }
        String oldPrefix = OfflineFlowIndexService.normalizeFolderPrefix(oldFolderPath);
        String newPrefix = OfflineFlowIndexService.normalizeFolderPrefix(newFolderPath);
        String oldExact = OfflineFlowIndexService.normalizeFolderPath(oldFolderPath);
        String newExact = OfflineFlowIndexService.normalizeFolderPath(newFolderPath);
        if (oldPrefix.isEmpty() || newPrefix.isEmpty() || oldPrefix.equals(newPrefix)) {
            return;
        }
        String branch = ctx.resolveActiveBranch(groupId);
        var folderMapper = ctx.getFolderMapper();
        var parameterRefMapper = ctx.getParameterRefMapper();
        try {
            List<WbOfflineFlowIndex> movingRows =
                    ctx.indexMapper.findByGroupAndBranchAndPathPrefix(groupId, branch, oldPrefix);
            List<WbOfflineFolderIndex> movingFolders = folderMapper != null && !oldExact.isEmpty()
                    ? collectMovedFolderEntities(groupId, branch, newExact, oldPrefix, newPrefix)
                    : List.of();
            if (movingRows.isEmpty() && movingFolders.isEmpty()) {
                if (folderMapper != null && !newExact.isEmpty()) {
                    ctx.runInTransaction(() -> ensureAncestorFoldersIndexed(groupId, branch, newExact));
                }
                return;
            }
            ctx.runInTransaction(() -> {
                ctx.indexMapper.deleteByGroupAndBranchAndPathPrefix(groupId, branch, newPrefix);
                int movedFlows = ctx.indexMapper.batchMoveFolderFlows(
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
                    Map<String, OfflineFlowIndexContext.FileStat> statsByNewPath = new HashMap<>(movingRows.size());
                    for (WbOfflineFlowIndex row : movingRows) {
                        String currentPath = row.getFlowPath();
                        if (currentPath == null || !currentPath.startsWith(oldPrefix)) {
                            continue;
                        }
                        String nextPath = newPrefix + currentPath.substring(oldPrefix.length());
                        Path nextFile = repoPath == null ? null : repoPath.resolve(nextPath);
                        statsByNewPath.put(nextPath, OfflineFlowIndexContext.readFileStat(nextFile));
                    }
                    for (WbOfflineFlowIndex row : movingRows) {
                        String currentPath = row.getFlowPath();
                        if (currentPath == null || !currentPath.startsWith(oldPrefix)) {
                            continue;
                        }
                        String nextPath = newPrefix + currentPath.substring(oldPrefix.length());
                        OfflineFlowIndexContext.FileStat stat =
                                statsByNewPath.getOrDefault(nextPath, OfflineFlowIndexContext.FileStat.EMPTY);
                        row.setBranch(branch);
                        row.setFlowPath(nextPath);
                        row.setParentDir(OfflineFlowIndexService.extractParentDir(nextPath));
                        row.setFileMtimeMs(stat.mtimeMs());
                        row.setFileSize(stat.size());
                        row.setUpdatedAt(LocalDateTime.now());
                        ctx.indexMapper.updateById(row);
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
            ctx.invalidateGraphHealth(groupId, branch);
        } catch (RuntimeException ex) {
            log.error("移动文件夹离线任务索引失败，已标记待自愈: groupId={}, branch={}, old={}, new={}",
                    groupId, branch, oldPrefix, newPrefix, ex);
            ctx.markDirty(groupId, branch);
        }
    }

    void deleteFlowIndicesBatch(List<Long> ids) {
        if (ids.isEmpty()) {
            return;
        }
        deleteRelatedRowsBatch(ids);
        int deleted = ctx.indexMapper.deleteByIds(ids);
        if (deleted == 0) {
            for (Long id : ids) {
                ctx.indexMapper.deleteById(id);
            }
        }
    }

    void insertFlowsBatch(List<OfflineFlowIndexContext.PreparedFlowIndex> items) {
        if (items.isEmpty()) {
            return;
        }
        List<WbOfflineFlowIndex> entities = items.stream()
                .map(OfflineFlowIndexContext.PreparedFlowIndex::entity)
                .toList();
        int inserted = ctx.indexMapper.insertBatch(entities);
        boolean needSingleInsert = inserted == 0 || entities.stream().anyMatch(e -> e.getId() == null);
        if (needSingleInsert) {
            for (WbOfflineFlowIndex entity : entities) {
                if (entity.getId() == null) {
                    ctx.indexMapper.insert(entity);
                }
            }
        }
        persistRelatedRowsBatch(items);
    }

    void updateFlowsBatch(List<OfflineFlowIndexContext.PreparedFlowIndex> items) {
        if (items.isEmpty()) {
            return;
        }
        List<Long> ids = items.stream()
                .map(p -> p.entity().getId())
                .filter(Objects::nonNull)
                .toList();
        if (!ids.isEmpty()) {
            deleteRelatedRowsBatch(ids);
        }
        List<WbOfflineFlowIndex> entities = items.stream()
                .map(OfflineFlowIndexContext.PreparedFlowIndex::entity)
                .toList();
        int updated = ctx.indexMapper.upsertBatch(entities);
        if (updated == 0) {
            for (OfflineFlowIndexContext.PreparedFlowIndex item : items) {
                ctx.indexMapper.updateById(item.entity());
            }
        }
        persistRelatedRowsBatch(items);
    }

    private void deleteRelatedRowsBatch(List<Long> ids) {
        int deletedDeps = ctx.dependencyMapper.deleteByFlowIndexIds(ids);
        if (deletedDeps == 0) {
            for (Long id : ids) {
                ctx.dependencyMapper.deleteByFlowIndexId(id);
            }
        }
        var parameterRefMapper = ctx.getParameterRefMapper();
        if (parameterRefMapper != null) {
            parameterRefMapper.deleteByFlowIndexIds(ids);
        }
        var datasourceRefMapper = ctx.getDatasourceRefMapper();
        if (datasourceRefMapper != null) {
            datasourceRefMapper.deleteByFlowIndexIds(ids);
        }
    }

    private void persistRelatedRowsBatch(List<OfflineFlowIndexContext.PreparedFlowIndex> items) {
        List<WbOfflineFlowDependency> allDeps = new ArrayList<>();
        List<WbOfflineFlowParameterRef> allParamRefs = new ArrayList<>();
        List<WbOfflineFlowDatasourceRef> allDsRefs = new ArrayList<>();
        for (OfflineFlowIndexContext.PreparedFlowIndex item : items) {
            Long flowIndexId = item.entity().getId();
            if (flowIndexId == null) {
                continue;
            }
            for (WbOfflineFlowDependency dep : item.dependencies()) {
                dep.setFlowIndexId(flowIndexId);
                allDeps.add(dep);
            }
            for (WbOfflineFlowParameterRef ref : item.parameterRefs()) {
                ref.setFlowIndexId(flowIndexId);
                allParamRefs.add(ref);
            }
            for (WbOfflineFlowDatasourceRef dsRef : item.datasourceRefs()) {
                dsRef.setFlowIndexId(flowIndexId);
                allDsRefs.add(dsRef);
            }
        }
        if (!allDeps.isEmpty()) {
            int inserted = ctx.dependencyMapper.insertBatch(allDeps);
            if (inserted == 0) {
                for (WbOfflineFlowDependency dep : allDeps) {
                    ctx.dependencyMapper.insert(dep);
                }
            }
        }
        var parameterRefMapper = ctx.getParameterRefMapper();
        if (parameterRefMapper != null && !allParamRefs.isEmpty()) {
            int inserted = parameterRefMapper.insertBatch(allParamRefs);
            if (inserted == 0) {
                for (WbOfflineFlowParameterRef ref : allParamRefs) {
                    parameterRefMapper.insert(ref);
                }
            }
        }
        var datasourceRefMapper = ctx.getDatasourceRefMapper();
        if (datasourceRefMapper != null && !allDsRefs.isEmpty()) {
            datasourceRefMapper.insertBatchIgnore(allDsRefs);
        }
    }

    void deleteFoldersBatch(List<Long> ids) {
        var folderMapper = ctx.getFolderMapper();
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

    private void upsertFlowUnlocked(Long groupId,
                                    String branch,
                                    String normalizedPath,
                                    String yamlContent,
                                    OfflineFlowIndexContext.FileStat stat) {
        WbOfflineFlowIndex existing = ctx.indexMapper.findByGroupAndBranchAndPath(groupId, branch, normalizedPath);
        persistParsedFlow(groupId, branch, normalizedPath, yamlContent, stat, existing);
        if (existing == null) {
            ctx.adjustStateFlowCount(groupId, branch, 1);
        }
    }

    private void persistParsedFlow(Long groupId,
                                   String branch,
                                   String normalizedPath,
                                   @Nullable String yamlContent,
                                   OfflineFlowIndexContext.FileStat stat,
                                   @Nullable WbOfflineFlowIndex existing) {
        Path repoPath = ctx.resolveEffectiveRepoPath(groupId);
        OfflineFlowIndexContext.PreparedFlowIndex prepared = prepareFlowForPersistence(
                groupId, branch, normalizedPath, repoPath, yamlContent, stat, existing);
        WbOfflineFlowIndex entity = prepared.entity();
        var parameterRefMapper = ctx.getParameterRefMapper();
        var datasourceRefMapper = ctx.getDatasourceRefMapper();
        if (existing != null && existing.getId() != null) {
            entity.setId(existing.getId());
            ctx.indexMapper.updateById(entity);
            ctx.dependencyMapper.deleteByFlowIndexId(existing.getId());
            if (parameterRefMapper != null) {
                parameterRefMapper.deleteByFlowIndexId(existing.getId());
            }
            if (datasourceRefMapper != null) {
                datasourceRefMapper.deleteByFlowIndexId(existing.getId());
            }
        } else {
            ctx.indexMapper.insert(entity);
        }
        persistRelatedRowsBatch(List.of(prepared));
    }

    OfflineFlowIndexContext.PreparedFlowIndex prepareFlowForPersistence(
            Long groupId,
            String branch,
            String normalizedPath,
            Path repoPath,
            @Nullable String yamlContent,
            OfflineFlowIndexContext.FileStat stat,
            @Nullable WbOfflineFlowIndex existing) {
        OfflineFlowIndexContext.ParsedFlowProjection parsed = parseForProjection(yamlContent);
        WbOfflineFlowIndex entity = parsed.toEntity(groupId, branch, normalizedPath, stat);
        if (existing != null && existing.getId() != null) {
            entity.setId(existing.getId());
        }
        List<WbOfflineFlowDependency> deps = new ArrayList<>();
        if (OfflineFlowIndexContext.PARSE_STATUS_OK.equals(entity.getParseStatus())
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
        List<WbOfflineFlowParameterRef> paramRefs =
                collectParameterRefs(groupId, branch, normalizedPath, repoPath, entity.getId());
        List<WbOfflineFlowDatasourceRef> dsRefs =
                collectDatasourceRefs(groupId, branch, repoPath, yamlContent, entity.getId());
        return new OfflineFlowIndexContext.PreparedFlowIndex(entity, deps, paramRefs, dsRefs);
    }

    private List<WbOfflineFlowParameterRef> collectParameterRefs(Long groupId,
                                                                 String branch,
                                                                 String normalizedFlowPath,
                                                                 Path repoPath,
                                                                 @Nullable Long flowIndexId) {
        if (ctx.getParameterRefMapper() == null) {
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
        List<WbOfflineFlowParameterRef> refs = new ArrayList<>();
        try {
            String json = Files.readString(paramFile, StandardCharsets.UTF_8);
            FlowParameterSnapshot snapshot = FlowParameterSnapshotCodec.read(ctx.getObjectMapper(), json);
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
        if (ctx.getDatasourceRefMapper() == null || yamlContent == null || yamlContent.isBlank()) {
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

    private WbOfflineFlowParameterRef buildParameterRef(@Nullable Long flowIndexId,
                                                        Long flowGroupId,
                                                        String flowPath,
                                                        String branch,
                                                        String scope,
                                                        @Nullable Long sourceGroupId,
                                                        String code,
                                                        int boundVersion) {
        WbOfflineFlowParameterRef ref = new WbOfflineFlowParameterRef();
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
        if (ctx.getFolderMapper() == null || folderPath == null || folderPath.isBlank()) {
            return;
        }
        String normalized = OfflineFlowIndexService.normalizeFolderPath(folderPath);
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
                                                                   String newExact,
                                                                   String oldPrefix,
                                                                   String newPrefix) {
        var folderMapper = ctx.getFolderMapper();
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
        rootMoved.setParentDir(OfflineFlowIndexService.extractFolderParentDir(newExact));
        rootMoved.setName(OfflineFlowIndexService.extractFolderName(newExact));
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
                copy.setParentDir(OfflineFlowIndexService.extractFolderParentDir(nextFolderPath));
                copy.setName(OfflineFlowIndexService.extractFolderName(nextFolderPath));
                moved.add(copy);
            }
        }
        return moved;
    }

    void insertFolderEntitiesInBatches(List<WbOfflineFolderIndex> folders) {
        var folderMapper = ctx.getFolderMapper();
        if (folderMapper == null || folders.isEmpty()) {
            return;
        }
        for (int start = 0; start < folders.size(); start += OfflineFlowIndexContext.INDEX_BATCH_SIZE) {
            List<WbOfflineFolderIndex> slice = folders.subList(
                    start, Math.min(start + OfflineFlowIndexContext.INDEX_BATCH_SIZE, folders.size()));
            folderMapper.insertBatchIgnore(slice);
        }
    }

    private OfflineFlowIndexContext.ParsedFlowProjection parseForProjection(@Nullable String yamlContent) {
        if (yamlContent == null) {
            return OfflineFlowIndexContext.ParsedFlowProjection.invalid();
        }
        try {
            OfflineFlowYamlSupport.FlowIndexMetadata meta = ctx.yamlSupport.parseIndexMetadata(yamlContent);
            return new OfflineFlowIndexContext.ParsedFlowProjection(
                    OfflineFlowIndexContext.PARSE_STATUS_OK,
                    meta.flowId(),
                    meta.ownerUserId(),
                    meta.schedule(),
                    meta.crossGroupDependency(),
                    meta.failurePolicy(),
                    meta.dependencies()
            );
        } catch (RuntimeException ex) {
            return OfflineFlowIndexContext.ParsedFlowProjection.invalid();
        }
    }
}
