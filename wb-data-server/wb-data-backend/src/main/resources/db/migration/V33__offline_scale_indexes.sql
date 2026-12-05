ALTER TABLE `wb_offline_flow_index`
    ADD COLUMN `parent_dir` VARCHAR(512) NOT NULL DEFAULT '_flows' COMMENT '直接父目录路径（根目录任务为 _flows）' AFTER `flow_path`,
    ADD KEY `idx_ofi_group_branch_parent` (`group_id`, `branch`, `parent_dir`),
    ADD KEY `idx_ofi_parse_group_branch_flow` (`parse_status`, `group_id`, `branch`, `flow_id`);

UPDATE `wb_offline_flow_index`
SET `parent_dir` = CASE
    WHEN `flow_path` LIKE '_flows/%/%/flow.yaml' THEN
        LEFT(
            LEFT(`flow_path`, CHAR_LENGTH(`flow_path`) - 10),
            CHAR_LENGTH(LEFT(`flow_path`, CHAR_LENGTH(`flow_path`) - 10))
                - CHAR_LENGTH(SUBSTRING_INDEX(LEFT(`flow_path`, CHAR_LENGTH(`flow_path`) - 10), '/', -1))
                - 1
        )
    ELSE '_flows'
END;

CREATE TABLE IF NOT EXISTS `wb_offline_folder_index` (
    `id` BIGINT AUTO_INCREMENT PRIMARY KEY,
    `group_id` BIGINT NOT NULL COMMENT '项目组 ID',
    `branch` VARCHAR(191) NOT NULL DEFAULT 'main' COMMENT '所属 Git 分支',
    `folder_path` VARCHAR(512) NOT NULL COMMENT '目录相对路径（如 _flows/a/b）',
    `parent_dir` VARCHAR(512) NOT NULL COMMENT '直接父目录路径（根目录为 _flows）',
    `name` VARCHAR(255) NOT NULL COMMENT '目录名称',
    UNIQUE KEY `uk_ofold_group_branch_path` (`group_id`, `branch`, `folder_path`),
    KEY `idx_ofold_group_branch_parent` (`group_id`, `branch`, `parent_dir`),
    CONSTRAINT `fk_ofold_group` FOREIGN KEY (`group_id`) REFERENCES `wb_project_group` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='离线任务目录树索引';

CREATE TABLE IF NOT EXISTS `wb_offline_flow_datasource_ref` (
    `id` BIGINT AUTO_INCREMENT PRIMARY KEY,
    `flow_index_id` BIGINT NOT NULL COMMENT '所属任务索引 ID',
    `group_id` BIGINT NOT NULL COMMENT '项目组 ID',
    `branch` VARCHAR(191) NOT NULL DEFAULT 'main' COMMENT '所属 Git 分支',
    `datasource_id` BIGINT NOT NULL COMMENT '引用的数据源 ID',
    UNIQUE KEY `uk_ofdr_flow_ds` (`flow_index_id`, `datasource_id`),
    KEY `idx_ofdr_group_branch_ds` (`group_id`, `branch`, `datasource_id`),
    CONSTRAINT `fk_ofdr_flow_index` FOREIGN KEY (`flow_index_id`) REFERENCES `wb_offline_flow_index` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='离线任务数据源引用索引';

CREATE TABLE IF NOT EXISTS `wb_offline_publish_flow` (
    `id` BIGINT AUTO_INCREMENT PRIMARY KEY,
    `publish_record_id` BIGINT NOT NULL COMMENT '关联发布记录 ID',
    `group_id` BIGINT NOT NULL COMMENT '项目组 ID',
    `branch` VARCHAR(191) NOT NULL COMMENT 'Git 分支名',
    `flow_path` VARCHAR(512) NOT NULL COMMENT '任务相对路径（如 _flows/foo/flow.yaml）',
    `attributed_sha` VARCHAR(64) NOT NULL COMMENT '归属提交 SHA',
    UNIQUE KEY `uk_opf_record_flow` (`publish_record_id`, `flow_path`),
    KEY `idx_opf_group_branch_flow` (`group_id`, `branch`, `flow_path`, `publish_record_id`),
    CONSTRAINT `fk_opf_publish_record` FOREIGN KEY (`publish_record_id`) REFERENCES `wb_offline_publish_record` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='离线任务发布版本关联索引';

ALTER TABLE `wb_offline_publish_record`
    ADD COLUMN `flows_indexed` BOOLEAN NOT NULL DEFAULT FALSE COMMENT '是否已回填 wb_offline_publish_flow' AFTER `sync_message`;
