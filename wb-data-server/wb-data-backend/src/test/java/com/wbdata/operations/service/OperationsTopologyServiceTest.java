package com.wbdata.operations.service;

import com.wbdata.git.dto.GitSyncConfigResponse;
import com.wbdata.git.service.GitSyncConfigService;
import com.wbdata.group.dto.GroupOwnerInfo;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.offline.entity.WbOfflineFlowDependency;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionPage;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.mapper.WbOfflineFlowDependencyMapper;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import com.wbdata.operations.dto.OperationsTopologyResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.springframework.web.server.ResponseStatusException;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OperationsTopologyServiceTest {

    @Mock
    private WbOfflineFlowIndexMapper flowIndexMapper;
    @Mock
    private WbOfflineFlowDependencyMapper dependencyMapper;
    @Mock
    private GitSyncConfigService gitSyncConfigService;
    @Mock
    private KestraClient kestraClient;
    @Mock
    private GroupOwnerService groupOwnerService;

    private OperationsTopologyService service;

    @BeforeEach
    void setUp() {
        service = new OperationsTopologyService(
                flowIndexMapper,
                dependencyMapper,
                gitSyncConfigService,
                kestraClient
        );
        service.setGroupOwnerService(groupOwnerService);
    }

    @Test
    void buildsTopologyWithIntraGroupEdgesExternalCountsAndLatestDayStatuses() {
        when(gitSyncConfigService.listEnabledSyncConfigs(4L)).thenReturn(List.of(
                new GitSyncConfigResponse(1L, 4L, "main", "prod", "生产环境", "wb.g4", "sync-main", true,
                        null, "SUCCESS", null, null, null, null)
        ));

        WbOfflineFlowIndex ods = flow(1L, 4L, "ods_orders_d", 10L);
        WbOfflineFlowIndex dwd = flow(2L, 4L, "dwd_orders_d", 10L);
        WbOfflineFlowIndex ads = flow(3L, 4L, "ads_revenue_d", 11L);
        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(ods, dwd, ads));

        WbOfflineFlowDependency d1 = dep(2L, 4L, "dwd_orders_d", 4L, "ods_orders_d");
        WbOfflineFlowDependency d2 = dep(3L, 4L, "ads_revenue_d", 4L, "dwd_orders_d");
        WbOfflineFlowDependency ext = dep(1L, 4L, "ods_orders_d", 9L, "ext_source_d");
        when(dependencyMapper.findByFlowIndexIds(List.of(3L, 2L, 1L))).thenReturn(List.of(d1, d2, ext));

        when(groupOwnerService.resolveOwners(eq(4L), org.mockito.ArgumentMatchers.anySet())).thenReturn(Map.of(
                10L, new GroupOwnerInfo(10L, "alice", "Alice", "ACTIVE"),
                11L, new GroupOwnerInfo(11L, "bob", "Bob", "ACTIVE")
        ));

        Instant t1 = Instant.parse("2026-12-26T02:00:00Z");
        Instant t2 = Instant.parse("2026-12-26T02:05:00Z");
        KestraExecutionSnapshot odsForceSuccess = new KestraExecutionSnapshot(
                "exec-ods", "wb.g4", "ods_orders_d", "SUCCESS", t1, t1, t2, t2,
                List.of(), Map.of(), Map.of(OperationsForceSuccess.LABEL_FORCE_SUCCESS, "true"), Map.of(), null, 1, 0
        );
        KestraExecutionSnapshot dwdFailed = new KestraExecutionSnapshot(
                "exec-dwd", "wb.g4", "dwd_orders_d", "FAILED", t2, t2, t2.plusSeconds(30), t2.plusSeconds(30),
                List.of(), Map.of(), Map.of(), Map.of(), null, 1, 0
        );
        when(kestraClient.searchExecutionsPage(anyMap(), anyInt(), anyInt(), anyString()))
                .thenReturn(new KestraExecutionPage(List.of(dwdFailed, odsForceSuccess), 2L));

        OperationsTopologyResponse res = service.getTopology(4L, "main", "2026-12-26");
        assertThat(res.branch()).isEqualTo("main");
        assertThat(res.edges()).hasSize(2);
        assertThat(res.summary().totalFlows()).isEqualTo(3);
        assertThat(res.summary().success()).isEqualTo(1);
        assertThat(res.summary().failed()).isEqualTo(1);
        assertThat(res.summary().notRun()).isEqualTo(1);

        Map<String, OperationsTopologyResponse.TopologyFlowNode> byId = new java.util.HashMap<>();
        res.flows().forEach(n -> byId.put(n.flowId(), n));
        assertThat(byId.get("ods_orders_d").latestStatus()).isEqualTo("FORCE_SUCCESS");
        assertThat(byId.get("ods_orders_d").hasSchedule()).isTrue();
        assertThat(byId.get("ods_orders_d").externalUpstreamCount()).isEqualTo(1);
        assertThat(byId.get("ods_orders_d").downstreamCount()).isEqualTo(2);
        assertThat(byId.get("ods_orders_d").ownerName()).isEqualTo("Alice");
        assertThat(byId.get("dwd_orders_d").latestStatus()).isEqualTo("FAILED");
        assertThat(byId.get("dwd_orders_d").failedCountOnDate()).isEqualTo(1);
        assertThat(byId.get("ads_revenue_d").latestStatus()).isEqualTo("NOT_RUN");
    }

    @Test
    void returnsEmptyTopologyWhenNoSyncedBranchesExist() {
        when(gitSyncConfigService.listEnabledSyncConfigs(4L)).thenReturn(List.of());
        OperationsTopologyResponse res = service.getTopology(4L, null, "2026-12-26");
        assertThat(res.flows()).isEmpty();
        assertThat(res.edges()).isEmpty();
        assertThat(res.summary().totalFlows()).isZero();
    }

    @Test
    void throwsBadGatewayWhenKestraSearchFailsInsteadOfFakeNotRun() {
        when(gitSyncConfigService.listEnabledSyncConfigs(4L)).thenReturn(List.of(
                new GitSyncConfigResponse(1L, 4L, "main", "prod", "生产环境", "wb.g4", "sync-main", true,
                        null, "SUCCESS", null, null, null, null)
        ));
        WbOfflineFlowIndex ods = flow(1L, 4L, "ods_orders_d", 10L);
        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(ods));
        when(dependencyMapper.findByFlowIndexIds(List.of(1L))).thenReturn(List.of());
        when(groupOwnerService.resolveOwners(eq(4L), org.mockito.ArgumentMatchers.anySet())).thenReturn(Map.of());
        when(kestraClient.searchExecutionsPage(anyMap(), anyInt(), anyInt(), anyString()))
                .thenThrow(new RuntimeException("kestra connection refused"));

        assertThatThrownBy(() -> service.getTopology(4L, "main", "2026-12-26"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("查询 Kestra 执行记录失败");
    }

    private static WbOfflineFlowIndex flow(Long id, Long groupId, String flowId, Long ownerId) {
        WbOfflineFlowIndex f = new WbOfflineFlowIndex();
        f.setId(id);
        f.setGroupId(groupId);
        f.setBranch("main");
        f.setFlowId(flowId);
        f.setFlowPath("_flows/" + flowId + "/flow.yaml");
        f.setHasSchedule(true);
        f.setSchedulePeriod("DAILY");
        f.setScheduleCron("0 2 * * *");
        f.setScheduleEnabled(true);
        f.setOwnerUserId(ownerId);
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
