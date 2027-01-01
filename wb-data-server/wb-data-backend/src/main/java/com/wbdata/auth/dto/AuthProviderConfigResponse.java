package com.wbdata.auth.dto;

import java.time.LocalDateTime;
import java.util.Map;

public record AuthProviderConfigResponse(
        Long id,
        String providerKey,
        String protocol,
        String displayName,
        boolean enabled,
        int sortOrder,
        String clientId,
        boolean hasClientSecret,
        String redirectUri,
        Map<String, String> config,
        boolean autoLinkByUsername,
        boolean autoCreateUser,
        LocalDateTime updatedAt
) {
}
