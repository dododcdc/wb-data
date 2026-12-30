CREATE TABLE IF NOT EXISTS wb_user_identity (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '关联本地 wb_user.id',
    provider VARCHAR(64) NOT NULL COMMENT '外部认证源标识，如 oidc',
    external_subject VARCHAR(255) NOT NULL COMMENT '外部身份唯一标识（OIDC sub）',
    external_username VARCHAR(128) NULL COMMENT '外部登录名或邮箱快照',
    external_display_name VARCHAR(128) NULL COMMENT '外部展示名快照',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_wb_user_identity_provider_sub (provider, external_subject),
    UNIQUE KEY uk_wb_user_identity_provider_user (provider, user_id),
    KEY idx_wb_user_identity_user (user_id),
    CONSTRAINT fk_wb_user_identity_user FOREIGN KEY (user_id) REFERENCES wb_user (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='外部身份绑定关系';
