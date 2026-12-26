package com.wbdata.operations.service;

import com.wbdata.offline.entity.WbOfflineFlowDependency;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.operations.dto.BackfillIntradayFilter;
import com.wbdata.operations.dto.BackfillPreviewResponse;
import com.wbdata.operations.dto.BackfillTimeRange;
import com.wbdata.operations.entity.WbBackfillBatch;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BackfillPlannerTest {

    @Test
    void plansDailyCronPointsInAscAndDescOrder() {
        WbOfflineFlowIndex flow = flow(1L, 4L, "ods_orders_d", "DAILY", "0 2 * * *", "Asia/Shanghai");

        BackfillPlanner.TimePlanResult asc = BackfillPlanner.planTimePoints(
                flow, "2026-12-01", "2026-12-03", WbBackfillBatch.ORDER_ASC);
        assertThat(asc.fallbackManualDaily()).isFalse();
        assertThat(asc.periodLimitExceeded()).isFalse();
        assertThat(asc.timePoints()).extracting(BackfillPreviewResponse.TimePoint::scheduleKey)
                .containsExactly("2026-12-01", "2026-12-02", "2026-12-03");
        // 02:00 Asia/Shanghai == 18:00 UTC previous day
        assertThat(asc.timePoints().get(0).plannedTime()).isEqualTo("2026-11-30T18:00:00Z");

        BackfillPlanner.TimePlanResult desc = BackfillPlanner.planTimePoints(
                flow, "2026-12-01", "2026-12-03", WbBackfillBatch.ORDER_DESC);
        assertThat(desc.timePoints()).extracting(BackfillPreviewResponse.TimePoint::scheduleKey)
                .containsExactly("2026-12-03", "2026-12-02", "2026-12-01");
    }

    @Test
    void fallsBackToManualDailyWhenFlowHasNoCron() {
        WbOfflineFlowIndex flow = flow(1L, 4L, "manual_etl", null, null, "Asia/Shanghai");

        BackfillPlanner.TimePlanResult result = BackfillPlanner.planTimePoints(
                flow, "2026-12-01", "2026-12-02", "ASC");
        assertThat(result.fallbackManualDaily()).isTrue();
        assertThat(result.schedulePeriod()).isEqualTo("MANUAL_DAILY");
        assertThat(result.timePoints()).hasSize(2);
        assertThat(result.warnings()).isNotEmpty();
    }

    @Test
    void flagsPeriodLimitExceededWhenRangeTooWide() {
        WbOfflineFlowIndex flow = flow(1L, 4L, "hourly_job", "HOURLY", "0 * * * *", "Asia/Shanghai");

        BackfillPlanner.TimePlanResult result = BackfillPlanner.planTimePoints(
                flow, "2026-12-01", "2026-12-20", "ASC");
        assertThat(result.periodLimitExceeded()).isTrue();
        assertThat(result.timePoints()).hasSize(BackfillPlanner.MAX_PERIODS);
    }

    @Test
    void clipsCronBySecondPrecisionAndMergesMultipleRangesWithoutDuplicates() {
        WbOfflineFlowIndex flow = flow(1L, 4L, "multi_hour_job", "CUSTOM", "0 1,3,5 * * *", "Asia/Shanghai");

        // Single narrow range: 02:00:00 ~ 06:00:00 skips 01:00 and hits 03:00 & 05:00
        BackfillPlanner.TimePlanResult clipped = BackfillPlanner.planTimePoints(
                flow, "2026-01-01 02:00:00", "2026-01-01 06:00:00", "ASC");
        assertThat(clipped.supportsIntradayFilter()).isTrue();
        assertThat(clipped.dailyTimeSlots()).containsExactly("01:00", "03:00", "05:00");
        assertThat(clipped.timePoints()).extracting(BackfillPreviewResponse.TimePoint::scheduleKey)
                .containsExactly("2026-01-01 03:00", "2026-01-01 05:00");

        // Multi-range union with overlap deduplication
        List<BackfillTimeRange> ranges = List.of(
                new BackfillTimeRange("2026-01-01 04:11:11", "2026-01-01 23:59:59"),
                new BackfillTimeRange("2026-01-02 02:11:11", "2026-01-02 23:59:59"),
                new BackfillTimeRange("2026-01-02 04:00:00", "2026-01-03 05:00:00")
        );
        BackfillPlanner.TimePlanResult merged = BackfillPlanner.planTimePoints(
                flow, null, null, ranges, null, null, "ASC", BackfillPlanner.MAX_PERIODS);
        assertThat(merged.timePoints()).extracting(BackfillPreviewResponse.TimePoint::scheduleKey)
                .containsExactly(
                        "2026-01-01 05:00",
                        "2026-01-02 03:00",
                        "2026-01-02 05:00",
                        "2026-01-03 01:00",
                        "2026-01-03 03:00",
                        "2026-01-03 05:00"
                );
    }

    @Test
    void filtersIntradayLastNSelectedTimesAndManualExclusionsAcrossLongRange() {
        WbOfflineFlowIndex flow = flow(1L, 4L, "multi_hour_job", "HOURLY", "0 1,3,5 * * *", "Asia/Shanghai");

        // 151 days (Jan 1 ~ May 31) x 3/day = 453 raw hits, but LAST_N(1) keeps only 151 points (05:00 each day)
        BackfillPlanner.TimePlanResult lastOne = BackfillPlanner.planTimePoints(
                flow,
                "2026-01-01 00:00:00",
                "2026-05-31 23:59:59",
                null,
                new BackfillIntradayFilter(BackfillIntradayFilter.MODE_LAST_N, 1, null),
                null,
                "ASC",
                BackfillPlanner.MAX_PERIODS
        );
        assertThat(lastOne.periodLimitExceeded()).isFalse();
        assertThat(lastOne.timePoints()).hasSize(151);
        assertThat(lastOne.timePoints().get(0).scheduleKey()).isEqualTo("2026-01-01 05:00");
        assertThat(lastOne.timePoints().get(150).scheduleKey()).isEqualTo("2026-05-31 05:00");

        // LAST_N(2) over 2 days keeps 03:00 & 05:00 each day
        BackfillPlanner.TimePlanResult lastTwo = BackfillPlanner.planTimePoints(
                flow,
                "2026-01-01 00:00:00",
                "2026-01-02 23:59:59",
                null,
                new BackfillIntradayFilter(BackfillIntradayFilter.MODE_LAST_N, 2, null),
                null,
                "ASC",
                BackfillPlanner.MAX_PERIODS
        );
        assertThat(lastTwo.timePoints()).extracting(BackfillPreviewResponse.TimePoint::scheduleKey)
                .containsExactly("2026-01-01 03:00", "2026-01-01 05:00", "2026-01-02 03:00", "2026-01-02 05:00");

        // SELECTED_TIMES + manual exclusion of one plannedTime
        String excluded = lastTwo.timePoints().get(1).plannedTime(); // 2026-01-01 05:00
        BackfillPlanner.TimePlanResult selected = BackfillPlanner.planTimePoints(
                flow,
                "2026-01-01 00:00:00",
                "2026-01-02 23:59:59",
                null,
                new BackfillIntradayFilter(BackfillIntradayFilter.MODE_SELECTED_TIMES, null, List.of("03:00", "05:00")),
                List.of(excluded),
                "ASC",
                BackfillPlanner.MAX_PERIODS
        );
        assertThat(selected.timePoints()).extracting(BackfillPreviewResponse.TimePoint::scheduleKey)
                .containsExactly("2026-01-01 03:00", "2026-01-02 03:00", "2026-01-02 05:00");
    }

    @Test
    void rejectsEndBeforeStart() {
        WbOfflineFlowIndex flow = flow(1L, 4L, "ods_orders_d", "DAILY", "0 2 * * *", "Asia/Shanghai");
        assertThatThrownBy(() -> BackfillPlanner.planTimePoints(flow, "2026-12-05", "2026-12-01", "ASC"))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void buildsTopologicalDownstreamGraphAndPreservesTransitiveAncestorsWhenSkippingMiddleNode() {
        WbOfflineFlowIndex ods = flow(1L, 4L, "ods_a", "DAILY", "0 1 * * *", "Asia/Shanghai");
        WbOfflineFlowIndex dwd = flow(2L, 4L, "dwd_b", "DAILY", "0 2 * * *", "Asia/Shanghai");
        WbOfflineFlowIndex ads = flow(3L, 4L, "ads_c", "DAILY", "0 3 * * *", "Asia/Shanghai");
        WbOfflineFlowIndex other = flow(4L, 4L, "unrelated_d", "DAILY", "0 3 * * *", "Asia/Shanghai");

        WbOfflineFlowDependency d1 = dep(2L, 4L, "dwd_b", 4L, "ods_a");
        WbOfflineFlowDependency d2 = dep(3L, 4L, "ads_c", 4L, "dwd_b");
        // Cross-group edge should be ignored
        WbOfflineFlowDependency cross = dep(99L, 9L, "ext_x", 4L, "ods_a");

        List<BackfillPreviewResponse.FlowNode> full = BackfillPlanner.planFlowGraph(
                ods, List.of(ods, dwd, ads, other), List.of(d1, d2, cross), true, null);
        assertThat(full).extracting(BackfillPreviewResponse.FlowNode::flowId)
                .containsExactly("ods_a", "dwd_b", "ads_c");
        assertThat(full.get(2).upstreamFlowIds()).containsExactly("dwd_b");

        // Unselect middle node dwd_b; ads_c must still wait for ods_a
        List<BackfillPreviewResponse.FlowNode> subset = BackfillPlanner.planFlowGraph(
                ods, List.of(ods, dwd, ads), List.of(d1, d2), true, List.of("ods_a", "ads_c"));
        BackfillPreviewResponse.FlowNode adsNode = subset.stream()
                .filter(n -> "ads_c".equals(n.flowId())).findFirst().orElseThrow();
        assertThat(adsNode.selected()).isTrue();
        assertThat(adsNode.upstreamFlowIds()).containsExactly("ods_a");
    }

    @Test
    void mergesMultiRootDiamondDagWithDepthCapAndCrossPeriodAlignment() {
        WbOfflineFlowIndex odsHourly = flow(1L, 4L, "ods_h", "HOURLY", "0 1,3,5 * * *", "Asia/Shanghai");
        WbOfflineFlowIndex odsDaily = flow(2L, 4L, "ods_d", "DAILY", "0 2 * * *", "Asia/Shanghai");
        WbOfflineFlowIndex dwdDaily = flow(3L, 4L, "dwd_join_d", "DAILY", "0 6 * * *", "Asia/Shanghai");
        WbOfflineFlowIndex adsDaily = flow(4L, 4L, "ads_final_d", "DAILY", "0 7 * * *", "Asia/Shanghai");

        List<WbOfflineFlowDependency> deps = List.of(
                dep(3L, 4L, "dwd_join_d", 4L, "ods_h"),
                dep(3L, 4L, "dwd_join_d", 4L, "ods_d"),
                dep(4L, 4L, "ads_final_d", 4L, "dwd_join_d")
        );
        List<WbOfflineFlowIndex> allFlows = List.of(odsHourly, odsDaily, dwdDaily, adsDaily);

        // Depth cap = 1 reaches dwd_join_d (shared once!) and omits ads_final_d
        BackfillPlanner.FlowGraphPlan depth1 = BackfillPlanner.planFlowGraph(
                List.of(odsHourly, odsDaily), allFlows, deps, true, 1, null);
        assertThat(depth1.nodes()).extracting(BackfillPreviewResponse.FlowNode::flowId)
                .containsExactly("ods_d", "ods_h", "dwd_join_d");
        assertThat(depth1.edges()).hasSize(2);

        // Full cross-period execution plan with intraday LAST_N(1):
        // ods_h runs 05:00 only; ods_d runs 02:00; dwd_join_d runs 06:00 waiting on BOTH ods_h@05:00 & ods_d@02:00!
        BackfillPlanner.BatchExecutionPlan plan = BackfillPlanner.planBatchExecution(
                List.of(odsHourly, odsDaily),
                allFlows,
                deps,
                true,
                null,
                null,
                "2026-12-01 00:00:00",
                "2026-12-01 23:59:59",
                null,
                new BackfillIntradayFilter(BackfillIntradayFilter.MODE_LAST_N, 1, null),
                null,
                null,
                "ASC",
                BackfillPlanner.MAX_PERIODS
        );
        assertThat(plan.supportsIntradayFilter()).isTrue();
        assertThat(plan.dailyTimeSlots()).containsExactly("01:00", "03:00", "05:00");
        assertThat(plan.instances()).hasSize(4);

        BackfillPreviewResponse.PlannedInstance dwdInst = plan.instances().stream()
                .filter(i -> "dwd_join_d".equals(i.flowId())).findFirst().orElseThrow();
        BackfillPreviewResponse.PlannedInstance odsHInst = plan.instances().stream()
                .filter(i -> "ods_h".equals(i.flowId())).findFirst().orElseThrow();
        BackfillPreviewResponse.PlannedInstance odsDInst = plan.instances().stream()
                .filter(i -> "ods_d".equals(i.flowId())).findFirst().orElseThrow();
        assertThat(odsHInst.scheduleKey()).isEqualTo("2026-12-01 05:00");
        assertThat(dwdInst.upstreamItemKeys()).containsExactlyInAnyOrder(odsHInst.itemKey(), odsDInst.itemKey());

        // Excluding dwd_join_d single instance preserves transitive dependency for ads_final_d
        BackfillPlanner.BatchExecutionPlan pruned = BackfillPlanner.planBatchExecution(
                List.of(odsHourly, odsDaily),
                allFlows,
                deps,
                true,
                null,
                null,
                "2026-12-01 00:00:00",
                "2026-12-01 23:59:59",
                null,
                new BackfillIntradayFilter(BackfillIntradayFilter.MODE_LAST_N, 1, null),
                null,
                List.of(dwdInst.itemKey()),
                "ASC",
                BackfillPlanner.MAX_PERIODS
        );
        BackfillPreviewResponse.PlannedInstance adsInst = pruned.instances().stream()
                .filter(i -> "ads_final_d".equals(i.flowId())).findFirst().orElseThrow();
        assertThat(adsInst.upstreamItemKeys()).containsExactlyInAnyOrder(odsHInst.itemKey(), odsDInst.itemKey());
    }

    @Test
    void manualDailyOverlappingRangesDeduplicateBeforeMaxPeriodCheckAndSubHourSamePeriodAlignsExactInstant() {
        // Overlapping MANUAL_DAILY ranges (3 unique days with maxPeriods=3) must NOT falsely exceed limit
        WbOfflineFlowIndex manual = flow(1L, 4L, "manual_etl", null, null, "Asia/Shanghai");
        List<BackfillTimeRange> overlapping = List.of(
                new BackfillTimeRange("2026-12-01 00:00:00", "2026-12-03 23:59:59"),
                new BackfillTimeRange("2026-12-01 00:00:00", "2026-12-03 23:59:59")
        );
        BackfillPlanner.TimePlanResult manualPlan = BackfillPlanner.planTimePoints(
                manual, null, null, overlapping, null, null, "ASC", 3);
        assertThat(manualPlan.periodLimitExceeded()).isFalse();
        assertThat(manualPlan.timePoints()).hasSize(3);

        // Sub-hour SAME_PERIOD (0,30 * * * *): down@08:30 must align to up@08:30, NOT up@08:00
        WbOfflineFlowIndex up = flow(10L, 4L, "up_half_h", "HOURLY", "0,30 * * * *", "Asia/Shanghai");
        WbOfflineFlowIndex down = flow(11L, 4L, "down_half_h", "HOURLY", "0,30 * * * *", "Asia/Shanghai");
        WbOfflineFlowDependency dep = dep(11L, 4L, "down_half_h", 4L, "up_half_h");

        BackfillPlanner.BatchExecutionPlan halfHourPlan = BackfillPlanner.planBatchExecution(
                List.of(up), List.of(up, down), List.of(dep),
                true, null, null,
                "2026-12-01 08:00:00", "2026-12-01 08:45:00",
                null, null, null, null, "ASC", BackfillPlanner.MAX_PERIODS
        );
        BackfillPreviewResponse.PlannedInstance up0830 = halfHourPlan.instances().stream()
                .filter(i -> "up_half_h".equals(i.flowId()) && "2026-12-01 08:30".equals(i.scheduleKey()))
                .findFirst().orElseThrow();
        BackfillPreviewResponse.PlannedInstance down0830 = halfHourPlan.instances().stream()
                .filter(i -> "down_half_h".equals(i.flowId()) && "2026-12-01 08:30".equals(i.scheduleKey()))
                .findFirst().orElseThrow();
        assertThat(down0830.upstreamItemKeys()).containsExactly(up0830.itemKey());
    }

    private static WbOfflineFlowIndex flow(Long id, Long groupId, String flowId, String period, String cron, String tz) {
        WbOfflineFlowIndex f = new WbOfflineFlowIndex();
        f.setId(id);
        f.setGroupId(groupId);
        f.setBranch("main");
        f.setFlowId(flowId);
        f.setFlowPath("_flows/" + flowId + "/flow.yaml");
        f.setSchedulePeriod(period);
        f.setScheduleCron(cron);
        f.setScheduleTimezone(tz);
        return f;
    }

    private static WbOfflineFlowDependency dep(Long flowIndexId, Long downGroup, String downFlow, Long upGroup, String upFlow) {
        WbOfflineFlowDependency d = new WbOfflineFlowDependency();
        d.setFlowIndexId(flowIndexId);
        d.setDownstreamGroupId(downGroup);
        d.setDownstreamFlowId(downFlow);
        d.setUpstreamGroupId(upGroup);
        d.setUpstreamFlowId(upFlow);
        return d;
    }
}
