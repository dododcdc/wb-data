package com.wbdata.parameter.dto;

public record ParameterPreviewValueResponse(
        String key,
        String valueSource,
        String timeBasis,
        String value,
        boolean overridden,
        String resolvedEnvCode,
        boolean fallbackToProd
) {
    public ParameterPreviewValueResponse(
            String key,
            String valueSource,
            String timeBasis,
            String value,
            boolean overridden) {
        this(key, valueSource, timeBasis, value, overridden, "prod", false);
    }
}
