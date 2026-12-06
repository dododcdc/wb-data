package com.wbdata.offline.parameter.dto;

import java.util.List;

public record FlowParameterGroupBindingSnapshot(
        String scope,
        Long sourceGroupId,
        String sourceGroupName,
        String groupCode,
        int groupVersion,
        List<FlowParameterDefinitionSnapshot> definitions
) {
}
