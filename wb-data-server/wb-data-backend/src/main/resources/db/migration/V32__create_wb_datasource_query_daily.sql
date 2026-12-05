CREATE TABLE IF NOT EXISTS `wb_datasource_query_daily` (
    `id` BIGINT AUTO_INCREMENT PRIMARY KEY,
    `group_id` BIGINT NOT NULL COMMENT '项目组 ID',
    `datasource_id` BIGINT NOT NULL COMMENT '数据源 ID',
    `stat_date` DATE NOT NULL COMMENT '统计日期',
    `query_count` INT NOT NULL DEFAULT 0 COMMENT '当日自助查询执行次数',
    `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY `uk_dqd_group_ds_date` (`group_id`, `datasource_id`, `stat_date`),
    KEY `idx_dqd_group_date` (`group_id`, `stat_date`),
    CONSTRAINT `fk_dqd_group` FOREIGN KEY (`group_id`) REFERENCES `wb_project_group` (`id`) ON DELETE CASCADE,
    CONSTRAINT `fk_dqd_datasource` FOREIGN KEY (`datasource_id`) REFERENCES `datasource` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='自助查询数据源日级调用计数';
