package com.wbdata.auth.dto;

public record SsoCallbackResponse(
        LoginResponse login,
        String returnTo
) {
}
