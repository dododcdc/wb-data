package com.wbdata.auth.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.wbdata.auth.dto.CurrentUserResponse;
import com.wbdata.auth.dto.LoginResponse;
import com.wbdata.common.concurrency.DistributedLockExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

@Slf4j
@Service
public class AuthTokenService {
    private static final Duration TOKEN_TTL = Duration.ofHours(12);

    private final AuthUserAccountPort userAccountPort;
    @Nullable
    private final AuthSessionStore sessionStore;
    private final Clock clock;
    private final Cache<String, CachedSession> sessions = Caffeine.newBuilder()
            .expireAfterWrite(TOKEN_TTL)
            .maximumSize(10_000)
            .build();
    @Autowired(required = false)
    private DistributedLockExecutor distributedLockExecutor;

    @Autowired
    public AuthTokenService(AuthUserAccountPort userAccountPort,
                            @Nullable AuthSessionStore sessionStore) {
        this(userAccountPort, sessionStore, Clock.systemUTC());
    }

    public AuthTokenService(AuthUserAccountPort userAccountPort) {
        this(userAccountPort, null, Clock.systemUTC());
    }

    AuthTokenService(AuthUserAccountPort userAccountPort, Clock clock) {
        this(userAccountPort, null, clock);
    }

    AuthTokenService(AuthUserAccountPort userAccountPort,
                     @Nullable AuthSessionStore sessionStore,
                     Clock clock) {
        this.userAccountPort = userAccountPort;
        this.sessionStore = sessionStore;
        this.clock = clock;
    }

    public LoginResponse issueToken(AuthUserAccountPort.AuthUserAccount user) {
        String token = UUID.randomUUID().toString();
        Instant expiresAt = Instant.now(clock).plus(TOKEN_TTL);
        AuthSession session = new AuthSession(
                user.id(),
                user.username(),
                user.displayName(),
                user.systemRole(),
                expiresAt,
                user.mustChangePassword()
        );
        if (sessionStore != null) {
            sessionStore.save(new AuthSessionStore.PersistedSession(
                    hashToken(token),
                    user.id(),
                    user.authVersion(),
                    expiresAt
            ));
        } else {
            sessions.put(token, new CachedSession(session, user.authVersion()));
        }
        return new LoginResponse(token, "Bearer", expiresAt, session.toCurrentUserResponse());
    }

    public CurrentUserResponse getCurrentUser(String authorizationHeader) {
        return requireSession(authorizationHeader).toCurrentUserResponse();
    }

    public AuthSession resolveToken(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        Instant now = Instant.now(clock);
        Long userId;
        long sessionAuthVersion;
        Instant expiresAt;
        CachedSession cached = null;
        if (sessionStore != null) {
            // 持久化存储开启时始终走主键点查（token_hash），避免副本 A 登出后副本 B 仍命中本地缓存。
            AuthSessionStore.PersistedSession persisted = sessionStore.findByTokenHash(hashToken(token)).orElse(null);
            if (persisted == null) {
                return null;
            }
            userId = persisted.userId();
            sessionAuthVersion = persisted.authVersion();
            expiresAt = persisted.expiresAt();
        } else {
            cached = sessions.getIfPresent(token);
            if (cached == null) {
                return null;
            }
            userId = cached.session().id();
            sessionAuthVersion = cached.authVersion();
            expiresAt = cached.session().expiresAt();
        }

        if (!expiresAt.isAfter(now)) {
            invalidateToken(token);
            return null;
        }
        AuthUserAccountPort.AuthUserAccount user = userAccountPort.findById(userId).orElse(null);
        if (user == null || !"ACTIVE".equalsIgnoreCase(user.status())
                || user.authVersion() != sessionAuthVersion) {
            invalidateToken(token);
            return null;
        }
        AuthSession currentSession = new AuthSession(
                user.id(),
                user.username(),
                user.displayName(),
                user.systemRole(),
                expiresAt,
                user.mustChangePassword()
        );
        if (sessionStore == null && (cached == null || !currentSession.equals(cached.session()))) {
            sessions.put(token, new CachedSession(currentSession, user.authVersion()));
        }
        return currentSession;
    }

    private record CachedSession(AuthSession session, long authVersion) {}

    public void invalidateToken(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        sessions.invalidate(token);
        if (sessionStore != null) {
            sessionStore.deleteByTokenHash(hashToken(token));
        }
    }

    public void invalidateUserSessions(Long userId) {
        if (userId == null) {
            return;
        }
        sessions.asMap().entrySet().removeIf(entry -> userId.equals(entry.getValue().session().id()));
        if (sessionStore != null) {
            sessionStore.deleteByUserId(userId);
        }
    }

    @Scheduled(cron = "${wbdata.security.session-cleanup-cron:0 15 * * * *}")
    public void cleanupExpiredSessionsScheduled() {
        if (distributedLockExecutor != null) {
            distributedLockExecutor.runIfAcquired(
                    "sched:auth-session-cleanup",
                    Duration.ofMinutes(5),
                    Duration.ofSeconds(30),
                    this::cleanupExpiredSessions);
            return;
        }
        cleanupExpiredSessions();
    }

    public void cleanupExpiredSessions() {
        if (sessionStore == null) {
            return;
        }
        try {
            int deleted = sessionStore.deleteExpired(Instant.now(clock));
            if (deleted > 0) {
                log.info("已清理过期登录会话记录: count={}", deleted);
            }
        } catch (RuntimeException ex) {
            log.warn("清理过期登录会话失败: {}", ex.getMessage());
        }
    }

    static String hashToken(String rawToken) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 算法不可用", ex);
        }
    }

    private AuthSession requireSession(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "缺少 Authorization 请求头");
        }

        String prefix = "Bearer ";
        if (!authorizationHeader.startsWith(prefix)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authorization 格式错误，应为 Bearer token");
        }

        String token = authorizationHeader.substring(prefix.length()).trim();
        if (token.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "访问令牌不能为空");
        }

        AuthSession session = resolveToken(token);
        if (session == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "登录状态已失效，请重新登录");
        }

        return session;
    }
}
