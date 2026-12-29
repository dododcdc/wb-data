package com.wbdata.audit.service;

import com.wbdata.audit.entity.WbSecurityAuditLog;
import com.wbdata.audit.mapper.WbSecurityAuditLogMapper;
import com.wbdata.common.observability.RequestTraceFilter;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.common.observability.SecurityAuditRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;

import java.time.LocalDateTime;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class SecurityAuditPersistenceServiceTest {

    @AfterEach
    void tearDown() {
        SecurityAuditLogger.clearSink();
        MDC.remove(RequestTraceFilter.MDC_KEY);
    }

    @Test
    void record_deliversSanitizedRecordWithMdcTraceIdToRegisteredSink() {
        WbSecurityAuditLogMapper mapper = mock(WbSecurityAuditLogMapper.class);
        SecurityAuditPersistenceService service =
                new SecurityAuditPersistenceService(mapper, 180, directExecutor(), false);
        service.registerSink();
        MDC.put(RequestTraceFilter.MDC_KEY, "trace-abc-123");

        SecurityAuditLogger.record("LOGIN_SUCCESS", 7L, "alice\n", "SUCCESS", "ip=1.2.3.4\tfoo");

        ArgumentCaptor<WbSecurityAuditLog> captor = ArgumentCaptor.forClass(WbSecurityAuditLog.class);
        verify(mapper).insert(captor.capture());
        WbSecurityAuditLog saved = captor.getValue();
        assertThat(saved.getEvent()).isEqualTo("LOGIN_SUCCESS");
        assertThat(saved.getActorUserId()).isEqualTo(7L);
        assertThat(saved.getTarget()).isEqualTo("alice");
        assertThat(saved.getResult()).isEqualTo("SUCCESS");
        assertThat(saved.getDetail()).isEqualTo("ip=1.2.3.4 foo");
        assertThat(saved.getTraceId()).isEqualTo("trace-abc-123");
        assertThat(saved.getCreatedAt()).isNotNull();
    }

    @Test
    void enqueue_dropsGracefullyWhenQueueFullAndNeverThrowsToCaller() {
        WbSecurityAuditLogMapper mapper = mock(WbSecurityAuditLogMapper.class);
        ExecutorService rejectingExecutor = mock(ExecutorService.class);
        doThrow(new RejectedExecutionException("full")).when(rejectingExecutor).execute(any(Runnable.class));

        SecurityAuditPersistenceService service =
                new SecurityAuditPersistenceService(mapper, 180, rejectingExecutor, false);
        service.registerSink();

        SecurityAuditLogger.record("LOGIN_FAILED", null, "bob", "FAILED", "ip=1.2.3.4");

        assertThat(service.getDroppedCount()).isEqualTo(1L);
        verifyNoInteractions(mapper);
    }

    @Test
    void persist_swallowsDatabaseExceptions() {
        WbSecurityAuditLogMapper mapper = mock(WbSecurityAuditLogMapper.class);
        when(mapper.insert(any(WbSecurityAuditLog.class))).thenThrow(new RuntimeException("db down"));

        SecurityAuditPersistenceService service =
                new SecurityAuditPersistenceService(mapper, 180, directExecutor(), false);
        service.persist(new SecurityAuditRecord(
                "USER_CREATE", 1L, "bob", "SUCCESS", "-", "trace-1", LocalDateTime.now()));

        verify(mapper).insert(any(WbSecurityAuditLog.class));
    }

    @Test
    void cleanupExpiredLogs_deletesInBatchesUntilDrained() {
        WbSecurityAuditLogMapper mapper = mock(WbSecurityAuditLogMapper.class);
        when(mapper.deleteCreatedBeforeBatch(any(LocalDateTime.class), eq(1_000)))
                .thenReturn(1_000, 250);

        SecurityAuditPersistenceService service =
                new SecurityAuditPersistenceService(mapper, 90, directExecutor(), false);

        int deleted = service.cleanupExpiredLogs();
        assertThat(deleted).isEqualTo(1_250);
        verify(mapper, times(2)).deleteCreatedBeforeBatch(any(LocalDateTime.class), eq(1_000));
    }

    private static ExecutorService directExecutor() {
        return new AbstractExecutorService() {
            private volatile boolean shutdown;
            @Override public void shutdown() { shutdown = true; }
            @Override public List<Runnable> shutdownNow() { shutdown = true; return List.of(); }
            @Override public boolean isShutdown() { return shutdown; }
            @Override public boolean isTerminated() { return shutdown; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) { command.run(); }
        };
    }
}
