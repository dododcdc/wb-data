package com.wbdata.auth.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.wbdata.auth.config.LoginSecurityProperties;
import com.wbdata.common.concurrency.HaProperties;
import com.wbdata.common.observability.SecurityAuditLogger;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 登录与 SSO 防爆破限流器（按用户名、客户端 IP 与 SSO 发起频率多维度限流）。
 * 生产启用 {@link LoginRateLimitStore}（MySQL 共享存储）实现多副本一致限流；
 * 单机无库测试或降级场景自动使用有界本地 Caffeine 缓存。
 */
@Slf4j
@Component
public class LoginRateLimiter {

    static final String SCOPE_LOGIN_USER = "LOGIN_USER";
    static final String SCOPE_LOGIN_IP = "LOGIN_IP";
    static final String SCOPE_SSO_AUTH_IP = "SSO_AUTH_IP";

    private static final int MAX_ENTRIES = 50_000;
    private static final int MAX_SSO_AUTHORIZE_PER_MINUTE = 30;
    private static final Pattern SAFE_IP = Pattern.compile("^[0-9a-fA-F.:]{3,45}$");

    private final LoginSecurityProperties properties;
    private final Clock clock;
    @Nullable
    private final LoginRateLimitStore sharedStore;
    @Nullable
    private final HaProperties haProperties;
    private final Cache<String, LoginRateLimitStore.BucketState> fallbackBuckets;

    @Autowired
    public LoginRateLimiter(
            LoginSecurityProperties properties,
            @Nullable LoginRateLimitStore sharedStore,
            @Nullable HaProperties haProperties) {
        this(properties, Clock.systemUTC(), sharedStore, haProperties);
    }

    public LoginRateLimiter(LoginSecurityProperties properties) {
        this(properties, Clock.systemUTC(), null, null);
    }

    public LoginRateLimiter(LoginSecurityProperties properties, Clock clock) {
        this(properties, clock, null, null);
    }

    LoginRateLimiter(
            LoginSecurityProperties properties,
            Clock clock,
            @Nullable LoginRateLimitStore sharedStore,
            @Nullable HaProperties haProperties) {
        this.properties = properties;
        this.clock = clock;
        this.sharedStore = sharedStore;
        this.haProperties = haProperties;
        long maxMinutes = Math.max(2L, Math.max(properties.getUsernameLockMinutes(), properties.getIpWindowMinutes()) * 2L);
        this.fallbackBuckets = Caffeine.newBuilder()
                .maximumSize(MAX_ENTRIES)
                .expireAfterWrite(Duration.ofMinutes(maxMinutes))
                .build();
    }

    public void checkAllowed(String username, String clientIp) {
        Instant now = Instant.now(clock);
        String userKey = normalizeKey(username);
        String ipKey = normalizeKey(clientIp);

        checkState(getBucket(SCOPE_LOGIN_USER, userKey), now, "登录失败次数过多，账号已临时锁定",
                "LOGIN_RATE_LIMITED", null, userKey, clientIp, "");
        checkState(getBucket(SCOPE_LOGIN_IP, ipKey), now, "当前网络登录尝试过于频繁",
                "LOGIN_RATE_LIMITED", null, userKey, clientIp, "");
    }

    public void checkIpAllowed(String clientIp, String auditEvent) {
        Instant now = Instant.now(clock);
        String ipKey = normalizeKey(clientIp);
        checkState(getBucket(SCOPE_LOGIN_IP, ipKey), now, "当前网络登录尝试过于频繁",
                auditEvent, null, ipKey, clientIp, "reason=ip_rate_limited ");
    }

    public void recordIpFailure(String clientIp) {
        Instant now = Instant.now(clock);
        String ipKey = normalizeKey(clientIp);
        incrementBucket(SCOPE_LOGIN_IP, ipKey, now,
                Math.max(1, properties.getMaxFailuresPerIp()),
                Duration.ofMinutes(Math.max(1, properties.getIpWindowMinutes())));
    }

    public void checkAndRecordSsoAuthorize(String clientIp) {
        Instant now = Instant.now(clock);
        String ipKey = normalizeKey(clientIp);
        checkState(getBucket(SCOPE_LOGIN_IP, ipKey), now, "当前网络登录尝试过于频繁",
                "SSO_LOGIN_FAILED", null, ipKey, clientIp, "reason=ip_rate_limited ");
        checkState(getBucket(SCOPE_SSO_AUTH_IP, ipKey), now, "单点登录发起过于频繁",
                "SSO_LOGIN_FAILED", null, ipKey, clientIp, "reason=authorize_rate_limited ");
        LoginRateLimitStore.BucketState after = incrementBucket(
                SCOPE_SSO_AUTH_IP, ipKey, now, MAX_SSO_AUTHORIZE_PER_MINUTE + 1, Duration.ofMinutes(1));
        checkState(after, now, "单点登录发起过于频繁",
                "SSO_LOGIN_FAILED", null, ipKey, clientIp, "reason=authorize_rate_limited ");
    }

    public void checkChangePasswordAllowed(Long actorUserId, String username, String clientIp) {
        Instant now = Instant.now(clock);
        String userKey = normalizeKey(username);
        String ipKey = normalizeKey(clientIp);

        checkState(getBucket(SCOPE_LOGIN_USER, userKey), now, "密码修改尝试过于频繁",
                "USER_CHANGE_PASSWORD", actorUserId, userKey, clientIp, "reason=rate_limited ");
        checkState(getBucket(SCOPE_LOGIN_IP, ipKey), now, "当前网络密码修改尝试过于频繁",
                "USER_CHANGE_PASSWORD", actorUserId, userKey, clientIp, "reason=rate_limited ");
    }

    public void recordFailure(String username, String clientIp) {
        Instant now = Instant.now(clock);
        String userKey = normalizeKey(username);
        String ipKey = normalizeKey(clientIp);

        incrementBucket(SCOPE_LOGIN_USER, userKey, now,
                Math.max(1, properties.getMaxFailuresPerUsername()),
                Duration.ofMinutes(Math.max(1, properties.getUsernameLockMinutes())));
        incrementBucket(SCOPE_LOGIN_IP, ipKey, now,
                Math.max(1, properties.getMaxFailuresPerIp()),
                Duration.ofMinutes(Math.max(1, properties.getIpWindowMinutes())));
    }

    public void recordSuccess(String username) {
        clearBucket(SCOPE_LOGIN_USER, normalizeKey(username));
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

    private boolean useSharedStore() {
        return sharedStore != null && (haProperties == null || haProperties.isEnabled());
    }

    private LoginRateLimitStore.BucketState getBucket(String scope, String key) {
        if (useSharedStore()) {
            try {
                Optional<LoginRateLimitStore.BucketState> found = sharedStore.get(scope, key);
                return found.orElse(null);
            } catch (RuntimeException ex) {
                log.warn("读取共享限流状态失败，降级本地缓存: scope={}, error={}", scope, ex.getMessage());
            }
        }
        return fallbackBuckets.getIfPresent(scope + ":" + key);
    }

    private LoginRateLimitStore.BucketState incrementBucket(
            String scope, String key, Instant now, int maxFailures, Duration window) {
        if (useSharedStore()) {
            try {
                return sharedStore.increment(scope, key, now, maxFailures, window);
            } catch (RuntimeException ex) {
                log.warn("更新共享限流状态失败，降级本地缓存: scope={}, error={}", scope, ex.getMessage());
            }
        }
        return fallbackBuckets.asMap().compute(scope + ":" + key, (ignored, current) -> {
            if (current != null && current.lockedUntil() != null && current.lockedUntil().isAfter(now)) {
                return current;
            }
            if (current == null || !current.windowExpiresAt().isAfter(now)) {
                Instant expires = now.plus(window);
                Instant lockedUntil = maxFailures <= 1 ? expires : null;
                return new LoginRateLimitStore.BucketState(1, expires, lockedUntil);
            }
            int nextCount = current.count() + 1;
            Instant lockedUntil = current.lockedUntil();
            Instant expires = current.windowExpiresAt();
            if (nextCount >= maxFailures) {
                lockedUntil = now.plus(window);
                expires = lockedUntil;
            }
            return new LoginRateLimitStore.BucketState(nextCount, expires, lockedUntil);
        });
    }

    private void clearBucket(String scope, String key) {
        fallbackBuckets.invalidate(scope + ":" + key);
        if (useSharedStore()) {
            try {
                sharedStore.clear(scope, key);
            } catch (RuntimeException ex) {
                log.warn("清除共享限流状态失败: scope={}, error={}", scope, ex.getMessage());
            }
        }
    }

    private void checkState(LoginRateLimitStore.BucketState state,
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

    private static String normalizeKey(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return normalized.length() > 128 ? normalized.substring(0, 128) : normalized;
    }

    private static String sanitizeIp(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return SAFE_IP.matcher(trimmed).matches() ? trimmed : null;
    }
}
