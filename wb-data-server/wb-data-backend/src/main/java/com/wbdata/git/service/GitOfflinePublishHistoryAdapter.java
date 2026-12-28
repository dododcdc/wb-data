package com.wbdata.git.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.wbdata.git.entity.WbGitSyncConfig;
import com.wbdata.git.entity.WbOfflinePublishFlow;
import com.wbdata.git.entity.WbOfflinePublishRecord;
import com.wbdata.git.mapper.WbGitSyncConfigMapper;
import com.wbdata.git.mapper.WbOfflinePublishFlowMapper;
import com.wbdata.git.mapper.WbOfflinePublishRecordMapper;
import com.wbdata.offline.repo.service.OfflinePublishHistoryPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * offline 域发布历史端口的适配器：将推送记录写入与分支同步状态查询桥接到 git 模块。
 */
@Service
@RequiredArgsConstructor
public class GitOfflinePublishHistoryAdapter implements OfflinePublishHistoryPort {

    private static final int FLOW_INSERT_BATCH_SIZE = 500;

    private final OfflinePublishRecordService publishRecordService;
    private final WbOfflinePublishRecordMapper publishRecordMapper;
    private final WbGitSyncConfigMapper syncConfigMapper;
    @Nullable
    private WbOfflinePublishFlowMapper publishFlowMapper;

    @Autowired(required = false)
    public void setPublishFlowMapper(@Nullable WbOfflinePublishFlowMapper publishFlowMapper) {
        this.publishFlowMapper = publishFlowMapper;
    }

    @Override
    public Long recordPush(Long groupId, Long pushedBy, String branch, String beforeSha, String afterSha) {
        WbOfflinePublishRecord record = publishRecordService.recordPush(groupId, pushedBy, branch, beforeSha, afterSha);
        return record.getId();
    }

    @Override
    @Transactional
    public Long recordPushWithFlows(Long groupId,
                                    Long pushedBy,
                                    String branch,
                                    String beforeSha,
                                    String afterSha,
                                    Map<String, String> flowPathToAttributedSha) {
        boolean indexed = publishFlowMapper != null;
        WbOfflinePublishRecord record = publishRecordService.recordPush(
                groupId, pushedBy, branch, beforeSha, afterSha, indexed);
        if (indexed && record.getId() != null && flowPathToAttributedSha != null && !flowPathToAttributedSha.isEmpty()) {
            insertFlowEntries(record.getId(), groupId, branch, flowPathToAttributedSha);
        }
        return record.getId();
    }

    @Override
    @Nullable
    public OfflinePublishHistoryPort.ExistingPublishRecord findPublishRecord(Long groupId, String branch, String afterSha) {
        if (groupId == null || branch == null || afterSha == null) {
            return null;
        }
        List<WbOfflinePublishRecord> found = publishRecordMapper.selectList(
                new LambdaQueryWrapper<WbOfflinePublishRecord>()
                        .eq(WbOfflinePublishRecord::getGroupId, groupId)
                        .eq(WbOfflinePublishRecord::getBranch, branch)
                        .eq(WbOfflinePublishRecord::getAfterSha, afterSha)
                        .orderByDesc(WbOfflinePublishRecord::getId)
                        .last("LIMIT 1"));
        if (found == null || found.isEmpty()) {
            return null;
        }
        WbOfflinePublishRecord record = found.get(0);
        boolean triggered = record.getSyncExecutionId() != null
                && ("RUNNING".equals(record.getSyncStatus()) || "SUCCESS".equals(record.getSyncStatus()));
        return new OfflinePublishHistoryPort.ExistingPublishRecord(record.getId(), triggered);
    }

    @Override
    public OfflinePublishHistoryPort.PushSyncStatus resolvePostPushSync(Long groupId,
                                                                       String branch,
                                                                       @Nullable Long publishRecordId,
                                                                       boolean eventPublished,
                                                                       @Nullable String listenerError) {
        String normalizedBranch = branch == null ? "" : branch.trim();
        WbGitSyncConfig config = syncConfigMapper.selectOne(new LambdaQueryWrapper<WbGitSyncConfig>()
                .eq(WbGitSyncConfig::getGroupId, groupId)
                .eq(WbGitSyncConfig::getBranch, normalizedBranch));
        boolean syncEnabled = config != null && Boolean.TRUE.equals(config.getEnabled());
        if (!syncEnabled) {
            return new OfflinePublishHistoryPort.PushSyncStatus(false, false, null);
        }
        WbOfflinePublishRecord record = publishRecordId == null ? null : publishRecordMapper.selectById(publishRecordId);
        if (record != null && record.getSyncExecutionId() != null
                && ("RUNNING".equals(record.getSyncStatus()) || "SUCCESS".equals(record.getSyncStatus()))) {
            return new OfflinePublishHistoryPort.PushSyncStatus(true, true, null);
        }
        if (record == null) {
            String branchSyncStatus = config.getLastSyncStatus();
            if (eventPublished && branchSyncStatus != null
                    && ("RUNNING".equals(branchSyncStatus)
                    || "SUCCESS".equals(branchSyncStatus)
                    || "CREATED".equals(branchSyncStatus)
                    || "QUEUED".equals(branchSyncStatus))) {
                return new OfflinePublishHistoryPort.PushSyncStatus(true, true, null);
            }
            if ("FAILED_TO_TRIGGER".equals(branchSyncStatus)
                    && config.getLastSyncMessage() != null && !config.getLastSyncMessage().isBlank()) {
                return new OfflinePublishHistoryPort.PushSyncStatus(true, false, config.getLastSyncMessage());
            }
        }
        String reason = record != null && record.getSyncMessage() != null && !record.getSyncMessage().isBlank()
                ? record.getSyncMessage()
                : (listenerError != null && !listenerError.isBlank() ? listenerError : null);
        return new OfflinePublishHistoryPort.PushSyncStatus(true, false, reason);
    }

    @Override
    @Transactional
    public void recordPublishFlows(Long publishRecordId,
                                   Long groupId,
                                   String branch,
                                   Map<String, String> flowPathToAttributedSha) {
        if (publishFlowMapper == null || publishRecordId == null) {
            return;
        }
        if (flowPathToAttributedSha != null && !flowPathToAttributedSha.isEmpty()) {
            insertFlowEntries(publishRecordId, groupId, branch, flowPathToAttributedSha);
        }
        publishRecordMapper.update(
                null,
                new LambdaUpdateWrapper<WbOfflinePublishRecord>()
                        .eq(WbOfflinePublishRecord::getId, publishRecordId)
                        .set(WbOfflinePublishRecord::getFlowsIndexed, true)
        );
    }

    @Override
    public BranchPublishHistory loadBranchPublishHistory(Long groupId, String branch) {
        SyncDeploymentState deploymentState = loadDeploymentState(groupId, branch);

        List<WbOfflinePublishRecord> records = publishRecordMapper.selectList(
                new LambdaQueryWrapper<WbOfflinePublishRecord>()
                        .eq(WbOfflinePublishRecord::getGroupId, groupId)
                        .eq(WbOfflinePublishRecord::getBranch, branch)
                        .eq(WbOfflinePublishRecord::getSyncEnabledAtPush, true)
                        .orderByAsc(WbOfflinePublishRecord::getPushedAt)
                        .orderByAsc(WbOfflinePublishRecord::getCreatedAt)
                        .orderByAsc(WbOfflinePublishRecord::getId));

        List<PublishEntry> entries = records.stream()
                .map(this::toPublishEntry)
                .toList();

        return new BranchPublishHistory(deploymentState, entries);
    }

    @Override
    @Nullable
    public FlowPublishHistory loadFlowPublishHistory(Long groupId, String branch, String flowPath) {
        if (publishFlowMapper == null) {
            return null;
        }
        SyncDeploymentState deploymentState = loadDeploymentState(groupId, branch);
        List<WbOfflinePublishRecord> unindexed = publishRecordMapper.selectList(
                new LambdaQueryWrapper<WbOfflinePublishRecord>()
                        .eq(WbOfflinePublishRecord::getGroupId, groupId)
                        .eq(WbOfflinePublishRecord::getBranch, branch)
                        .eq(WbOfflinePublishRecord::getSyncEnabledAtPush, true)
                        .eq(WbOfflinePublishRecord::getFlowsIndexed, false)
                        .orderByAsc(WbOfflinePublishRecord::getPushedAt)
                        .orderByAsc(WbOfflinePublishRecord::getCreatedAt)
                        .orderByAsc(WbOfflinePublishRecord::getId));
        List<WbOfflinePublishFlowMapper.PublishedFlowRow> indexedRows =
                publishFlowMapper.findPublishedFlows(groupId, branch, flowPath);

        List<FlowPublishEntry> flowEntries = indexedRows == null ? List.of() : indexedRows.stream()
                .map(row -> new FlowPublishEntry(
                        row.publishRecordId(),
                        row.beforeSha(),
                        row.afterSha(),
                        row.pushedAt(),
                        row.syncStatus(),
                        row.attributedSha()))
                .toList();
        List<PublishEntry> unindexedEntries = unindexed == null ? List.of() : unindexed.stream()
                .map(this::toPublishEntry)
                .toList();
        return new FlowPublishHistory(deploymentState, flowEntries, unindexedEntries);
    }

    private SyncDeploymentState loadDeploymentState(Long groupId, String branch) {
        WbGitSyncConfig syncConfig = syncConfigMapper.selectOne(new LambdaQueryWrapper<WbGitSyncConfig>()
                .eq(WbGitSyncConfig::getGroupId, groupId)
                .eq(WbGitSyncConfig::getBranch, branch));
        return syncConfig == null
                ? null
                : new SyncDeploymentState(syncConfig.getDeploymentEvidence(), syncConfig.getLastDeployedSha());
    }

    private PublishEntry toPublishEntry(WbOfflinePublishRecord record) {
        return new PublishEntry(
                record.getId(),
                record.getBeforeSha(),
                record.getAfterSha(),
                record.getPushedAt(),
                record.getSyncStatus()
        );
    }

    private void insertFlowEntries(Long publishRecordId,
                                   Long groupId,
                                   String branch,
                                   Map<String, String> flowPathToAttributedSha) {
        List<WbOfflinePublishFlow> items = new ArrayList<>(flowPathToAttributedSha.size());
        for (Map.Entry<String, String> entry : flowPathToAttributedSha.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()
                    || entry.getValue() == null || entry.getValue().isBlank()) {
                continue;
            }
            WbOfflinePublishFlow row = new WbOfflinePublishFlow();
            row.setPublishRecordId(publishRecordId);
            row.setGroupId(groupId);
            row.setBranch(branch);
            row.setFlowPath(entry.getKey());
            row.setAttributedSha(entry.getValue());
            items.add(row);
        }
        for (int start = 0; start < items.size(); start += FLOW_INSERT_BATCH_SIZE) {
            List<WbOfflinePublishFlow> slice = items.subList(start, Math.min(start + FLOW_INSERT_BATCH_SIZE, items.size()));
            publishFlowMapper.insertBatchIgnore(slice);
        }
    }
}
