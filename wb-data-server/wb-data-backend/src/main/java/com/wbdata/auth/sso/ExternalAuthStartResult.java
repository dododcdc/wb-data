package com.wbdata.auth.sso;

public record ExternalAuthStartResult(
        String providerId,
        String authorizationUrl,
        String state
) {
}
