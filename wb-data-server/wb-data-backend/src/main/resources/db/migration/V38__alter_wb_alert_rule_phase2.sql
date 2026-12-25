ALTER TABLE `wb_alert_rule`
    ADD COLUMN `on_sla_breach` TINYINT(1) NOT NULL DEFAULT 0 COMMENT 'SLA 截止时间未完成告警' AFTER `on_killed`,
    ADD COLUMN `sla_deadline_time` VARCHAR(5) NULL COMMENT '每日 SLA 截止时间（HH:mm，按任务运行时区解释）' AFTER `on_sla_breach`,
    ADD COLUMN `on_git_sync_failed` TINYINT(1) NOT NULL DEFAULT 0 COMMENT 'Git 同步 Kestra 失败告警' AFTER `sla_deadline_time`,
    ADD COLUMN `cooldown_minutes` INT NULL COMMENT '冷却静默时间（分钟，NULL 表示不冷却）' AFTER `mention_owner`,
    ADD COLUMN `quiet_hours_start` VARCHAR(5) NULL COMMENT '免打扰开始时间（HH:mm）' AFTER `cooldown_minutes`,
    ADD COLUMN `quiet_hours_end` VARCHAR(5) NULL COMMENT '免打扰结束时间（HH:mm）' AFTER `quiet_hours_start`,
    ADD COLUMN `quiet_hours_timezone` VARCHAR(64) NULL COMMENT '免打扰时区（IANA，默认 Asia/Shanghai）' AFTER `quiet_hours_end`;

ALTER TABLE `wb_alert_delivery_log`
    ADD KEY `idx_alert_delivery_cooldown` (`group_id`, `rule_id`, `channel_id`, `event_type`, `branch`, `flow_id`, `triggered_at`);
