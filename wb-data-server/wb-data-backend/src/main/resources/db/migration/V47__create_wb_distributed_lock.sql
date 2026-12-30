CREATE TABLE IF NOT EXISTS wb_distributed_lock (
    lock_name VARCHAR(128) NOT NULL COMMENT '分布式锁标识',
    owner_id VARCHAR(128) NOT NULL COMMENT '持有者实例与租约令牌',
    locked_until DATETIME(3) NOT NULL COMMENT '租约到期时间（UTC）',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (lock_name),
    KEY idx_wb_distributed_lock_until (locked_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='多副本分布式租约锁';
