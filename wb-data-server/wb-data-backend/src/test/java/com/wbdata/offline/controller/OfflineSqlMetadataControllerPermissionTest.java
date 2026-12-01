package com.wbdata.offline.controller;

import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.service.AuthorizedDataSourceService;
import com.wbdata.plugin.api.DialectMetadata;
import com.wbdata.plugin.api.PageResult;
import com.wbdata.query.service.MetadataService;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OfflineSqlMetadataControllerPermissionTest {

    @Test
    void allEndpointsRequireOfflineRead() throws Exception {
        Method databases = OfflineSqlMetadataController.class.getMethod(
                "getDatabases", GroupAuthContext.class, Long.class, Long.class);
        Method tables = OfflineSqlMetadataController.class.getMethod(
                "getTables", GroupAuthContext.class, Long.class, Long.class, String.class, String.class, int.class, int.class);
        Method columns = OfflineSqlMetadataController.class.getMethod(
                "getColumns", GroupAuthContext.class, Long.class, Long.class, String.class, String.class);
        Method ddl = OfflineSqlMetadataController.class.getMethod(
                "getTableDdl", GroupAuthContext.class, Long.class, Long.class, String.class, String.class);
        Method dialect = OfflineSqlMetadataController.class.getMethod(
                "getDialectMetadata", GroupAuthContext.class, Long.class, Long.class);
        Method dialectByType = OfflineSqlMetadataController.class.getMethod(
                "getDialectMetadataByType", GroupAuthContext.class, Long.class, String.class);

        assertThat(auth(databases).value()).isEqualTo(Permission.OFFLINE_READ);
        assertThat(auth(tables).value()).isEqualTo(Permission.OFFLINE_READ);
        assertThat(auth(columns).value()).isEqualTo(Permission.OFFLINE_READ);
        assertThat(auth(ddl).value()).isEqualTo(Permission.OFFLINE_READ);
        assertThat(auth(dialect).value()).isEqualTo(Permission.OFFLINE_READ);
        assertThat(auth(dialectByType).value()).isEqualTo(Permission.OFFLINE_READ);
    }

    @Test
    void dataSourceEndpointsRequireEnabledDataSourceReadInSameGroup() {
        MetadataService metadataService = mock(MetadataService.class);
        AuthorizedDataSourceService authorizedDataSourceService = mock(AuthorizedDataSourceService.class);
        DataSource dataSource = new DataSource();
        dataSource.setGroupId(4L);
        when(authorizedDataSourceService.requireEnabledDataSource(10L, Permission.DATASOURCE_READ)).thenReturn(dataSource);
        when(metadataService.getDatabases(10L)).thenReturn(List.of("ods"));
        when(metadataService.getTables(10L, "ods", null, 1, 200)).thenReturn(new PageResult<>(List.of(), 0, 1, 200));
        when(metadataService.getColumns(10L, "ods", "orders")).thenReturn(List.of());
        when(metadataService.getTableDdl(10L, "ods", "orders")).thenReturn("CREATE TABLE orders (id BIGINT)");
        when(metadataService.getDialectMetadata(10L)).thenReturn(new DialectMetadata(List.of("SELECT"), List.of(), List.of()));

        OfflineSqlMetadataController controller = new OfflineSqlMetadataController(metadataService, authorizedDataSourceService);

        assertThat(controller.getDatabases(null, 4L, 10L).getData()).containsExactly("ods");
        controller.getTables(null, 4L, 10L, "ods", null, 1, 200);
        controller.getColumns(null, 4L, 10L, "ods", "orders");
        assertThat(controller.getTableDdl(null, 4L, 10L, "ods", "orders").getData()).contains("CREATE TABLE");
        assertThat(controller.getDialectMetadata(null, 4L, 10L).getData().keywords()).containsExactly("SELECT");

        verify(metadataService).getDatabases(10L);
        verify(metadataService).getTables(10L, "ods", null, 1, 200);
        verify(metadataService).getColumns(10L, "ods", "orders");
        verify(metadataService).getTableDdl(10L, "ods", "orders");
        verify(metadataService).getDialectMetadata(10L);
    }

    @Test
    void rejectsDataSourceBelongingToAnotherGroup() {
        MetadataService metadataService = mock(MetadataService.class);
        AuthorizedDataSourceService authorizedDataSourceService = mock(AuthorizedDataSourceService.class);
        DataSource dataSource = new DataSource();
        dataSource.setGroupId(4L);
        when(authorizedDataSourceService.requireEnabledDataSource(10L, Permission.DATASOURCE_READ)).thenReturn(dataSource);

        OfflineSqlMetadataController controller = new OfflineSqlMetadataController(metadataService, authorizedDataSourceService);

        assertThatThrownBy(() -> controller.getColumns(null, 5L, 10L, "ods", "orders"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("404 NOT_FOUND");
        verifyNoInteractions(metadataService);
    }

    @Test
    void dialectByTypeDelegatesWithoutDataSourceLookup() {
        MetadataService metadataService = mock(MetadataService.class);
        AuthorizedDataSourceService authorizedDataSourceService = mock(AuthorizedDataSourceService.class);
        DialectMetadata expected = new DialectMetadata(List.of("SELECT", "FINAL"), List.of(), List.of("String"));
        when(metadataService.getDialectMetadataByType("CLICKHOUSE")).thenReturn(expected);

        OfflineSqlMetadataController controller = new OfflineSqlMetadataController(metadataService, authorizedDataSourceService);

        assertThat(controller.getDialectMetadataByType(null, 4L, "CLICKHOUSE").getData()).isEqualTo(expected);
        verify(metadataService).getDialectMetadataByType("CLICKHOUSE");
        verifyNoInteractions(authorizedDataSourceService);
    }

    private RequireGroupAuth auth(Method method) {
        return (RequireGroupAuth) method.getParameters()[0].getAnnotations()[0];
    }
}
