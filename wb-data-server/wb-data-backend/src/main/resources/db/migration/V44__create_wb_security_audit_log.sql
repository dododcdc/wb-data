CREATE TABLE IF NOT EXISTS wb_security_audit_log (
    id BIGINT NOT NULL AUTO_INCREMENT,
    event VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NULL,
    target VARCHAR(256) NOT NULL,
    result VARCHAR(32) NOT NULL,
    detail VARCHAR(512) NOT NULL,
    trace_id VARCHAR(64) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_wb_audit_created (created_at),
    KEY idx_wb_audit_event_created (event, created_at),
    KEY idx_wb_audit_actor_created (actor_user_id, created_at),
    KEY idx_wb_audit_result_created (result, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
