CREATE TABLE IF NOT EXISTS wb_rate_limit_bucket (
    scope VARCHAR(32) NOT NULL COMMENT '限流维度: LOGIN_USER / LOGIN_IP / SSO_AUTH_IP',
    bucket_key VARCHAR(128) NOT NULL COMMENT '归一化限流键（用户名或 IP）',
    hit_count INT NOT NULL DEFAULT 0 COMMENT '窗口内累计次数',
    window_expires_at DATETIME(3) NOT NULL COMMENT '统计窗口过期时间（UTC）',
    locked_until DATETIME(3) NULL COMMENT '锁定截止时间（UTC）',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (scope, bucket_key),
    KEY idx_wb_rate_limit_window (window_expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='跨副本共享的登录与 SSO 限流桶';
