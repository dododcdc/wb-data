package com.wbdata.query.controller;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.dto.PageResult;
import com.wbdata.datasource.service.AuthorizedDataSourceService;
import com.wbdata.query.dto.HighRiskSqlConfirmationPayload;
import com.wbdata.query.dto.QueryCancelResponse;
import com.wbdata.query.dto.QueryExportCreateRequest;
import com.wbdata.query.dto.QueryHistoryItemResponse;
import com.wbdata.query.dto.QueryPageResponse;
import com.wbdata.query.enums.ExportFormat;
import com.wbdata.query.enums.QueryCancelStatus;
import com.wbdata.query.exception.HighRiskSqlConfirmationRequiredException;
import com.wbdata.query.exception.QueryCancelledException;
import com.wbdata.query.exception.QueryReadOnlyBlockedException;
import com.wbdata.query.service.ActiveQueryRegistry;
import com.wbdata.query.service.MetadataService;
import com.wbdata.query.service.QueryExportService;
import com.wbdata.query.service.QueryHistoryService;
import com.wbdata.query.service.QueryResultPageService;
import com.wbdata.sql.QuerySqlInspector;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class QueryControllerPermissionTest {

    private final MetadataService metadataService = Mockito.mock(MetadataService.class);
    private final QueryResultPageService queryResultPageService = Mockito.mock(QueryResultPageService.class);
    private final QueryExportService queryExportService = Mockito.mock(QueryExportService.class);
    private final QueryHistoryService queryHistoryService = Mockito.mock(QueryHistoryService.class);
    private final AuthorizedDataSourceService authorizedDataSourceService = Mockito.mock(AuthorizedDataSourceService.class);
    private final ActiveQueryRegistry activeQueryRegistry = Mockito.mock(ActiveQueryRegistry.class);
    private final QueryController controller = new QueryController(
            metadataService, queryResultPageService, queryExportService, queryHistoryService,
            authorizedDataSourceService, activeQueryRegistry);

    @Test
    void executeRequiresQueryUsePermission() {
        QueryPageResponse result = new QueryPageResponse(
                "r1", List.of(), List.of(), 1L, "OK", false, 5000, 1, 100, 0, 0, false, false);
        when(queryResultPageService.executePagedQuery(1L, "select 1", "db", null, 100, false, null)).thenReturn(result);

        assertThat(controller.execute(1L, new QueryRequest("select 1", "db", null, 100)).getData()).isSameAs(result);
        verify(authorizedDataSourceService).requireEnabledDataSource(1L, Permission.QUERY_USE);
    }

    @Test
    void executeForwardsConfirmHighRiskAndMapsConflictResponse() {
        QueryPageResponse result = new QueryPageResponse(
                null, List.of(), List.of(), 5L, "OK", false, 5000, 1, 100, 0, 0, false, false);
        when(queryResultPageService.executePagedQuery(1L, "DROP TABLE tmp_x", "db", 1, 100, true, null)).thenReturn(result);

        assertThat(controller.execute(1L, new QueryRequest("DROP TABLE tmp_x", "db", 1, 100, true)).getData())
                .isSameAs(result);

        var response = controller.handleHighRiskConfirmation(
                new HighRiskSqlConfirmationRequiredException(
                        QuerySqlInspector.HighRiskKind.DROP, "prod_mysql", "db"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getCode()).isEqualTo(409);
        assertThat(response.getBody().getData().code())
                .isEqualTo(HighRiskSqlConfirmationPayload.ERROR_CODE);
        assertThat(response.getBody().getData().kind()).isEqualTo("DROP");

        var roResponse = controller.handleQueryReadOnlyBlocked(new QueryReadOnlyBlockedException("prod_mysql"));
        assertThat(roResponse.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(roResponse.getBody()).isNotNull();
        assertThat(roResponse.getBody().getCode()).isEqualTo(403);
        assertThat(roResponse.getBody().getData()).containsEntry("code", QueryReadOnlyBlockedException.ERROR_CODE);

        var cancelExResponse = controller.handleQueryCancelled(new QueryCancelledException("q-1"));
        assertThat(cancelExResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(cancelExResponse.getBody()).isNotNull();
        assertThat(cancelExResponse.getBody().getData())
                .containsEntry("code", QueryCancelledException.ERROR_CODE)
                .containsEntry("queryId", "q-1");
    }

    @Test
    void cancelDelegatesWithCurrentAuthenticatedUser() {
        AuthContext.set(new AuthSession(7L, "alice", "Alice", "USER", Instant.now().plusSeconds(300)));
        try {
            QueryCancelResponse expected = new QueryCancelResponse("q-cancel-1", true, QueryCancelStatus.CANCELLED);
            when(activeQueryRegistry.cancel("q-cancel-1", 7L, false)).thenReturn(expected);

            assertThat(controller.cancel("q-cancel-1").getData()).isSameAs(expected);
        } finally {
            AuthContext.clear();
        }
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

    @Test
    void historyEndpointsRequireQueryUseGroupAuthAndDelegateToService() throws NoSuchMethodException {
        GroupAuthContext auth = new GroupAuthContext(
                new AuthSession(7L, "alice", "Alice", "USER", Instant.now().plusSeconds(3600)),
                10L,
                "Analytics");
        PageResult<QueryHistoryItemResponse> page = new PageResult<>();
        page.setRecords(List.of());
        page.setTotal(0);
        page.setCurrent(1);
        page.setSize(30);
        page.setPages(0);
        when(queryHistoryService.listHistory(10L, 7L, 3L, "SUCCESS", "orders", 2, 20)).thenReturn(page);
        when(queryHistoryService.clearHistory(10L, 7L)).thenReturn(5);

        assertThat(controller.listHistory(auth, 3L, "SUCCESS", "orders", 2, 20).getData()).isSameAs(page);
        assertThat(controller.deleteHistory(auth, 99L).getData()).isNull();
        assertThat(controller.clearHistory(auth).getData()).isEqualTo(5);

        verify(queryHistoryService).listHistory(10L, 7L, 3L, "SUCCESS", "orders", 2, 20);
        verify(queryHistoryService).deleteHistory(10L, 7L, 99L);
        verify(queryHistoryService).clearHistory(10L, 7L);

        assertRequireQueryUseOnFirstParam(QueryController.class.getMethod(
                "listHistory", GroupAuthContext.class, Long.class, String.class, String.class, int.class, int.class));
        assertRequireQueryUseOnFirstParam(QueryController.class.getMethod(
                "deleteHistory", GroupAuthContext.class, Long.class));
        assertRequireQueryUseOnFirstParam(QueryController.class.getMethod(
                "clearHistory", GroupAuthContext.class));
    }

    private static void assertRequireQueryUseOnFirstParam(Method method) {
        RequireGroupAuth annotation = method.getParameters()[0].getAnnotation(RequireGroupAuth.class);
        assertThat(annotation).isNotNull();
        assertThat(annotation.value()).isEqualTo(Permission.QUERY_USE);
    }
}
