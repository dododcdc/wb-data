package com.wbdata.offline.parameter.service;

import com.wbdata.group.entity.WbProjectGroup;
import com.wbdata.group.mapper.WbProjectGroupMapper;
import com.wbdata.offline.entity.WbOfflineFlowParameterRef;
import com.wbdata.offline.mapper.WbOfflineFlowParameterRefMapper;
import com.wbdata.offline.service.OfflineFlowIndexService;
import com.wbdata.parameter.dto.ParameterGroupReferencesResponse;
import com.wbdata.parameter.dto.ParameterGroupReferencesResponse.GroupReferenceSummary;
import com.wbdata.parameter.service.ParameterGroupReferencePort;
import com.wbdata.parameter.service.ParameterGroupService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class FlowParameterReferenceService implements ParameterGroupReferencePort {
    private static final int SAMPLE_LIMIT = 5;

    private final WbOfflineFlowParameterRefMapper parameterRefMapper;
    private final OfflineFlowIndexService offlineFlowIndexService;
    private final WbProjectGroupMapper projectGroupMapper;

    @Autowired
    public FlowParameterReferenceService(WbOfflineFlowParameterRefMapper parameterRefMapper,
                                         OfflineFlowIndexService offlineFlowIndexService,
                                         WbProjectGroupMapper projectGroupMapper) {
        this.parameterRefMapper = Objects.requireNonNull(parameterRefMapper, "parameterRefMapper");
        this.offlineFlowIndexService = Objects.requireNonNull(offlineFlowIndexService, "offlineFlowIndexService");
        this.projectGroupMapper = Objects.requireNonNull(projectGroupMapper, "projectGroupMapper");
    }

    @Override
    public ParameterGroupReferencesResponse findReferences(Long groupId, String parameterGroupCode) {
        return findReferences(ParameterGroupService.SCOPE_GROUP, groupId, parameterGroupCode);
    }

    @Override
    public ParameterGroupReferencesResponse findReferences(String scope,
                                                           @Nullable Long sourceGroupId,
                                                           String parameterGroupCode) {
        String effectiveScope = scope == null || scope.isBlank()
                ? ParameterGroupService.SCOPE_GROUP
                : scope;
        offlineFlowIndexService.ensureGlobalIndexReady();
        Long effectiveSourceGroupId = ParameterGroupService.SCOPE_GLOBAL.equals(effectiveScope)
                ? null
                : sourceGroupId;
        List<WbOfflineFlowParameterRef> rows = parameterRefMapper.findByTarget(
                effectiveScope, effectiveSourceGroupId, parameterGroupCode);
        return buildIndexedResponse(rows);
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
        if (groupIds.isEmpty()) {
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
}
