package com.wbdata.offline.parameter.service;

import com.wbdata.offline.parameter.dto.FlowParameterBindingItemResponse;
import com.wbdata.offline.parameter.dto.FlowParameterBindingRequest;
import com.wbdata.offline.parameter.dto.FlowParameterBindingResponse;
import com.wbdata.offline.parameter.dto.FlowParameterDefinitionSnapshot;
import com.wbdata.offline.parameter.dto.FlowParameterGroupBindingSnapshot;
import com.wbdata.offline.parameter.dto.FlowParameterSnapshot;
import com.wbdata.parameter.dto.ParameterDefinitionResponse;
import com.wbdata.parameter.dto.ParameterGroupResponse;
import com.wbdata.parameter.entity.WbParameterGroup;
import com.wbdata.parameter.service.ParameterGroupService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Component
public class FlowParameterBindingAssembler {

    public static final int CURRENT_SCHEMA_VERSION = 3;

    public record ParameterSnapshotUpdate(boolean requested, FlowParameterSnapshot snapshot) {
    }

    private final ParameterGroupService parameterGroupService;
    private final FlowParameterSnapshotStore parameterSnapshotStore;

    public FlowParameterBindingAssembler(ParameterGroupService parameterGroupService,
                                         FlowParameterSnapshotStore parameterSnapshotStore) {
        this.parameterGroupService = parameterGroupService;
        this.parameterSnapshotStore = parameterSnapshotStore;
    }

    public ParameterSnapshotUpdate prepareParameterSnapshotUpdate(Long groupId,
                                                                  FlowParameterBindingRequest singleBinding,
                                                                  List<FlowParameterBindingRequest> multipleBindings,
                                                                  String runtimeTimezone) {
        List<FlowParameterBindingRequest> bindings;
        if (multipleBindings != null) {
            bindings = multipleBindings;
        } else if (singleBinding != null) {
            bindings = List.of(singleBinding);
        } else {
            return new ParameterSnapshotUpdate(false, null);
        }

        if (bindings.isEmpty() || (bindings.size() == 1 && bindings.get(0).parameterGroupId() == null)) {
            FlowParameterBindingRequest first = bindings.isEmpty() ? null : bindings.get(0);
            if (first != null && first.expectedVersion() != null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "解除参数组绑定时不能提供 expectedVersion");
            }
            return new ParameterSnapshotUpdate(true, null);
        }

        List<FlowParameterGroupBindingSnapshot> groupSnapshots = new ArrayList<>();
        Map<String, FlowParameterDefinitionSnapshot> mergedDefinitions = new LinkedHashMap<>();

        for (FlowParameterBindingRequest binding : bindings) {
            if (binding.parameterGroupId() == null) {
                continue;
            }
            if (binding.expectedVersion() == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "绑定参数组时必须提供 expectedVersion");
            }

            ParameterGroupResponse group = parameterGroupService.getAccessible(groupId, binding.parameterGroupId());
            if ("ARCHIVED".equals(group.status())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "已归档的参数组不能绑定到任务");
            }
            if (!group.version().equals(binding.expectedVersion())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "参数组版本已变化，请刷新后重试");
            }

            List<FlowParameterDefinitionSnapshot> groupDefs = group.definitions().stream()
                    .map(this::toSnapshotDefinition)
                    .toList();

            groupSnapshots.add(new FlowParameterGroupBindingSnapshot(
                    group.scope(),
                    group.sourceGroupId(),
                    group.sourceGroupName(),
                    group.code(),
                    group.version(),
                    groupDefs
            ));

            for (FlowParameterDefinitionSnapshot def : groupDefs) {
                mergedDefinitions.putIfAbsent(def.key(), def);
            }
        }

        if (groupSnapshots.isEmpty()) {
            return new ParameterSnapshotUpdate(true, null);
        }

        FlowParameterGroupBindingSnapshot firstGroup = groupSnapshots.get(0);
        FlowParameterSnapshot snapshot = new FlowParameterSnapshot(
                CURRENT_SCHEMA_VERSION,
                runtimeTimezone,
                firstGroup.groupCode(),
                firstGroup.groupVersion(),
                new ArrayList<>(mergedDefinitions.values()),
                groupSnapshots
        );
        return new ParameterSnapshotUpdate(true, snapshot);
    }

    public ParameterSnapshotUpdate normalizeParameterSnapshotForSave(ParameterSnapshotUpdate requestedUpdate,
                                                                     FlowParameterSnapshot effectiveSnapshot,
                                                                     String runtimeTimezone) {
        if (effectiveSnapshot == null) {
            return requestedUpdate;
        }
        if ((effectiveSnapshot.schemaVersion() == 2 || effectiveSnapshot.schemaVersion() == CURRENT_SCHEMA_VERSION)
                && runtimeTimezone.equals(effectiveSnapshot.runtimeTimezone())) {
            return requestedUpdate;
        }
        int nextVersion = effectiveSnapshot.schemaVersion() >= CURRENT_SCHEMA_VERSION
                ? effectiveSnapshot.schemaVersion()
                : CURRENT_SCHEMA_VERSION;
        return new ParameterSnapshotUpdate(true, new FlowParameterSnapshot(
                nextVersion,
                runtimeTimezone,
                effectiveSnapshot.groupCode(),
                effectiveSnapshot.groupVersion(),
                effectiveSnapshot.definitions(),
                effectiveSnapshot.groups()
        ));
    }

    public void applyParameterSnapshotUpdate(Path repoPath,
                                             String flowPath,
                                             ParameterSnapshotUpdate update) throws IOException {
        if (!update.requested()) {
            return;
        }
        if (update.snapshot() == null) {
            parameterSnapshotStore.delete(repoPath, flowPath);
        } else {
            parameterSnapshotStore.write(repoPath, flowPath, update.snapshot());
        }
    }

    public FlowParameterSnapshot resolveEffectiveParameterSnapshot(Path repoPath,
                                                                   String flowPath,
                                                                   ParameterSnapshotUpdate update) throws IOException {
        if (update.requested()) {
            return update.snapshot();
        }
        return parameterSnapshotStore.read(repoPath, flowPath)
                .map(FlowParameterSnapshotStore.SnapshotFile::snapshot)
                .orElse(null);
    }

    public FlowParameterBindingResponse resolveParameterBinding(Long groupId, FlowParameterSnapshot snapshot) {
        if (snapshot == null) {
            return null;
        }

        if (snapshot.groups() != null && !snapshot.groups().isEmpty()) {
            List<FlowParameterBindingItemResponse> itemResponses = new ArrayList<>();
            Map<String, FlowParameterDefinitionSnapshot> mergedDefs = new LinkedHashMap<>();
            boolean anyOutdated = false;
            boolean anyArchived = false;
            boolean anyRevoked = false;
            boolean anyMissing = false;

            for (FlowParameterGroupBindingSnapshot groupSnapshot : snapshot.groups()) {
                FlowParameterBindingItemResponse item = resolveSingleBindingItem(
                        groupId,
                        groupSnapshot.scope(),
                        groupSnapshot.sourceGroupId(),
                        groupSnapshot.sourceGroupName(),
                        groupSnapshot.groupCode(),
                        groupSnapshot.groupVersion(),
                        groupSnapshot.definitions()
                );
                itemResponses.add(item);
                switch (item.status()) {
                    case "MISSING" -> anyMissing = true;
                    case "REVOKED" -> anyRevoked = true;
                    case "ARCHIVED" -> anyArchived = true;
                    case "OUTDATED" -> anyOutdated = true;
                    default -> {
                    }
                }

                if (groupSnapshot.definitions() != null) {
                    for (FlowParameterDefinitionSnapshot def : groupSnapshot.definitions()) {
                        mergedDefs.putIfAbsent(def.key(), def);
                    }
                }
            }

            FlowParameterBindingItemResponse firstItem = itemResponses.get(0);
            String compositeStatus = anyMissing
                    ? "MISSING"
                    : anyRevoked
                        ? "REVOKED"
                        : anyArchived
                            ? "ARCHIVED"
                            : anyOutdated ? "OUTDATED" : "CURRENT";

            return new FlowParameterBindingResponse(
                    firstItem.parameterGroupId(),
                    firstItem.code(),
                    firstItem.name(),
                    firstItem.boundVersion(),
                    firstItem.currentVersion(),
                    compositeStatus,
                    new ArrayList<>(mergedDefs.values()),
                    itemResponses
            );
        }

        FlowParameterBindingItemResponse item = resolveSingleBindingItem(
                groupId,
                ParameterGroupService.SCOPE_GROUP,
                groupId,
                null,
                snapshot.groupCode(),
                snapshot.groupVersion(),
                snapshot.definitions()
        );
        return new FlowParameterBindingResponse(
                item.parameterGroupId(),
                item.code(),
                item.name(),
                item.boundVersion(),
                item.currentVersion(),
                item.status(),
                snapshot.definitions(),
                List.of(item)
        );
    }

    private FlowParameterBindingItemResponse resolveSingleBindingItem(
            Long viewerGroupId,
            String rawScope,
            Long rawSourceGroupId,
            String snapshotSourceGroupName,
            String groupCode,
            int boundVersion,
            List<FlowParameterDefinitionSnapshot> definitions) {
        String scope = rawScope == null || rawScope.isBlank() ? ParameterGroupService.SCOPE_GROUP : rawScope;
        if (ParameterGroupService.SCOPE_GLOBAL.equals(scope)) {
            Optional<ParameterGroupResponse> current = parameterGroupService.findGlobalByCode(groupCode);
            if (current.isEmpty()) {
                return new FlowParameterBindingItemResponse(
                        null, ParameterGroupService.SCOPE_GLOBAL, null,
                        snapshotSourceGroupName != null ? snapshotSourceGroupName : "系统公共",
                        groupCode, null, boundVersion, null, "MISSING", definitions);
            }
            ParameterGroupResponse group = current.get();
            String status = resolveStatus(group, boundVersion);
            return new FlowParameterBindingItemResponse(
                    group.id(), ParameterGroupService.SCOPE_GLOBAL, null, "系统公共",
                    groupCode, group.name(), boundVersion, group.version(), status, definitions);
        }

        Long sourceGroupId = rawSourceGroupId != null ? rawSourceGroupId : viewerGroupId;
        if (Objects.equals(sourceGroupId, viewerGroupId)) {
            Optional<ParameterGroupResponse> current = parameterGroupService.findByCode(viewerGroupId, groupCode);
            if (current.isEmpty()) {
                return new FlowParameterBindingItemResponse(
                        null, ParameterGroupService.SCOPE_GROUP, viewerGroupId, snapshotSourceGroupName,
                        groupCode, null, boundVersion, null, "MISSING", definitions);
            }
            ParameterGroupResponse group = current.get();
            String status = resolveStatus(group, boundVersion);
            return new FlowParameterBindingItemResponse(
                    group.id(), ParameterGroupService.SCOPE_GROUP, group.sourceGroupId(), group.sourceGroupName(),
                    groupCode, group.name(), boundVersion, group.version(), status, definitions);
        }

        Optional<WbParameterGroup> entityOpt = parameterGroupService.findEntityByScopeAndCode(
                ParameterGroupService.SCOPE_GROUP, sourceGroupId, groupCode);
        if (entityOpt.isEmpty()) {
            return new FlowParameterBindingItemResponse(
                    null, ParameterGroupService.SCOPE_GROUP, sourceGroupId, snapshotSourceGroupName,
                    groupCode, null, boundVersion, null, "MISSING", definitions);
        }
        WbParameterGroup entity = entityOpt.get();
        if (!parameterGroupService.isAccessibleByGroup(viewerGroupId, entity)) {
            return new FlowParameterBindingItemResponse(
                    null, ParameterGroupService.SCOPE_GROUP, sourceGroupId, snapshotSourceGroupName,
                    groupCode, entity.getName(), boundVersion, null, "REVOKED", definitions);
        }
        ParameterGroupResponse group = parameterGroupService.getAccessible(viewerGroupId, entity.getId());
        String status = resolveStatus(group, boundVersion);
        return new FlowParameterBindingItemResponse(
                group.id(), ParameterGroupService.SCOPE_GROUP, group.sourceGroupId(), group.sourceGroupName(),
                groupCode, group.name(), boundVersion, group.version(), status, definitions);
    }

    private String resolveStatus(ParameterGroupResponse group, int boundVersion) {
        if ("ARCHIVED".equals(group.status())) {
            return "ARCHIVED";
        }
        return group.version().equals(boundVersion) ? "CURRENT" : "OUTDATED";
    }

    private FlowParameterDefinitionSnapshot toSnapshotDefinition(ParameterDefinitionResponse definition) {
        return new FlowParameterDefinitionSnapshot(
                definition.key(),
                definition.valueSource(),
                definition.constantValue(),
                definition.envValues() == null || definition.envValues().isEmpty()
                        ? null
                        : definition.envValues(),
                definition.format(),
                definition.offsetDays(),
                definition.description(),
                definition.sortOrder(),
                definition.timeBasis()
        );
    }
}
