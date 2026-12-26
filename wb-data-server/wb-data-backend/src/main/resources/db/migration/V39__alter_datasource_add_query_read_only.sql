ALTER TABLE `datasource`
    ADD COLUMN `query_read_only` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '自助查询仅允许只读语句（不影响离线任务写入）' AFTER `status`;
