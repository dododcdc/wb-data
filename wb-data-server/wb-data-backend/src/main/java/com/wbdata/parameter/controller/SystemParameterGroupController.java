package com.wbdata.parameter.controller;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.Result;
import com.wbdata.common.dto.PageQuery;
import com.wbdata.common.dto.PageResult;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.parameter.dto.CreateParameterGroupRequest;
import com.wbdata.parameter.dto.ParameterGroupReferencesResponse;
import com.wbdata.parameter.dto.ParameterGroupResponse;
import com.wbdata.parameter.dto.ParameterGroupSummaryResponse;
import com.wbdata.parameter.dto.ParameterPreviewRequest;
import com.wbdata.parameter.dto.ParameterPreviewResponse;
import com.wbdata.parameter.dto.UpdateParameterGroupRequest;
import com.wbdata.parameter.service.ParameterGroupReferencePort;
import com.wbdata.parameter.service.ParameterGroupService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "系统公共参数组", description = "平台级公共参数组管理（SYSTEM_ADMIN 可写，全平台只读）")
@RestController
@RequestMapping("/api/v1/system/parameter-groups")
@RequiredArgsConstructor
public class SystemParameterGroupController {

    private final ParameterGroupService parameterGroupService;
    private final ParameterGroupReferencePort parameterGroupReferencePort;

    @Operation(summary = "系统公共参数组列表")
    @GetMapping
    public Result<PageResult<ParameterGroupSummaryResponse>> list(
            @Validated PageQuery query,
            @RequestParam(required = false) String status) {
        AuthContext.require();
        return Result.success(parameterGroupService.listGlobal(query, status));
    }

    @Operation(summary = "获取系统公共参数组详情")
    @GetMapping("/{id}")
    public Result<ParameterGroupResponse> get(@PathVariable Long id) {
        AuthContext.require();
        return Result.success(parameterGroupService.getGlobal(id));
    }

    @Operation(summary = "创建系统公共参数组")
    @PostMapping
    public Result<ParameterGroupResponse> create(@Valid @RequestBody CreateParameterGroupRequest request) {
        AuthSession operator = AuthContext.requireSystemAdmin();
        ParameterGroupResponse created = parameterGroupService.createGlobal(operator.id(), request);
        SecurityAuditLogger.record("SYSTEM_PARAM_CREATE", operator.id(), "param:" + request.code(), "SUCCESS", "name=" + request.name());
        return Result.success(created);
    }

    @Operation(summary = "更新系统公共参数组")
    @PutMapping("/{id}")
    public Result<ParameterGroupResponse> update(
            @PathVariable Long id,
            @Valid @RequestBody UpdateParameterGroupRequest request) {
        AuthSession operator = AuthContext.requireSystemAdmin();
        ParameterGroupResponse updated = parameterGroupService.updateGlobal(id, operator.id(), request);
        SecurityAuditLogger.record("SYSTEM_PARAM_UPDATE", operator.id(), "param:" + id, "SUCCESS", "name=" + request.name());
        return Result.success(updated);
    }

    @Operation(summary = "归档系统公共参数组")
    @PostMapping("/{id}/archive")
    public Result<ParameterGroupResponse> archive(@PathVariable Long id) {
        AuthSession operator = AuthContext.requireSystemAdmin();
        ParameterGroupResponse updated = parameterGroupService.archiveGlobal(id, operator.id());
        SecurityAuditLogger.record("SYSTEM_PARAM_STATUS_CHANGE", operator.id(), "param:" + id, "SUCCESS", "status=ARCHIVED");
        return Result.success(updated);
    }

    @Operation(summary = "恢复系统公共参数组")
    @PostMapping("/{id}/restore")
    public Result<ParameterGroupResponse> restore(@PathVariable Long id) {
        AuthSession operator = AuthContext.requireSystemAdmin();
        ParameterGroupResponse updated = parameterGroupService.restoreGlobal(id, operator.id());
        SecurityAuditLogger.record("SYSTEM_PARAM_STATUS_CHANGE", operator.id(), "param:" + id, "SUCCESS", "status=ACTIVE");
        return Result.success(updated);
    }

    @Operation(summary = "系统公共参数组绑定引用统计")
    @GetMapping("/{id}/references")
    public Result<ParameterGroupReferencesResponse> references(@PathVariable Long id) {
        AuthContext.require();
        ParameterGroupResponse group = parameterGroupService.getGlobal(id);
        return Result.success(parameterGroupReferencePort.findReferences(
                ParameterGroupService.SCOPE_GLOBAL, null, group.code()));
    }

    @Operation(summary = "预览系统公共参数组解析结果")
    @PostMapping("/{id}/preview")
    public Result<ParameterPreviewResponse> preview(
            @PathVariable Long id,
            @Valid @RequestBody ParameterPreviewRequest request) {
        AuthContext.require();
        return Result.success(parameterGroupService.previewGlobal(id, request));
    }
}
