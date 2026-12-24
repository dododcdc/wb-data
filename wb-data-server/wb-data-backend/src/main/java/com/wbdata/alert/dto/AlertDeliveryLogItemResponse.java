package com.wbdata.alert.dto;

import java.time.LocalDateTime;

public record AlertDeliveryLogItemResponse(
        Long id,
        Long groupId,
        Long ruleId,
        String ruleName,
        Long channelId,
        String channelName,
        String channelType,
        String eventType,
        String branch,
        String flowId,
        String flowPath,
        String flowName,
        String executionId,
        String ownerName,
        String status,
        int retryCount,
        Integer httpStatus,
        String errorMessage,
        String payloadSummary,
        LocalDateTime triggeredAt,
        LocalDateTime sentAt
) {
}
