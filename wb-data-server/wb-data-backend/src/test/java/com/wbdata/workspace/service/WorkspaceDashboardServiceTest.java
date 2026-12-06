package com.wbdata.workspace.service;

import com.wbdata.auth.context.GroupAccessContext;
import com.wbdata.auth.enums.Permission;
import com.wbdata.auth.enums.SystemRole;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.mapper.DataSourceMapper;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import com.wbdata.offline.repo.dto.OfflineRepoStatusResponse;
import com.wbdata.offline.repo.service.OfflineRepoStatusService;
import com.wbdata.offline.service.OfflineBranchSummaryService;
import com.wbdata.offline.service.OfflineBranchSummaryService.BranchAnalyticsSnapshot;
import com.wbdata.offline.service.OfflineBranchSummaryService.FlowScheduleEntry;
import com.wbdata.offline.service.OfflineFlowIndexService;
import com.wbdata.operations.service.OperationsExecutionService;
import com.wbdata.operations.service.OperationsExecutionService.DashboardExecutionWindow;
import com.wbdata.operations.service.OperationsExecutionService.ExecutionSample;
import com.wbdata.query.mapper.WbDatasourceQueryDailyMapper;
import com.wbdata.query.mapper.WbDatasourceQueryDailyMapper.DataSourceQueryCountRow;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkspaceDashboardServiceTest {

    @Mock
    private DataSourceMapper dataSourceMapper;
    @Mock
    private OfflineRepoStatusService offlineRepoStatusService;
    @Mock
    private OfflineBranchSummaryService offlineBranchSummaryService;
    @Mock
    private OperationsExecutionService operationsExecutionService;
    @Mock
    private OfflineFlowIndexService offlineFlowIndexService;
    @Mock
    private WbDatasourceQueryDailyMapper queryDailyMapper;

    private WorkspaceDashboardService service;
    private Clock fixedClock;

    @BeforeEach
    void setUp() {
        fixedClock = Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);
        service = new WorkspaceDashboardService(
                dataSourceMapper,
                offlineRepoStatusService,
                offlineBranchSummaryService,
                operationsExecutionService,
                offlineFlowIndexService,
                queryDailyMapper,
                fixedClock
        );
    }

    @Test
    void aggregatesFullDashboardWithMergedDataSourceUsage() {
        GroupAccessContext access = accessContext(Set.of(Permission.OFFLINE_READ, Permission.DATASOURCE_READ));

        when(offlineRepoStatusService.getRepoStatus(1L)).thenReturn(new OfflineRepoStatusResponse(
                1L, "/data/repos/wb-data-1", true, true, false, false, true, true,
                "main", "abc1234", "feat: update", Instant.parse("2026-12-05T09:00:00Z")
        ));
        when(offlineBranchSummaryService.listAvailableBranches(1L)).thenReturn(List.of("main", "feat/q4"));
        when(operationsExecutionService.listExecutionWindowForDashboard(eq(1L), eq("main"), any(), any(), anyInt()))
                .thenReturn(new DashboardExecutionWindow(
                        List.of("main"),
                        true,
                        2,
                        List.of(
                                new ExecutionSample("ods_order_pay_sync", "SUCCESS", Instant.parse("2026-12-05T02:00:00Z"), 42_000L),
                                new ExecutionSample("dwd_member_profile_df", "FAILED", Instant.parse("2026-12-04T03:00:00Z"), 120_000L)
                        )
                ));
        when(offlineFlowIndexService.isEnabled()).thenReturn(true);
        when(offlineFlowIndexService.summarizeScheduleDistribution(1L)).thenReturn(List.of(
                new WbOfflineFlowIndexMapper.ScheduleDistRow("OK", true, true, "DAILY", "0 2 * * *", 1L)
        ));
        when(offlineFlowIndexService.summarizeWorkingTreeDataSourceRefs(1L)).thenReturn(Map.of(101L, 5, 102L, 2));

        DataSource ds1 = dataSource(101L, "prod_order_mysql", "MYSQL", "ENABLED");
        DataSource ds2 = dataSource(102L, "dwh_hive_prod", "HIVE", "ENABLED");
        when(dataSourceMapper.selectList(any())).thenReturn(List.of(ds1, ds2));
        when(queryDailyMapper.sumByGroupAndDateRange(eq(1L), any(), any())).thenReturn(List.of(
                new DataSourceQueryCountRow(101L, 10L),
                new DataSourceQueryCountRow(102L, 20L)
        ));

        WorkspaceDashboardResponse response = service.getDashboard(access, null, "7d");

        assertThat(response.range()).isEqualTo("7d");
        assertThat(response.selectedBranch()).isEqualTo("main");
        assertThat(response.branchSynced()).isTrue();
        assertThat(response.operationsAvailable()).isTrue();
        assertThat(response.dailyTrend()).hasSize(7);
        assertThat(response.kpi().totalExecutions()).isEqualTo(2);
        assertThat(response.kpi().activeCount()).isEqualTo(2);
        assertThat(response.scheduleDistribution().peakHour()).isEqualTo(2);
        assertThat(response.datasourceUsage().topItems()).hasSize(2);
        assertThat(response.datasourceUsage().topItems().getFirst().name()).isEqualTo("dwh_hive_prod");
        assertThat(response.datasourceUsage().topItems().getFirst().totalUsage()).isEqualTo(22);
    }

    @Test
    void degradesGracefullyWhenKestraIsUnavailable() {
        GroupAccessContext access = accessContext(Set.of(Permission.OFFLINE_READ, Permission.DATASOURCE_READ));
        when(offlineRepoStatusService.getRepoStatus(1L)).thenReturn(new OfflineRepoStatusResponse(
                1L, "/data/repos/wb-data-1", true, true, false, false, true, false,
                "feat/q4", "def5678", "wip: q4", Instant.parse("2026-12-05T09:00:00Z")
        ));
        when(offlineBranchSummaryService.listAvailableBranches(1L)).thenReturn(List.of("main", "feat/q4"));
        when(operationsExecutionService.listExecutionWindowForDashboard(eq(1L), eq("main"), any(), any(), anyInt()))
                .thenThrow(new RuntimeException("connection refused"));
        when(offlineBranchSummaryService.summarizeBranchAnalytics(1L, "main")).thenReturn(
                new BranchAnalyticsSnapshot(true, 1, 1, List.of(new FlowScheduleEntry(true, "DAILY", "0 3 * * *")), Map.of())
        );
        when(dataSourceMapper.selectList(any())).thenReturn(List.of());

        WorkspaceDashboardResponse response = service.getDashboard(access, "main", "14d");

        assertThat(response.operationsAvailable()).isFalse();
        assertThat(response.operationsErrorMessage()).isNotBlank();
        assertThat(response.scheduleDistribution().scheduledFlowCount()).isEqualTo(1);
        assertThat(response.scheduleDistribution().peakHour()).isEqualTo(3);
    }

    @Test
    void usesIndexedBranchStatsForNonWorkingTreeBranchWhenCommitMatches() {
        GroupAccessContext access = accessContext(Set.of(Permission.OFFLINE_READ));
        when(offlineRepoStatusService.getCurrentBranch(1L)).thenReturn("feat/q4");
        when(offlineBranchSummaryService.listAvailableBranches(1L)).thenReturn(List.of("main", "feat/q4"));
        when(operationsExecutionService.listExecutionWindowForDashboard(eq(1L), eq("main"), any(), any(), anyInt()))
                .thenReturn(new DashboardExecutionWindow(List.of("main"), true, 0, List.of()));
        when(offlineFlowIndexService.isEnabled()).thenReturn(true);
        when(offlineBranchSummaryService.resolveBranchHeadCommit(1L, "main")).thenReturn("deadbeef001");
        when(offlineFlowIndexService.isBranchIndexedAtCommit(1L, "main", "deadbeef001")).thenReturn(true);
        when(offlineFlowIndexService.summarizeScheduleDistributionForBranch(1L, "main")).thenReturn(List.of(
                new WbOfflineFlowIndexMapper.ScheduleDistRow("OK", true, true, "DAILY", "0 4 * * *", 3L)
        ));
        when(offlineFlowIndexService.summarizeDataSourceRefsForBranch(1L, "main")).thenReturn(Map.of());

        WorkspaceDashboardResponse response = service.getDashboard(access, "main", "7d");

        assertThat(response.scheduleDistribution().scheduledFlowCount()).isEqualTo(3);
        assertThat(response.scheduleDistribution().peakHour()).isEqualTo(4);
        org.mockito.Mockito.verify(offlineBranchSummaryService, org.mockito.Mockito.never())
                .summarizeBranchAnalytics(1L, "main");
    }

    @Test
    void omitsDataSourceAndOfflineStatsWithoutPermissionsAndRejectsInvalidRange() {
        GroupAccessContext noPerm = accessContext(Set.of(Permission.QUERY_USE));
        WorkspaceDashboardResponse emptyResp = service.getDashboard(noPerm, null, "30d");
        assertThat(emptyResp.datasourceUsage()).isNull();
        assertThat(emptyResp.operationsAvailable()).isFalse();
        verifyNoInteractions(dataSourceMapper, operationsExecutionService);

        assertThatThrownBy(() -> service.getDashboard(noPerm, null, "90d"))
                .isInstanceOf(ResponseStatusException.class);
    }

    private GroupAccessContext accessContext(Set<Permission> permissions) {
        AuthSession user = new AuthSession(10L, "linchen", "林晨", SystemRole.USER.name(), Instant.now().plusSeconds(3600));
        Set<String> codes = permissions.stream().map(Permission::code).collect(java.util.stream.Collectors.toSet());
        return new GroupAccessContext(user, 1L, "核心交易数仓", "GROUP_ADMIN", false, codes);
    }

    private DataSource dataSource(Long id, String name, String type, String status) {
        DataSource ds = new DataSource();
        ds.setId(id);
        ds.setGroupId(1L);
        ds.setName(name);
        ds.setType(type);
        ds.setStatus(status);
        return ds;
    }
}
