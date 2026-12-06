package com.wbdata.query.service.impl;

import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.plugin.DataSourceConnectionInfoFactory;
import com.wbdata.datasource.plugin.DataSourcePluginRegistry;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.DataSourcePlugin;
import com.wbdata.plugin.api.DialectMetadata;
import com.wbdata.plugin.api.FunctionMetadata;
import com.wbdata.plugin.api.PageResult;
import com.wbdata.plugin.api.TableSummary;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MetadataServiceImplTest {

    private final DataSourceService dataSourceService = Mockito.mock(DataSourceService.class);
    private final DataSourcePluginRegistry pluginRegistry = Mockito.mock(DataSourcePluginRegistry.class);
    private final DataSourcePlugin plugin = Mockito.mock(DataSourcePlugin.class);
    private final DataSourceConnectionInfoFactory connectionInfoFactory = new DataSourceConnectionInfoFactory();
    private final MetadataServiceImpl service = new MetadataServiceImpl(dataSourceService, pluginRegistry, connectionInfoFactory);

    @Test
    void missingDataSourceReturnsEmptyInsteadOfThrowing() {
        when(dataSourceService.getById(99L)).thenReturn(null);

        assertThat(service.getDatabases(99L)).isEmpty();
        assertThat(service.getTables(99L, "db", null, 1, 200).data()).isEmpty();
        assertThat(service.getColumns(99L, "db", "t")).isEmpty();
        assertThat(service.getDialectMetadata(99L).keywords()).isEmpty();
    }

    @Test
    void missingPluginReturnsEmptyInsteadOfThrowing() {
        when(dataSourceService.getById(1L)).thenReturn(dataSource());
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.empty());

        assertThat(service.getDatabases(1L)).isEmpty();
        assertThat(service.getTables(1L, "db", null, 1, 200).data()).isEmpty();
        assertThat(service.getColumns(1L, "db", "t")).isEmpty();
    }

    @Test
    void delegatesToPluginWhenDataSourceAndPluginExist() {
        when(dataSourceService.getById(1L)).thenReturn(dataSource());
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        when(plugin.getDatabases(Mockito.any())).thenReturn(List.of("db1", "db2"));

        assertThat(service.getDatabases(1L)).containsExactly("db1", "db2");
    }

    @Test
    void getDialectMetadataByTypeNormalizesNodeKindsAndUnknownTypes() {
        DialectMetadata hiveDialect = new DialectMetadata(
                List.of("SELECT", "LATERAL VIEW"),
                List.of(new FunctionMetadata("NVL", "空值替换", "NVL(${1:a}, ${2:b})")),
                List.of("STRING")
        );
        when(pluginRegistry.getPlugin("HIVE")).thenReturn(Optional.of(plugin));
        when(plugin.getDialectMetadata()).thenReturn(hiveDialect);
        when(pluginRegistry.getPlugin("UNKNOWN")).thenReturn(Optional.empty());

        assertThat(service.getDialectMetadataByType(" hive_sql ")).isEqualTo(hiveDialect);
        assertThat(service.getDialectMetadataByType("UNKNOWN").keywords()).isEmpty();
        assertThat(service.getDialectMetadataByType("   ").keywords()).isEmpty();
    }

    @Test
    void cachesMetadataPerDataSourceAndReloadsAfterInvalidate() {
        when(dataSourceService.getById(1L)).thenReturn(dataSource());
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        when(plugin.getDatabases(Mockito.any())).thenReturn(List.of("db1"));
        when(plugin.listAllTables(Mockito.any(), Mockito.eq("db1")))
                .thenReturn(List.of(
                        new TableSummary("orders", "TABLE", ""),
                        new TableSummary("users", "TABLE", "")
                ));
        when(plugin.getColumns(Mockito.any(), Mockito.eq("db1"), Mockito.eq("orders")))
                .thenReturn(List.of(new ColumnMetadata("id", "BIGINT", 20, false, "", true)));
        when(plugin.getTableDdl(Mockito.any(), Mockito.eq("db1"), Mockito.eq("orders")))
                .thenReturn("CREATE TABLE db1.orders (id BIGINT)");

        assertThat(service.getDatabases(1L)).containsExactly("db1");
        assertThat(service.getDatabases(1L)).containsExactly("db1");
        assertThat(service.getTables(1L, "db1", null, 1, 200).data()).hasSize(2);
        assertThat(service.getTables(1L, " DB1 ", "ord", 1, 50).data())
                .extracting(TableSummary::name)
                .containsExactly("orders");
        assertThat(service.getTables(1L, " DB1 ", " ", 2, 1).data())
                .extracting(TableSummary::name)
                .containsExactly("users");
        assertThat(service.getColumns(1L, "db1", "orders")).hasSize(1);
        assertThat(service.getColumns(1L, "DB1", "ORDERS")).hasSize(1);
        assertThat(service.getTableDdl(1L, "db1", "orders")).isEqualTo("CREATE TABLE db1.orders (id BIGINT)");
        assertThat(service.getTableDdl(1L, "DB1", "ORDERS")).isEqualTo("CREATE TABLE db1.orders (id BIGINT)");

        verify(plugin, times(1)).getDatabases(Mockito.any());
        verify(plugin, times(1)).listAllTables(Mockito.any(), Mockito.anyString());
        verify(plugin, times(1)).getColumns(Mockito.any(), Mockito.anyString(), Mockito.anyString());
        verify(plugin, times(1)).getTableDdl(Mockito.any(), Mockito.anyString(), Mockito.anyString());
        // Cache hits on tables (3 calls -> 1 load), columns (2 -> 1), ddl (2 -> 1) should not re-fetch DataSource
        verify(dataSourceService, times(4)).getById(1L);

        service.invalidate(1L);

        assertThat(service.getDatabases(1L)).containsExactly("db1");
        assertThat(service.getTables(1L, "db1", null, 1, 200).data()).hasSize(2);
        assertThat(service.getColumns(1L, "db1", "orders")).hasSize(1);
        assertThat(service.getTableDdl(1L, "db1", "orders")).isEqualTo("CREATE TABLE db1.orders (id BIGINT)");

        verify(plugin, times(2)).getDatabases(Mockito.any());
        verify(plugin, times(2)).listAllTables(Mockito.any(), Mockito.anyString());
        verify(plugin, times(2)).getColumns(Mockito.any(), Mockito.anyString(), Mockito.anyString());
        verify(plugin, times(2)).getTableDdl(Mockito.any(), Mockito.anyString(), Mockito.anyString());
    }

    @Test
    void preservesCaseSensitivityForPostgresAndAvoidsWritingStaleDataAcrossInvalidateRace() {
        DataSource pgDs = new DataSource();
        pgDs.setId(2L);
        pgDs.setType("POSTGRESQL");
        pgDs.setHost("localhost");
        when(dataSourceService.getById(2L)).thenReturn(pgDs);
        when(pluginRegistry.getPlugin("POSTGRESQL")).thenReturn(Optional.of(plugin));

        when(plugin.getColumns(Mockito.any(), Mockito.eq("Analytics"), Mockito.eq("User")))
                .thenReturn(List.of(new ColumnMetadata("upper_id", "INT", 11, false, "", true)));
        when(plugin.getColumns(Mockito.any(), Mockito.eq("Analytics"), Mockito.eq("user")))
                .thenReturn(List.of(new ColumnMetadata("lower_id", "INT", 11, false, "", true)));

        assertThat(service.getColumns(2L, "Analytics", "User")).extracting(ColumnMetadata::name)
                .containsExactly("upper_id");
        assertThat(service.getColumns(2L, "Analytics", "user")).extracting(ColumnMetadata::name)
                .containsExactly("lower_id");

        // In-flight load interrupted by invalidate() must not write stale databases into cache
        when(plugin.getDatabases(Mockito.any())).thenAnswer(invocation -> {
            service.invalidate(2L);
            return List.of("stale_db");
        }).thenReturn(List.of("fresh_db"));

        assertThat(service.getDatabases(2L)).containsExactly("stale_db");
        assertThat(service.getDatabases(2L)).containsExactly("fresh_db");
    }

    private static DataSource dataSource() {
        DataSource ds = new DataSource();
        ds.setId(1L);
        ds.setType("MYSQL");
        ds.setHost("localhost");
        return ds;
    }
}
