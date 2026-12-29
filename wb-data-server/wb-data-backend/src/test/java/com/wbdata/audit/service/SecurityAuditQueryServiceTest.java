package com.wbdata.audit.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wbdata.audit.dto.SecurityAuditFilter;
import com.wbdata.audit.dto.SecurityAuditLogResponse;
import com.wbdata.audit.dto.SecurityAuditQuery;
import com.wbdata.audit.entity.WbSecurityAuditLog;
import com.wbdata.audit.mapper.WbSecurityAuditLogMapper;
import com.wbdata.common.dto.PageResult;
import com.wbdata.user.entity.WbUser;
import com.wbdata.user.mapper.WbUserMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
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
                service.exportCsv(new SecurityAuditFilter(null, null, null, null, null, null, null)),
                StandardCharsets.UTF_8);

        assertThat(csv).startsWith("\uFEFFID,时间,事件类型");
        assertThat(csv).contains("'+Admin");
        assertThat(csv).contains("\"'=HYPERLINK(\"\"http://evil\"\")\"");
        assertThat(csv).contains("\"sql=\"\"DROP\"\", -1+1\"");
        assertThat(csv).contains("trace-csv-1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void listLogs_actorKeywordEscapesWildcardsAndFiltersByMatchedUserIds() {
        WbSecurityAuditLogMapper logMapper = mock(WbSecurityAuditLogMapper.class);
        WbUserMapper userMapper = mock(WbUserMapper.class);
        SecurityAuditQueryService service = new SecurityAuditQueryService(logMapper, userMapper);

        WbUser alice = new WbUser();
        alice.setId(5L);
        alice.setUsername("alice_admin");
        alice.setDisplayName("Alice %");
        when(userMapper.selectList(any())).thenReturn(List.of(alice));
        when(userMapper.selectBatchIds(any())).thenReturn(List.of(alice));

        WbSecurityAuditLog row = new WbSecurityAuditLog();
        row.setId(1L);
        row.setEvent("USER_UPDATE");
        row.setActorUserId(5L);
        row.setTarget("user:9");
        row.setResult("SUCCESS");
        Page<WbSecurityAuditLog> page = new Page<>(1, 30);
        page.setTotal(1);
        page.setRecords(List.of(row));
        when(logMapper.selectPage(any(Page.class), any())).thenReturn(page);

        PageResult<SecurityAuditLogResponse> result = service.listLogs(new SecurityAuditQuery(
                null, null, null, "alice_%", null, null, null, 1, 30));

        assertThat(result.getRecords()).hasSize(1);
        assertThat(result.getRecords().get(0).actorUsername()).isEqualTo("alice_admin");
        ArgumentCaptor<QueryWrapper<WbUser>> userQueryCaptor = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(userMapper).selectList(userQueryCaptor.capture());
        String sqlSegment = userQueryCaptor.getValue().getSqlSegment();
        assertThat(sqlSegment).contains("username LIKE", "display_name LIKE", "LIMIT 200");
        assertThat(userQueryCaptor.getValue().getParamNameValuePairs().values())
                .contains("%alice\\_\\%%");
        assertThat(SecurityAuditQueryService.escapeLike("a%b_c\\d")).isEqualTo("a\\%b\\_c\\\\d");
    }

    @Test
    void csvExporterNeutralizesLeadingWhitespaceNewlineFormulasAndPreservesSingleDash() {
        assertThat(SecurityAuditCsvExporter.csvCell(" =HYPERLINK(\"http://evil\")"))
                .isEqualTo("\"' =HYPERLINK(\"\"http://evil\"\")\"");
        assertThat(SecurityAuditCsvExporter.csvCell("\n=1+1")).isEqualTo("' =1+1");
        assertThat(SecurityAuditCsvExporter.csvCell("\tcmd")).isEqualTo("'\tcmd");
        assertThat(SecurityAuditCsvExporter.csvCell(" -1+1")).isEqualTo("' -1+1");
        assertThat(SecurityAuditCsvExporter.csvCell("line1\r\nline2")).isEqualTo("line1 line2");
        assertThat(SecurityAuditCsvExporter.csvCell("-")).isEqualTo("-");
    }

    @Test
    @SuppressWarnings("unchecked")
    void exportCsv_enforcesMaxExportRowsCapAcrossBatches() {
        WbSecurityAuditLogMapper logMapper = mock(WbSecurityAuditLogMapper.class);
        WbUserMapper userMapper = mock(WbUserMapper.class);
        SecurityAuditQueryService service = new SecurityAuditQueryService(logMapper, userMapper);

        WbSecurityAuditLog r1 = new WbSecurityAuditLog();
        r1.setId(1L);
        r1.setEvent("LOGIN_SUCCESS");
        r1.setResult("SUCCESS");
        WbSecurityAuditLog r2 = new WbSecurityAuditLog();
        r2.setId(2L);
        r2.setEvent("LOGIN_SUCCESS");
        r2.setResult("SUCCESS");
        WbSecurityAuditLog r3 = new WbSecurityAuditLog();
        r3.setId(3L);
        r3.setEvent("LOGIN_SUCCESS");
        r3.setResult("SUCCESS");

        Page<WbSecurityAuditLog> batch = new Page<>(1, 2, false);
        batch.setRecords(List.of(r1, r2, r3));
        when(logMapper.selectPage(any(Page.class), any())).thenReturn(batch);

        String csv = new String(
                service.exportCsv(new SecurityAuditFilter(null, null, null, null, null, null, null), 2),
                StandardCharsets.UTF_8);

        String[] lines = csv.split("\r\n");
        assertThat(lines).hasSize(3); // header + 2 rows capped
        assertThat(lines[1]).startsWith("1,");
        assertThat(lines[2]).startsWith("2,");
    }
}
