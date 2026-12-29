package com.wbdata.audit.controller;

import com.wbdata.audit.dto.SecurityAuditLogResponse;
import com.wbdata.audit.dto.SecurityAuditQuery;
import com.wbdata.audit.service.SecurityAuditQueryService;
import com.wbdata.auth.context.AuthContext;
import com.wbdata.common.Result;
import com.wbdata.common.dto.PageResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "安全审计日志", description = "系统管理员查询持久化安全审计事件")
@RestController
@RequestMapping("/api/v1/system/audit-logs")
@RequiredArgsConstructor
public class SystemAuditLogController {

    private final SecurityAuditQueryService auditQueryService;

    @Operation(summary = "分页查询安全审计日志")
    @GetMapping
    public Result<PageResult<SecurityAuditLogResponse>> list(
            @RequestParam(required = false) String event,
            @RequestParam(required = false) String result,
            @RequestParam(required = false) Long actorUserId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "30") int size) {
        AuthContext.requireSystemAdmin();
        return Result.success(auditQueryService.listLogs(new SecurityAuditQuery(
                event, result, actorUserId, keyword, startTime, endTime, page, size)));
    }
}
