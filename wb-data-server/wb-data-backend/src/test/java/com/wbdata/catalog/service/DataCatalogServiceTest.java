package com.wbdata.catalog.service;

import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.wbdata.catalog.dto.CatalogTableDetailResponse;
import com.wbdata.catalog.dto.CatalogTableListResponse;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.plugin.DataSourceConnectionInfoFactory;
import com.wbdata.datasource.plugin.DataSourcePluginRegistry;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.offline.dto.OfflineFlowDocumentResponse;
import com.wbdata.offline.dto.OfflineFlowNodeResponse;
import com.wbdata.offline.dto.OfflineFlowStageResponse;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import com.wbdata.offline.repo.service.GitWorktreeManager;
import com.wbdata.offline.repo.service.OfflineRepoStatusService;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import com.wbdata.offline.transfer.dto.TransferConfig;
import com.wbdata.offline.transfer.dto.TransferEndpointConfig;
import com.wbdata.offline.transfer.dto.TransferWriteMode;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.DataSourcePlugin;
import com.wbdata.quality.entity.WbQualityCheckLog;
import com.wbdata.quality.mapper.WbQualityCheckLogMapper;
import com.wbdata.quality.service.QualityExecutionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DataCatalogServiceTest {

    @Mock
    private WbOfflineFlowIndexMapper flowIndexMapper;
    @Mock
    private OfflineRepoStatusService repoStatusService;
    @Mock
    private OfflineFlowDocumentService flowDocumentService;
    @Mock
    private DataSourceService dataSourceService;
    @Mock
    private DataSourcePluginRegistry pluginRegistry;
    @Mock
    private DataSourceConnectionInfoFactory connectionInfoFactory;
    @Mock
    private WbQualityCheckLogMapper qualityLogMapper;
    @Mock
    private QualityExecutionService qualityExecutionService;
    @Mock
    private DataSourcePlugin plugin;

    private DataCatalogService service;

    @BeforeEach
    void setUp() {
        service = new DataCatalogService(
                flowIndexMapper,
                repoStatusService,
                flowDocumentService,
                dataSourceService,
                pluginRegistry,
                connectionInfoFactory,
                qualityLogMapper,
                qualityExecutionService
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildsEndToEndTableLineageAcrossTransferSqlAndQualityChecks() {
        DataSource mysqlDs = new DataSource();
        mysqlDs.setId(10L);
        mysqlDs.setGroupId(4L);
        mysqlDs.setName("crm-mysql");
        mysqlDs.setType("MYSQL");
        mysqlDs.setDatabaseName("crm");

        DataSource hiveDs = new DataSource();
        hiveDs.setId(20L);
        hiveDs.setGroupId(4L);
        hiveDs.setName("dw-hive");
        hiveDs.setType("HIVE");
        hiveDs.setDatabaseName("dw");

        LambdaQueryChainWrapper<DataSource> dsChain = mock(LambdaQueryChainWrapper.class);
        when(dataSourceService.lambdaQuery()).thenReturn(dsChain);
        when(dsChain.eq(any(), eq(4L))).thenReturn(dsChain);
        when(dsChain.list()).thenReturn(List.of(mysqlDs, hiveDs));

        when(repoStatusService.getCurrentBranch(4L)).thenReturn("main");

        WbOfflineFlowIndex f1 = new WbOfflineFlowIndex();
        f1.setGroupId(4L);
        f1.setBranch("main");
        f1.setFlowId("ods_orders_sync");
        f1.setFlowPath("_flows/ods_orders_sync/flow.yaml");
        f1.setHasSchedule(true);
        f1.setScheduleEnabled(true);
        f1.setSchedulePeriod("DAILY");
        f1.setFileMtimeMs(1000L);
        f1.setFileSize(200L);

        WbOfflineFlowIndex f2 = new WbOfflineFlowIndex();
        f2.setGroupId(4L);
        f2.setBranch("main");
        f2.setFlowId("dwd_orders_build");
        f2.setFlowPath("_flows/dwd_orders_build/flow.yaml");
        f2.setHasSchedule(true);
        f2.setScheduleEnabled(true);
        f2.setSchedulePeriod("DAILY");
        f2.setFileMtimeMs(2000L);
        f2.setFileSize(300L);

        when(flowIndexMapper.findByGroupAndBranch(4L, "main")).thenReturn(List.of(f1, f2));

        // Flow 1: Transfer mysql crm.t_orders -> hive dw.ods_orders
        TransferConfig tx = new TransferConfig(
                new TransferEndpointConfig(10L, "MYSQL", "crm", "t_orders", null, null, null, null),
                new TransferEndpointConfig(20L, "HIVE", "dw", "ods_orders", null, TransferWriteMode.OVERWRITE_TABLE, null, null),
                List.of(),
                List.of()
        );
        OfflineFlowDocumentResponse doc1 = emptyDoc(4L, "ods_orders_sync", f1.getFlowPath(), "Alice", List.of(
                new OfflineFlowStageResponse("s1", false, List.of(
                        new OfflineFlowNodeResponse("tx_1", "TRANSFER", null, null, null, null, tx, null)
                ))
        ));

        // Flow 2: HiveSQL dw.ods_orders -> dw.dwd_orders_d + DataQuality on dw.dwd_orders_d
        String dqJson = """
                {"database":"dw","table":"dwd_orders_d","rules":[{"id":"r1","name":"非空","type":"ROW_COUNT","operator":"GT","expectedValue":0,"severity":"BLOCK","enabled":true}]}
                """;
        OfflineFlowDocumentResponse doc2 = emptyDoc(4L, "dwd_orders_build", f2.getFlowPath(), "Bob", List.of(
                new OfflineFlowStageResponse("s1", false, List.of(
                        new OfflineFlowNodeResponse("sql_1", "HIVE_SQL", "scripts/sql_1.hql",
                                "INSERT OVERWRITE TABLE dw.dwd_orders_d SELECT * FROM dw.ods_orders",
                                20L, "HIVE", null, null),
                        new OfflineFlowNodeResponse("dq_1", "DATA_QUALITY", "scripts/dq_1.json",
                                dqJson, 20L, "HIVE", null, null)
                ))
        ));

        when(flowDocumentService.getFlowDocument(4L, f1.getFlowPath())).thenReturn(doc1);
        when(flowDocumentService.getFlowDocument(4L, f2.getFlowPath())).thenReturn(doc2);

        WbQualityCheckLog latestQ = new WbQualityCheckLog();
        latestQ.setId(55L);
        latestQ.setGroupId(4L);
        latestQ.setDatasourceId(20L);
        latestQ.setDatasourceName("dw-hive");
        latestQ.setTargetDatabase("dw");
        latestQ.setTargetTable("dwd_orders_d");
        latestQ.setOverallStatus("WARNED");
        latestQ.setExecutionId("exec-55");
        latestQ.setCreatedAt(LocalDateTime.of(2026, 12, 27, 8, 0));
        when(qualityLogMapper.findLatestPerTableByGroup(4L)).thenReturn(List.of(latestQ));

        CatalogTableListResponse list = service.listTables(4L, null, null, null, false, 1, 20);
        assertThat(list.allTableCount()).isEqualTo(3);
        assertThat(list.totalTables()).isEqualTo(3);
        assertThat(list.producedTables()).isEqualTo(2);
        assertThat(list.qualityCoveredTables()).isEqualTo(1);
        assertThat(list.alertTables()).isEqualTo(1);

        // Explicit non-existent database should return 404 rather than matching another database's table
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                service.getTableDetail(4L, 20L, "other_db", "ods_orders"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);

        // Inspect detail for middle table dw.ods_orders -> should see upstream crm.t_orders and downstream dw.dwd_orders_d
        when(dataSourceService.getById(20L)).thenReturn(hiveDs);
        when(pluginRegistry.getPlugin("HIVE")).thenReturn(Optional.of(plugin));
        when(connectionInfoFactory.pooled(hiveDs, "dw")).thenReturn(null);
        when(plugin.getColumns(null, "dw", "ods_orders")).thenReturn(List.of(
                new ColumnMetadata("order_id", "BIGINT", 20, false, "订单号", true)
        ));
        when(plugin.getTableDdl(null, "dw", "ods_orders")).thenReturn("CREATE TABLE dw.ods_orders (order_id BIGINT)");
        when(qualityExecutionService.listRecentByTable(4L, 20L, "dw", "ods_orders", 10)).thenReturn(List.of());

        CatalogTableDetailResponse detail = service.getTableDetail(4L, 20L, "dw", "ods_orders");
        assertThat(detail.producers()).hasSize(1);
        assertThat(detail.producers().get(0).flowId()).isEqualTo("ods_orders_sync");
        assertThat(detail.consumers()).hasSize(1);
        assertThat(detail.consumers().get(0).flowId()).isEqualTo("dwd_orders_build");
        assertThat(detail.lineageNodes()).hasSize(3);
        assertThat(detail.lineageEdges()).hasSize(2);
        assertThat(detail.columns()).hasSize(1);
        assertThat(detail.ddl()).contains("CREATE TABLE dw.ods_orders");
    }

    @Test
    @SuppressWarnings("unchecked")
    void supportsExplicitBranchAndReportsOtherBranchesWithAssets() {
        LambdaQueryChainWrapper<DataSource> dsChain = mock(LambdaQueryChainWrapper.class);
        when(dataSourceService.lambdaQuery()).thenReturn(dsChain);
        when(dsChain.eq(any(), eq(7L))).thenReturn(dsChain);
        when(dsChain.list()).thenReturn(List.of());
        when(repoStatusService.getCurrentBranch(7L)).thenReturn("main");

        WbOfflineFlowIndex featureRow = new WbOfflineFlowIndex();
        featureRow.setGroupId(7L);
        featureRow.setBranch("feature/daily-user-stats");
        featureRow.setFlowId("sim_daily_user_report");
        featureRow.setFlowPath("_flows/sim_daily_user_report/flow.yaml");
        when(flowIndexMapper.findByGroup(7L)).thenReturn(List.of(featureRow));
        when(flowIndexMapper.findByGroupAndBranch(7L, "main")).thenReturn(List.of());
        when(flowIndexMapper.findByGroupAndBranch(7L, "feature/daily-user-stats")).thenReturn(List.of(featureRow));
        when(qualityLogMapper.findLatestPerTableByGroup(7L)).thenReturn(List.of());
        when(flowDocumentService.getFlowDocument(7L, "_flows/sim_daily_user_report/flow.yaml"))
                .thenReturn(emptyDoc(7L, "sim_daily_user_report", "_flows/sim_daily_user_report/flow.yaml", "Alice", List.of()));

        CatalogTableListResponse mainRes = service.listTables(7L, null, null, null, false, 1, 20);
        assertThat(mainRes.branch()).isEqualTo("main");
        assertThat(mainRes.availableBranches()).containsExactly("main", "feature/daily-user-stats");
        assertThat(mainRes.otherBranchesWithAssets())
                .containsExactly(new CatalogTableListResponse.BranchAssetCount("feature/daily-user-stats", 1));

        CatalogTableListResponse featureRes = service.listTables(
                7L, "feature/daily-user-stats", null, null, null, false, 1, 20);
        assertThat(featureRes.branch()).isEqualTo("feature/daily-user-stats");
        assertThat(featureRes.scannedFlowCount()).isEqualTo(1);
        assertThat(featureRes.otherBranchesWithAssets()).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void unifiesPostgresTransferAndSqlLineageUnderSchemaKeyAndProbesConfiguredDatabase() {
        DataSource ckDs = new DataSource();
        ckDs.setId(7L);
        ckDs.setGroupId(1L);
        ckDs.setName("retail_ck_dwh");
        ckDs.setType("CLICKHOUSE");
        ckDs.setDatabaseName("retail_dw");

        DataSource pgDs = new DataSource();
        pgDs.setId(8L);
        pgDs.setGroupId(1L);
        pgDs.setName("retail_pg_mart");
        pgDs.setType("POSTGRESQL");
        pgDs.setDatabaseName("retail_mart");

        LambdaQueryChainWrapper<DataSource> dsChain = mock(LambdaQueryChainWrapper.class);
        when(dataSourceService.lambdaQuery()).thenReturn(dsChain);
        when(dsChain.eq(any(), eq(1L))).thenReturn(dsChain);
        when(dsChain.list()).thenReturn(List.of(ckDs, pgDs));
        when(repoStatusService.getCurrentBranch(1L)).thenReturn("main");

        WbOfflineFlowIndex flow = new WbOfflineFlowIndex();
        flow.setGroupId(1L);
        flow.setBranch("main");
        flow.setFlowId("ads_load_sales_report_pg");
        flow.setFlowPath("_flows/retail_dw/04_ads/ads_load_sales_report_pg/flow.yaml");
        flow.setFileMtimeMs(1000L);
        flow.setFileSize(300L);
        when(flowIndexMapper.findByGroupAndBranch(1L, "main")).thenReturn(List.of(flow));
        WbQualityCheckLog pgQLog = new WbQualityCheckLog();
        pgQLog.setId(88L);
        pgQLog.setGroupId(1L);
        pgQLog.setDatasourceId(8L);
        pgQLog.setDatasourceName("retail_pg_mart");
        pgQLog.setTargetDatabase("retail_mart");
        pgQLog.setTargetTable("ads_daily_sales_report");
        pgQLog.setOverallStatus("PASSED");
        pgQLog.setExecutionId("exec-88");
        pgQLog.setCreatedAt(LocalDateTime.of(2027, 1, 2, 0, 45));
        when(qualityLogMapper.findLatestPerTableByGroup(1L)).thenReturn(List.of(pgQLog));

        TransferConfig tx = new TransferConfig(
                new TransferEndpointConfig(7L, "CLICKHOUSE", "retail_dw", "dws_city_category_sales", null, null, null, null),
                new TransferEndpointConfig(8L, "POSTGRESQL", "retail_mart", "ads_daily_sales_report",
                        null, TransferWriteMode.APPEND,
                        List.of("DELETE FROM public.ads_daily_sales_report WHERE biz_date = '2026-12-31'"), null),
                List.of(),
                List.of()
        );
        OfflineFlowDocumentResponse doc = emptyDoc(1L, "ads_load_sales_report_pg", flow.getFlowPath(), "admin", List.of(
                new OfflineFlowStageResponse("flow_dag", false, List.of(
                        new OfflineFlowNodeResponse("transfer_node_1", "TRANSFER", null, null, null, null, tx, null),
                        new OfflineFlowNodeResponse("postgresql_node_1", "POSTGRESQL", "scripts/pg.sql",
                                "INSERT INTO public.ads_pipeline_audit SELECT biz_date, COUNT(*) FROM public.ads_daily_sales_report GROUP BY biz_date",
                                8L, "POSTGRESQL", null, null)
                ))
        ));
        when(flowDocumentService.getFlowDocument(1L, flow.getFlowPath())).thenReturn(doc);

        CatalogTableListResponse list = service.listTables(1L, null, null, null, false, 1, 20);
        // Should be 3 distinct tables (dws_city_category_sales, public.ads_daily_sales_report, public.ads_pipeline_audit),
        // NOT 4 split across retail_mart.ads_daily_sales_report and public.ads_daily_sales_report.
        assertThat(list.allTableCount()).isEqualTo(3);
        assertThat(list.records()).extracting(i -> i.database() + "." + i.table())
                .containsExactlyInAnyOrder(
                        "retail_dw.dws_city_category_sales",
                        "public.ads_daily_sales_report",
                        "public.ads_pipeline_audit"
                );

        when(dataSourceService.getById(8L)).thenReturn(pgDs);
        when(pluginRegistry.getPlugin("POSTGRESQL")).thenReturn(Optional.of(plugin));
        when(connectionInfoFactory.pooled(pgDs, "retail_mart")).thenReturn(null);
        when(plugin.getColumns(null, "retail_mart", "public.ads_daily_sales_report")).thenReturn(List.of(
                new ColumnMetadata("biz_date", "varchar", 10, false, "", false)
        ));
        when(plugin.getTableDdl(null, "retail_mart", "public.ads_daily_sales_report"))
                .thenReturn("CREATE TABLE \"public\".\"ads_daily_sales_report\" (\"biz_date\" varchar(10));");
        when(qualityExecutionService.listRecentByTable(1L, 8L, "public", "ads_daily_sales_report", 10)).thenReturn(List.of());

        CatalogTableDetailResponse detail = service.getTableDetail(1L, 8L, "public", "ads_daily_sales_report");
        assertThat(detail.producers()).hasSize(1);
        assertThat(detail.consumers()).hasSize(1);
        assertThat(detail.lineageNodes()).hasSize(3);
        assertThat(detail.lineageEdges()).hasSize(2);
        assertThat(detail.columns()).hasSize(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolvesWorktreeOncePerBuildAndReusesStaticLineageWhenOnlyQualityLogsChange() {
        GitWorktreeManager worktreeManager = mock(GitWorktreeManager.class);
        when(worktreeManager.findExistingWorktree(4L, "feature/catalog"))
                .thenReturn(Optional.of(java.nio.file.Path.of("/tmp/wb-data-4-feature")));
        service.setWorktreeManager(worktreeManager);

        DataSource mysqlDs = new DataSource();
        mysqlDs.setId(10L);
        mysqlDs.setGroupId(4L);
        mysqlDs.setName("crm-mysql");
        mysqlDs.setType("MYSQL");
        mysqlDs.setDatabaseName("crm");

        LambdaQueryChainWrapper<DataSource> dsChain = mock(LambdaQueryChainWrapper.class);
        when(dataSourceService.lambdaQuery()).thenReturn(dsChain);
        when(dsChain.eq(any(), eq(4L))).thenReturn(dsChain);
        when(dsChain.list()).thenReturn(List.of(mysqlDs));
        when(repoStatusService.getCurrentBranch(4L)).thenReturn("feature/catalog");

        WbOfflineFlowIndex f1 = new WbOfflineFlowIndex();
        f1.setGroupId(4L);
        f1.setBranch("feature/catalog");
        f1.setFlowId("flow_1");
        f1.setFlowPath("_flows/flow_1/flow.yaml");
        f1.setFileMtimeMs(1000L);
        f1.setFileSize(120L);

        WbOfflineFlowIndex f2 = new WbOfflineFlowIndex();
        f2.setGroupId(4L);
        f2.setBranch("feature/catalog");
        f2.setFlowId("flow_2");
        f2.setFlowPath("_flows/flow_2/flow.yaml");
        f2.setFileMtimeMs(2000L);
        f2.setFileSize(140L);

        when(flowIndexMapper.findByGroupAndBranch(4L, "feature/catalog")).thenReturn(List.of(f1, f2));
        when(flowDocumentService.getFlowDocument(4L, f1.getFlowPath())).thenReturn(
                emptyDoc(4L, "flow_1", f1.getFlowPath(), "Alice", List.of(
                        new OfflineFlowStageResponse("s1", false, List.of(
                                new OfflineFlowNodeResponse("sql_1", "MYSQL", "scripts/1.sql",
                                        "INSERT INTO crm.orders_agg SELECT * FROM crm.orders_raw", 10L, "MYSQL", null, null)
                        ))
                )));
        when(flowDocumentService.getFlowDocument(4L, f2.getFlowPath())).thenReturn(
                emptyDoc(4L, "flow_2", f2.getFlowPath(), "Bob", List.of(
                        new OfflineFlowStageResponse("s1", false, List.of(
                                new OfflineFlowNodeResponse("sql_2", "MYSQL", "scripts/2.sql",
                                        "INSERT INTO crm.orders_report SELECT * FROM crm.orders_agg", 10L, "MYSQL", null, null)
                        ))
                )));

        WbQualityCheckLog qPassed = new WbQualityCheckLog();
        qPassed.setId(1L);
        qPassed.setGroupId(4L);
        qPassed.setDatasourceId(10L);
        qPassed.setTargetDatabase("crm");
        qPassed.setTargetTable("orders_agg");
        qPassed.setOverallStatus(WbQualityCheckLog.STATUS_PASSED);
        qPassed.setCreatedAt(LocalDateTime.of(2027, 1, 2, 10, 0));

        WbQualityCheckLog qBlocked = new WbQualityCheckLog();
        qBlocked.setId(2L);
        qBlocked.setGroupId(4L);
        qBlocked.setDatasourceId(10L);
        qBlocked.setTargetDatabase("crm");
        qBlocked.setTargetTable("orders_agg");
        qBlocked.setOverallStatus(WbQualityCheckLog.STATUS_BLOCKED);
        qBlocked.setCreatedAt(LocalDateTime.of(2027, 1, 2, 11, 0));

        when(qualityLogMapper.findLatestPerTableByGroup(4L))
                .thenReturn(List.of(qPassed))
                .thenReturn(List.of(qBlocked));

        CatalogTableListResponse first = service.listTables(4L, "feature/catalog", null, null, null, false, 1, 20);
        assertThat(first.alertTables()).isZero();
        verify(worktreeManager, times(1)).findExistingWorktree(4L, "feature/catalog");
        verify(flowDocumentService, times(1)).getFlowDocument(4L, f1.getFlowPath());
        verify(flowDocumentService, times(1)).getFlowDocument(4L, f2.getFlowPath());

        CatalogTableListResponse second = service.listTables(4L, "feature/catalog", null, null, "BLOCKED", false, 1, 20);
        assertThat(second.alertTables()).isEqualTo(1);
        assertThat(second.records()).hasSize(1);
        assertThat(second.records().getFirst().table()).isEqualTo("orders_agg");
        assertThat(second.records().getFirst().latestQualityStatus()).isEqualTo(WbQualityCheckLog.STATUS_BLOCKED);

        // Static flow lineage must NOT be re-parsed when only quality logs changed
        verify(worktreeManager, times(1)).findExistingWorktree(4L, "feature/catalog");
        verify(flowDocumentService, times(1)).getFlowDocument(4L, f1.getFlowPath());
        verify(flowDocumentService, times(1)).getFlowDocument(4L, f2.getFlowPath());
    }

    private static OfflineFlowDocumentResponse emptyDoc(Long groupId,
                                                        String flowId,
                                                        String path,
                                                        String ownerName,
                                                        List<OfflineFlowStageResponse> stages) {
        return new OfflineFlowDocumentResponse(
                groupId, path, flowId, "pg-" + groupId, "h1", 1000L,
                stages, List.of(), Map.of(), null, null, "Asia/Shanghai",
                null, 1L, ownerName, "user", "ACTIVE"
        );
    }
}
