package com.wbdata.audit.controller;

import com.wbdata.audit.dto.SecurityAuditFilter;
import com.wbdata.audit.dto.SecurityAuditLogResponse;
import com.wbdata.audit.dto.SecurityAuditQuery;
import com.wbdata.audit.service.SecurityAuditQueryService;
import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.Result;
import com.wbdata.common.dto.PageResult;
import com.wbdata.common.observability.SecurityAuditLogger;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

@Tag(name = "安全审计日志", description = "系统管理员查询与导出持久化安全审计事件")
@RestController
@RequestMapping("/api/v1/system/audit-logs")
@RequiredArgsConstructor
public class SystemAuditLogController {

    private static final DateTimeFormatter FILE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final SecurityAuditQueryService auditQueryService;

    @Operation(summary = "分页查询安全审计日志")
    @GetMapping
    public Result<PageResult<SecurityAuditLogResponse>> list(
            @RequestParam(required = false) String event,
            @RequestParam(required = false) String result,
            @RequestParam(required = false) Long actorUserId,
            @RequestParam(required = false) String actorKeyword,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "30") int size) {
        AuthContext.requireSystemAdmin();
        return Result.success(auditQueryService.listLogs(new SecurityAuditQuery(
                event, result, actorUserId, actorKeyword, keyword, startTime, endTime, page, size)));
    }

    @Operation(summary = "导出安全审计日志（CSV，最多 10000 条）")
    @GetMapping("/export")
    public ResponseEntity<byte[]> exportCsv(
            @RequestParam(required = false) String event,
            @RequestParam(required = false) String result,
            @RequestParam(required = false) Long actorUserId,
            @RequestParam(required = false) String actorKeyword,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime) {
        AuthSession operator = AuthContext.requireSystemAdmin();
        SecurityAuditFilter filter = new SecurityAuditFilter(
                event, result, actorUserId, actorKeyword, keyword, startTime, endTime);
        byte[] csvBytes = auditQueryService.exportCsv(filter);
        SecurityAuditLogger.record(
                "AUDIT_LOG_EXPORT",
                operator.id(),
                "audit-logs",
                "SUCCESS",
                "event=" + safeOrDash(event)
                        + " result=" + safeOrDash(result)
                        + " actor=" + safeOrDash(actorKeyword)
                        + " start=" + safeOrDash(startTime)
                        + " end=" + safeOrDash(endTime)
                        + " bytes=" + csvBytes.length
        );
        String filename = "wb-data-audit-logs-" + FILE_TIME_FORMATTER.format(LocalDateTime.now()) + ".csv";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(filename, StandardCharsets.UTF_8).build().toString())
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csvBytes);
    }

    private static String safeOrDash(String value) {
        return (value == null || value.isBlank()) ? "-" : value.trim();
    }
}
