package com.wbdata.auth.sso;

import java.time.Instant;
import java.util.Optional;

/**
 * 一次性 OIDC/SSO 授权事务存储（state / nonce / PKCE code_verifier / 浏览器绑定令牌）。
 * 默认使用单机有界 Caffeine 实现；多副本部署时可替换为共享数据库或 Redis 实现。
 */
public interface SsoStateStore {

    record SsoAuthTransaction(
            String state,
            String providerId,
            String nonce,
            String codeVerifier,
            String browserBindingToken,
            String returnTo,
            Instant expiresAt
    ) {
    }

    void save(SsoAuthTransaction transaction);

    Optional<SsoAuthTransaction> consume(String state);
}
