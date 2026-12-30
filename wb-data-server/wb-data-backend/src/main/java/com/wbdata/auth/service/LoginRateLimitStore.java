package com.wbdata.auth.service;

import org.springframework.lang.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * 登录与 SSO 防爆破限流状态存储端口（默认 MySQL 多副本共享实现；测试可降级内存实现）。
 */
public interface LoginRateLimitStore {

    enum RateLimitScope {
        LOGIN_USER,
        LOGIN_IP,
        SSO_AUTH_IP
    }

    record BucketState(int count, Instant windowExpiresAt, Instant lockedUntil) {

        /**
         * 统一推进限流桶状态：已锁定时不延长锁定期，窗口过期时重置计数，达到上限时触发锁定。
         */
        public static BucketState advance(
                @Nullable BucketState current,
                Instant now,
                int maxHits,
                Duration window) {
            if (current != null && current.lockedUntil() != null && current.lockedUntil().isAfter(now)) {
                return current;
            }
            if (current == null || current.count() <= 0 || !current.windowExpiresAt().isAfter(now)) {
                Instant expires = now.plus(window);
                Instant lockedUntil = maxHits <= 1 ? expires : null;
                return new BucketState(1, expires, lockedUntil);
            }
            int nextCount = current.count() + 1;
            Instant lockedUntil = current.lockedUntil();
            Instant expires = current.windowExpiresAt();
            if (nextCount >= maxHits) {
                lockedUntil = now.plus(window);
                expires = lockedUntil;
            }
            return new BucketState(nextCount, expires, lockedUntil);
        }
    }

    Optional<BucketState> get(RateLimitScope scope, String key);

    BucketState increment(RateLimitScope scope, String key, Instant now, int maxHits, Duration window);

    void clear(RateLimitScope scope, String key);
}
