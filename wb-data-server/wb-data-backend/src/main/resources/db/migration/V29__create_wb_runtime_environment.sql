CREATE TABLE IF NOT EXISTS `wb_runtime_environment` (
    `id` BIGINT AUTO_INCREMENT PRIMARY KEY,
    `code` VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '环境标识，如 prod / dev / uat',
    `name` VARCHAR(64) NOT NULL COMMENT '展示名称，如 生产环境 / 测试环境',
    `description` VARCHAR(255) NULL COMMENT '环境说明',
    `is_prod` BOOLEAN NOT NULL DEFAULT FALSE COMMENT '是否生产主环境（全局仅 prod 为 true）',
    `is_default_debug` BOOLEAN NOT NULL DEFAULT FALSE COMMENT '是否画布调试默认环境',
    `is_builtin` BOOLEAN NOT NULL DEFAULT FALSE COMMENT '是否内置环境（内置不可删除）',
    `status` VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / ARCHIVED',
    `sort_order` INT NOT NULL DEFAULT 0 COMMENT '排序值',
    `created_by` BIGINT NULL COMMENT '创建人 ID',
    `updated_by` BIGINT NULL COMMENT '最后更新人 ID',
    `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY `uk_wb_runtime_env_code` (`code`),
    KEY `idx_wb_runtime_env_status_order` (`status`, `sort_order`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='系统级运行环境字典';

INSERT INTO `wb_runtime_environment` (`code`, `name`, `description`, `is_prod`, `is_default_debug`, `is_builtin`, `status`, `sort_order`)
VALUES
    ('prod', '生产环境', '正式发布与 main 分支调度使用的生产环境', TRUE, FALSE, TRUE, 'ACTIVE', 0),
    ('dev', '测试环境', '默认开发调试与测试分支调度使用的测试环境', FALSE, TRUE, TRUE, 'ACTIVE', 10);
