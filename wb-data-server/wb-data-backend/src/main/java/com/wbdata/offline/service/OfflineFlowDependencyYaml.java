package com.wbdata.offline.service;

import com.wbdata.offline.enums.OfflineCrossGroupDependency;
import com.wbdata.offline.enums.OfflineFailurePolicy;
import com.wbdata.offline.enums.OfflineSchedulePeriod;
import com.wbdata.offline.parameter.service.ExecutionTimeContext;
import com.wbdata.offline.schedule.dto.OfflineFlowDependencyRef;
import com.wbdata.offline.schedule.dto.OfflineFlowDependencySettings;
import com.wbdata.offline.yaml.KestraFlowInput;
import com.wbdata.offline.yaml.KestraFlowModel;
import com.wbdata.offline.yaml.KestraStandardTask;
import com.wbdata.offline.yaml.KestraTaskModel;
import com.wbdata.offline.yaml.KestraUpstreamRef;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 前置依赖 labels 与依赖闸门（WaitUpstream task + 旁路/计划时间 input）的强类型 IR 编译。
 * 闸门内容完全由 YAML 自身推导（namespace 的 pg-N、依赖/策略 labels、调度 trigger），
 * 所有改动调度或依赖的编译路径在收尾时调用一次 {@link #applyDependencyGate} 即可保持一致；
 * 无依赖且上一期失败策略不为 PAUSE 时自动剥除；debug 旁路用 {@link #stripDependencyGate}。
 */
final class OfflineFlowDependencyYaml {

    static final String DEPENDENCIES_LABEL = "wbdataDependencies";
    static final String FAILURE_POLICY_LABEL = "wbdataFailurePolicy";
    static final String CROSS_GROUP_DEPENDENCY_LABEL = "wbdataCrossGroupDependency";
    static final String GATE_TASK_ID = KestraTaskModel.GATE_TASK_ID;
    static final String GATE_TASK_TYPE = "io.wbdata.kestra.core.WaitUpstream";
    static final String BYPASS_GATE_INPUT = "wbdata_bypass_gate";
    private static final Pattern REPO_NAMESPACE_PATTERN = Pattern.compile("^pg-(\\d+)$");

    private final FlowYamlCodec yaml;
    private final OfflineFlowScheduleYaml scheduleYaml;

    OfflineFlowDependencyYaml(FlowYamlCodec yaml, OfflineFlowScheduleYaml scheduleYaml) {
        this.yaml = yaml;
        this.scheduleYaml = scheduleYaml;
    }

    OfflineFlowDependencySettings readDependencyConfig(String source) {
        return readDependencyConfig(yaml.parse(source));
    }

    OfflineFlowDependencySettings readDependencyConfig(KestraFlowModel flow) {
        return new OfflineFlowDependencySettings(
                readDependencies(flow), readFailurePolicy(flow), readCrossGroupDependency(flow));
    }

    List<OfflineFlowDependencyRef> readDependencies(String source) {
        return readDependencies(yaml.parse(source));
    }

    List<OfflineFlowDependencyRef> readDependencies(KestraFlowModel flow) {
        return parseDependenciesLabel(flow.getLabel(DEPENDENCIES_LABEL));
    }

    static List<OfflineFlowDependencyRef> parseDependenciesLabel(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        List<OfflineFlowDependencyRef> refs = new ArrayList<>();
        for (String entry : value.split(",")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int separator = trimmed.indexOf(':');
            if (separator <= 0 || separator == trimmed.length() - 1) {
                continue;
            }
            try {
                long groupId = Long.parseLong(trimmed.substring(0, separator).trim());
                String flowId = trimmed.substring(separator + 1).trim();
                if (!flowId.isEmpty()) {
                    refs.add(new OfflineFlowDependencyRef(groupId, flowId));
                }
            } catch (NumberFormatException ignored) {
                // 忽略无法解析的历史 label 项
            }
        }
        return List.copyOf(refs);
    }

    static String encodeDependencies(List<OfflineFlowDependencyRef> dependencies) {
        return String.join(",", dependencies.stream()
                .map(ref -> ref.groupId() + ":" + ref.flowId())
                .toList());
    }

    OfflineFailurePolicy readFailurePolicy(String source) {
        return readFailurePolicy(yaml.parse(source));
    }

    OfflineFailurePolicy readFailurePolicy(KestraFlowModel flow) {
        return parseEnumLabel(flow.getLabel(FAILURE_POLICY_LABEL),
                OfflineFailurePolicy.class, OfflineFailurePolicy.CONTINUE);
    }

    OfflineCrossGroupDependency readCrossGroupDependency(String source) {
        return readCrossGroupDependency(yaml.parse(source));
    }

    OfflineCrossGroupDependency readCrossGroupDependency(KestraFlowModel flow) {
        return parseEnumLabel(flow.getLabel(CROSS_GROUP_DEPENDENCY_LABEL),
                OfflineCrossGroupDependency.class, OfflineCrossGroupDependency.ALLOW);
    }

    private static <E extends Enum<E>> E parseEnumLabel(String value, Class<E> type, E fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, value.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }

    String applyDependencyConfig(String source,
                                 List<OfflineFlowDependencyRef> dependencies,
                                 OfflineFailurePolicy failurePolicy,
                                 OfflineCrossGroupDependency crossGroupDependency) {
        KestraFlowModel flow = yaml.parse(source);
        applyDependencyConfig(flow, dependencies, failurePolicy, crossGroupDependency);
        return yaml.dump(flow);
    }

    void applyDependencyConfig(KestraFlowModel flow,
                               List<OfflineFlowDependencyRef> dependencies,
                               OfflineFailurePolicy failurePolicy,
                               OfflineCrossGroupDependency crossGroupDependency) {
        flow.setLabel(DEPENDENCIES_LABEL,
                dependencies == null || dependencies.isEmpty() ? null : encodeDependencies(dependencies));
        flow.setLabel(FAILURE_POLICY_LABEL,
                failurePolicy == null || failurePolicy == OfflineFailurePolicy.CONTINUE ? null : failurePolicy.name());
        flow.setLabel(CROSS_GROUP_DEPENDENCY_LABEL,
                crossGroupDependency == null || crossGroupDependency == OfflineCrossGroupDependency.ALLOW
                        ? null
                        : crossGroupDependency.name());
        applyDependencyGate(flow);
    }

    String applyDependencyGate(String source) {
        KestraFlowModel flow = yaml.parse(source);
        applyDependencyGate(flow);
        return yaml.dump(flow);
    }

    void applyDependencyGate(KestraFlowModel flow) {
        List<KestraTaskModel> tasks = flow.getTasks() == null
                ? new ArrayList<>()
                : new ArrayList<>(flow.getTasks());
        tasks.removeIf(task -> task != null && task.isGateTask());
        flow.removeInputById(BYPASS_GATE_INPUT);

        List<OfflineFlowDependencyRef> dependencies = readDependencies(flow);
        OfflineFailurePolicy failurePolicy = readFailurePolicy(flow);
        boolean hasDependencies = !dependencies.isEmpty();
        boolean needsPauseGate = failurePolicy == OfflineFailurePolicy.PAUSE;
        if (!hasDependencies && !needsPauseGate) {
            flow.setTasks(tasks);
            return;
        }

        OfflineFlowYamlSupport.ScheduleData schedule = scheduleYaml.readSchedule(flow);
        boolean hasStandardSchedule = schedule != null
                && schedule.period() != null
                && schedule.period() != OfflineSchedulePeriod.CUSTOM;
        if (!hasStandardSchedule) {
            if (hasDependencies) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "配置前置依赖需要先配置标准调度频率");
            }
            flow.setTasks(tasks);
            return;
        }

        Matcher namespaceMatcher = REPO_NAMESPACE_PATTERN.matcher(flow.requireNamespace());
        if (!namespaceMatcher.matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务命名空间不合法，无法生成依赖闸门");
        }

        KestraStandardTask gate = new KestraStandardTask();
        gate.setId(GATE_TASK_ID);
        gate.setType(GATE_TASK_TYPE);
        gate.setSelfGroupId(namespaceMatcher.group(1));
        gate.setUpstreams(dependencies.stream()
                .map(ref -> new KestraUpstreamRef(String.valueOf(ref.groupId()), ref.flowId()))
                .toList());
        gate.setPeriod(schedule.period().name());
        gate.setCron(schedule.cron());
        if (schedule.timezone() != null && !schedule.timezone().isBlank()) {
            gate.setTimezone(schedule.timezone());
        }
        gate.setPlannedTime("{{ inputs.wbdata_planned_time ?? trigger.date }}");
        gate.setFailurePolicy(failurePolicy.name());
        gate.setBypass("{{ inputs.wbdata_bypass_gate ?? false }}");

        tasks.add(0, gate);
        flow.setTasks(tasks);
        ensureGateInputs(flow);
    }

    /** debug 执行旁路依赖闸门：剥除闸门 task 与旁路 input 声明。 */
    void stripDependencyGate(KestraFlowModel flow) {
        if (flow.getTasks() != null) {
            List<KestraTaskModel> retained = new ArrayList<>();
            for (KestraTaskModel task : flow.getTasks()) {
                if (task != null && !task.isGateTask()) {
                    retained.add(task);
                }
            }
            flow.setTasks(retained);
        }
        flow.removeInputById(BYPASS_GATE_INPUT);
    }

    /** 闸门专用 input 声明：按 id 合并，不覆盖参数编译已声明的同义 input。 */
    private void ensureGateInputs(KestraFlowModel flow) {
        flow.upsertInputIfAbsent(KestraFlowInput.optionalDateTime(ExecutionTimeContext.PLANNED_TIME_INPUT));
        flow.upsertInputIfAbsent(KestraFlowInput.boolWithDefault(BYPASS_GATE_INPUT, false));
    }
}
