package com.wbdata.offline.parameter.dto;

import java.util.List;

public record FlowParameterSnapshot(
        int schemaVersion,
        String runtimeTimezone,
        String groupCode,
        int groupVersion,
        List<FlowParameterDefinitionSnapshot> definitions,
        List<FlowParameterGroupBindingSnapshot> groups
) {
}
