package com.wbdata.offline.service;

import com.wbdata.offline.yaml.KestraDagTask;
import com.wbdata.offline.yaml.KestraDagTaskEntry;
import com.wbdata.offline.yaml.KestraFlowModel;
import com.wbdata.offline.yaml.KestraStandardTask;
import com.wbdata.offline.yaml.KestraTaskModel;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * debug 执行流编译：在强类型 {@link KestraFlowModel} 上改写命名空间、写 debug labels、
 * 剥除依赖闸门与触发器，SELECTED 模式下未选中的节点置 disabled 并裁剪指向它们的 dependsOn。
 */
final class OfflineFlowDebugYaml {

    private final FlowYamlCodec yaml;
    private final OfflineFlowDependencyYaml dependencyYaml;

    OfflineFlowDebugYaml(FlowYamlCodec yaml, OfflineFlowDependencyYaml dependencyYaml) {
        this.yaml = yaml;
        this.dependencyYaml = dependencyYaml;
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
        return buildDebugFlow(source, debugNamespace, flowPath, groupId, requestedBy, branch,
                sourceRevision, mode, selectedTaskIds, Set.of());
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
        return buildDebugFlow(source, debugNamespace, flowPath, groupId, requestedBy, branch,
                sourceRevision, mode, selectedTaskIds, parameterOverrideKeys, null);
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
        KestraFlowModel flow = yaml.parse(source);
        flow.setNamespace(debugNamespace);
        flow.setTriggers(null);
        flow.setRetry(null);
        dependencyYaml.stripDependencyGate(flow);
        flow.removeInputById(OfflineFlowGraphYaml.RERUN_TASKS_INPUT);
        flow.stripRunIfFromAllTasks();

        flow.setLabel("wbdataMode", "DEBUG");
        flow.setLabel("wbdataFlowPath", flowPath);
        flow.setLabel("wbdataGroupId", String.valueOf(groupId));
        flow.setLabel("wbdataRequestedBy", String.valueOf(requestedBy));
        flow.setLabel("wbdataBranch", branch);
        flow.setLabel("wbdataDebugNamespace", debugNamespace);
        flow.setLabel("wbdataSourceRevision", sourceRevision);
        flow.setLabel("wbdataSelectedTaskIds", String.join("---", new LinkedHashSet<>(selectedTaskIds)));
        flow.setLabel("wbdataEnv", envCode == null || envCode.isBlank() ? null : envCode.trim());
        flow.setLabel("wbdataParameterOverrideKeys",
                parameterOverrideKeys == null || parameterOverrideKeys.isEmpty()
                        ? null
                        : String.join("---", parameterOverrideKeys));

        if (!"ALL".equalsIgnoreCase(mode) && !"SELECTED".equalsIgnoreCase(mode)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "执行模式不合法");
        }
        if ("SELECTED".equalsIgnoreCase(mode)) {
            Set<String> selected = new LinkedHashSet<>(selectedTaskIds);
            if (selected.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择要执行的节点");
            }
            applySelection(flow.requireTasks(), selected);
        }

        return yaml.dump(flow);
    }

    private boolean applySelection(List<KestraTaskModel> tasks, Set<String> selectedTaskIds) {
        boolean subtreeSelected = false;
        for (KestraTaskModel task : tasks) {
            if (task == null) {
                continue;
            }
            boolean selected = selectedTaskIds.contains(task.requireId());
            boolean descendantSelected = false;

            if (task instanceof KestraDagTask dag) {
                List<KestraDagTaskEntry> dagChildren = dag.getDagTasks();
                if (dagChildren != null && !dagChildren.isEmpty()) {
                    List<KestraTaskModel> unwrappedChildren = new ArrayList<>();
                    for (KestraDagTaskEntry entry : dagChildren) {
                        if (entry != null && entry.getTask() != null) {
                            unwrappedChildren.add(entry.getTask());
                        }
                    }
                    descendantSelected = applySelection(unwrappedChildren, selectedTaskIds);
                    pruneDagDependencies(dagChildren);
                }
                if (!descendantSelected) {
                    dag.setDisabled(true);
                }
                subtreeSelected = subtreeSelected || selected || descendantSelected;
            } else {
                if (task instanceof KestraStandardTask std && std.getChildTasks() != null && !std.getChildTasks().isEmpty()) {
                    descendantSelected = applySelection(std.getChildTasks(), selectedTaskIds);
                }
                if (!selected) {
                    task.setDisabled(true);
                }
                subtreeSelected = subtreeSelected || selected || descendantSelected;
            }
        }
        return subtreeSelected;
    }

    private void pruneDagDependencies(List<KestraDagTaskEntry> dagTasks) {
        Set<String> enabledTaskIds = new LinkedHashSet<>();
        for (KestraDagTaskEntry entry : dagTasks) {
            if (entry != null && entry.getTask() != null && !Boolean.TRUE.equals(entry.getTask().getDisabled())) {
                enabledTaskIds.add(entry.getTask().requireId());
            }
        }

        for (KestraDagTaskEntry entry : dagTasks) {
            if (entry == null || entry.getDependsOn() == null) {
                continue;
            }
            List<String> retained = entry.getDependsOn().stream()
                    .filter(enabledTaskIds::contains)
                    .toList();
            entry.setDependsOn(retained.isEmpty() ? null : retained);
        }
    }
}
