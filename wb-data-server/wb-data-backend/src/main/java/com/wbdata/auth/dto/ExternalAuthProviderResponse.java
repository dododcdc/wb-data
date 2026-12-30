package com.wbdata.auth.dto;

public record ExternalAuthProviderResponse(
        String id,
        String displayName,
        String protocol
) {
}
