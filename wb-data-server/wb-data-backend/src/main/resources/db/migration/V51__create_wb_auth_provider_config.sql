-- V51: 系统登录认证配置表与全局登录策略表（支持飞书、钉钉、企业微信、标准 OIDC 动态配置）

CREATE TABLE IF NOT EXISTS wb_auth_settings (
    setting_key VARCHAR(64) NOT NULL PRIMARY KEY COMMENT '配置键（固定 global）',
    allow_local_login TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否允许本地用户名密码登录',
    updated_by BIGINT NULL COMMENT '最后更新人用户 ID',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='全局认证登录策略';

CREATE TABLE IF NOT EXISTS wb_auth_provider_config (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    provider_key VARCHAR(64) NOT NULL COMMENT '认证源唯一标识（用于回调路径与外部身份绑定）',
    protocol VARCHAR(32) NOT NULL COMMENT '协议类型: FEISHU | DINGTALK | WECOM | OIDC',
    display_name VARCHAR(128) NOT NULL COMMENT '登录页按钮展示名称',
    enabled TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否启用',
    sort_order INT NOT NULL DEFAULT 100 COMMENT '登录页展示排序（越小越靠前）',
    client_id VARCHAR(255) NULL COMMENT 'App ID / Client ID / Corp ID',
    client_secret_enc TEXT NULL COMMENT 'AES-256-GCM 加密后的 App Secret / Client Secret',
    redirect_uri VARCHAR(512) NULL COMMENT 'OAuth2 / OIDC 回调地址',
    config_json TEXT NULL COMMENT '协议特有非敏感配置 JSON（如 domain/corpId/agentId/issuerUri 等）',
    auto_link_by_username TINYINT(1) NOT NULL DEFAULT 1 COMMENT '首次登录是否按用户名自动绑定已有本地账号',
    auto_create_user TINYINT(1) NOT NULL DEFAULT 0 COMMENT '未命中本地账号时是否自动创建新账号',
    created_by BIGINT NULL COMMENT '创建人用户 ID',
    updated_by BIGINT NULL COMMENT '最后更新人用户 ID',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_wb_auth_provider_key (provider_key),
    INDEX idx_wb_auth_provider_enabled_sort (enabled, sort_order, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='外部身份认证源配置';
