package com.wbdata.query.service;

import com.wbdata.query.dto.QueryCancelResponse;
import com.wbdata.query.enums.QueryCancelStatus;
import com.wbdata.query.exception.QueryCancelledException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ActiveQueryRegistryTest {

    @Test
    void cancelInvokesJdbcStatementCancelForOwnerAndIsIdempotent() throws Exception {
        ActiveQueryRegistry registry = new ActiveQueryRegistry();
        Statement statement = mock(Statement.class);

        try (ActiveQueryRegistry.ActiveQueryHandle handle = registry.register("q-1001", 42L, 7L)) {
            handle.asExecutionListener().onStatementCreated(statement);

            QueryCancelResponse first = registry.cancel("q-1001", 42L, false);
            assertThat(first.cancelled()).isTrue();
            assertThat(first.status()).isEqualTo(QueryCancelStatus.CANCELLED);
            assertThat(handle.isCancelled()).isTrue();
            verify(statement, times(1)).cancel();

            QueryCancelResponse second = registry.cancel("q-1001", 42L, false);
            assertThat(second.cancelled()).isTrue();
            assertThat(second.status()).isEqualTo(QueryCancelStatus.ALREADY_CANCELLED);

            handle.asExecutionListener().onStatementClosed(statement);
        }

        assertThat(registry.activeCount()).isZero();
        QueryCancelResponse afterClose = registry.cancel("q-1001", 42L, false);
        assertThat(afterClose.cancelled()).isFalse();
        assertThat(afterClose.status()).isEqualTo(QueryCancelStatus.NOT_FOUND);
    }

    @Test
    void cancelAfterStatementClosedReturnsNotFoundAndDoesNotInterruptThread() throws Exception {
        ActiveQueryRegistry registry = new ActiveQueryRegistry();
        Statement statement = mock(Statement.class);

        try (ActiveQueryRegistry.ActiveQueryHandle handle = registry.register("q-post-close", 42L, 7L)) {
            var listener = handle.asExecutionListener();
            listener.onStatementCreated(statement);
            listener.onStatementClosed(statement);

            QueryCancelResponse response = registry.cancel("q-post-close", 42L, false);
            assertThat(response.cancelled()).isFalse();
            assertThat(response.status()).isEqualTo(QueryCancelStatus.NOT_FOUND);
            assertThat(handle.isCancelled()).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isFalse();
            verify(statement, never()).cancel();
        }
    }

    @Test
    void cancelForbidsDifferentNonAdminUserButAllowsSystemAdmin() throws Exception {
        ActiveQueryRegistry registry = new ActiveQueryRegistry();
        Statement statement = mock(Statement.class);

        try (ActiveQueryRegistry.ActiveQueryHandle handle = registry.register("q-owned", 42L, 7L)) {
            handle.asExecutionListener().onStatementCreated(statement);

            assertThatThrownBy(() -> registry.cancel("q-owned", 99L, false))
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            verify(statement, never()).cancel();

            QueryCancelResponse adminCancel = registry.cancel("q-owned", 99L, true);
            assertThat(adminCancel.cancelled()).isTrue();
            assertThat(adminCancel.status()).isEqualTo(QueryCancelStatus.CANCELLED);
            verify(statement, times(1)).cancel();
        }
    }

    @Test
    void cancelBeforeStatementCreationImmediatelyCancelsAndClearsInterruptOnClose() throws Exception {
        ActiveQueryRegistry registry = new ActiveQueryRegistry();
        Statement statement = mock(Statement.class);

        try (ActiveQueryRegistry.ActiveQueryHandle handle = registry.register("q-early", 42L, 7L)) {
            QueryCancelResponse response = registry.cancel("q-early", 42L, false);
            assertThat(response.cancelled()).isTrue();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();

            assertThatThrownBy(() -> handle.asExecutionListener().onStatementCreated(statement))
                    .isInstanceOf(QueryCancelledException.class);
            verify(statement, times(1)).cancel();
        }
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void cancelFallsBackToThreadInterruptWhenDriverDoesNotSupportStatementCancel() throws Exception {
        ActiveQueryRegistry registry = new ActiveQueryRegistry();
        Statement statement = mock(Statement.class);
        doThrow(new SQLFeatureNotSupportedException("unsupported")).when(statement).cancel();

        try (ActiveQueryRegistry.ActiveQueryHandle handle = registry.register("q-nosupport", 42L, 7L)) {
            handle.asExecutionListener().onStatementCreated(statement);
            QueryCancelResponse response = registry.cancel("q-nosupport", 42L, false);
            assertThat(response.cancelled()).isTrue();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        }
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void rejectsInvalidOrDuplicateActiveQueryId() {
        ActiveQueryRegistry registry = new ActiveQueryRegistry();
        assertThatThrownBy(() -> registry.register("bad/id with spaces", 1L, 2L))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        try (ActiveQueryRegistry.ActiveQueryHandle ignored = registry.register("q-dup", 1L, 2L)) {
            assertThatThrownBy(() -> registry.register("q-dup", 1L, 2L))
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                    .isEqualTo(HttpStatus.CONFLICT);
        }
    }
}
