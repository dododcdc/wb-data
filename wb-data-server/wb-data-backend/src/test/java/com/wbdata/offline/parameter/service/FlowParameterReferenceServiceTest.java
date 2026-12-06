package com.wbdata.offline.parameter.service;

import com.wbdata.group.entity.WbProjectGroup;
import com.wbdata.group.mapper.WbProjectGroupMapper;
import com.wbdata.offline.entity.WbOfflineFlowParameterRef;
import com.wbdata.offline.mapper.WbOfflineFlowParameterRefMapper;
import com.wbdata.offline.service.OfflineFlowIndexService;
import com.wbdata.parameter.service.ParameterGroupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FlowParameterReferenceServiceTest {

    private WbOfflineFlowParameterRefMapper refMapper;
    private OfflineFlowIndexService indexService;
    private WbProjectGroupMapper groupMapper;
    private FlowParameterReferenceService service;

    @BeforeEach
    void createService() {
        refMapper = Mockito.mock(WbOfflineFlowParameterRefMapper.class);
        indexService = Mockito.mock(OfflineFlowIndexService.class);
        groupMapper = Mockito.mock(WbProjectGroupMapper.class);
        service = new FlowParameterReferenceService(refMapper, indexService, groupMapper);
    }

    @Test
    void returnsEmptyWhenIndexHasNoReferences() {
        when(refMapper.findByTarget(ParameterGroupService.SCOPE_GROUP, 1L, "crm")).thenReturn(List.of());

        var resp = service.findReferences(1L, "crm");

        assertThat(resp.totalCount()).isZero();
        assertThat(resp.sampleFlows()).isEmpty();
        assertThat(resp.groupBreakdown()).isEmpty();
        verify(indexService).ensureGlobalIndexReady();
    }

    @Test
    void countsDistinctSortedFlowsAndLimitsSamplesToFive() {
        List<WbOfflineFlowParameterRef> rows = new ArrayList<>();
        for (int i = 6; i >= 0; i--) {
            var row = new WbOfflineFlowParameterRef();
            row.setFlowGroupId(1L);
            row.setFlowPath("_flows/flow-" + (char) ('a' + i) + "/flow.yaml");
            rows.add(row);
        }
        // Duplicate row for flow-a should be deduplicated
        var dup = new WbOfflineFlowParameterRef();
        dup.setFlowGroupId(1L);
        dup.setFlowPath("_flows/flow-a/flow.yaml");
        rows.add(dup);

        when(refMapper.findByTarget(ParameterGroupService.SCOPE_GROUP, 1L, "crm")).thenReturn(rows);
        var group1 = new WbProjectGroup();
        group1.setId(1L);
        group1.setName("项目组1");
        when(groupMapper.selectBatchIds(Mockito.anyCollection())).thenReturn(List.of(group1));

        var resp = service.findReferences(1L, "crm");

        assertThat(resp.totalCount()).isEqualTo(7);
        assertThat(resp.sampleFlows()).containsExactly(
                "_flows/flow-a", "_flows/flow-b", "_flows/flow-c", "_flows/flow-d", "_flows/flow-e");
        assertThat(resp.groupBreakdown()).singleElement().satisfies(item -> {
            assertThat(item.groupName()).isEqualTo("项目组1");
            assertThat(item.count()).isEqualTo(7);
            assertThat(item.sampleFlows()).hasSize(5);
        });
    }

    @Test
    void passesNullSourceGroupIdForGlobalScopeAndBuildsCrossGroupBreakdown() {
        var row1 = new WbOfflineFlowParameterRef();
        row1.setFlowGroupId(1L);
        row1.setFlowPath("_flows/a/flow.yaml");
        var row2 = new WbOfflineFlowParameterRef();
        row2.setFlowGroupId(2L);
        row2.setFlowPath("_flows/b/flow.yaml");

        when(refMapper.findByTarget(ParameterGroupService.SCOPE_GLOBAL, null, "shared_cfg"))
                .thenReturn(List.of(row1, row2));
        var g1 = new WbProjectGroup();
        g1.setId(1L);
        g1.setName("项目组A");
        var g2 = new WbProjectGroup();
        g2.setId(2L);
        g2.setName("项目组B");
        when(groupMapper.selectBatchIds(Mockito.anyCollection())).thenReturn(List.of(g1, g2));

        var resp = service.findReferences(ParameterGroupService.SCOPE_GLOBAL, 1L, "shared_cfg");

        verify(indexService).ensureGlobalIndexReady();
        assertThat(resp.totalCount()).isEqualTo(2);
        assertThat(resp.groupBreakdown()).hasSize(2);
        assertThat(resp.groupBreakdown().get(0).groupName()).isEqualTo("项目组A");
        assertThat(resp.groupBreakdown().get(1).groupName()).isEqualTo("项目组B");
    }
}
