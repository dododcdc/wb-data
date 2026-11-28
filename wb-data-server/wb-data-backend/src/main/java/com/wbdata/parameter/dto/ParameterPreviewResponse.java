package com.wbdata.parameter.dto;

import java.time.OffsetDateTime;
import java.util.List;

public record ParameterPreviewResponse(
        Long parameterGroupId,
        Integer version,
        String envCode,
        String runtimeTimezone,
        OffsetDateTime plannedTime,
        OffsetDateTime executionStartTime,
        List<ParameterPreviewValueResponse> values
) {
    public ParameterPreviewResponse(
            Long parameterGroupId,
            Integer version,
            String runtimeTimezone,
            OffsetDateTime plannedTime,
            OffsetDateTime executionStartTime,
            List<ParameterPreviewValueResponse> values) {
        this(parameterGroupId, version, "prod", runtimeTimezone, plannedTime, executionStartTime, values);
    }
}
