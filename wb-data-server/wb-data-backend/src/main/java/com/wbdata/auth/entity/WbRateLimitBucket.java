package com.wbdata.auth.entity;

import lombok.Data;

import java.time.LocalDateTime;

@Data
public class WbRateLimitBucket {

    private String scope;

    private String bucketKey;

    private Integer hitCount;

    private LocalDateTime windowExpiresAt;

    private LocalDateTime lockedUntil;

    private LocalDateTime updatedAt;
}
