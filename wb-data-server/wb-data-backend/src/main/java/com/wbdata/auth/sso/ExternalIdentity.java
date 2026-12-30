package com.wbdata.auth.sso;

/**
 * 外部认证源返回的标准身份载荷，用于解耦具体协议（OIDC / 未来私有企业 IM）与本地账号体系。
 */
public record ExternalIdentity(
        String providerId,
        String externalSubject,
        String username,
        String displayName,
        String email,
        boolean emailVerified
) {
    public ExternalIdentity(
            String providerId,
            String externalSubject,
            String username,
            String displayName,
            String email) {
        this(providerId, externalSubject, username, displayName, email, false);
    }
}
