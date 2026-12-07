package com.wbdata.offline.parameter.service;

import com.wbdata.offline.yaml.FlowYamlMapper;
import com.wbdata.offline.yaml.KestraFlowModel;

public final class FlowParameterMetadata {

    private FlowParameterMetadata() {
    }

    public static String readSnapshotId(String flowSource) {
        KestraFlowModel flow = FlowYamlMapper.parseLenient(flowSource);
        return flow == null ? null : flow.getLabel(ExecutionParameterSnapshotRegistry.LABEL_KEY);
    }

    /** 判断 flow YAML 是否声明了某个 input（未声明的 input 传入会被 Kestra 丢弃并告警）。 */
    public static boolean declaresInput(String flowSource, String inputId) {
        KestraFlowModel flow = FlowYamlMapper.parseLenient(flowSource);
        return flow != null && flow.declaresInput(inputId);
    }
}
