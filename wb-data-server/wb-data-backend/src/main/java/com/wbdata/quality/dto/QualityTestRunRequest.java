package com.wbdata.quality.dto;

import java.util.Map;

public record QualityTestRunRequest(
        Long dataSourceId,
        QualityNodeConfig config,
        Map<String, String> parameters
) {
}
