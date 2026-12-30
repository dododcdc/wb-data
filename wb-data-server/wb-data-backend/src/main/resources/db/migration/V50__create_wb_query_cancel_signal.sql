CREATE TABLE IF NOT EXISTS wb_query_cancel_signal (
    query_id VARCHAR(64) NOT NULL COMMENT '交互式查询唯一标识',
    requester_user_id BIGINT NOT NULL COMMENT '发起取消的用户 ID',
    requester_is_admin TINYINT(1) NOT NULL DEFAULT 0 COMMENT '发起取消者是否为 SYSTEM_ADMIN',
    expires_at DATETIME(3) NOT NULL COMMENT '信令过期时间（UTC）',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (query_id, requester_user_id),
    KEY idx_wb_query_cancel_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='跨副本交互式慢 SQL 取消信令表';
