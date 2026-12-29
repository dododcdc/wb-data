package com.wbdata.environment.controller;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.Result;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.environment.dto.CreateRuntimeEnvironmentRequest;
import com.wbdata.environment.dto.RuntimeEnvironmentResponse;
import com.wbdata.environment.dto.UpdateRuntimeEnvironmentRequest;
import com.wbdata.environment.service.RuntimeEnvironmentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@Tag(name = "运行环境", description = "系统级运行环境字典（prod / dev / 自定义测试环境）")
@RestController
@RequiredArgsConstructor
public class RuntimeEnvironmentController {

    private final RuntimeEnvironmentService environmentService;

    @Operation(summary = "查询可用运行环境列表")
    @GetMapping("/api/v1/environments")
    public Result<List<RuntimeEnvironmentResponse>> list(@RequestParam(required = false) String status) {
        AuthContext.require();
        return Result.success(environmentService.list(status));
    }

    @Operation(summary = "新增测试运行环境")
    @PostMapping("/api/v1/system/environments")
    @ResponseStatus(HttpStatus.CREATED)
    public Result<RuntimeEnvironmentResponse> create(@Valid @RequestBody CreateRuntimeEnvironmentRequest request) {
        AuthSession operator = AuthContext.requireSystemAdmin();
        RuntimeEnvironmentResponse created = environmentService.create(operator.id(), request);
        SecurityAuditLogger.record("ENV_CREATE", operator.id(), "env:" + request.code(), "SUCCESS", "name=" + request.name());
        return Result.success(created);
    }

    @Operation(summary = "更新运行环境信息")
    @PutMapping("/api/v1/system/environments/{id}")
    public Result<RuntimeEnvironmentResponse> update(
            @PathVariable Long id,
            @Valid @RequestBody UpdateRuntimeEnvironmentRequest request) {
        AuthSession operator = AuthContext.requireSystemAdmin();
        RuntimeEnvironmentResponse updated = environmentService.update(id, operator.id(), request);
        SecurityAuditLogger.record("ENV_UPDATE", operator.id(), "env:" + id, "SUCCESS", "name=" + request.name());
        return Result.success(updated);
    }

    @Operation(summary = "归档测试运行环境")
    @PostMapping("/api/v1/system/environments/{id}/archive")
    public Result<RuntimeEnvironmentResponse> archive(@PathVariable Long id) {
        AuthSession operator = AuthContext.requireSystemAdmin();
        RuntimeEnvironmentResponse updated = environmentService.archive(id, operator.id());
        SecurityAuditLogger.record("ENV_STATUS_CHANGE", operator.id(), "env:" + id, "SUCCESS", "status=ARCHIVED");
        return Result.success(updated);
    }

    @Operation(summary = "恢复测试运行环境")
    @PostMapping("/api/v1/system/environments/{id}/restore")
    public Result<RuntimeEnvironmentResponse> restore(@PathVariable Long id) {
        AuthSession operator = AuthContext.requireSystemAdmin();
        RuntimeEnvironmentResponse updated = environmentService.restore(id, operator.id());
        SecurityAuditLogger.record("ENV_STATUS_CHANGE", operator.id(), "env:" + id, "SUCCESS", "status=ACTIVE");
        return Result.success(updated);
    }
}
