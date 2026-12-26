package com.wbdata.quality.controller;

import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.Result;
import com.wbdata.quality.dto.QualityCheckLogListResponse;
import com.wbdata.quality.dto.QualityCheckRunResponse;
import com.wbdata.quality.dto.QualityTestRunRequest;
import com.wbdata.quality.service.QualityExecutionService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping({"/api/v1/quality", "/api/v1/groups/{groupId}/quality"})
@RequiredArgsConstructor
public class QualityController {

    private final QualityExecutionService qualityExecutionService;

    @PostMapping("/test-run")
    public Result<QualityCheckRunResponse> testRun(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @RequestBody QualityTestRunRequest request) {
        return Result.success(qualityExecutionService.testRun(context.groupId(), request));
    }

    @GetMapping("/executions/{executionId}")
    public Result<List<QualityCheckRunResponse>> listByExecution(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @PathVariable String executionId) {
        return Result.success(qualityExecutionService.listByExecution(context.groupId(), executionId));
    }

    @GetMapping("/logs")
    public Result<QualityCheckLogListResponse> listLogs(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize) {
        return Result.success(qualityExecutionService.listLogs(context.groupId(), status, keyword, page, pageSize));
    }
}
