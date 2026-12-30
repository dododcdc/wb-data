package com.wbdata.auth.sso;

/**
 * 外部身份认证提供方扩展接口。
 * 平台内置标准 OIDC 实现；后续若需对接企业私有 IM / 非标单点登录，仅需新增此接口的实现 Bean。
 */
public interface ExternalAuthProvider {

    String providerId();

    String displayName();

    String protocol();

    boolean isEnabled();

    default UserExternalIdentityPort.ProvisioningPolicy provisioningPolicy() {
        return new UserExternalIdentityPort.ProvisioningPolicy(true, false);
    }

    ExternalAuthStartResult buildAuthorizationRequest(String state, String nonce, String codeChallenge);

    ExternalIdentity exchangeAuthorizationCode(String code, String expectedNonce, String codeVerifier);
}
