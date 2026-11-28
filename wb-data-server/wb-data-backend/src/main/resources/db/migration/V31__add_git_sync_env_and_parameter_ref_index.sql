ALTER TABLE `wb_git_sync_config`
    ADD COLUMN `env_code` VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'dev' COMMENT '目标运行环境（main 固定 prod，其余默认 dev）' AFTER `branch`,
    ADD KEY `idx_wb_git_sync_group_env_enabled` (`group_id`, `env_code`, `enabled`),
    ADD CONSTRAINT `fk_wb_git_sync_env` FOREIGN KEY (`env_code`) REFERENCES `wb_runtime_environment` (`code`);

UPDATE `wb_git_sync_config`
SET `env_code` = 'prod'
WHERE `branch` = 'main';

UPDATE `wb_git_sync_config`
SET `env_code` = 'dev'
WHERE `branch` <> 'main';

CREATE TABLE IF NOT EXISTS `wb_offline_flow_parameter_ref` (
    `id` BIGINT AUTO_INCREMENT PRIMARY KEY,
    `flow_index_id` BIGINT NOT NULL COMMENT '所属任务索引 ID',
    `flow_group_id` BIGINT NOT NULL COMMENT '引用方任务所属项目组 ID',
    `flow_path` VARCHAR(512) NOT NULL COMMENT '引用方任务路径',
    `branch` VARCHAR(255) NOT NULL DEFAULT 'main' COMMENT '引用方分支',
    `param_scope` VARCHAR(16) NOT NULL COMMENT 'GLOBAL / GROUP',
    `source_group_id` BIGINT NULL COMMENT '参数组来源项目组 ID（GLOBAL 为 NULL）',
    `param_group_code` VARCHAR(64) NOT NULL COMMENT '参数组代码',
    `bound_version` INT NOT NULL COMMENT '当前绑定的快照版本',
    KEY `idx_ofpr_target` (`param_scope`, `source_group_id`, `param_group_code`),
    KEY `idx_ofpr_flow_index` (`flow_index_id`),
    CONSTRAINT `fk_ofpr_flow_index` FOREIGN KEY (`flow_index_id`) REFERENCES `wb_offline_flow_index` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='离线任务参数组绑定引用索引（支持跨组反查）';
