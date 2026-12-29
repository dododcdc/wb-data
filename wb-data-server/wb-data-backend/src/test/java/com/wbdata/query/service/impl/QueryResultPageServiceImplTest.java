package com.wbdata.query.service.impl;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.service.AuthGroupAccessPort;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.auth.service.GroupAuthorizationService;
import com.wbdata.auth.service.PermissionService;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.event.DataSourceInvalidatedEvent;
import com.wbdata.datasource.service.AuthorizedDataSourceService;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.QueryExecutionListener;
import com.wbdata.plugin.api.QueryResult;
import com.wbdata.query.dto.QueryPageResponse;
import com.wbdata.query.exception.HighRiskSqlConfirmationRequiredException;
import com.wbdata.query.exception.QueryCancelledException;
import com.wbdata.query.exception.QueryReadOnlyBlockedException;
import com.wbdata.query.service.ActiveQueryRegistry;
import com.wbdata.query.service.QueryHistoryService;
import com.wbdata.query.service.QueryService;
import com.wbdata.sql.QuerySqlInspector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QueryResultPageServiceImplTest {

    private final QueryService queryService = Mockito.mock(QueryService.class);
    private final DataSourceService dataSourceService = Mockito.mock(DataSourceService.class);
    private final AuthGroupAccessPort groupAccessPort = Mockito.mock(AuthGroupAccessPort.class);
    private final GroupAuthorizationService authorizationService = new GroupAuthorizationService(
            groupAccessPort, new PermissionService());
    private final AuthorizedDataSourceService authorizedDataSourceService = new AuthorizedDataSourceService(
            dataSourceService, authorizationService);
    private final QueryResultPageServiceImpl service = new QueryResultPageServiceImpl(
            queryService, authorizedDataSourceService);
    private final DataSource dataSource = new DataSource();
    private final Map<Long, Set<Long>> membershipsByGroup = new LinkedHashMap<>();

    @BeforeEach
    void setup() {
        login(1L, "USER");
        dataSource.setId(1L);
        dataSource.setGroupId(10L);
        dataSource.setStatus("ENABLED");
        when(dataSourceService.getById(1L)).thenReturn(dataSource);
        for (long groupId : List.of(10L, 20L)) {
            membershipsByGroup.put(groupId, new LinkedHashSet<>(List.of(1L, 2L)));
        }
        when(groupAccessPort.findGroupAccess(anyLong(), anyLong(), anyBoolean())).thenAnswer(invocation -> {
            Long groupId = invocation.getArgument(0);
            Long userId = invocation.getArgument(1);
            boolean includeMembership = invocation.getArgument(2);
            Set<Long> members = membershipsByGroup.get(groupId);
            if (members == null) {
                return Optional.empty();
            }
            String role = includeMembership && members.contains(userId) ? "DEVELOPER" : null;
            return Optional.of(new AuthGroupAccessPort.AuthGroupSnapshot(
                    groupId, "group-" + groupId, "active", role));
        });
    }

    @AfterEach
    void tearDown() {
        AuthContext.clear();
    }

    @Test
    void executePagedQueryFetchesInteractiveLimitAndSlicesPages() {
        List<ColumnMetadata> columns = List.of(new ColumnMetadata("id", "BIGINT", 20, false, "", true));
        List<Map<String, Object>> rows = rows(250);
        when(queryService.executeQuery(1L, "SELECT id FROM orders", "db", QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT, false))
                .thenReturn(new QueryResult(columns, rows, 42L, "Success", false, QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT));

        QueryPageResponse page1 = service.executePagedQuery(1L, "SELECT id FROM orders", "db", null, null);
        assertThat(page1.resultId()).isNotBlank();
        assertThat(page1.page()).isEqualTo(1);
        assertThat(page1.pageSize()).isEqualTo(QueryResultPageServiceImpl.DEFAULT_PAGE_SIZE);
        assertThat(page1.totalRows()).isEqualTo(250);
        assertThat(page1.totalPages()).isEqualTo(3);
        assertThat(page1.hasPreviousPage()).isFalse();
        assertThat(page1.hasNextPage()).isTrue();
        assertThat(page1.rows()).hasSize(100);
        assertThat(page1.rows().get(0)).containsEntry("id", 1);
        assertThat(page1.rows().get(99)).containsEntry("id", 100);
        verify(queryService).executeQuery(1L, "SELECT id FROM orders", "db", QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT, false);

        QueryPageResponse page3 = service.getPage(page1.resultId(), 3, 100);
        assertThat(page3.page()).isEqualTo(3);
        assertThat(page3.totalRows()).isEqualTo(250);
        assertThat(page3.totalPages()).isEqualTo(3);
        assertThat(page3.hasPreviousPage()).isTrue();
        assertThat(page3.hasNextPage()).isFalse();
        assertThat(page3.rows()).hasSize(50);
        assertThat(page3.rows().get(0)).containsEntry("id", 201);
        assertThat(page3.rows().get(49)).containsEntry("id", 250);

        QueryPageResponse resized = service.getPage(page1.resultId(), 99, 50);
        assertThat(resized.page()).isEqualTo(5);
        assertThat(resized.pageSize()).isEqualTo(50);
        assertThat(resized.totalPages()).isEqualTo(5);
        assertThat(resized.rows()).hasSize(50);
        assertThat(resized.rows().get(0)).containsEntry("id", 201);
    }

    @Test
    void clampsPageSizeToAllowedBounds() {
        List<ColumnMetadata> columns = List.of(new ColumnMetadata("id", "BIGINT", 20, false, "", true));
        when(queryService.executeQuery(1L, "SELECT id FROM t", "db", QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT, false))
                .thenReturn(new QueryResult(columns, rows(30), 5L, "Success", false, QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT));

        QueryPageResponse minClamped = service.executePagedQuery(1L, "SELECT id FROM t", "db", 1, 1);
        assertThat(minClamped.pageSize()).isEqualTo(QueryResultPageServiceImpl.MIN_PAGE_SIZE);
        assertThat(minClamped.rows()).hasSize(10);
        assertThat(minClamped.totalPages()).isEqualTo(3);

        QueryPageResponse maxClamped = service.getPage(minClamped.resultId(), 1, 5000);
        assertThat(maxClamped.pageSize()).isEqualTo(QueryResultPageServiceImpl.MAX_PAGE_SIZE);
        assertThat(maxClamped.rows()).hasSize(30);
        assertThat(maxClamped.totalPages()).isEqualTo(1);
    }

    @Test
    void emptyOrNonTabularResultDoesNotAllocateCachedSession() {
        when(queryService.executeQuery(1L, "DROP TABLE tmp_x", "db", QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT, true))
                .thenReturn(new QueryResult(List.of(), List.of(), 12L, "执行成功", false, QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT));

        QueryPageResponse response = service.executePagedQuery(1L, "DROP TABLE tmp_x", "db", 1, 100, true);
        assertThat(response.resultId()).isNull();
        assertThat(response.totalRows()).isZero();
        assertThat(response.totalPages()).isZero();
        assertThat(response.hasNextPage()).isFalse();
        assertThat(response.hasPreviousPage()).isFalse();
        assertThat(response.message()).isEqualTo("执行成功");
    }

    @ParameterizedTest
    @ValueSource(strings = {"USER", "SYSTEM_ADMIN"})
    void otherUsersCannotReadOwnersCachedResultPage(String otherRole) {
        List<ColumnMetadata> columns = List.of(new ColumnMetadata("id", "BIGINT", 20, false, "", true));
        when(queryService.executeQuery(1L, "SELECT 1", "db", QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT, false))
                .thenReturn(new QueryResult(columns, rows(15), 3L, "Success", false, QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT));

        String resultId = service.executePagedQuery(1L, "SELECT 1", "db", 1, 10).resultId();
        login(2L, otherRole);

        assertStatus(HttpStatus.NOT_FOUND, () -> service.getPage(resultId, 1, 10));
    }

    @Test
    void groupReassignmentInvalidatesAccessToCachedResultPage() {
        List<ColumnMetadata> columns = List.of(new ColumnMetadata("id", "BIGINT", 20, false, "", true));
        when(queryService.executeQuery(1L, "SELECT 1", "db", QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT, false))
                .thenReturn(new QueryResult(columns, rows(15), 3L, "Success", false, QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT));

        String resultId = service.executePagedQuery(1L, "SELECT 1", "db", 1, 10).resultId();
        dataSource.setGroupId(20L);

        assertStatus(HttpStatus.FORBIDDEN, () -> service.getPage(resultId, 1, 10));
    }

    @Test
    void invalidationEventEvictsMatchingDataSourceSessionsOnly() {
        DataSource ds2 = new DataSource();
        ds2.setId(2L);
        ds2.setGroupId(10L);
        ds2.setStatus("ENABLED");
        when(dataSourceService.getById(2L)).thenReturn(ds2);

        List<ColumnMetadata> columns = List.of(new ColumnMetadata("id", "BIGINT", 20, false, "", true));
        when(queryService.executeQuery(1L, "SELECT 1", "db", QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT, false))
                .thenReturn(new QueryResult(columns, rows(12), 2L, "Success", false, QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT));
        when(queryService.executeQuery(2L, "SELECT 2", "db", QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT, false))
                .thenReturn(new QueryResult(columns, rows(12), 2L, "Success", false, QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT));

        String r1 = service.executePagedQuery(1L, "SELECT 1", "db", 1, 10).resultId();
        String r2 = service.executePagedQuery(2L, "SELECT 2", "db", 1, 10).resultId();

        service.onDataSourceInvalidated(new DataSourceInvalidatedEvent(1L));

        assertStatus(HttpStatus.NOT_FOUND, () -> service.getPage(r1, 1, 10));
        assertThat(service.getPage(r2, 2, 10).rows()).hasSize(2);
    }

    @Test
    void boundedWeightEvictsOlderSessionsWhenRowBudgetExceeded() {
        QueryResultPageServiceImpl bounded = new QueryResultPageServiceImpl(
                queryService, authorizedDataSourceService, 20L, 100);
        List<ColumnMetadata> columns = List.of(new ColumnMetadata("id", "BIGINT", 20, false, "", true));
        when(queryService.executeQuery(1L, "SELECT 1", "db", 100, false))
                .thenReturn(new QueryResult(columns, rows(10), 2L, "Success", false, 100))
                .thenReturn(new QueryResult(columns, rows(10), 2L, "Success", false, 100))
                .thenReturn(new QueryResult(columns, rows(10), 2L, "Success", false, 100))
                .thenReturn(new QueryResult(columns, rows(10), 2L, "Success", false, 100));

        List<String> sessionIds = List.of(
                bounded.executePagedQuery(1L, "SELECT 1", "db", 1, 5).resultId(),
                bounded.executePagedQuery(1L, "SELECT 1", "db", 1, 5).resultId(),
                bounded.executePagedQuery(1L, "SELECT 1", "db", 1, 5).resultId(),
                bounded.executePagedQuery(1L, "SELECT 1", "db", 1, 5).resultId()
        );
        assertThat(bounded.cachedSessionCountForTest()).isLessThanOrEqualTo(2);

        int evictedCount = 0;
        for (String id : sessionIds) {
            try {
                bounded.getPage(id, 1, 5);
            } catch (ResponseStatusException ex) {
                assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
                evictedCount++;
            }
        }
        assertThat(evictedCount).isGreaterThanOrEqualTo(2);
    }

    @Test
    void executePagedQueryRecordsHistoryOnSuccessAndFailure() {
        QueryHistoryService historyService = Mockito.mock(QueryHistoryService.class);
        service.setQueryHistoryService(historyService);

        List<ColumnMetadata> columns = List.of(new ColumnMetadata("id", "BIGINT", 20, false, "", true));
        when(queryService.executeQuery(1L, "SELECT id FROM orders", "db", QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT, false))
                .thenReturn(new QueryResult(columns, rows(3), 45L, "Success", false, QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT));

        service.executePagedQuery(1L, "SELECT id FROM orders", "db", 1, 50);

        verify(historyService).recordSuccess(10L, 1L, dataSource, "db", "SELECT id FROM orders", 45L, 3);

        when(queryService.executeQuery(1L, "SELECT * FROM missing_tbl", "db", QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT, false))
                .thenThrow(new IllegalStateException("Table 'db.missing_tbl' doesn't exist"));

        assertThatThrownBy(() -> service.executePagedQuery(1L, "SELECT * FROM missing_tbl", "db", 1, 50))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing_tbl");

        verify(historyService).recordFailure(
                Mockito.eq(10L),
                Mockito.eq(1L),
                Mockito.same(dataSource),
                Mockito.eq("db"),
                Mockito.eq("SELECT * FROM missing_tbl"),
                Mockito.anyLong(),
                Mockito.eq("Table 'db.missing_tbl' doesn't exist"));
    }

    @Test
    void guardrailBlocksDoNotPolluteQueryHistory() {
        QueryHistoryService historyService = Mockito.mock(QueryHistoryService.class);
        service.setQueryHistoryService(historyService);

        when(queryService.executeQuery(1L, "DROP TABLE tmp_x", "db", QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT, false))
                .thenThrow(new HighRiskSqlConfirmationRequiredException(
                        QuerySqlInspector.HighRiskKind.DROP, "prod_mysql", "db"));
        assertThatThrownBy(() -> service.executePagedQuery(1L, "DROP TABLE tmp_x", "db", 1, 50, false))
                .isInstanceOf(HighRiskSqlConfirmationRequiredException.class);

        when(queryService.executeQuery(1L, "DELETE FROM orders WHERE id = 1", "db", QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT, false))
                .thenThrow(new QueryReadOnlyBlockedException("prod_mysql"));
        assertThatThrownBy(() -> service.executePagedQuery(1L, "DELETE FROM orders WHERE id = 1", "db", 1, 50, false))
                .isInstanceOf(QueryReadOnlyBlockedException.class);

        Mockito.verifyNoInteractions(historyService);
    }

    @Test
    void activeQueryCancellationConvertsRuntimeErrorToCancelledRecordsHistoryAndCleansUpRegistry() throws Exception {
        ActiveQueryRegistry registry = new ActiveQueryRegistry();
        QueryHistoryService historyService = Mockito.mock(QueryHistoryService.class);
        service.setActiveQueryRegistry(registry);
        service.setQueryHistoryService(historyService);
        java.sql.Statement statement = Mockito.mock(java.sql.Statement.class);

        when(queryService.executeQuery(
                Mockito.eq(1L),
                Mockito.eq("SELECT SLEEP(30)"),
                Mockito.eq("db"),
                Mockito.eq(QueryResultPageServiceImpl.INTERACTIVE_FETCH_LIMIT),
                Mockito.eq(false),
                Mockito.any(QueryExecutionListener.class)))
                .thenAnswer(invocation -> {
                    QueryExecutionListener listener = invocation.getArgument(5);
                    listener.onStatementCreated(statement);
                    try {
                        registry.cancel("q-live-cancel", 1L, false);
                        throw new IllegalStateException("MySQLStatementCancelledException");
                    } finally {
                        listener.onStatementClosed(statement);
                    }
                });

        assertThatThrownBy(() -> service.executePagedQuery(1L, "SELECT SLEEP(30)", "db", 1, 50, false, "q-live-cancel"))
                .isInstanceOf(QueryCancelledException.class)
                .hasMessage("查询已被用户取消");

        verify(statement).cancel();
        assertThat(registry.activeCount()).isZero();
        verify(historyService).recordFailure(
                Mockito.eq(10L),
                Mockito.eq(1L),
                Mockito.same(dataSource),
                Mockito.eq("db"),
                Mockito.eq("SELECT SLEEP(30)"),
                Mockito.anyLong(),
                Mockito.eq("查询已被用户取消"));
    }

    private static List<Map<String, Object>> rows(int count) {
        List<Map<String, Object>> rows = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            rows.add(Map.of("id", i));
        }
        return rows;
    }

    private static void login(Long userId, String role) {
        AuthContext.set(new AuthSession(
                userId,
                "user-" + userId,
                "User " + userId,
                role,
                Instant.now().plusSeconds(3600)));
    }

    private static void assertStatus(HttpStatus expected, org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        assertThatThrownBy(callable)
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> assertThat(((ResponseStatusException) error).getStatusCode()).isEqualTo(expected));
    }
}
