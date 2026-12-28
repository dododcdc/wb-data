package com.wbdata.git.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wbdata.git.entity.WbGitSyncConfig;
import com.wbdata.git.entity.WbOfflinePublishRecord;
import com.wbdata.git.mapper.WbGitSyncConfigMapper;
import com.wbdata.git.mapper.WbOfflinePublishFlowMapper;
import com.wbdata.git.mapper.WbOfflinePublishRecordMapper;
import com.wbdata.offline.repo.service.OfflinePublishHistoryPort;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GitOfflinePublishHistoryAdapterTest {

    private final OfflinePublishRecordService publishRecordService = mock(OfflinePublishRecordService.class);
    private final WbOfflinePublishRecordMapper publishRecordMapper = mock(WbOfflinePublishRecordMapper.class);
    private final WbGitSyncConfigMapper syncConfigMapper = mock(WbGitSyncConfigMapper.class);
    private final GitOfflinePublishHistoryAdapter adapter = new GitOfflinePublishHistoryAdapter(
            publishRecordService, publishRecordMapper, syncConfigMapper);

    @Test
    void recordPushDelegatesAndReturnsRecordId() {
        WbOfflinePublishRecord record = new WbOfflinePublishRecord();
        record.setId(88L);
        when(publishRecordService.recordPush(4L, 9L, "main", "sha1", "sha2")).thenReturn(record);

        Long id = adapter.recordPush(4L, 9L, "main", "sha1", "sha2");

        assertThat(id).isEqualTo(88L);
    }

    @Test
    void loadBranchPublishHistoryMapsSyncStateAndRecords() {
        WbGitSyncConfig syncConfig = new WbGitSyncConfig();
        syncConfig.setDeploymentEvidence("CONFIRMED");
        syncConfig.setLastDeployedSha("sha2");
        when(syncConfigMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(syncConfig);

        WbOfflinePublishRecord entry = new WbOfflinePublishRecord();
        entry.setId(11L);
        entry.setBeforeSha("sha1");
        entry.setAfterSha("sha2");
        LocalDateTime pushedAt = LocalDateTime.of(2026, 11, 22, 10, 0);
        entry.setPushedAt(pushedAt);
        entry.setSyncStatus("SUCCESS");
        when(publishRecordMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(entry));

        OfflinePublishHistoryPort.BranchPublishHistory history = adapter.loadBranchPublishHistory(4L, "main");

        assertThat(history.deploymentState())
                .isEqualTo(new OfflinePublishHistoryPort.SyncDeploymentState("CONFIRMED", "sha2"));
        assertThat(history.records())
                .containsExactly(new OfflinePublishHistoryPort.PublishEntry(
                        11L, "sha1", "sha2", pushedAt, "SUCCESS"));
    }

    @Test
    void resolvePostPushSync_distinguishesDisabledTriggeredAndFailedStates() {
        WbGitSyncConfig disabled = new WbGitSyncConfig();
        disabled.setEnabled(false);
        when(syncConfigMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(disabled);
        assertThat(adapter.resolvePostPushSync(4L, "feature/x", 11L, true, null))
                .isEqualTo(new OfflinePublishHistoryPort.PushSyncStatus(false, false, null));

        WbGitSyncConfig enabled = new WbGitSyncConfig();
        enabled.setEnabled(true);
        when(syncConfigMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(enabled);

        WbOfflinePublishRecord running = new WbOfflinePublishRecord();
        running.setId(11L);
        running.setSyncExecutionId("exec-123");
        running.setSyncStatus("RUNNING");
        when(publishRecordMapper.selectById(11L)).thenReturn(running);
        assertThat(adapter.resolvePostPushSync(4L, "feature/x", 11L, true, null))
                .isEqualTo(new OfflinePublishHistoryPort.PushSyncStatus(true, true, null));

        WbOfflinePublishRecord failed = new WbOfflinePublishRecord();
        failed.setId(12L);
        failed.setSyncStatus("FAILED");
        failed.setSyncMessage("Kestra 执行创建失败：HTTP 503");
        when(publishRecordMapper.selectById(12L)).thenReturn(failed);
        assertThat(adapter.resolvePostPushSync(4L, "feature/x", 12L, true, null))
                .isEqualTo(new OfflinePublishHistoryPort.PushSyncStatus(true, false, "Kestra 执行创建失败：HTTP 503"));

        OfflinePublishHistoryPort.PushSyncStatus listenerFailed =
                adapter.resolvePostPushSync(4L, "feature/x", null, false, "listener boom");
        assertThat(listenerFailed.syncTriggered()).isFalse();
        assertThat(listenerFailed.failureReason()).isEqualTo("listener boom");
    }

    @Test
    void recordPushWithFlowsAndLoadFlowPublishHistoryUsePublishFlowMapper() {
        WbOfflinePublishFlowMapper flowMapper = mock(WbOfflinePublishFlowMapper.class);
        adapter.setPublishFlowMapper(flowMapper);

        WbOfflinePublishRecord record = new WbOfflinePublishRecord();
        record.setId(99L);
        when(publishRecordService.recordPush(4L, 9L, "main", "sha1", "sha2", true)).thenReturn(record);

        Long id = adapter.recordPushWithFlows(
                4L, 9L, "main", "sha1", "sha2",
                Map.of("_flows/a/flow.yaml", "sha2"));

        assertThat(id).isEqualTo(99L);
        verify(flowMapper).insertBatchIgnore(anyList());

        WbGitSyncConfig syncConfig = new WbGitSyncConfig();
        syncConfig.setDeploymentEvidence("CONFIRMED");
        syncConfig.setLastDeployedSha("sha2");
        when(syncConfigMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(syncConfig);

        LocalDateTime pushedAt = LocalDateTime.of(2026, 11, 22, 10, 0);
        when(publishRecordMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());

        WbOfflinePublishFlowMapper.PublishedFlowRow row = new WbOfflinePublishFlowMapper.PublishedFlowRow(
                99L, "sha1", "sha2", pushedAt, "SUCCESS", "sha2");
        when(flowMapper.findPublishedFlows(4L, "main", "_flows/a/flow.yaml")).thenReturn(List.of(row));

        OfflinePublishHistoryPort.FlowPublishHistory flowHistory =
                adapter.loadFlowPublishHistory(4L, "main", "_flows/a/flow.yaml");

        assertThat(flowHistory).isNotNull();
        assertThat(flowHistory.unindexedRecords()).isEmpty();
        assertThat(flowHistory.records()).containsExactly(
                new OfflinePublishHistoryPort.FlowPublishEntry(
                        99L, "sha1", "sha2", pushedAt, "SUCCESS", "sha2"));

        WbOfflinePublishRecord legacy = new WbOfflinePublishRecord();
        legacy.setId(77L);
        legacy.setBeforeSha("sha0");
        legacy.setAfterSha("sha1");
        legacy.setPushedAt(pushedAt.minusHours(1));
        legacy.setSyncStatus("SUCCESS");
        legacy.setFlowsIndexed(false);
        when(publishRecordMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(legacy));

        OfflinePublishHistoryPort.FlowPublishHistory withLegacy =
                adapter.loadFlowPublishHistory(4L, "main", "_flows/a/flow.yaml");
        assertThat(withLegacy.unindexedRecords()).containsExactly(
                new OfflinePublishHistoryPort.PublishEntry(77L, "sha0", "sha1", pushedAt.minusHours(1), "SUCCESS"));
    }

    @Test
    void resolvePostPushSyncWhenRecordInsertFailedAndEventDeliveredUsesBranchSyncEvidence() {
        WbGitSyncConfig enabled = new WbGitSyncConfig();
        enabled.setEnabled(true);
        enabled.setLastSyncStatus("RUNNING");
        enabled.setLastSyncMessage("exec-from-event-without-record");
        enabled.setLastSyncAt(LocalDateTime.now());
        when(syncConfigMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(enabled);

        // insert 失败导致 publishRecordId=null，但事件已投递且 Kestra 执行已启动 → syncTriggered 应为 true
        assertThat(adapter.resolvePostPushSync(4L, "feature/x", null, true, null))
                .isEqualTo(new OfflinePublishHistoryPort.PushSyncStatus(true, true, null));

        enabled.setLastSyncStatus("SUCCESS");
        assertThat(adapter.resolvePostPushSync(4L, "feature/x", null, true, null).syncTriggered()).isTrue();

        enabled.setLastSyncStatus("FAILED_TO_TRIGGER");
        enabled.setLastSyncMessage("Kestra 503 Service Unavailable");
        OfflinePublishHistoryPort.PushSyncStatus failed =
                adapter.resolvePostPushSync(4L, "feature/x", null, false, null);
        assertThat(failed.syncTriggered()).isFalse();
        assertThat(failed.failureReason()).isEqualTo("Kestra 503 Service Unavailable");
    }
}
