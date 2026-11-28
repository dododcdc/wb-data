package com.wbdata.offline.parameter.dto;

import java.util.Map;

public record FlowParameterDefinitionSnapshot(
        String key,
        String valueSource,
        String constantValue,
        Map<String, String> envValues,
        String format,
        Integer offsetDays,
        String description,
        Integer sortOrder,
        String timeBasis
) {
    public FlowParameterDefinitionSnapshot(
            String key,
            String valueSource,
            String constantValue,
            String format,
            Integer offsetDays,
            String description,
            Integer sortOrder,
            String timeBasis) {
        this(key, valueSource, constantValue, null, format, offsetDays, description, sortOrder, timeBasis);
    }
}
