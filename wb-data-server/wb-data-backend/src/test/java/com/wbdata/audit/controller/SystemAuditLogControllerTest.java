package com.wbdata.audit.controller;

import com.wbdata.audit.dto.SecurityAuditLogResponse;
import com.wbdata.audit.dto.SecurityAuditQuery;
import com.wbdata.audit.service.SecurityAuditQueryService;
import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.dto.PageResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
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
    }

    @Test
    void listRejectsUnauthenticatedAndNonAdminUsers() {
        assertThatThrownBy(() -> controller.list(null, null, null, null, null, null, 1, 30))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        AuthContext.set(new AuthSession(2L, "dev", "Dev", "USER", Instant.now().plusSeconds(300)));
        assertThatThrownBy(() -> controller.list(null, null, null, null, null, null, 1, 30))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        verifyNoInteractions(queryService);
    }

    @Test
    void listAllowsSystemAdminAndForwardsQueryParameters() {
        AuthContext.set(new AuthSession(1L, "admin", "Admin", "SYSTEM_ADMIN", Instant.now().plusSeconds(300)));
        SecurityAuditQuery expectedQuery = new SecurityAuditQuery(
                "LOGIN_FAILED", "FAILED", 7L, "alice", "2026-12-29T00:00", "2026-12-29T23:59", 2, 50);
        PageResult<SecurityAuditLogResponse> expected = new PageResult<>();
        expected.setRecords(List.of());
        expected.setTotal(0L);
        expected.setSize(50L);
        expected.setCurrent(2L);
        expected.setPages(0L);
        when(queryService.listLogs(expectedQuery)).thenReturn(expected);

        assertThat(controller.list(
                "LOGIN_FAILED", "FAILED", 7L, "alice", "2026-12-29T00:00", "2026-12-29T23:59", 2, 50).getData())
                .isSameAs(expected);
        verify(queryService).listLogs(expectedQuery);
    }
}
