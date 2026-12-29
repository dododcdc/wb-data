package com.wbdata.auth.service;

import java.time.Instant;
import java.util.Optional;

/**
 * 登录会话持久化端口（仅存储 SHA-256 令牌摘要，绝不落盘明文 Bearer Token）。
 */
public interface AuthSessionStore {

    record PersistedSession(String tokenHash, Long userId, long authVersion, Instant expiresAt) {
    }

    void save(PersistedSession session);

    Optional<PersistedSession> findByTokenHash(String tokenHash);

    void deleteByTokenHash(String tokenHash);

    default void deleteByUserId(Long userId) {
    }

    int deleteExpired(Instant cutoff);
}
