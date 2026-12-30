package com.wbdata.auth.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.wbdata.auth.config.LoginSecurityProperties;
import com.wbdata.common.observability.SecurityAuditLogger;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 基于内存有界 Caffeine 缓存的登录防爆破限流器（按用户名与客户端 IP 双维度）。
 * 单机部署有效；多副本部署需迁移至 Redis 等共享存储。
 */
@Component
public class LoginRateLimiter {

    private static final int MAX_ENTRIES = 50_000;
    private static final int MAX_SSO_AUTHORIZE_PER_MINUTE = 30;
    private static final Pattern SAFE_IP = Pattern.compile("^[0-9a-fA-F.:]{3,45}$");

    private final LoginSecurityProperties properties;
    private final Clock clock;
    private final Cache<String, FailureState> usernameFailures;
    private final Cache<String, FailureState> ipFailures;
    private final Cache<String, FailureState> ssoAuthorizeCounts;

    @Autowired
    public LoginRateLimiter(LoginSecurityProperties properties) {
        this(properties, Clock.systemUTC());
    }

    public LoginRateLimiter(LoginSecurityProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
        this.usernameFailures = Caffeine.newBuilder()
                .maximumSize(MAX_ENTRIES)
                .expireAfterWrite(Duration.ofMinutes(Math.max(1, properties.getUsernameLockMinutes()) * 2L))
                .build();
        this.ipFailures = Caffeine.newBuilder()
                .maximumSize(MAX_ENTRIES)
                .expireAfterWrite(Duration.ofMinutes(Math.max(1, properties.getIpWindowMinutes()) * 2L))
                .build();
        this.ssoAuthorizeCounts = Caffeine.newBuilder()
                .maximumSize(MAX_ENTRIES)
                .expireAfterWrite(Duration.ofMinutes(2))
                .build();
    }

    public void checkAllowed(String username, String clientIp) {
        Instant now = Instant.now(clock);
        String userKey = normalizeKey(username);
        String ipKey = normalizeKey(clientIp);

        checkState(usernameFailures.getIfPresent(userKey), now, "登录失败次数过多，账号已临时锁定",
                "LOGIN_RATE_LIMITED", null, userKey, clientIp, "");
        checkState(ipFailures.getIfPresent(ipKey), now, "当前网络登录尝试过于频繁",
                "LOGIN_RATE_LIMITED", null, userKey, clientIp, "");
    }

    public void checkIpAllowed(String clientIp, String auditEvent) {
        Instant now = Instant.now(clock);
        String ipKey = normalizeKey(clientIp);
        checkState(ipFailures.getIfPresent(ipKey), now, "当前网络登录尝试过于频繁",
                auditEvent, null, ipKey, clientIp, "reason=ip_rate_limited ");
    }

    public void recordIpFailure(String clientIp) {
        Instant now = Instant.now(clock);
        String ipKey = normalizeKey(clientIp);
        increment(ipFailures, ipKey, now,
                Math.max(1, properties.getMaxFailuresPerIp()),
                Duration.ofMinutes(Math.max(1, properties.getIpWindowMinutes())));
    }

    public void checkAndRecordSsoAuthorize(String clientIp) {
        Instant now = Instant.now(clock);
        String ipKey = normalizeKey(clientIp);
        checkState(ipFailures.getIfPresent(ipKey), now, "当前网络登录尝试过于频繁",
                "SSO_LOGIN_FAILED", null, ipKey, clientIp, "reason=ip_rate_limited ");
        checkState(ssoAuthorizeCounts.getIfPresent(ipKey), now, "单点登录发起过于频繁",
                "SSO_LOGIN_FAILED", null, ipKey, clientIp, "reason=authorize_rate_limited ");
        increment(ssoAuthorizeCounts, ipKey, now, MAX_SSO_AUTHORIZE_PER_MINUTE + 1, Duration.ofMinutes(1));
        checkState(ssoAuthorizeCounts.getIfPresent(ipKey), now, "单点登录发起过于频繁",
                "SSO_LOGIN_FAILED", null, ipKey, clientIp, "reason=authorize_rate_limited ");
    }

    public void checkChangePasswordAllowed(Long actorUserId, String username, String clientIp) {
        Instant now = Instant.now(clock);
        String userKey = normalizeKey(username);
        String ipKey = normalizeKey(clientIp);

        checkState(usernameFailures.getIfPresent(userKey), now, "密码修改尝试过于频繁",
                "USER_CHANGE_PASSWORD", actorUserId, userKey, clientIp, "reason=rate_limited ");
        checkState(ipFailures.getIfPresent(ipKey), now, "当前网络密码修改尝试过于频繁",
                "USER_CHANGE_PASSWORD", actorUserId, userKey, clientIp, "reason=rate_limited ");
    }

    public void recordFailure(String username, String clientIp) {
        Instant now = Instant.now(clock);
        String userKey = normalizeKey(username);
        String ipKey = normalizeKey(clientIp);

        increment(usernameFailures, userKey, now,
                Math.max(1, properties.getMaxFailuresPerUsername()),
                Duration.ofMinutes(Math.max(1, properties.getUsernameLockMinutes())));
        increment(ipFailures, ipKey, now,
                Math.max(1, properties.getMaxFailuresPerIp()),
                Duration.ofMinutes(Math.max(1, properties.getIpWindowMinutes())));
    }

    public void recordSuccess(String username) {
        usernameFailures.invalidate(normalizeKey(username));
    }

    public String resolveClientIp(HttpServletRequest request) {
        if (request == null) {
            return "unknown";
        }
        if (properties.isTrustProxyHeaders()) {
            String cfIp = sanitizeIp(request.getHeader("CF-Connecting-IP"));
            if (cfIp != null) {
                return cfIp;
            }
            // Prefer X-Real-IP (unconditionally overwritten by our Nginx edge) over X-Forwarded-For
            // so attackers cannot bypass IP rate limits by prepending spoofed X-Forwarded-For entries.
            String realIp = sanitizeIp(request.getHeader("X-Real-IP"));
            if (realIp != null) {
                return realIp;
            }
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                String[] parts = forwarded.split(",");
                for (int i = parts.length - 1; i >= 0; i--) {
                    String candidate = sanitizeIp(parts[i]);
                    if (candidate != null) {
                        return candidate;
                    }
                }
            }
        }
        String remote = sanitizeIp(request.getRemoteAddr());
        return remote != null ? remote : "unknown";
    }

    private void checkState(FailureState state,
                            Instant now,
                            String prefix,
                            String auditEvent,
                            Long actorUserId,
                            String userKey,
                            String clientIp,
                            String detailPrefix) {
        if (state == null || state.lockedUntil() == null || !state.lockedUntil().isAfter(now)) {
            return;
        }
        long waitSeconds = Math.max(1, Duration.between(now, state.lockedUntil()).toSeconds());
        String waitText = waitSeconds >= 60
                ? ((waitSeconds + 59) / 60) + " 分钟"
                : waitSeconds + " 秒";
        SecurityAuditLogger.record(auditEvent, actorUserId, userKey, "DENIED",
                detailPrefix + "ip=" + clientIp + " retryAfterSeconds=" + waitSeconds);
        throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, prefix + "，请 " + waitText + " 后再试");
    }

    private static void increment(Cache<String, FailureState> cache,
                                  String key,
                                  Instant now,
                                  int maxFailures,
                                  Duration window) {
        cache.asMap().compute(key, (ignored, current) -> {
            if (current != null && current.lockedUntil() != null && current.lockedUntil().isAfter(now)) {
                // Keep the original lock expiry so repeated attacks cannot extend lockout indefinitely.
                return current;
            }
            if (current == null || !current.windowExpiresAt().isAfter(now)) {
                Instant expires = now.plus(window);
                Instant lockedUntil = maxFailures <= 1 ? expires : null;
                return new FailureState(1, expires, lockedUntil);
            }
            int nextCount = current.count() + 1;
            Instant lockedUntil = current.lockedUntil();
            Instant expires = current.windowExpiresAt();
            if (nextCount >= maxFailures) {
                lockedUntil = now.plus(window);
                expires = lockedUntil;
            }
            return new FailureState(nextCount, expires, lockedUntil);
        });
    }

    private static String normalizeKey(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static String sanitizeIp(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return SAFE_IP.matcher(trimmed).matches() ? trimmed : null;
    }

    private record FailureState(int count, Instant windowExpiresAt, Instant lockedUntil) {
    }
}
