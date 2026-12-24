package com.wbdata.alert.dto;

import java.time.LocalDateTime;
import java.util.List;

public record AlertRuleResponse(
        Long id,
        Long groupId,
        String name,
        boolean enabled,
        String scopeType,
        String branch,
        List<String> flowPaths,
        boolean onFailed,
        boolean excludeGateFailed,
        boolean onTimeout,
        Integer timeoutMinutes,
        boolean onRecovery,
        boolean onKilled,
        List<Long> channelIds,
        List<ChannelSummary> channels,
        boolean mentionOwner,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public record ChannelSummary(
            Long id,
            String name,
            String channelType,
            boolean enabled
    ) {
    }
}
