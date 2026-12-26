ALTER TABLE wb_backfill_batch
    ADD COLUMN root_flow_ids_json TEXT NULL COMMENT '多起点任务 Flow ID 列表 JSON' AFTER root_flow_path;

ALTER TABLE wb_backfill_item
    ADD COLUMN item_key VARCHAR(192) NULL COMMENT '批次内实例唯一键：flowId@plannedTime' AFTER namespace,
    ADD COLUMN upstream_item_keys_json TEXT NULL COMMENT '同批次内直接上游实例键列表 JSON（支持跨周期精确对齐）' AFTER upstream_flow_ids_json;
