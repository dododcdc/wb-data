package com.wbdata.alert.sender;

import com.wbdata.alert.enums.AlertEventType;

import java.time.Instant;

public record AlertMessage(
        AlertEventType eventType,
        String title,
        String summary,
        String groupName,
        String branch,
        String flowName,
        String flowPath,
        String flowId,
        String executionId,
        String ownerName,
        boolean mentionOwner,
        String detailUrl,
        String reason,
        Long elapsedMinutes,
        Instant triggeredAt
) {
}
