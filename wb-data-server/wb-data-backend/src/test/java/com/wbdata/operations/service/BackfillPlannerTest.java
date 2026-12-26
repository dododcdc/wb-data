package com.wbdata.operations.service;

import com.wbdata.offline.entity.WbOfflineFlowDependency;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.operations.dto.BackfillPreviewResponse;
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
                flow, "2026-12-01", "2026-12-10", "ASC");
        assertThat(result.periodLimitExceeded()).isTrue();
        assertThat(result.timePoints()).hasSize(BackfillPlanner.MAX_PERIODS);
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
