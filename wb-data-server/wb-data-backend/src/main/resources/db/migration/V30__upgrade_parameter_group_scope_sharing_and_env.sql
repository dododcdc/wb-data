ALTER TABLE `wb_parameter_group`
    DROP FOREIGN KEY `fk_wb_parameter_group_group`,
    DROP INDEX `uk_wb_parameter_group_group_code`,
    DROP INDEX `idx_wb_parameter_group_group_status`,
    DROP INDEX `idx_wb_parameter_group_group_owner`;

ALTER TABLE `wb_parameter_group`
    MODIFY COLUMN `group_id` BIGINT NULL COMMENT '所属项目组 ID；scope=GLOBAL 时为 NULL',
    ADD COLUMN `scope` VARCHAR(16) NOT NULL DEFAULT 'GROUP' COMMENT 'GLOBAL / GROUP' AFTER `id`,
    ADD COLUMN `scope_group_id` BIGINT NOT NULL DEFAULT 0 COMMENT '唯一索引辅助列：GROUP 等于 group_id，GLOBAL 为 0' AFTER `group_id`,
    ADD COLUMN `visibility` VARCHAR(24) NOT NULL DEFAULT 'PRIVATE' COMMENT 'PRIVATE / SHARED_GROUPS / ALL_GROUPS' AFTER `status`;

UPDATE `wb_parameter_group`
SET `scope_group_id` = COALESCE(`group_id`, 0);

ALTER TABLE `wb_parameter_group`
    ADD UNIQUE KEY `uk_wb_pg_scope_group_code` (`scope`, `scope_group_id`, `code`),
    ADD KEY `idx_wb_pg_scope_group_status` (`scope`, `scope_group_id`, `status`),
    ADD KEY `idx_wb_pg_group_owner` (`group_id`, `owner_user_id`),
    ADD CONSTRAINT `fk_wb_parameter_group_group` FOREIGN KEY (`group_id`) REFERENCES `wb_project_group` (`id`) ON DELETE CASCADE;

UPDATE `wb_parameter_group`
SET `visibility` = 'ALL_GROUPS'
WHERE `scope` = 'GLOBAL';

CREATE TABLE IF NOT EXISTS `wb_parameter_group_share` (
    `id` BIGINT AUTO_INCREMENT PRIMARY KEY,
    `parameter_group_id` BIGINT NOT NULL COMMENT '被共享的参数组 ID（仅 scope=GROUP）',
    `target_group_id` BIGINT NOT NULL COMMENT '被授权只读引用的目标项目组 ID',
    `created_by` BIGINT NOT NULL COMMENT '授权操作人 ID',
    `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY `uk_wb_pg_share_pg_target` (`parameter_group_id`, `target_group_id`),
    KEY `idx_wb_pg_share_target` (`target_group_id`),
    CONSTRAINT `fk_wb_pg_share_pg` FOREIGN KEY (`parameter_group_id`) REFERENCES `wb_parameter_group` (`id`) ON DELETE CASCADE,
    CONSTRAINT `fk_wb_pg_share_target_group` FOREIGN KEY (`target_group_id`) REFERENCES `wb_project_group` (`id`) ON DELETE CASCADE,
    CONSTRAINT `fk_wb_pg_share_created_by` FOREIGN KEY (`created_by`) REFERENCES `wb_user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='参数组跨项目组只读共享白名单';

ALTER TABLE `wb_parameter_definition`
    ADD COLUMN `env_values` JSON NULL COMMENT '非 prod 环境常量覆写值，如 {"dev":"dev_ads","uat":"uat_ads"}；仅 CONSTANT 使用' AFTER `constant_value`;
