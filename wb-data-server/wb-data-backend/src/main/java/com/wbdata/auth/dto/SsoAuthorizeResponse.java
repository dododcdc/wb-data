package com.wbdata.auth.dto;

public record SsoAuthorizeResponse(
        String providerId,
        String authorizationUrl,
        String state
) {
}
