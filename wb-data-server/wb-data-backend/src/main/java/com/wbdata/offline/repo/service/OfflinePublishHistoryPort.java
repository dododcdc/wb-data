package com.wbdata.offline.repo.service;

import org.springframework.lang.Nullable;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * offline 域对发布记录与同步部署状态的窄端口：隔离 git 持久层与同步状态实体，
 * 由 git 包的 GitOfflinePublishHistoryAdapter 实现。
 */
public interface OfflinePublishHistoryPort {

    record SyncDeploymentState(String deploymentEvidence, String lastDeployedSha) {}

    record PublishEntry(Long id, String beforeSha, String afterSha, LocalDateTime pushedAt, String syncStatus) {}

    record BranchPublishHistory(SyncDeploymentState deploymentState, List<PublishEntry> records) {}

    record FlowPublishEntry(
            Long id,
            String beforeSha,
            String afterSha,
            LocalDateTime pushedAt,
            String syncStatus,
            String attributedSha
    ) {}

    record FlowPublishHistory(
            SyncDeploymentState deploymentState,
            List<FlowPublishEntry> records,
            List<PublishEntry> unindexedRecords
    ) {}

    /** 记录一次成功推送并返回发布记录 ID */
    Long recordPush(Long groupId, Long pushedBy, String branch, String beforeSha, String afterSha);

    /** 记录一次成功推送及其变更任务归属索引并返回发布记录 ID */
    default Long recordPushWithFlows(Long groupId,
                                     Long pushedBy,
                                     String branch,
                                     String beforeSha,
                                     String afterSha,
                                     Map<String, String> flowPathToAttributedSha) {
        return recordPush(groupId, pushedBy, branch, beforeSha, afterSha);
    }

    /** 回填某条历史推送记录的任务归属索引 */
    default void recordPublishFlows(Long publishRecordId,
                                    Long groupId,
                                    String branch,
                                    Map<String, String> flowPathToAttributedSha) {
    }

    record PushSyncStatus(boolean syncEnabled, boolean syncTriggered, String failureReason) {}

    /**
     * 推送已完成到远端后，解析自动同步是否开启、是否成功触发及失败原因；默认实现表示未开启自动同步。
     */
    default PushSyncStatus resolvePostPushSync(Long groupId,
                                               String branch,
                                               @Nullable Long publishRecordId,
                                               boolean eventPublished,
                                               @Nullable String listenerError) {
        return new PushSyncStatus(false, false, null);
    }

    /** 查询指定项目组和分支的同步部署状态及已启用同步的推送记录 */
    BranchPublishHistory loadBranchPublishHistory(Long groupId, String branch);

    /** 按任务路径查询已索引的发布记录与待回填记录；返回 null 时回退到全分支查询 */
    @Nullable
    default FlowPublishHistory loadFlowPublishHistory(Long groupId, String branch, String flowPath) {
        return null;
    }

    /**
     * 已存在的发布记录摘要：id 与是否已触发过同步执行（syncExecutionId 非空且 RUNNING/SUCCESS）。
     */
    record ExistingPublishRecord(Long id, boolean syncTriggered) {}

    /**
     * 按 (groupId, branch, afterSha) 只读查询已存在的推送发布记录；不存在返回 null。
     * 默认实现返回 null 以兼容旧适配器；生产适配器覆写为真实只读查询以支撑幂等与重试自愈。
     */
    @Nullable
    default ExistingPublishRecord findPublishRecord(Long groupId, String branch, String afterSha) {
        return null;
    }
}
