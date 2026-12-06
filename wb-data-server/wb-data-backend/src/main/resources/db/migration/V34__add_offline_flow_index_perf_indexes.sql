ALTER TABLE `wb_offline_flow_index`
    ADD KEY `idx_ofi_owner_group_path` (`owner_user_id`, `group_id`, `flow_path`),
    ADD KEY `idx_ofi_group_flow_id` (`group_id`, `flow_id`);
