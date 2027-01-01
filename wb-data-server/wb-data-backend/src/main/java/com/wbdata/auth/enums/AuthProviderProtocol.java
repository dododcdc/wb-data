package com.wbdata.auth.enums;

import java.util.Locale;

/**
 * 平台支持的外部身份认证协议类型。
 */
public enum AuthProviderProtocol {
    FEISHU,
    DINGTALK,
    WECOM,
    OIDC;

    public static AuthProviderProtocol parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return AuthProviderProtocol.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
