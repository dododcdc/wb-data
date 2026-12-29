CREATE TABLE IF NOT EXISTS wb_auth_session (
    token_hash CHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    auth_version BIGINT NOT NULL DEFAULT 0,
    expires_at DATETIME NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (token_hash),
    KEY idx_wb_auth_session_user (user_id),
    KEY idx_wb_auth_session_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
