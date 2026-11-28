package com.wbdata.parameter.dto;

import java.util.Map;

public record ParameterDefinitionResponse(
        Long id,
        String key,
        String valueSource,
        String constantValue,
        Map<String, String> envValues,
        String timeBasis,
        String format,
        Integer offsetDays,
        String description,
        Integer sortOrder
) {
    public ParameterDefinitionResponse(
            Long id,
            String key,
            String valueSource,
            String constantValue,
            String timeBasis,
            String format,
            Integer offsetDays,
            String description,
            Integer sortOrder) {
        this(id, key, valueSource, constantValue, Map.of(), timeBasis, format, offsetDays, description, sortOrder);
    }
}
