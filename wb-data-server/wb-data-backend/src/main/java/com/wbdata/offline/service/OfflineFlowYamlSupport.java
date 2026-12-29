package com.wbdata.offline.service;

import com.wbdata.datasource.entity.DataSource;
import com.wbdata.offline.config.OfflineShellProperties;
import com.wbdata.offline.config.OfflineTransferProperties;
import org.springframework.lang.Nullable;
import com.wbdata.offline.enums.OfflineCrossGroupDependency;
import com.wbdata.offline.enums.OfflineFailurePolicy;
import com.wbdata.offline.enums.OfflineSchedulePeriod;
import com.wbdata.offline.parameter.service.ExecutionParameterSnapshotRegistry;
import com.wbdata.offline.schedule.dto.OfflineFlowDependencyRef;
import com.wbdata.offline.schedule.dto.OfflineFlowDependencySettings;
import com.wbdata.offline.schedule.dto.OfflineFlowSchedule;
import com.wbdata.offline.yaml.KestraFlowModel;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Flow YAML 操作的统一入口：组合调度、依赖闸门、图编译、debug 执行流编译四个协作类，
 * 基于强类型 {@link KestraFlowModel} IR 实现「单次解析 → 内存编排 → 单次序列化」，
 * 并持有「调度/依赖/图变更 → 闸门统一重生成」的链式收尾不变量。
 */
final class OfflineFlowYamlSupport {

    static final String OWNER_LABEL_KEY = "wbdataOwnerUserId";

    private final FlowYamlCodec yaml;
    private final OfflineFlowScheduleYaml scheduleYaml;
    private final OfflineFlowDependencyYaml dependencyYaml;
    private final OfflineFlowGraphYaml graphYaml;
    private final OfflineFlowDebugYaml debugYaml;

    OfflineFlowYamlSupport() {
        this(new OfflineNodeTaskCompiler());
    }

    OfflineFlowYamlSupport(OfflineTransferProperties transferProperties) {
        this(new OfflineNodeTaskCompiler(transferProperties));
    }

    OfflineFlowYamlSupport(OfflineTransferProperties transferProperties,
                           @Nullable OfflineShellProperties shellProperties) {
        this(new OfflineNodeTaskCompiler(transferProperties, shellProperties));
    }

    private OfflineFlowYamlSupport(OfflineNodeTaskCompiler nodeTaskCompiler) {
        this.yaml = new FlowYamlCodec();
        this.scheduleYaml = new OfflineFlowScheduleYaml(yaml);
        this.dependencyYaml = new OfflineFlowDependencyYaml(yaml, scheduleYaml);
        this.graphYaml = new OfflineFlowGraphYaml(yaml, dependencyYaml, nodeTaskCompiler);
        this.debugYaml = new OfflineFlowDebugYaml(yaml, dependencyYaml);
    }

    String buildEmptyFlowYaml(String flowId, String namespace) {
        return yaml.dump(KestraFlowModel.empty(flowId, namespace));
    }

    FlowIdentity parseIdentity(String source) {
        KestraFlowModel flow = yaml.parse(source);
        return new FlowIdentity(flow.requireNamespace(), flow.requireId());
    }

    FlowIndexMetadata parseIndexMetadata(String source) {
        KestraFlowModel flow = yaml.parse(source);
        String flowId = flow.requireId();
        Long ownerUserId = parsePositiveLong(flow.getLabel(OWNER_LABEL_KEY));
        ScheduleData schedule = scheduleYaml.readSchedule(flow);
        List<OfflineFlowDependencyRef> dependencies = dependencyYaml.readDependencies(flow);
        OfflineFailurePolicy failurePolicy = dependencyYaml.readFailurePolicy(flow);
        OfflineCrossGroupDependency crossGroupDependency = dependencyYaml.readCrossGroupDependency(flow);
        return new FlowIndexMetadata(flowId, ownerUserId, schedule, dependencies, failurePolicy, crossGroupDependency);
    }

    OfflineFlowInspector.InspectedFlow inspectFlow(String source) {
        KestraFlowModel flow = yaml.parse(source);
        ScheduleData schedule = scheduleYaml.readSchedule(flow);
        return new OfflineFlowInspector.InspectedFlow(
                flow.requireId(),
                schedule == null ? null : new OfflineFlowInspector.InspectedSchedule(
                        schedule.cron(),
                        schedule.timezone(),
                        schedule.enabled(),
                        schedule.period(),
                        schedule.retryEnabled(),
                        schedule.retryCount(),
                        schedule.retryIntervalMinutes()),
                dependencyYaml.readDependencies(flow),
                dependencyYaml.readFailurePolicy(flow)
        );
    }

    ParsedSnapshot parseSnapshot(String source) {
        KestraFlowModel flow = yaml.parse(source);
        return new ParsedSnapshot(
                graphYaml.parseDocument(flow),
                graphYaml.parseGraph(flow),
                scheduleYaml.readSchedule(flow)
        );
    }

    Long readOwnerUserId(String source) {
        if (source == null || source.isBlank()) {
            return null;
        }
        return parsePositiveLong(readLabel(source, OWNER_LABEL_KEY));
    }

    String applyOwnerUserIdLabel(String source, Long ownerUserId) {
        KestraFlowModel flow = yaml.parse(source);
        flow.setLabel(OWNER_LABEL_KEY, ownerUserId == null || ownerUserId <= 0 ? null : String.valueOf(ownerUserId));
        return yaml.dump(flow);
    }

    private static Long parsePositiveLong(String rawValue) {
        if (rawValue == null || rawValue.isBlank()) {
            return null;
        }
        try {
            long parsed = Long.parseLong(rawValue.trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    String readLabel(String source, String key) {
        return yaml.parse(source).getLabel(key);
    }

    String buildDebugFlow(String source,
                          String debugNamespace,
                          String flowPath,
                          Long groupId,
                          Long requestedBy,
                          String branch,
                          String sourceRevision,
                          String mode,
                          List<String> selectedTaskIds) {
        return debugYaml.buildDebugFlow(source, debugNamespace, flowPath, groupId, requestedBy, branch,
                sourceRevision, mode, selectedTaskIds);
    }

    String buildDebugFlow(String source,
                          String debugNamespace,
                          String flowPath,
                          Long groupId,
                          Long requestedBy,
                          String branch,
                          String sourceRevision,
                          String mode,
                          List<String> selectedTaskIds,
                          Set<String> parameterOverrideKeys) {
        return debugYaml.buildDebugFlow(source, debugNamespace, flowPath, groupId, requestedBy, branch,
                sourceRevision, mode, selectedTaskIds, parameterOverrideKeys);
    }

    String buildDebugFlow(String source,
                          String debugNamespace,
                          String flowPath,
                          Long groupId,
                          Long requestedBy,
                          String branch,
                          String sourceRevision,
                          String mode,
                          List<String> selectedTaskIds,
                          Set<String> parameterOverrideKeys,
                          String envCode) {
        return debugYaml.buildDebugFlow(source, debugNamespace, flowPath, groupId, requestedBy, branch,
                sourceRevision, mode, selectedTaskIds, parameterOverrideKeys, envCode);
    }

    String applyParameterSnapshotId(String source, String snapshotId) {
        KestraFlowModel flow = yaml.parse(source);
        flow.setLabel(ExecutionParameterSnapshotRegistry.LABEL_KEY, snapshotId);
        return yaml.dump(flow);
    }

    String applyRuntimeTimezoneLabel(String source, String runtimeTimezone) {
        if (runtimeTimezone == null || runtimeTimezone.isBlank()) {
            return source;
        }
        KestraFlowModel flow = yaml.parse(source);
        flow.setLabel("wbdataRuntimeTimezone", runtimeTimezone.trim());
        return yaml.dump(flow);
    }

    String sha256Hex(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("计算内容哈希失败", ex);
        }
    }

    ScheduleData readSchedule(String source) {
        return scheduleYaml.readSchedule(source);
    }

    String updateSchedule(String source, String cron, String timezone, OfflineSchedulePeriod period) {
        return updateSchedule(source, cron, timezone, period, null, null, null);
    }

    String updateSchedule(String source,
                          String cron,
                          String timezone,
                          OfflineSchedulePeriod period,
                          Boolean retryEnabled,
                          Integer retryCount,
                          Integer retryIntervalMinutes) {
        KestraFlowModel flow = yaml.parse(source);
        scheduleYaml.updateSchedule(flow, cron, timezone, period, retryEnabled, retryCount, retryIntervalMinutes);
        dependencyYaml.applyDependencyGate(flow);
        return yaml.dump(flow);
    }

    String updateScheduleStatus(String source, boolean enabled) {
        return scheduleYaml.updateScheduleStatus(source, enabled);
    }

    /** 调度变更后闸门统一重生成，保持「调度 → 闸门」链式不变量。 */
    String applySchedule(String source, OfflineFlowSchedule schedule) {
        if (schedule == null) {
            return source;
        }
        KestraFlowModel flow = yaml.parse(source);
        scheduleYaml.applySchedule(flow, schedule);
        dependencyYaml.applyDependencyGate(flow);
        return yaml.dump(flow);
    }

    OfflineFlowDependencySettings readDependencyConfig(String source) {
        return dependencyYaml.readDependencyConfig(source);
    }

    List<OfflineFlowDependencyRef> readDependencies(String source) {
        return dependencyYaml.readDependencies(source);
    }

    OfflineFailurePolicy readFailurePolicy(String source) {
        return dependencyYaml.readFailurePolicy(source);
    }

    OfflineCrossGroupDependency readCrossGroupDependency(String source) {
        return dependencyYaml.readCrossGroupDependency(source);
    }

    String applyDependencyConfig(String source,
                                 List<OfflineFlowDependencyRef> dependencies,
                                 OfflineFailurePolicy failurePolicy,
                                 OfflineCrossGroupDependency crossGroupDependency) {
        return dependencyYaml.applyDependencyConfig(source, dependencies, failurePolicy, crossGroupDependency);
    }

    String applyDependencyGate(String source) {
        return dependencyYaml.applyDependencyGate(source);
    }

    List<String> collectNamespaceFiles(String source) {
        return graphYaml.collectNamespaceFiles(source);
    }

    FlowDocument parseDocument(String source) {
        return graphYaml.parseDocument(source);
    }

    FlowGraph parseGraph(String source) {
        return graphYaml.parseGraph(source);
    }

    OfflineFlowInspector.InspectedGraph inspectGraph(String source) {
        return graphYaml.inspectGraph(source);
    }

    String compileGraph(String existingSource,
                        List<OfflineFlowNode> nodes,
                        List<FlowEdge> edges,
                        Map<Long, DataSource> dataSourceMap) {
        return graphYaml.compileGraph(existingSource, nodes, edges, dataSourceMap);
    }

    String compileGraph(String existingSource,
                        List<OfflineFlowNode> nodes,
                        List<FlowEdge> edges,
                        Map<Long, DataSource> dataSourceMap,
                        FlowParameterCompiler.Compilation parameterCompilation) {
        return graphYaml.compileGraph(existingSource, nodes, edges, dataSourceMap, parameterCompilation);
    }

    String unbindSqlDataSources(String source, Set<String> taskIds) {
        return graphYaml.unbindSqlDataSources(source, taskIds);
    }

    record ParsedSnapshot(
            FlowDocument document,
            FlowGraph graph,
            ScheduleData scheduleData
    ) {
    }

    record FlowIdentity(String namespace, String flowId) {
    }

    record FlowIndexMetadata(
            String flowId,
            Long ownerUserId,
            ScheduleData schedule,
            List<OfflineFlowDependencyRef> dependencies,
            OfflineFailurePolicy failurePolicy,
            OfflineCrossGroupDependency crossGroupDependency
    ) {
        FlowIndexMetadata(
                String flowId,
                ScheduleData schedule,
                List<OfflineFlowDependencyRef> dependencies,
                OfflineFailurePolicy failurePolicy,
                OfflineCrossGroupDependency crossGroupDependency
        ) {
            this(flowId, null, schedule, dependencies, failurePolicy, crossGroupDependency);
        }
    }

    record FlowDocument(
            String flowId,
            String namespace,
            List<FlowStage> stages
    ) {
    }

    record FlowStage(
            String stageId,
            boolean parallel,
            List<OfflineFlowNode> nodes
    ) {
    }

    record FlowEdge(
            String source,
            String target
    ) {
    }

    record FlowGraph(
            String flowId,
            String namespace,
            List<OfflineFlowNode> nodes,
            List<FlowEdge> edges
    ) {
    }

    record ScheduleData(
            String triggerId,
            String cron,
            String timezone,
            boolean enabled,
            OfflineSchedulePeriod period,
            boolean retryEnabled,
            Integer retryCount,
            Integer retryIntervalMinutes
    ) {
        ScheduleData(
                String triggerId,
                String cron,
                String timezone,
                boolean enabled,
                OfflineSchedulePeriod period
        ) {
            this(triggerId, cron, timezone, enabled, period, false, null, null);
        }
    }
}
