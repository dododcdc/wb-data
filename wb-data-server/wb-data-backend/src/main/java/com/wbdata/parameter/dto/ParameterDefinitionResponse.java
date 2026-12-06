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
}
