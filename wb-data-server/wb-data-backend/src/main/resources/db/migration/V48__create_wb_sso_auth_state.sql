CREATE TABLE IF NOT EXISTS wb_sso_auth_state (
    state VARCHAR(128) NOT NULL COMMENT 'OIDC 一次性 state 参数',
    provider_id VARCHAR(64) NOT NULL COMMENT '外部认证源 ID',
    nonce VARCHAR(128) NOT NULL COMMENT 'OIDC id_token nonce',
    code_verifier VARCHAR(128) NOT NULL COMMENT 'PKCE code_verifier',
    browser_binding_token VARCHAR(128) NOT NULL COMMENT '防 Login CSRF 浏览器绑定令牌',
    return_to VARCHAR(512) NOT NULL DEFAULT '/' COMMENT '登录后跳转路径',
    expires_at DATETIME(3) NOT NULL COMMENT '过期时间（UTC）',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (state),
    KEY idx_wb_sso_auth_state_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='跨副本共享的 OIDC 一次性授权事务状态';
