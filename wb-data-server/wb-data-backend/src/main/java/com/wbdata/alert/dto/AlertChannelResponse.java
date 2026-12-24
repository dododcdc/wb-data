package com.wbdata.alert.dto;

import java.time.LocalDateTime;

public record AlertChannelResponse(
        Long id,
        Long groupId,
        String name,
        String channelType,
        String endpointUrlMasked,
        boolean hasSecret,
        boolean enabled,
        int referencedRuleCount,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
