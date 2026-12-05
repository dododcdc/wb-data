package com.wbdata.offline.parameter.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.group.entity.WbProjectGroup;
import com.wbdata.group.mapper.WbProjectGroupMapper;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.entity.WbOfflineFlowParameterRef;
import com.wbdata.offline.mapper.WbOfflineFlowParameterRefMapper;
import com.wbdata.offline.repo.service.RepoLockManager;
import com.wbdata.offline.service.OfflineFlowIndexService;
import com.wbdata.parameter.dto.ParameterGroupReferencesResponse;
import com.wbdata.parameter.dto.ParameterGroupReferencesResponse.GroupReferenceSummary;
import com.wbdata.parameter.service.ParameterGroupReferencePort;
import com.wbdata.parameter.service.ParameterGroupService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class FlowParameterReferenceService implements ParameterGroupReferencePort {
    private static final String FLOWS_DIR_NAME = "_flows";
    private static final String SNAPSHOT_FILE_NAME = ".parameters.json";
    private static final int SAMPLE_LIMIT = 5;

    private final OfflineProperties offlineProperties;
    private final ObjectMapper objectMapper;
    private final RepoLockManager repoLockManager;
    @Nullable
    private WbOfflineFlowParameterRefMapper parameterRefMapper;
    @Nullable
    private OfflineFlowIndexService offlineFlowIndexService;
    @Nullable
    private WbProjectGroupMapper projectGroupMapper;

    @Autowired
    public FlowParameterReferenceService(OfflineProperties offlineProperties,
                                         ObjectMapper objectMapper,
                                         RepoLockManager repoLockManager) {
        this.offlineProperties = offlineProperties;
        this.objectMapper = objectMapper;
        this.repoLockManager = repoLockManager;
    }

    FlowParameterReferenceService(OfflineProperties offlineProperties, ObjectMapper objectMapper) {
        this(offlineProperties, objectMapper, new RepoLockManager());
    }

    @Autowired(required = false)
    public void setParameterRefMapper(@Nullable WbOfflineFlowParameterRefMapper parameterRefMapper) {
        this.parameterRefMapper = parameterRefMapper;
    }

    @Autowired(required = false)
    public void setOfflineFlowIndexService(@Nullable OfflineFlowIndexService offlineFlowIndexService) {
        this.offlineFlowIndexService = offlineFlowIndexService;
    }

    @Autowired(required = false)
    public void setProjectGroupMapper(@Nullable WbProjectGroupMapper projectGroupMapper) {
        this.projectGroupMapper = projectGroupMapper;
    }

    @Override
    public ParameterGroupReferencesResponse findReferences(Long groupId, String parameterGroupCode) {
        return findReferences(ParameterGroupService.SCOPE_GROUP, groupId, parameterGroupCode);
    }

    @Override
    public ParameterGroupReferencesResponse findReferences(String scope,
                                                           Long sourceGroupId,
                                                           String parameterGroupCode) {
        String effectiveScope = scope == null || scope.isBlank()
                ? ParameterGroupService.SCOPE_GROUP
                : scope;
        if (parameterRefMapper != null && (offlineFlowIndexService == null || offlineFlowIndexService.isEnabled())) {
            if (offlineFlowIndexService != null) {
                offlineFlowIndexService.ensureGlobalIndexReady();
            }
            Long effectiveSourceGroupId = ParameterGroupService.SCOPE_GLOBAL.equals(effectiveScope)
                    ? null
                    : sourceGroupId;
            List<WbOfflineFlowParameterRef> rows = parameterRefMapper.findByTarget(
                    effectiveScope, effectiveSourceGroupId, parameterGroupCode);
            return buildIndexedResponse(rows);
        }
        if (sourceGroupId == null) {
            return new ParameterGroupReferencesResponse(0, List.of(), List.of());
        }
        References refs = scan(sourceGroupId, parameterGroupCode);
        return new ParameterGroupReferencesResponse(refs.totalCount(), refs.sampleFlows(), List.of());
    }

    private ParameterGroupReferencesResponse buildIndexedResponse(List<WbOfflineFlowParameterRef> rows) {
        if (rows == null || rows.isEmpty()) {
            return new ParameterGroupReferencesResponse(0, List.of(), List.of());
        }
        Map<Long, Set<String>> pathsByGroup = new LinkedHashMap<>();
        Set<String> allDistinctFlows = new LinkedHashSet<>();
        for (WbOfflineFlowParameterRef row : rows) {
            if (row == null || row.getFlowGroupId() == null || row.getFlowPath() == null) {
                continue;
            }
            String flowDir = toFlowDir(row.getFlowPath());
            pathsByGroup.computeIfAbsent(row.getFlowGroupId(), ignored -> new LinkedHashSet<>()).add(flowDir);
            allDistinctFlows.add(flowDir);
        }
        if (pathsByGroup.isEmpty()) {
            return new ParameterGroupReferencesResponse(0, List.of(), List.of());
        }

        Map<Long, String> groupNames = resolveGroupNames(pathsByGroup.keySet());
        int totalCount = 0;
        List<GroupReferenceSummary> breakdown = new ArrayList<>();
        for (Map.Entry<Long, Set<String>> entry : pathsByGroup.entrySet()) {
            Long gid = entry.getKey();
            List<String> sortedFlows = entry.getValue().stream().sorted().toList();
            totalCount += sortedFlows.size();
            breakdown.add(new GroupReferenceSummary(
                    gid,
                    groupNames.getOrDefault(gid, "项目组 #" + gid),
                    sortedFlows.size(),
                    sortedFlows.stream().limit(SAMPLE_LIMIT).toList()
            ));
        }

        List<String> sampleFlows = allDistinctFlows.stream().sorted().limit(SAMPLE_LIMIT).toList();
        return new ParameterGroupReferencesResponse(totalCount, sampleFlows, breakdown);
    }

    private Map<Long, String> resolveGroupNames(Set<Long> groupIds) {
        if (projectGroupMapper == null || groupIds.isEmpty()) {
            return Map.of();
        }
        return projectGroupMapper.selectBatchIds(groupIds).stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(WbProjectGroup::getId, WbProjectGroup::getName));
    }

    private String toFlowDir(String flowPath) {
        String normalized = flowPath.replace('\\', '/');
        if (normalized.endsWith("/flow.yaml")) {
            return normalized.substring(0, normalized.length() - "/flow.yaml".length());
        }
        return normalized;
    }

    public References scan(Long groupId, String groupCode) {
        return repoLockManager.withBranchReadLock(groupId, () -> scanUnlocked(groupId, groupCode));
    }

    private References scanUnlocked(Long groupId, String groupCode) {
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        Path flowsDir = repoPath.resolve(FLOWS_DIR_NAME);
        if (!Files.isDirectory(flowsDir)) {
            return new References(0, List.of());
        }
        List<String> flows = new ArrayList<>();
        try {
            Files.walkFileTree(flowsDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(flowsDir) && dir.getFileName().toString().startsWith(".")) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (SNAPSHOT_FILE_NAME.equals(file.getFileName().toString())
                            && referencesGroup(file, groupCode)) {
                        flows.add(repoPath.relativize(file.getParent()).toString().replace('\\', '/'));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "参数组引用统计失败", ex);
        }
        Collections.sort(flows);
        return new References(flows.size(), flows.stream().limit(SAMPLE_LIMIT).toList());
    }

    private boolean referencesGroup(Path snapshotFile, String groupCode) {
        try {
            JsonNode root = objectMapper.readTree(snapshotFile.toFile());
            if (groupCode.equals(root.path("groupCode").asText(null))) {
                return true;
            }
            JsonNode groups = root.path("groups");
            if (groups.isArray()) {
                for (JsonNode group : groups) {
                    if (groupCode.equals(group.path("groupCode").asText(null))) {
                        return true;
                    }
                }
            }
            return false;
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    public record References(int totalCount, List<String> sampleFlows) {
    }
}
