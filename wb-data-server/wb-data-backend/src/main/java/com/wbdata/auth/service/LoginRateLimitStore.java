package com.wbdata.auth.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * 登录与 SSO 防爆破限流状态存储端口（默认 MySQL 多副本共享实现；测试可降级内存实现）。
 */
public interface LoginRateLimitStore {

    record BucketState(int count, Instant windowExpiresAt, Instant lockedUntil) {
    }

    Optional<BucketState> get(String scope, String key);

    BucketState increment(String scope, String key, Instant now, int maxHits, Duration window);

    void clear(String scope, String key);
}
