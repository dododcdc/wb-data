package com.wbdata.offline.parameter.dto;

import java.util.List;

public record FlowParameterBindingItemResponse(
        Long parameterGroupId,
        String scope,
        Long sourceGroupId,
        String sourceGroupName,
        String code,
        String name,
        Integer boundVersion,
        Integer currentVersion,
        String status,
        List<FlowParameterDefinitionSnapshot> definitions
) {
    public FlowParameterBindingItemResponse(
            Long parameterGroupId,
            String code,
            String name,
            Integer boundVersion,
            Integer currentVersion,
            String status,
            List<FlowParameterDefinitionSnapshot> definitions) {
        this(parameterGroupId, "GROUP", null, null, code, name, boundVersion, currentVersion, status, definitions);
    }
}
