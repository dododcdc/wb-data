package com.wbdata.query.controller;

import com.wbdata.auth.enums.Permission;
import com.wbdata.datasource.service.AuthorizedDataSourceService;
import com.wbdata.query.dto.QueryExportCreateRequest;
import com.wbdata.query.dto.QueryPageResponse;
import com.wbdata.query.enums.ExportFormat;
import com.wbdata.query.service.MetadataService;
import com.wbdata.query.service.QueryExportService;
import com.wbdata.query.service.QueryResultPageService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.core.io.ByteArrayResource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class QueryControllerPermissionTest {

    private final MetadataService metadataService = Mockito.mock(MetadataService.class);
    private final QueryResultPageService queryResultPageService = Mockito.mock(QueryResultPageService.class);
    private final QueryExportService queryExportService = Mockito.mock(QueryExportService.class);
    private final AuthorizedDataSourceService authorizedDataSourceService = Mockito.mock(AuthorizedDataSourceService.class);
    private final QueryController controller = new QueryController(
            metadataService, queryResultPageService, queryExportService, authorizedDataSourceService);

    @Test
    void executeRequiresQueryUsePermission() {
        QueryPageResponse result = new QueryPageResponse(
                "r1", List.of(), List.of(), 1L, "OK", false, 5000, 1, 100, 0, 0, false, false);
        when(queryResultPageService.executePagedQuery(1L, "select 1", "db", null, 100)).thenReturn(result);

        assertThat(controller.execute(1L, new QueryRequest("select 1", "db", null, 100)).getData()).isSameAs(result);
        verify(authorizedDataSourceService).requireEnabledDataSource(1L, Permission.QUERY_USE);
    }

    @Test
    void resultPageDelegatesToPageService() {
        QueryPageResponse result = new QueryPageResponse(
                "r1", List.of(), List.of(), 1L, "OK", false, 5000, 2, 100, 150, 2, false, true);
        when(queryResultPageService.getPage("r1", 2, 100)).thenReturn(result);

        assertThat(controller.getResultPage("r1", 2, 100).getData()).isSameAs(result);
        verify(queryResultPageService).getPage("r1", 2, 100);
        verifyNoInteractions(authorizedDataSourceService);
    }

    @Test
    void metadataEndpointsRequireQueryUsePermission() {
        controller.getDatabases(1L);
        controller.getTables(2L, "db", null, 1, 200);
        controller.getColumns(3L, "db", "table");
        controller.getDialectMetadata(4L);
        controller.getTableDdl(5L, "db", "table");

        for (long dataSourceId = 1; dataSourceId <= 5; dataSourceId++) {
            verify(authorizedDataSourceService).requireEnabledDataSource(dataSourceId, Permission.QUERY_USE);
        }
    }

    @Test
    void exportCreationDelegatesAuthorizationToService() {
        controller.createExportTask(1L, new QueryExportCreateRequest("select 1", "db", ExportFormat.CSV));

        verify(queryExportService).createExportTask(1L, "select 1", "db", "csv");
        verifyNoInteractions(authorizedDataSourceService);
    }

    @Test
    void exportDefaultsToCsvWhenFormatOmitted() {
        controller.createExportTask(1L, new QueryExportCreateRequest("select 1", "db", null));
        verify(queryExportService).createExportTask(1L, "select 1", "db", "csv");
    }

    @Test
    void taskListingDetailsDownloadAndCancelDelegateAuthorizationToService() {
        ByteArrayResource resource = new ByteArrayResource(new byte[0]);
        when(queryExportService.getDownload("t1"))
                .thenReturn(new QueryExportService.ExportDownload("export.csv", resource));

        controller.listExportTasks();
        controller.getExportTask("t1");
        controller.cancelExportTask("t1");
        assertThat(controller.downloadExportTask("t1").getBody()).isSameAs(resource);

        verify(queryExportService).listTasks();
        verify(queryExportService).getTask("t1");
        verify(queryExportService).cancelTask("t1");
        verify(queryExportService).getDownload("t1");
        verifyNoInteractions(authorizedDataSourceService);
    }
}
