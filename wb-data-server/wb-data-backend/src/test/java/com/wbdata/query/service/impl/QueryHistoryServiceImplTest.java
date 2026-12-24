package com.wbdata.query.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wbdata.common.dto.PageResult;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.query.dto.QueryHistoryItemResponse;
import com.wbdata.query.entity.WbQueryHistory;
import com.wbdata.query.mapper.WbQueryHistoryMapper;
import com.wbdata.query.service.QueryHistoryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QueryHistoryServiceImplTest {

    private final WbQueryHistoryMapper mapper = Mockito.mock(WbQueryHistoryMapper.class);
    private final QueryHistoryServiceImpl service = new QueryHistoryServiceImpl(mapper, 90);
    private final DataSource dataSource = new DataSource();

    @BeforeEach
    void setup() {
        dataSource.setId(11L);
        dataSource.setGroupId(2L);
        dataSource.setName("Analytics MySQL");
        dataSource.setType("MYSQL");
    }

    @Test
    void recordSuccessPersistsSnapshotAndTrimsFields() {
        service.recordSuccess(2L, 7L, dataSource, "  sales_db  ", "  SELECT * FROM orders  ", 128L, 42);

        ArgumentCaptor<WbQueryHistory> captor = ArgumentCaptor.forClass(WbQueryHistory.class);
        verify(mapper).insert(captor.capture());
        WbQueryHistory saved = captor.getValue();
        assertThat(saved.getGroupId()).isEqualTo(2L);
        assertThat(saved.getUserId()).isEqualTo(7L);
        assertThat(saved.getDatasourceId()).isEqualTo(11L);
        assertThat(saved.getDatasourceName()).isEqualTo("Analytics MySQL");
        assertThat(saved.getDatasourceType()).isEqualTo("MYSQL");
        assertThat(saved.getDatabaseName()).isEqualTo("sales_db");
        assertThat(saved.getSqlText()).isEqualTo("SELECT * FROM orders");
        assertThat(saved.getStatus()).isEqualTo(QueryHistoryService.STATUS_SUCCESS);
        assertThat(saved.getExecutionTimeMs()).isEqualTo(128L);
        assertThat(saved.getRowCount()).isEqualTo(42);
        assertThat(saved.getErrorMessage()).isNull();
        assertThat(saved.getExecutedAt()).isNotNull();
    }

    @Test
    void recordFailureTruncatesLongErrorAndSwallowsMapperExceptions() {
        String longError = "E".repeat(3_000);
        service.recordFailure(2L, 7L, dataSource, "   ", "SELECT broken", -5L, longError);

        ArgumentCaptor<WbQueryHistory> captor = ArgumentCaptor.forClass(WbQueryHistory.class);
        verify(mapper).insert(captor.capture());
        WbQueryHistory saved = captor.getValue();
        assertThat(saved.getStatus()).isEqualTo(QueryHistoryService.STATUS_FAILED);
        assertThat(saved.getDatabaseName()).isNull();
        assertThat(saved.getExecutionTimeMs()).isEqualTo(0L);
        assertThat(saved.getRowCount()).isNull();
        assertThat(saved.getErrorMessage()).hasSize(QueryHistoryServiceImpl.MAX_ERROR_LENGTH);

        doThrow(new RuntimeException("db down")).when(mapper).insert(any(WbQueryHistory.class));
        assertThatCode(() -> service.recordSuccess(2L, 7L, dataSource, "sales_db", "SELECT 1", 10L, 1))
                .doesNotThrowAnyException();
    }

    @Test
    void truncateDoesNotSplitUtf16SurrogatePair() {
        String emoji = "\uD83D\uDE80"; // rocket emoji (2 UTF-16 code units)
        String input = "abc" + emoji + "def";
        String truncated = QueryHistoryServiceImpl.truncate(input, 4);
        assertThat(truncated).isEqualTo("abc");
        assertThat(Character.isHighSurrogate(truncated.charAt(truncated.length() - 1))).isFalse();
    }

    @Test
    void escapeLikeKeywordEscapesWildcardsAndBackslash() {
        assertThat(QueryHistoryServiceImpl.escapeLikeKeyword("user_id%100\\raw"))
                .isEqualTo("user\\_id\\%100\\\\raw");
    }

    @Test
    void recordSkipsBlankSqlOrMissingContext() {
        service.recordSuccess(2L, 7L, dataSource, "sales_db", "   ", 10L, 0);
        service.recordSuccess(null, 7L, dataSource, "sales_db", "SELECT 1", 10L, 1);
        verify(mapper, never()).insert(any(WbQueryHistory.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void listHistoryClampsPagingAndConvertsRecords() {
        WbQueryHistory row = new WbQueryHistory();
        row.setId(101L);
        row.setGroupId(2L);
        row.setUserId(7L);
        row.setDatasourceId(11L);
        row.setDatasourceName("Analytics MySQL");
        row.setDatasourceType("MYSQL");
        row.setDatabaseName("sales_db");
        row.setSqlText("SELECT user_id FROM orders");
        row.setStatus("SUCCESS");
        row.setExecutionTimeMs(15L);
        row.setRowCount(1);
        row.setExecutedAt(LocalDateTime.of(2026, 12, 13, 10, 0, 0));

        Page<WbQueryHistory> pageResult = new Page<>(1, 100);
        pageResult.setRecords(List.of(row));
        pageResult.setTotal(1);
        when(mapper.selectPage(any(Page.class), any(Wrapper.class))).thenReturn(pageResult);

        PageResult<QueryHistoryItemResponse> result = service.listHistory(2L, 7L, 11L, "success", "user_id%1", 0, 500);

        ArgumentCaptor<Page<WbQueryHistory>> pageCaptor = ArgumentCaptor.forClass(Page.class);
        verify(mapper).selectPage(pageCaptor.capture(), any(Wrapper.class));
        assertThat(pageCaptor.getValue().getCurrent()).isEqualTo(1L);
        assertThat(pageCaptor.getValue().getSize()).isEqualTo(QueryHistoryServiceImpl.MAX_PAGE_SIZE);
        assertThat(result.getTotal()).isEqualTo(1L);
        assertThat(result.getRecords()).hasSize(1);
        assertThat(result.getRecords().get(0).id()).isEqualTo(101L);
        assertThat(result.getRecords().get(0).sql()).isEqualTo("SELECT user_id FROM orders");
    }

    @Test
    void listHistoryRejectsInvalidStatusFilter() {
        assertThatThrownBy(() -> service.listHistory(2L, 7L, null, "UNKNOWN", null, 1, 30))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteHistoryThrowsNotFoundWhenNoRecordMatchesOwnerAndGroup() {
        when(mapper.delete(any(Wrapper.class))).thenReturn(0);

        assertThatThrownBy(() -> service.deleteHistory(2L, 7L, 999L))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));

        when(mapper.delete(any(Wrapper.class))).thenReturn(1);
        assertThatCode(() -> service.deleteHistory(2L, 7L, 101L)).doesNotThrowAnyException();
    }

    @Test
    @SuppressWarnings("unchecked")
    void clearHistoryAndBatchedCleanupExpiredHistoryDelegateToMapper() {
        when(mapper.delete(any(Wrapper.class))).thenReturn(12);
        assertThat(service.clearHistory(2L, 7L)).isEqualTo(12);

        when(mapper.deleteExecutedBeforeBatch(any(LocalDateTime.class), eq(QueryHistoryServiceImpl.CLEANUP_BATCH_SIZE)))
                .thenReturn(QueryHistoryServiceImpl.CLEANUP_BATCH_SIZE)
                .thenReturn(8);
        assertThat(service.cleanupExpiredHistory()).isEqualTo(QueryHistoryServiceImpl.CLEANUP_BATCH_SIZE + 8);
        verify(mapper, times(2)).deleteExecutedBeforeBatch(any(LocalDateTime.class), eq(QueryHistoryServiceImpl.CLEANUP_BATCH_SIZE));
    }
}
