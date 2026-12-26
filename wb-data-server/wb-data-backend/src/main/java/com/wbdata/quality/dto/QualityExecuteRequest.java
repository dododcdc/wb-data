package com.wbdata.quality.dto;

import java.util.Map;

public record QualityExecuteRequest(
        Long groupId,
        String namespace,
        String flowId,
        String executionId,
        String taskId,
        Long dataSourceId,
        QualityNodeConfig config,
        String configBase64,
        Map<String, String> parameters
) {
    public QualityExecuteRequest(
            Long groupId,
            String flowId,
            String executionId,
            String taskId,
            Long dataSourceId,
            QualityNodeConfig config,
            String configBase64,
            Map<String, String> parameters) {
        this(groupId, null, flowId, executionId, taskId, dataSourceId, config, configBase64, parameters);
    }

    public QualityExecuteRequest(
            Long groupId,
            String flowId,
            String executionId,
            String taskId,
            Long dataSourceId,
            QualityNodeConfig config,
            Map<String, String> parameters) {
        this(groupId, null, flowId, executionId, taskId, dataSourceId, config, null, parameters);
    }
}
