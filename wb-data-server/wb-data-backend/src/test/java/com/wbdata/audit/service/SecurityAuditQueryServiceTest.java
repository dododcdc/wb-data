package com.wbdata.audit.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wbdata.audit.dto.SecurityAuditLogResponse;
import com.wbdata.audit.dto.SecurityAuditQuery;
import com.wbdata.audit.entity.WbSecurityAuditLog;
import com.wbdata.audit.mapper.WbSecurityAuditLogMapper;
import com.wbdata.common.dto.PageResult;
import com.wbdata.user.entity.WbUser;
import com.wbdata.user.mapper.WbUserMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SecurityAuditQueryServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void listLogs_enrichesActorNamesInSingleBatchLookup() {
        WbSecurityAuditLogMapper logMapper = mock(WbSecurityAuditLogMapper.class);
        WbUserMapper userMapper = mock(WbUserMapper.class);
        SecurityAuditQueryService service = new SecurityAuditQueryService(logMapper, userMapper);

        WbSecurityAuditLog row1 = new WbSecurityAuditLog();
        row1.setId(10L);
        row1.setEvent("USER_CHANGE_PASSWORD");
        row1.setActorUserId(5L);
        row1.setTarget("alice");
        row1.setResult("SUCCESS");
        row1.setDetail("ip=10.0.0.1");
        row1.setTraceId("req-1");
        row1.setCreatedAt(LocalDateTime.of(2026, 12, 29, 10, 0));

        WbSecurityAuditLog row2 = new WbSecurityAuditLog();
        row2.setId(9L);
        row2.setEvent("LOGIN_FAILED");
        row2.setActorUserId(null);
        row2.setTarget("unknown_user");
        row2.setResult("FAILED");
        row2.setDetail("ip=10.0.0.2");
        row2.setCreatedAt(LocalDateTime.of(2026, 12, 29, 9, 55));

        Page<WbSecurityAuditLog> page = new Page<>(1, 30);
        page.setTotal(2);
        page.setRecords(List.of(row1, row2));
        when(logMapper.selectPage(any(Page.class), any())).thenReturn(page);

        WbUser alice = new WbUser();
        alice.setId(5L);
        alice.setUsername("alice");
        alice.setDisplayName("Alice Chen");
        when(userMapper.selectBatchIds(any())).thenReturn(List.of(alice));

        PageResult<SecurityAuditLogResponse> result = service.listLogs(new SecurityAuditQuery(
                null, "success", null, "alice", "2026-12-29T00:00:00", "2026-12-29T23:59:59", 1, 30));

        assertThat(result.getTotal()).isEqualTo(2);
        assertThat(result.getRecords()).hasSize(2);
        assertThat(result.getRecords().get(0).actorUsername()).isEqualTo("alice");
        assertThat(result.getRecords().get(0).actorDisplayName()).isEqualTo("Alice Chen");
        assertThat(result.getRecords().get(1).actorUsername()).isNull();
        verify(userMapper, times(1)).selectBatchIds(any());
    }

    @Test
    void listLogs_rejectsInvalidResultAndDateRange() {
        WbSecurityAuditLogMapper logMapper = mock(WbSecurityAuditLogMapper.class);
        WbUserMapper userMapper = mock(WbUserMapper.class);
        SecurityAuditQueryService service = new SecurityAuditQueryService(logMapper, userMapper);

        assertThatThrownBy(() -> service.listLogs(new SecurityAuditQuery(null, "BOGUS", null, null, null, null, 1, 30)))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThatThrownBy(() -> service.listLogs(new SecurityAuditQuery(
                null, null, null, null, "2026-12-30T00:00:00", "2026-12-29T00:00:00", 1, 30)))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThatThrownBy(() -> service.listLogs(new SecurityAuditQuery(null, null, null, null, "not-a-date", null, 1, 30)))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void listLogs_actorKeywordWithNoMatchedUsersShortCircuitsEmptyPage() {
        WbSecurityAuditLogMapper logMapper = mock(WbSecurityAuditLogMapper.class);
        WbUserMapper userMapper = mock(WbUserMapper.class);
        SecurityAuditQueryService service = new SecurityAuditQueryService(logMapper, userMapper);

        when(userMapper.selectList(any())).thenReturn(List.of());

        PageResult<SecurityAuditLogResponse> result = service.listLogs(new SecurityAuditQuery(
                null, null, null, "nobody", null, null, null, 1, 30));

        assertThat(result.getRecords()).isEmpty();
        assertThat(result.getTotal()).isZero();
        verifyNoInteractions(logMapper);
    }

    @Test
    @SuppressWarnings("unchecked")
    void exportCsv_writesUtf8BomAndNeutralizesFormulaInjection() {
        WbSecurityAuditLogMapper logMapper = mock(WbSecurityAuditLogMapper.class);
        WbUserMapper userMapper = mock(WbUserMapper.class);
        SecurityAuditQueryService service = new SecurityAuditQueryService(logMapper, userMapper);

        WbSecurityAuditLog row = new WbSecurityAuditLog();
        row.setId(77L);
        row.setEvent("QUERY_WRITE_EXECUTE");
        row.setActorUserId(5L);
        row.setTarget("=HYPERLINK(\"http://evil\")");
        row.setResult("SUCCESS");
        row.setDetail("sql=\"DROP\", -1+1");
        row.setTraceId("trace-csv-1");
        row.setCreatedAt(LocalDateTime.of(2026, 12, 30, 1, 2, 3));

        Page<WbSecurityAuditLog> page = new Page<>(1, 1000, false);
        page.setRecords(List.of(row));
        when(logMapper.selectPage(any(Page.class), any())).thenReturn(page);

        WbUser user = new WbUser();
        user.setId(5L);
        user.setUsername("alice");
        user.setDisplayName("+Admin");
        when(userMapper.selectBatchIds(any())).thenReturn(List.of(user));

        String csv = new String(
                service.exportCsv(new SecurityAuditQuery(null, null, null, null, null, null, null, 1, 100)),
                java.nio.charset.StandardCharsets.UTF_8);

        assertThat(csv).startsWith("\uFEFFID,时间,事件类型");
        assertThat(csv).contains("'+Admin");
        assertThat(csv).contains("\"'=HYPERLINK(\"\"http://evil\"\")\"");
        assertThat(csv).contains("\"sql=\"\"DROP\"\", -1+1\"");
        assertThat(csv).contains("trace-csv-1");
    }
}
