package com.wbdata.operations.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.git.dto.GitSyncConfigResponse;
import com.wbdata.git.service.GitSyncConfigService;
import com.wbdata.offline.entity.WbOfflineFlowDependency;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.mapper.WbOfflineFlowDependencyMapper;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import com.wbdata.offline.parameter.service.ExecutionParameterSnapshotRegistry;
import com.wbdata.operations.dto.BackfillBatchDetailResponse;
import com.wbdata.operations.dto.BackfillBatchFilter;
import com.wbdata.operations.dto.BackfillBatchListResponse;
import com.wbdata.operations.dto.BackfillCandidateFlowResponse;
import com.wbdata.operations.dto.BackfillCreatorSummary;
import com.wbdata.operations.dto.BackfillIntradayFilter;
import com.wbdata.operations.dto.BackfillPreviewRequest;
import com.wbdata.operations.dto.BackfillPreviewResponse;
import com.wbdata.operations.dto.BackfillTimeRange;
import com.wbdata.operations.dto.CreateBackfillRequest;
import org.springframework.web.server.ResponseStatusException;
import com.wbdata.operations.entity.WbBackfillBatch;
import com.wbdata.operations.entity.WbBackfillItem;
import com.wbdata.operations.mapper.WbBackfillBatchMapper;
import com.wbdata.operations.mapper.WbBackfillItemMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BackfillServiceTest {

    @Mock
    private WbBackfillBatchMapper batchMapper;
    @Mock
    private WbBackfillItemMapper itemMapper;
    @Mock
    private WbOfflineFlowIndexMapper flowIndexMapper;
    @Mock
    private WbOfflineFlowDependencyMapper dependencyMapper;
    @Mock
    private GitSyncConfigService gitSyncConfigService;
    @Mock
    private KestraClient kestraClient;
    @Mock
    private ExecutionParameterSnapshotRegistry parameterSnapshotRegistry;

    private BackfillService backfillService;
    private final Map<Long, WbBackfillBatch> batches = new LinkedHashMap<>();
    private final Map<Long, WbBackfillItem> items = new LinkedHashMap<>();
    private final AtomicLong batchSeq = new AtomicLong(1);
    private final AtomicLong itemSeq = new AtomicLong(100);

    private static final String SAMPLE_FLOW_YAML = """
            id: ods_a
            namespace: wb.g4
            inputs:
              - id: wbdata_planned_time
                type: STRING
              - id: wbdata_bypass_gate
                type: BOOLEAN
                defaults: false
            tasks:
              - id: step1
                type: io.kestra.plugin.core.log.Log
                message: hi
            """;

    @BeforeEach
    void setUp() {
        backfillService = new BackfillService(
                batchMapper,
                itemMapper,
                flowIndexMapper,
                dependencyMapper,
                gitSyncConfigService,
                kestraClient,
                parameterSnapshotRegistry,
                new ObjectMapper()
        );

        lenient().when(batchMapper.insert(any(WbBackfillBatch.class))).thenAnswer(inv -> {
            WbBackfillBatch b = inv.getArgument(0);
            b.setId(batchSeq.getAndIncrement());
            batches.put(b.getId(), b);
            return 1;
        });
        lenient().when(batchMapper.updateById(any(WbBackfillBatch.class))).thenAnswer(inv -> {
            WbBackfillBatch b = inv.getArgument(0);
            batches.put(b.getId(), b);
            return 1;
        });
        lenient().when(batchMapper.selectById(anyLong())).thenAnswer(inv -> batches.get(inv.getArgument(0)));
        lenient().when(batchMapper.findByIdAndGroup(anyLong(), anyLong())).thenAnswer(inv -> {
            WbBackfillBatch b = batches.get(inv.getArgument(0));
            return b != null && b.getGroupId().equals(inv.getArgument(1)) ? b : null;
        });
        lenient().when(itemMapper.insert(any(WbBackfillItem.class))).thenAnswer(inv -> {
            WbBackfillItem it = inv.getArgument(0);
            it.setId(itemSeq.getAndIncrement());
            items.put(it.getId(), it);
            return 1;
        });
        lenient().when(itemMapper.updateById(any(WbBackfillItem.class))).thenAnswer(inv -> {
            WbBackfillItem it = inv.getArgument(0);
            items.put(it.getId(), it);
            return 1;
        });
        lenient().when(itemMapper.findByBatchIdOrdered(anyLong())).thenAnswer(inv -> {
            Long bid = inv.getArgument(0);
            return items.values().stream()
                    .filter(i -> bid.equals(i.getBatchId()))
                    .sorted(Comparator.comparingInt(WbBackfillItem::getPeriodIndex)
                            .thenComparingInt(WbBackfillItem::getTopoOrder)
                            .thenComparingLong(WbBackfillItem::getId))
                    .toList();
        });
        lenient().when(parameterSnapshotRegistry.find(anyLong(), anyString())).thenReturn(Optional.empty());
        lenient().when(gitSyncConfigService.listEnabledSyncConfigs(4L)).thenReturn(List.of(
                new GitSyncConfigResponse(1L, 4L, "main", "prod", "生产环境", "wb.g4", "sync-main", true,
                        null, "SUCCESS", null, null, null, null)
        ));
    }

    @Test
    void executesTopologicalDownstreamSeriallyAndPassesPlannedTimeAndBypassGate() {
        WbOfflineFlowIndex ods = flow(1L, 4L, "ods_a");
        WbOfflineFlowIndex dwd = flow(2L, 4L, "dwd_b");
        WbOfflineFlowDependency dep = new WbOfflineFlowDependency();
        dep.setFlowIndexId(2L);
        dep.setDownstreamGroupId(4L);
        dep.setDownstreamFlowId("dwd_b");
        dep.setUpstreamGroupId(4L);
        dep.setUpstreamFlowId("ods_a");

        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(ods, dwd));
        when(dependencyMapper.findByFlowIndexIds(List.of(1L, 2L))).thenReturn(List.of(dep));
        when(kestraClient.getFlowSource("wb.g4", "ods_a")).thenReturn(SAMPLE_FLOW_YAML);
        when(kestraClient.getFlowSource("wb.g4", "dwd_b")).thenReturn(SAMPLE_FLOW_YAML.replace("ods_a", "dwd_b"));

        AtomicLong execSeq = new AtomicLong(1);
        List<String> triggeredFlows = new ArrayList<>();
        when(kestraClient.createExecution(eq("wb.g4"), anyString(), anyMap(), anyMap())).thenAnswer(inv -> {
            String flowId = inv.getArgument(1);
            triggeredFlows.add(flowId);
            String execId = "exec-" + execSeq.getAndIncrement();
            return snapshot(execId, "wb.g4", flowId, "RUNNING");
        });

        WbBackfillBatch created = backfillService.createBatch(4L, 1L, "Alice", new CreateBackfillRequest(
                null, "main", "ods_a", null, true, null, null,
                "2026-12-01", "2026-12-01", null, null, null, null, "ASC", 1, "STOP_ON_FAILURE", true
        ));
        // Advance 1: should ONLY trigger ods_a (dwd_b must wait)
        backfillService.advanceBatch(created.getId());
        assertThat(triggeredFlows).containsExactly("ods_a");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> inputsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kestraClient).createExecution(eq("wb.g4"), eq("ods_a"), inputsCaptor.capture(), anyMap());
        assertThat(inputsCaptor.getValue())
                .containsEntry("wbdata_planned_time", "2026-11-30T18:00:00Z")
                .containsEntry("wbdata_bypass_gate", "true");

        // Mark exec-1 SUCCESS -> Advance 2 should now trigger dwd_b
        when(kestraClient.getExecution("exec-1")).thenReturn(snapshot("exec-1", "wb.g4", "ods_a", "SUCCESS"));
        backfillService.advanceBatch(created.getId());
        assertThat(triggeredFlows).containsExactly("ods_a", "dwd_b");

        // Mark exec-2 SUCCESS -> Advance 3 should complete batch
        when(kestraClient.getExecution("exec-2")).thenReturn(snapshot("exec-2", "wb.g4", "dwd_b", "SUCCESS"));
        backfillService.advanceBatch(created.getId());

        BackfillBatchDetailResponse detail = backfillService.getBatchDetail(4L, created.getId());
        assertThat(detail.batch().status()).isEqualTo(WbBackfillBatch.STATUS_COMPLETED);
        assertThat(detail.batch().successItems()).isEqualTo(2);
        assertThat(detail.batch().pendingItems()).isZero();
    }

    @Test
    void skipsDownstreamAndCancelsFuturePeriodsOnFailureThenRetriesCleanly() {
        WbOfflineFlowIndex ods = flow(1L, 4L, "ods_a");
        WbOfflineFlowIndex dwd = flow(2L, 4L, "dwd_b");
        WbOfflineFlowDependency dep = new WbOfflineFlowDependency();
        dep.setFlowIndexId(2L);
        dep.setDownstreamGroupId(4L);
        dep.setDownstreamFlowId("dwd_b");
        dep.setUpstreamGroupId(4L);
        dep.setUpstreamFlowId("ods_a");

        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(ods, dwd));
        when(dependencyMapper.findByFlowIndexIds(List.of(1L, 2L))).thenReturn(List.of(dep));
        when(kestraClient.getFlowSource(eq("wb.g4"), anyString())).thenReturn(SAMPLE_FLOW_YAML);

        AtomicLong execSeq = new AtomicLong(1);
        when(kestraClient.createExecution(eq("wb.g4"), anyString(), anyMap(), anyMap())).thenAnswer(inv -> {
            String flowId = inv.getArgument(1);
            return snapshot("exec-" + execSeq.getAndIncrement(), "wb.g4", flowId, "RUNNING");
        });

        WbBackfillBatch created = backfillService.createBatch(4L, 1L, "Alice", new CreateBackfillRequest(
                "测试失败中止", "main", "ods_a", null, true, null, null,
                "2026-12-01", "2026-12-02", null, null, null, null, "ASC", 1, "STOP_ON_FAILURE", true
        ));
        backfillService.advanceBatch(created.getId());

        // Day 1 ods_a FAILS
        when(kestraClient.getExecution("exec-1")).thenReturn(snapshot("exec-1", "wb.g4", "ods_a", "FAILED"));
        backfillService.advanceBatch(created.getId());

        BackfillBatchDetailResponse failedDetail = backfillService.getBatchDetail(4L, created.getId());
        assertThat(failedDetail.batch().status()).isEqualTo(WbBackfillBatch.STATUS_FAILED);
        assertThat(failedDetail.batch().failedItems()).isEqualTo(1);
        assertThat(failedDetail.batch().skippedItems()).isEqualTo(1); // Day 1 dwd_b
        assertThat(failedDetail.batch().cancelledItems()).isEqualTo(2); // Day 2 ods_a & dwd_b

        // Retry failed -> resets all 4 non-success items and starts exec-2 immediately
        BackfillBatchDetailResponse retried = backfillService.retryFailed(4L, created.getId());
        assertThat(retried.batch().status()).isEqualTo(WbBackfillBatch.STATUS_RUNNING);
        assertThat(retried.batch().runningItems()).isEqualTo(1);
        assertThat(retried.batch().pendingItems()).isEqualTo(3);
    }

    @Test
    void pauseResumeAndCancelControlBatchLifecycle() {
        WbOfflineFlowIndex ods = flow(1L, 4L, "ods_a");
        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(ods));
        when(dependencyMapper.findByFlowIndexIds(List.of(1L))).thenReturn(List.of());
        when(kestraClient.getFlowSource("wb.g4", "ods_a")).thenReturn(SAMPLE_FLOW_YAML);
        when(kestraClient.createExecution(eq("wb.g4"), eq("ods_a"), anyMap(), anyMap()))
                .thenReturn(snapshot("exec-1", "wb.g4", "ods_a", "RUNNING"));

        WbBackfillBatch created = backfillService.createBatch(4L, 1L, "Alice", new CreateBackfillRequest(
                null, "main", "ods_a", null, false, null, null,
                "2026-12-01", "2026-12-03", null, null, null, null, "ASC", 1, "CONTINUE_ON_FAILURE", true
        ));
        backfillService.advanceBatch(created.getId());

        BackfillBatchDetailResponse paused = backfillService.pauseBatch(4L, created.getId());
        assertThat(paused.batch().status()).isEqualTo(WbBackfillBatch.STATUS_PAUSED);

        BackfillBatchDetailResponse cancelled = backfillService.cancelBatch(4L, created.getId());
        verify(kestraClient).killExecution("exec-1");
        assertThat(cancelled.batch().status()).isEqualTo(WbBackfillBatch.STATUS_CANCELLED);
        assertThat(cancelled.batch().cancelledItems()).isEqualTo(3);
    }

    @Test
    void stopOnFailureWithConcurrencyPreservesEarlierRunningPeriodDownstreamAndSanitizesHourlyLabels() {
        WbOfflineFlowIndex ods = flow(1L, 4L, "ods_a");
        ods.setSchedulePeriod("HOURLY");
        ods.setScheduleCron("0 * * * *");
        WbOfflineFlowIndex dwd = flow(2L, 4L, "dwd_b");
        dwd.setSchedulePeriod("HOURLY");
        dwd.setScheduleCron("0 * * * *");
        WbOfflineFlowDependency dep = new WbOfflineFlowDependency();
        dep.setFlowIndexId(2L);
        dep.setDownstreamGroupId(4L);
        dep.setDownstreamFlowId("dwd_b");
        dep.setUpstreamGroupId(4L);
        dep.setUpstreamFlowId("ods_a");

        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(ods, dwd));
        when(dependencyMapper.findByFlowIndexIds(List.of(1L, 2L))).thenReturn(List.of(dep));
        when(kestraClient.getFlowSource(eq("wb.g4"), anyString())).thenReturn(SAMPLE_FLOW_YAML);

        AtomicLong execSeq = new AtomicLong(1);
        List<Map<String, String>> capturedLabels = new ArrayList<>();
        when(kestraClient.createExecution(eq("wb.g4"), anyString(), anyMap(), anyMap())).thenAnswer(inv -> {
            String flowId = inv.getArgument(1);
            @SuppressWarnings("unchecked")
            Map<String, String> labels = inv.getArgument(3);
            capturedLabels.add(labels);
            return snapshot("exec-" + execSeq.getAndIncrement(), "wb.g4", flowId, "RUNNING");
        });

        WbBackfillBatch created = backfillService.createBatch(4L, 1L, "Alice", new CreateBackfillRequest(
                "并发失败隔离", "main", "ods_a", null, true, null, null,
                "2026-12-01T08:00", "2026-12-01T10:00", null, null, null, null, "ASC", 2, "STOP_ON_FAILURE", true
        ));
        // Advance 1: launches period 0 ods_a (exec-1) and period 1 ods_a (exec-2)
        backfillService.advanceBatch(created.getId());
        assertThat(capturedLabels).hasSize(2);
        assertThat(capturedLabels.get(0).get(BackfillService.LABEL_BACKFILL_KEY)).isEqualTo("2026-12-01_08-00");
        assertThat(capturedLabels.get(0).get(BackfillService.LABEL_BACKFILL_KEY)).doesNotContain(":");

        // Period 1 ods_a (exec-2) FAILS while Period 0 ods_a (exec-1) is still RUNNING
        when(kestraClient.getExecution("exec-1")).thenReturn(snapshot("exec-1", "wb.g4", "ods_a", "RUNNING"));
        when(kestraClient.getExecution("exec-2")).thenReturn(snapshot("exec-2", "wb.g4", "ods_a", "FAILED"));
        backfillService.advanceBatch(created.getId());

        // Period 0 dwd_b must still be PENDING (not cancelled!), while Period 2 items are CANCELLED
        BackfillBatchDetailResponse mid = backfillService.getBatchDetail(4L, created.getId());
        assertThat(mid.items().stream()
                .filter(i -> i.periodIndex() == 0 && "dwd_b".equals(i.flowId()))
                .findFirst().orElseThrow().status())
                .isEqualTo(WbBackfillItem.STATUS_PENDING);
        assertThat(mid.items().stream()
                .filter(i -> i.periodIndex() == 2)
                .map(i -> i.status()))
                .containsOnly(WbBackfillItem.STATUS_CANCELLED);

        // Period 0 ods_a succeeds -> Period 0 dwd_b is still allowed to run!
        when(kestraClient.getExecution("exec-1")).thenReturn(snapshot("exec-1", "wb.g4", "ods_a", "SUCCESS"));
        backfillService.advanceBatch(created.getId());
        BackfillBatchDetailResponse afterP0 = backfillService.getBatchDetail(4L, created.getId());
        assertThat(afterP0.items().stream()
                .filter(i -> i.periodIndex() == 0 && "dwd_b".equals(i.flowId()))
                .findFirst().orElseThrow().status())
                .isEqualTo(WbBackfillItem.STATUS_RUNNING);
    }

    @Test
    void retryFailedHonorsManualForceSuccessAndPausedBatchTerminatesWhenNoPendingRemains() {
        WbOfflineFlowIndex ods = flow(1L, 4L, "ods_a");
        WbOfflineFlowIndex dwd = flow(2L, 4L, "dwd_b");
        WbOfflineFlowDependency dep = new WbOfflineFlowDependency();
        dep.setFlowIndexId(2L);
        dep.setDownstreamGroupId(4L);
        dep.setDownstreamFlowId("dwd_b");
        dep.setUpstreamGroupId(4L);
        dep.setUpstreamFlowId("ods_a");

        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(ods, dwd));
        when(dependencyMapper.findByFlowIndexIds(List.of(1L, 2L))).thenReturn(List.of(dep));
        when(kestraClient.getFlowSource(eq("wb.g4"), anyString())).thenReturn(SAMPLE_FLOW_YAML);

        AtomicLong execSeq = new AtomicLong(1);
        List<String> triggered = new ArrayList<>();
        when(kestraClient.createExecution(eq("wb.g4"), anyString(), anyMap(), anyMap())).thenAnswer(inv -> {
            String flowId = inv.getArgument(1);
            triggered.add(flowId);
            return snapshot("exec-" + execSeq.getAndIncrement(), "wb.g4", flowId, "RUNNING");
        });

        WbBackfillBatch created = backfillService.createBatch(4L, 1L, "Alice", new CreateBackfillRequest(
                "置成功恢复测试", "main", "ods_a", null, true, null, null,
                "2026-12-01", "2026-12-01", null, null, null, null, "ASC", 1, "STOP_ON_FAILURE", true
        ));
        backfillService.advanceBatch(created.getId());
        // exec-1 (ods_a) fails -> dwd_b skipped -> batch FAILED
        when(kestraClient.getExecution("exec-1")).thenReturn(snapshot("exec-1", "wb.g4", "ods_a", "FAILED"));
        backfillService.advanceBatch(created.getId());

        // Operator marks exec-1 FORCE_SUCCESS in OperationsCenter, then clicks retryFailed
        KestraExecutionSnapshot forceSuccessSnap = new KestraExecutionSnapshot(
                "exec-1", "wb.g4", "ods_a", "SUCCESS", Instant.now(), Instant.now(), Instant.now(), Instant.now(),
                List.of(), Map.of(), Map.of(OperationsForceSuccess.LABEL_FORCE_SUCCESS, "true"), Map.of(), null, 1, 0
        );
        when(kestraClient.getExecution("exec-1")).thenReturn(forceSuccessSnap);

        BackfillBatchDetailResponse retried = backfillService.retryFailed(4L, created.getId());
        // Should NOT re-run ods_a; should immediately dispatch dwd_b!
        assertThat(triggered).containsExactly("ods_a", "dwd_b");
        assertThat(retried.batch().successItems()).isEqualTo(1);
        assertThat(retried.batch().runningItems()).isEqualTo(1);

        // Pause while last item (dwd_b, exec-2) is running, then exec-2 succeeds -> batch must converge to COMPLETED
        backfillService.pauseBatch(4L, created.getId());
        when(kestraClient.getExecution("exec-2")).thenReturn(snapshot("exec-2", "wb.g4", "dwd_b", "SUCCESS"));
        backfillService.advanceBatch(created.getId());

        BackfillBatchDetailResponse finalDetail = backfillService.getBatchDetail(4L, created.getId());
        assertThat(finalDetail.batch().status()).isEqualTo(WbBackfillBatch.STATUS_COMPLETED);
        assertThat(finalDetail.batch().successItems()).isEqualTo(2);
    }

    @Test
    void previewsAndCreatesBatchWithMultiRangesIntradayFilterAndExcludedPoints() {
        WbOfflineFlowIndex ods = flow(1L, 4L, "ods_hourly");
        ods.setSchedulePeriod("CUSTOM");
        ods.setScheduleCron("0 1,3,5 * * *");
        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(ods));
        when(dependencyMapper.findByFlowIndexIds(List.of(1L))).thenReturn(List.of());

        List<BackfillTimeRange> ranges = List.of(
                new BackfillTimeRange("2026-01-01 00:00:00", "2026-01-02 23:59:59"),
                new BackfillTimeRange("2026-01-05 02:00:00", "2026-01-05 06:00:00")
        );
        BackfillIntradayFilter filter = new BackfillIntradayFilter(BackfillIntradayFilter.MODE_LAST_N, 1, null);

        BackfillPreviewResponse preview = backfillService.preview(4L, new BackfillPreviewRequest(
                "main", "ods_hourly", null, false, null, null, null, null, ranges, filter, "ASC"
        ));
        assertThat(preview.supportsIntradayFilter()).isTrue();
        assertThat(preview.dailyTimeSlots()).containsExactly("01:00", "03:00", "05:00");
        assertThat(preview.timePoints()).extracting(BackfillPreviewResponse.TimePoint::scheduleKey)
                .containsExactly("2026-01-01 05:00", "2026-01-02 05:00", "2026-01-05 05:00");

        // Exclude 2026-01-02 05:00 on create
        String excluded = preview.timePoints().get(1).plannedTime();
        WbBackfillBatch created = backfillService.createBatch(4L, 1L, "Alice", new CreateBackfillRequest(
                "多段+日内过滤", "main", "ods_hourly", null, false, null, null,
                null, null, ranges, filter, List.of(excluded), null, "ASC", 1, "STOP_ON_FAILURE", true
        ));
        BackfillBatchDetailResponse detail = backfillService.getBatchDetail(4L, created.getId());
        assertThat(detail.items()).extracting(i -> i.scheduleKey())
                .containsExactly("2026-01-01 05:00", "2026-01-05 05:00");
    }

    @Test
    void executesCrossPeriodHourlyToDailyDownstreamInStrictInstanceDependencyOrder() {
        WbOfflineFlowIndex odsHourly = flow(1L, 4L, "ods_h");
        odsHourly.setSchedulePeriod("HOURLY");
        odsHourly.setScheduleCron("0 1,3,5 * * *");
        WbOfflineFlowIndex dwdDaily = flow(2L, 4L, "dwd_d");
        dwdDaily.setSchedulePeriod("DAILY");
        dwdDaily.setScheduleCron("0 6 * * *");

        WbOfflineFlowDependency dep = new WbOfflineFlowDependency();
        dep.setFlowIndexId(2L);
        dep.setDownstreamGroupId(4L);
        dep.setDownstreamFlowId("dwd_d");
        dep.setUpstreamGroupId(4L);
        dep.setUpstreamFlowId("ods_h");

        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(odsHourly, dwdDaily));
        when(dependencyMapper.findByFlowIndexIds(List.of(1L, 2L))).thenReturn(List.of(dep));
        when(kestraClient.getFlowSource(eq("wb.g4"), anyString())).thenReturn(SAMPLE_FLOW_YAML);

        AtomicLong execSeq = new AtomicLong(1);
        List<String> triggered = new ArrayList<>();
        when(kestraClient.createExecution(eq("wb.g4"), anyString(), anyMap(), anyMap())).thenAnswer(inv -> {
            String flowId = inv.getArgument(1);
            triggered.add(flowId);
            return snapshot("exec-" + execSeq.getAndIncrement(), "wb.g4", flowId, "RUNNING");
        });

        WbBackfillBatch created = backfillService.createBatch(4L, 1L, "Alice", new CreateBackfillRequest(
                "跨周期联动", "main", null, List.of("ods_h"), true, null, null,
                "2026-12-01 00:00:00", "2026-12-01 23:59:59",
                null, new BackfillIntradayFilter(BackfillIntradayFilter.MODE_LAST_N, 1, null),
                null, null, "ASC", 2, "STOP_ON_FAILURE", true
        ));
        // Even with concurrency = 2, dwd_d@06:00 MUST wait for ods_h@05:00!
        backfillService.advanceBatch(created.getId());
        assertThat(triggered).containsExactly("ods_h");

        when(kestraClient.getExecution("exec-1")).thenReturn(snapshot("exec-1", "wb.g4", "ods_h", "SUCCESS"));
        backfillService.advanceBatch(created.getId());
        assertThat(triggered).containsExactly("ods_h", "dwd_d");

        when(kestraClient.getExecution("exec-2")).thenReturn(snapshot("exec-2", "wb.g4", "dwd_d", "SUCCESS"));
        backfillService.advanceBatch(created.getId());
        BackfillBatchDetailResponse detail = backfillService.getBatchDetail(4L, created.getId());
        assertThat(detail.batch().status()).isEqualTo(WbBackfillBatch.STATUS_COMPLETED);
        assertThat(detail.batch().rootFlowIds()).containsExactly("ods_h");
    }

    @Test
    void stopOnFailureDoesNotDeadlockIndependentRootsAtSamePeriodOrDescCrossPeriodDownstream() {
        // Case 1: Two independent daily roots sharing periodIndex=0 with concurrency=1
        WbOfflineFlowIndex rootA = flow(1L, 4L, "ods_a");
        WbOfflineFlowIndex rootB = flow(2L, 4L, "ods_b");
        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(rootA, rootB));
        when(dependencyMapper.findByFlowIndexIds(List.of(1L, 2L))).thenReturn(List.of());
        when(kestraClient.getFlowSource(eq("wb.g4"), anyString())).thenReturn(SAMPLE_FLOW_YAML);
        when(kestraClient.createExecution(eq("wb.g4"), anyString(), anyMap(), anyMap()))
                .thenReturn(snapshot("exec-a", "wb.g4", "ods_a", "RUNNING"));

        WbBackfillBatch created = backfillService.createBatch(4L, 1L, "Alice", new CreateBackfillRequest(
                "双起点失败防死锁", "main", null, List.of("ods_a", "ods_b"), false, null, null,
                "2026-12-01", "2026-12-01", null, null, null, null, "ASC", 1, "STOP_ON_FAILURE", true
        ));
        backfillService.advanceBatch(created.getId());
        when(kestraClient.getExecution("exec-a")).thenReturn(snapshot("exec-a", "wb.g4", "ods_a", "FAILED"));
        backfillService.advanceBatch(created.getId());

        BackfillBatchDetailResponse detail = backfillService.getBatchDetail(4L, created.getId());
        assertThat(detail.batch().status()).isEqualTo(WbBackfillBatch.STATUS_FAILED);
        assertThat(detail.batch().pendingItems()).isZero();
        assertThat(detail.batch().failedItems()).isEqualTo(1);
        assertThat(detail.batch().cancelledItems()).isEqualTo(1);

        // Case 2: DESC order + cross-period dependency (dwd_d@06:00 has periodIndex=0, ods_h@05:00 has periodIndex=1)
        // If another root at periodIndex=0 fails, ods_h@05:00 (periodIndex=1) gets CANCELLED -> dwd_d@06:00 must SKIP (not stay PENDING)
        WbOfflineFlowIndex failRoot = flow(10L, 4L, "ods_fail_d");
        failRoot.setScheduleCron("0 6 * * *");
        WbOfflineFlowIndex odsH = flow(11L, 4L, "ods_h");
        odsH.setSchedulePeriod("HOURLY");
        odsH.setScheduleCron("0 5 * * *");
        WbOfflineFlowIndex dwdD = flow(12L, 4L, "dwd_d");
        dwdD.setScheduleCron("0 6 * * *");
        WbOfflineFlowDependency dep = new WbOfflineFlowDependency();
        dep.setFlowIndexId(12L);
        dep.setDownstreamGroupId(4L);
        dep.setDownstreamFlowId("dwd_d");
        dep.setUpstreamGroupId(4L);
        dep.setUpstreamFlowId("ods_h");

        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(failRoot, odsH, dwdD));
        when(dependencyMapper.findByFlowIndexIds(List.of(10L, 11L, 12L))).thenReturn(List.of(dep));
        when(kestraClient.createExecution(eq("wb.g4"), eq("ods_fail_d"), anyMap(), anyMap()))
                .thenReturn(snapshot("exec-fail", "wb.g4", "ods_fail_d", "RUNNING"));

        WbBackfillBatch descBatch = backfillService.createBatch(4L, 1L, "Alice", new CreateBackfillRequest(
                "降序跨周期防死锁", "main", null, List.of("ods_fail_d", "ods_h"), true, null, null,
                "2026-12-01 00:00:00", "2026-12-01 23:59:59",
                null, null, null, null, "DESC", 1, "STOP_ON_FAILURE", true
        ));
        backfillService.advanceBatch(descBatch.getId());
        when(kestraClient.getExecution("exec-fail")).thenReturn(snapshot("exec-fail", "wb.g4", "ods_fail_d", "FAILED"));
        backfillService.advanceBatch(descBatch.getId());

        BackfillBatchDetailResponse descDetail = backfillService.getBatchDetail(4L, descBatch.getId());
        assertThat(descDetail.batch().status()).isEqualTo(WbBackfillBatch.STATUS_FAILED);
        assertThat(descDetail.batch().pendingItems()).isZero();
    }

    @Test
    void filtersOutUnscheduledFlowsFromCandidatesPreviewAndDownstream() {
        WbOfflineFlowIndex scheduled = flow(1L, 4L, "ods_daily");
        WbOfflineFlowIndex pausedScheduled = flow(2L, 4L, "dwd_paused");
        pausedScheduled.setScheduleEnabled(false);
        WbOfflineFlowIndex unscheduled = flow(3L, 4L, "adhoc_smoke");
        unscheduled.setHasSchedule(false);
        unscheduled.setScheduleEnabled(false);
        unscheduled.setSchedulePeriod(null);
        unscheduled.setScheduleCron(null);

        WbOfflineFlowDependency depScheduled = new WbOfflineFlowDependency();
        depScheduled.setFlowIndexId(2L);
        depScheduled.setDownstreamGroupId(4L);
        depScheduled.setDownstreamFlowId("dwd_paused");
        depScheduled.setUpstreamGroupId(4L);
        depScheduled.setUpstreamFlowId("ods_daily");

        WbOfflineFlowDependency depUnscheduled = new WbOfflineFlowDependency();
        depUnscheduled.setFlowIndexId(3L);
        depUnscheduled.setDownstreamGroupId(4L);
        depUnscheduled.setDownstreamFlowId("adhoc_smoke");
        depUnscheduled.setUpstreamGroupId(4L);
        depUnscheduled.setUpstreamFlowId("ods_daily");

        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(scheduled, pausedScheduled, unscheduled));
        when(dependencyMapper.findByFlowIndexIds(List.of(1L, 2L))).thenReturn(List.of(depScheduled, depUnscheduled));

        List<BackfillCandidateFlowResponse> candidates = backfillService.listCandidates(4L, "main");
        assertThat(candidates).extracting(BackfillCandidateFlowResponse::flowId)
                .containsExactly("dwd_paused", "ods_daily");
        assertThat(candidates.stream().filter(c -> c.flowId().equals("ods_daily")).findFirst().orElseThrow().downstreamCount())
                .isEqualTo(1);
        assertThat(candidates.stream().filter(c -> c.flowId().equals("dwd_paused")).findFirst().orElseThrow().scheduleEnabled())
                .isFalse();

        // Previewing with unscheduled root fails with 400
        assertThatThrownBy(() -> backfillService.preview(4L, new BackfillPreviewRequest(
                "main", "adhoc_smoke", null, false, null, null,
                "2026-12-01 00:00:00", "2026-12-02 23:59:59",
                null, null, "ASC"
        ))).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("未配置定时调度");

        // Previewing scheduled root with includeDownstream includes paused scheduled downstream, excludes unscheduled
        BackfillPreviewResponse preview = backfillService.preview(4L, new BackfillPreviewRequest(
                "main", null, List.of("ods_daily"), true, null, null,
                "2026-12-01 00:00:00", "2026-12-01 23:59:59",
                null, null, "ASC"
        ));
        assertThat(preview.flows()).extracting(BackfillPreviewResponse.FlowNode::flowId)
                .containsExactly("ods_daily", "dwd_paused");
    }

    @Test
    void listBatchesPassesCreatorAndCreatedTimeFiltersAndValidatesOrder() {
        when(batchMapper.countFiltered(eq(4L), eq("RUNNING"), eq(null), eq("%ods%"), eq(9L),
                eq(LocalDateTime.of(2026, 12, 1, 0, 0, 0)),
                eq(LocalDateTime.of(2026, 12, 3, 23, 59, 59)))).thenReturn(0L);

        BackfillBatchListResponse res = backfillService.listBatches(
                4L, new BackfillBatchFilter("RUNNING", null, "ods", 9L, "2026-12-01", "2026-12-03"), 1, 20
        );
        assertThat(res.total()).isZero();
        assertThat(res.records()).isEmpty();

        assertThatThrownBy(() -> backfillService.listBatches(
                4L, new BackfillBatchFilter(null, null, null, null, "2026-12-05 10:00:00", "2026-12-04 10:00:00"), 1, 20
        )).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("开始时间不能晚于结束时间");

        when(batchMapper.listCreators(4L)).thenReturn(List.of(new BackfillCreatorSummary(9L, "Alice", 3L)));
        assertThat(backfillService.listCreators(4L)).containsExactly(new BackfillCreatorSummary(9L, "Alice", 3L));
    }

    @Test
    void failedItemMessageIncludesFirstFailedTaskIdAndErrorLogSummary() {
        WbOfflineFlowIndex flowA = flow(1L, 4L, "ods_a");
        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(flowA));
        when(kestraClient.getFlowSource("wb.g4", "ods_a")).thenReturn(SAMPLE_FLOW_YAML);
        when(kestraClient.createExecution(eq("wb.g4"), eq("ods_a"), anyMap(), anyMap()))
                .thenReturn(snapshot("exec-fail-1", "wb.g4", "ods_a", "RUNNING"));

        WbBackfillBatch created = backfillService.createBatch(4L, 1L, "Alice", new CreateBackfillRequest(
                "fail-msg", "main", "ods_a", null, false, null, null,
                "2026-12-24", "2026-12-24", null, null, null, null, "ASC", 1, "STOP_ON_FAILURE", false
        ));
        backfillService.advanceBatch(created.getId());

        com.wbdata.offline.kestra.KestraExecutionSnapshot failedSnap = new com.wbdata.offline.kestra.KestraExecutionSnapshot(
                "exec-fail-1", "wb.g4", "ods_a", "FAILED", Instant.now(), Instant.now(), Instant.now(), Instant.now(),
                List.of(new com.wbdata.offline.kestra.KestraTaskRunSnapshot(
                        "transfer_node_1", "FAILED", Instant.now(), Instant.now(), 1)),
                Map.of(), Map.of(), Map.of(), null, 1, 0
        );
        when(kestraClient.getExecution("exec-fail-1")).thenReturn(failedSnap);
        when(kestraClient.getLogs("exec-fail-1", "transfer_node_1")).thenReturn(List.of(
                new com.wbdata.offline.kestra.KestraLogEntry(Instant.now(), "transfer_node_1", "ERROR",
                        "WB_DATA_INTERNAL_BASE_URL: parameter not set")
        ));

        backfillService.advanceBatch(created.getId());
        BackfillBatchDetailResponse detail = backfillService.getBatchDetail(4L, created.getId());
        assertThat(detail.items().get(0).errorMessage())
                .isEqualTo("transfer_node_1: WB_DATA_INTERNAL_BASE_URL: parameter not set");
    }

    private static WbOfflineFlowIndex flow(Long id, Long groupId, String flowId) {
        WbOfflineFlowIndex f = new WbOfflineFlowIndex();
        f.setId(id);
        f.setGroupId(groupId);
        f.setBranch("main");
        f.setFlowId(flowId);
        f.setFlowPath("_flows/" + flowId + "/flow.yaml");
        f.setHasSchedule(true);
        f.setScheduleEnabled(true);
        f.setSchedulePeriod("DAILY");
        f.setScheduleCron("0 2 * * *");
        f.setScheduleTimezone("Asia/Shanghai");
        return f;
    }

    private static KestraExecutionSnapshot snapshot(String id, String ns, String flowId, String status) {
        return new KestraExecutionSnapshot(
                id, ns, flowId, status, Instant.now(), Instant.now(), Instant.now(), null,
                List.of(), Map.of(), Map.of(), Map.of(), null, 1, 0
        );
    }
}
