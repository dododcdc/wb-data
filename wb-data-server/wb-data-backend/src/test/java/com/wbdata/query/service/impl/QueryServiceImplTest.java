package com.wbdata.query.service.impl;

import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.plugin.DataSourceConnectionInfoFactory;
import com.wbdata.datasource.plugin.DataSourcePluginRegistry;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.plugin.api.DataSourcePlugin;
import com.wbdata.plugin.api.QueryExecutionListener;
import com.wbdata.plugin.api.QueryRequest;
import com.wbdata.plugin.api.QueryResult;
import com.wbdata.plugin.api.QueryRowHandler;
import com.wbdata.plugin.api.QueryStreamSummary;
import com.wbdata.query.exception.HighRiskSqlConfirmationRequiredException;
import com.wbdata.query.exception.QueryReadOnlyBlockedException;
import com.wbdata.query.service.MetadataService;
import com.wbdata.sql.QuerySqlInspector;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class QueryServiceImplTest {

    private final DataSourceService dataSourceService = Mockito.mock(DataSourceService.class);
    private final DataSourcePluginRegistry pluginRegistry = Mockito.mock(DataSourcePluginRegistry.class);
    private final DataSourcePlugin plugin = Mockito.mock(DataSourcePlugin.class);
    private final MetadataService metadataService = Mockito.mock(MetadataService.class);
    private final DataSourceConnectionInfoFactory connectionInfoFactory = new DataSourceConnectionInfoFactory();
    private final QueryServiceImpl service = new QueryServiceImpl(
            dataSourceService, pluginRegistry, connectionInfoFactory, metadataService);

    @Test
    void missingDataSourceThrows() {
        when(dataSourceService.getById(99L)).thenReturn(null);

        assertThatThrownBy(() -> service.executeQuery(99L, "select 1", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("数据源不存在");
    }

    @Test
    void missingPluginThrows() {
        when(dataSourceService.getById(1L)).thenReturn(dataSource());
        when(pluginRegistry.getPlugin("UNKNOWN")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.executeQuery(1L, "select 1", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未找到对应类型的插件");
    }

    @Test
    void blankDatabaseFallsBackToDataSourceDefault() {
        DataSource ds = dataSource();
        when(dataSourceService.getById(1L)).thenReturn(ds);
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        QueryResult expected = new QueryResult(List.of(), List.of(), 1L, "OK", false, 0);
        when(plugin.executeQuery(any())).thenReturn(expected);

        QueryResult actual = service.executeQuery(1L, "select 1", "");

        assertThat(actual).isSameAs(expected);
        QueryRequest sent = capturedRequest();
        assertThat(sent.connectionInfo().databaseName()).isEqualTo("default_db");
    }

    @Test
    void explicitDatabaseOverridesDefaultAndRowLimitIsForwarded() {
        when(dataSourceService.getById(1L)).thenReturn(dataSource());
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        when(plugin.executeQuery(any())).thenReturn(new QueryResult(List.of(), List.of(), 1L, "OK", false, 0));

        service.executeQuery(1L, "select 1", "other_db", 500);

        QueryRequest sent = capturedRequest();
        assertThat(sent.connectionInfo().databaseName()).isEqualTo("other_db");
        assertThat(sent.rowLimit()).isEqualTo(500);
    }

    @Test
    void connectionInfoCarriesCredentialsAndParams() {
        DataSource ds = dataSource();
        when(dataSourceService.getById(1L)).thenReturn(ds);
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        when(plugin.executeQuery(any())).thenReturn(new QueryResult(List.of(), List.of(), 1L, "OK", false, 0));

        service.executeQuery(1L, "select 1", null);

        QueryRequest sent = capturedRequest();
        assertThat(sent.connectionInfo().host()).isEqualTo("localhost");
        assertThat(sent.connectionInfo().port()).isEqualTo(3306);
        assertThat(sent.connectionInfo().username()).isEqualTo("root");
        assertThat(sent.connectionInfo().password()).isEqualTo("secret");
        assertThat(sent.connectionInfo().connectionParams()).containsEntry("useSSL", "false");
    }

    @Test
    void streamQueryDelegatesWithPooledConnectionAndRowLimit() {
        DataSource ds = dataSource();
        when(dataSourceService.getById(1L)).thenReturn(ds);
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        QueryStreamSummary expected = new QueryStreamSummary(2, true, 15L);
        QueryRowHandler handler = Mockito.mock(QueryRowHandler.class);
        when(plugin.streamQuery(any(), Mockito.same(handler))).thenReturn(expected);

        QueryStreamSummary actual = service.streamQuery(1L, "select * from t", "analytics", 100_000, handler);

        assertThat(actual).isSameAs(expected);
        ArgumentCaptor<QueryRequest> captor = ArgumentCaptor.forClass(QueryRequest.class);
        Mockito.verify(plugin).streamQuery(captor.capture(), Mockito.same(handler));
        assertThat(captor.getValue().connectionInfo().databaseName()).isEqualTo("analytics");
        assertThat(captor.getValue().sql()).isEqualTo("select * from t");
        assertThat(captor.getValue().rowLimit()).isEqualTo(100_000);
    }

    @Test
    void multiStatementIsRejectedBeforeReachingPlugin() {
        when(dataSourceService.getById(1L)).thenReturn(dataSource());
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));

        assertThatThrownBy(() -> service.executeQuery(1L, "SELECT 1; DROP TABLE orders;", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("仅支持单条 SQL");
        verifyNoInteractions(plugin);
    }

    @Test
    void ddlStatementsExecuteAndInvalidateMetadataCache() {
        when(dataSourceService.getById(1L)).thenReturn(dataSource());
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        when(plugin.executeQuery(any())).thenReturn(new QueryResult(List.of(), List.of(), 5L, "Affected rows: 0", false, 500));

        service.executeQuery(1L, "DROP TABLE IF EXISTS tmp_orders", "crm_demo", 500, true);

        QueryRequest sent = capturedRequest();
        assertThat(sent.connectionInfo().dataSourceId()).isEqualTo(1L);
        assertThat(sent.connectionInfo().databaseName()).isEqualTo("crm_demo");
        verify(metadataService).invalidate(1L);
    }

    @Test
    void highRiskSqlRequiresConfirmationUnlessExplicitlyConfirmed() {
        DataSource ds = dataSource();
        ds.setName("analytics_mysql");
        when(dataSourceService.getById(1L)).thenReturn(ds);
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));

        assertThatThrownBy(() -> service.executeQuery(1L, "DROP TABLE tmp_orders", "crm_demo", 500, false))
                .isInstanceOf(HighRiskSqlConfirmationRequiredException.class)
                .satisfies(ex -> {
                    HighRiskSqlConfirmationRequiredException hre = (HighRiskSqlConfirmationRequiredException) ex;
                    assertThat(hre.getKind()).isEqualTo(QuerySqlInspector.HighRiskKind.DROP);
                    assertThat(hre.getDataSourceName()).isEqualTo("analytics_mysql");
                    assertThat(hre.getDatabaseName()).isEqualTo("crm_demo");
                });
        assertThatThrownBy(() -> service.executeQuery(1L, "DELETE FROM orders", "crm_demo", 500, false))
                .isInstanceOf(HighRiskSqlConfirmationRequiredException.class)
                .satisfies(ex -> assertThat(((HighRiskSqlConfirmationRequiredException) ex).getKind())
                        .isEqualTo(QuerySqlInspector.HighRiskKind.DELETE_NO_WHERE));
        verifyNoInteractions(plugin);

        when(plugin.executeQuery(any())).thenReturn(new QueryResult(List.of(), List.of(), 4L, "Affected rows: 2", false, 500));
        service.executeQuery(1L, "DELETE FROM orders", "crm_demo", 500, true);
        assertThat(capturedRequest().sql()).isEqualTo("DELETE FROM orders");
    }

    @Test
    void readOnlyDataSourceBlocksWritesEvenWhenConfirmedAndAllowsReadOnlyQueries() {
        DataSource ds = dataSource();
        ds.setName("prod_mysql");
        ds.setQueryReadOnly(true);
        when(dataSourceService.getById(1L)).thenReturn(ds);
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));

        assertThatThrownBy(() -> service.executeQuery(1L, "DELETE FROM orders WHERE id = 1", "prod_db", 500, true))
                .isInstanceOf(QueryReadOnlyBlockedException.class)
                .hasMessageContaining("prod_mysql")
                .hasMessageContaining("自助查询只读保护");
        assertThatThrownBy(() -> service.executeQuery(1L, "DROP TABLE orders", "prod_db", 500, true))
                .isInstanceOf(QueryReadOnlyBlockedException.class);
        verifyNoInteractions(plugin);

        QueryResult expected = new QueryResult(List.of(), List.of(), 2L, "OK", false, 500);
        when(plugin.executeQuery(any())).thenReturn(expected);
        assertThat(service.executeQuery(1L, "SELECT * FROM orders LIMIT 10", "prod_db", 500, false))
                .isSameAs(expected);
    }

    @Test
    void sessionMutatingStatementsBypassConnectionPool() {
        when(dataSourceService.getById(1L)).thenReturn(dataSource());
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        when(plugin.executeQuery(any())).thenReturn(new QueryResult(List.of(), List.of(), 2L, "Affected rows: 0", false, 500));

        service.executeQuery(1L, "USE other_db", "crm_demo");

        QueryRequest sent = capturedRequest();
        assertThat(sent.connectionInfo().dataSourceId()).isNull();
        assertThat(sent.connectionInfo().databaseName()).isEqualTo("crm_demo");
    }

    @Test
    void streamQueryRejectsWriteStatements() {
        when(dataSourceService.getById(1L)).thenReturn(dataSource());
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        QueryRowHandler handler = Mockito.mock(QueryRowHandler.class);

        assertThatThrownBy(() -> service.streamQuery(1L, "DELETE FROM orders", "analytics", 1000, handler))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("仅支持只读查询");
        verifyNoInteractions(plugin);
    }

    @Test
    void stripsTrailingSemicolonBeforeForwardingQueryAndStreamToPlugin() {
        DataSource hiveDs = dataSource();
        hiveDs.setType("HIVE");
        when(dataSourceService.getById(1L)).thenReturn(hiveDs);
        when(pluginRegistry.getPlugin("HIVE")).thenReturn(Optional.of(plugin));
        when(plugin.executeQuery(any())).thenReturn(new QueryResult(List.of(), List.of(), 5L, "Affected rows: 0", false, 500));

        service.executeQuery(1L, "CREATE TABLE if NOT EXISTS dm_crm.t (id string) stored as orc ;", "dm_crm");

        QueryRequest ddlRequest = capturedRequest();
        assertThat(ddlRequest.sql()).isEqualTo("CREATE TABLE if NOT EXISTS dm_crm.t (id string) stored as orc");
        verify(metadataService).invalidate(1L);

        QueryRowHandler handler = Mockito.mock(QueryRowHandler.class);
        when(plugin.streamQuery(any(), Mockito.same(handler)))
                .thenReturn(new QueryStreamSummary(1, false, 3L));
        service.streamQuery(1L, "SELECT * FROM dm_crm.t;", "dm_crm", 1000, handler);

        ArgumentCaptor<QueryRequest> streamCaptor = ArgumentCaptor.forClass(QueryRequest.class);
        verify(plugin).streamQuery(streamCaptor.capture(), Mockito.same(handler));
        assertThat(streamCaptor.getValue().sql()).isEqualTo("SELECT * FROM dm_crm.t");
    }

    @Test
    void forwardsExecutionListenerToPluginQueryRequest() {
        when(dataSourceService.getById(1L)).thenReturn(dataSource());
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        when(plugin.executeQuery(any())).thenReturn(new QueryResult(List.of(), List.of(), 1L, "OK", false, 10));
        QueryExecutionListener listener = Mockito.mock(QueryExecutionListener.class);

        service.executeQuery(1L, "SELECT 1", "default_db", 10, false, listener);

        assertThat(capturedRequest().executionListener()).isSameAs(listener);
    }

    private QueryRequest capturedRequest() {
        ArgumentCaptor<QueryRequest> captor = ArgumentCaptor.forClass(QueryRequest.class);
        Mockito.verify(plugin).executeQuery(captor.capture());
        return captor.getValue();
    }

    private static DataSource dataSource() {
        DataSource ds = new DataSource();
        ds.setId(1L);
        ds.setType("MYSQL");
        ds.setHost("localhost");
        ds.setPort(3306);
        ds.setDatabaseName("default_db");
        ds.setUsername("root");
        ds.setPassword("secret");
        ds.setConnectionParams(Map.of("useSSL", "false"));
        return ds;
    }
}
