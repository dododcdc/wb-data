package com.wbdata.audit.controller;

import com.wbdata.audit.dto.SecurityAuditFilter;
import com.wbdata.audit.dto.SecurityAuditLogResponse;
import com.wbdata.audit.dto.SecurityAuditQuery;
import com.wbdata.audit.service.SecurityAuditQueryService;
import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.dto.PageResult;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.common.observability.SecurityAuditRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class SystemAuditLogControllerTest {

    private final SecurityAuditQueryService queryService = mock(SecurityAuditQueryService.class);
    private final SystemAuditLogController controller = new SystemAuditLogController(queryService);

    @AfterEach
    void tearDown() {
        AuthContext.clear();
        SecurityAuditLogger.clearSink();
    }

    @Test
    void listAndExportRejectUnauthenticatedAndNonAdminUsers() {
        assertThatThrownBy(() -> controller.list(null, null, null, null, null, null, null, 1, 30))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThatThrownBy(() -> controller.exportCsv(null, null, null, null, null, null, null))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        AuthContext.set(new AuthSession(2L, "dev", "Dev", "USER", Instant.now().plusSeconds(300)));
        assertThatThrownBy(() -> controller.list(null, null, null, null, null, null, null, 1, 30))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThatThrownBy(() -> controller.exportCsv(null, null, null, null, null, null, null))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        verifyNoInteractions(queryService);
    }

    @Test
    void listAllowsSystemAdminAndForwardsQueryParameters() {
        AuthContext.set(new AuthSession(1L, "admin", "Admin", "SYSTEM_ADMIN", Instant.now().plusSeconds(300)));
        SecurityAuditQuery expectedQuery = new SecurityAuditQuery(
                "LOGIN_FAILED", "FAILED", 7L, "alice", "ip", "2026-12-29T00:00", "2026-12-29T23:59", 2, 50);
        PageResult<SecurityAuditLogResponse> expected = new PageResult<>();
        expected.setRecords(List.of());
        expected.setTotal(0L);
        expected.setSize(50L);
        expected.setCurrent(2L);
        expected.setPages(0L);
        when(queryService.listLogs(expectedQuery)).thenReturn(expected);

        assertThat(controller.list(
                "LOGIN_FAILED", "FAILED", 7L, "alice", "ip", "2026-12-29T00:00", "2026-12-29T23:59", 2, 50).getData())
                .isSameAs(expected);
        verify(queryService).listLogs(expectedQuery);
    }

    @Test
    void exportCsvStreamsAttachmentAndRecordsAuditEvent() {
        AuthContext.set(new AuthSession(1L, "admin", "Admin", "SYSTEM_ADMIN", Instant.now().plusSeconds(300)));
        byte[] payload = "\uFEFFID\r\n1\r\n".getBytes(StandardCharsets.UTF_8);
        SecurityAuditFilter expectedFilter = new SecurityAuditFilter(
                "LOGIN_FAILED", "FAILED", null, "alice", null, null, null);
        when(queryService.exportCsv(expectedFilter)).thenReturn(payload);
        List<SecurityAuditRecord> captured = new ArrayList<>();
        SecurityAuditLogger.registerSink(captured::add);

        ResponseEntity<byte[]> response = controller.exportCsv(
                "LOGIN_FAILED", "FAILED", null, "alice", null, null, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo(payload);
        assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION))
                .contains("attachment", "wb-data-audit-logs-", ".csv");
        verify(queryService).exportCsv(expectedFilter);
        assertThat(captured).singleElement().satisfies(rec -> {
            assertThat(rec.event()).isEqualTo("AUDIT_LOG_EXPORT");
            assertThat(rec.actorUserId()).isEqualTo(1L);
            assertThat(rec.detail()).contains("event=LOGIN_FAILED", "actor=alice");
        });
    }
}
