package com.wbdata.parameter.controller;

import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.Result;
import com.wbdata.common.dto.PageQuery;
import com.wbdata.common.dto.PageResult;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.group.dto.AssetOwnerSummaryResponse;
import com.wbdata.group.dto.TransferOwnerRequest;
import com.wbdata.group.dto.TransferOwnerResponse;
import com.wbdata.parameter.dto.CreateParameterGroupRequest;
import com.wbdata.parameter.dto.ParameterGroupReferencesResponse;
import com.wbdata.parameter.dto.ParameterGroupResponse;
import com.wbdata.parameter.dto.ParameterGroupSharingResponse;
import com.wbdata.parameter.dto.ParameterGroupSummaryResponse;
import com.wbdata.parameter.dto.ParameterPreviewRequest;
import com.wbdata.parameter.dto.ParameterPreviewResponse;
import com.wbdata.parameter.dto.ShareTargetGroupResponse;
import com.wbdata.parameter.dto.UpdateParameterGroupRequest;
import com.wbdata.parameter.dto.UpdateParameterGroupSharingRequest;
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

import java.util.List;

@Tag(name = "参数组", description = "项目组参数的管理、共享、版本控制和预览")
@RestController
@RequestMapping("/api/v1/groups/{groupId}/parameter-groups")
@RequiredArgsConstructor
public class ParameterGroupController {
    private final ParameterGroupService parameterGroupService;
    private final ParameterGroupReferencePort parameterGroupReferencePort;

    @Operation(summary = "参数组列表")
    @GetMapping
    public Result<PageResult<ParameterGroupSummaryResponse>> list(
            @RequireGroupAuth(Permission.PARAMETER_READ) GroupAuthContext context,
            @Validated PageQuery query,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long ownerUserId) {
        return Result.success(parameterGroupService.list(context.groupId(), query, status, ownerUserId));
    }

    @Operation(summary = "跨组共享给当前项目组的参数组列表")
    @GetMapping("/shared")
    public Result<PageResult<ParameterGroupSummaryResponse>> listShared(
            @RequireGroupAuth(Permission.PARAMETER_READ) GroupAuthContext context,
            @Validated PageQuery query,
            @RequestParam(required = false) String status) {
        return Result.success(parameterGroupService.listSharedWithGroup(context.groupId(), query, status));
    }

    @Operation(summary = "任务可引用的参数组列表（本组 + 共享 + 系统公共）")
    @GetMapping("/available")
    public Result<PageResult<ParameterGroupSummaryResponse>> listAvailable(
            @RequireGroupAuth(Permission.PARAMETER_READ) GroupAuthContext context,
            @Validated PageQuery query,
            @RequestParam(required = false) String scope) {
        return Result.success(parameterGroupService.listAvailableForBinding(context.groupId(), query, scope));
    }

    @Operation(summary = "可共享的目标项目组列表")
    @GetMapping("/share-targets")
    public Result<List<ShareTargetGroupResponse>> listShareTargets(
            @RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context) {
        return Result.success(parameterGroupService.listShareTargetGroups(context.groupId()));
    }

    @Operation(summary = "参数组负责人分布汇总")
    @GetMapping("/owners")
    public Result<List<AssetOwnerSummaryResponse>> listOwners(
            @RequireGroupAuth(Permission.PARAMETER_READ) GroupAuthContext context) {
        return Result.success(parameterGroupService.listOwners(context.groupId()));
    }

    @Operation(summary = "批量转移参数组负责人")
    @PostMapping("/transfer-owner")
    public Result<TransferOwnerResponse> transferOwner(
            @RequireGroupAuth(Permission.PARAMETER_WRITE) GroupAuthContext context,
            @Valid @RequestBody TransferOwnerRequest request) {
        TransferOwnerResponse response = parameterGroupService.transferOwner(
                context.groupId(), context.user().id(), request);
        SecurityAuditLogger.record(
                "GROUP_PARAM_TRANSFER_OWNER",
                context.user().id(),
                "group:" + context.groupId(),
                "SUCCESS",
                "to=" + request.targetOwnerUserId() + " updated=" + (response != null ? response.updatedCount() : 0)
        );
        return Result.success(response);
    }

    @Operation(summary = "创建参数组")
    @PostMapping
    public Result<ParameterGroupResponse> create(
            @RequireGroupAuth(Permission.PARAMETER_WRITE) GroupAuthContext context,
            @Valid @RequestBody CreateParameterGroupRequest request) {
        ParameterGroupResponse created = parameterGroupService.create(
                context.groupId(), context.user().id(), request);
        SecurityAuditLogger.record(
                "GROUP_PARAM_CREATE",
                context.user().id(),
                "group:" + context.groupId() + "/param:" + request.code(),
                "SUCCESS",
                "name=" + request.name()
        );
        return Result.success(created);
    }

    @Operation(summary = "获取参数组详情（含授权跨组与系统公共）")
    @GetMapping("/{id}")
    public Result<ParameterGroupResponse> get(
            @RequireGroupAuth(Permission.PARAMETER_READ) GroupAuthContext context,
            @PathVariable Long id) {
        return Result.success(parameterGroupService.getAccessible(context.groupId(), id));
    }

    @Operation(summary = "更新参数组")
    @PutMapping("/{id}")
    public Result<ParameterGroupResponse> update(
            @RequireGroupAuth(Permission.PARAMETER_WRITE) GroupAuthContext context,
            @PathVariable Long id,
            @Valid @RequestBody UpdateParameterGroupRequest request) {
        ParameterGroupResponse updated = parameterGroupService.update(
                context.groupId(), id, context.user().id(), request);
        SecurityAuditLogger.record(
                "GROUP_PARAM_UPDATE",
                context.user().id(),
                "group:" + context.groupId() + "/param:" + id,
                "SUCCESS",
                "name=" + request.name()
        );
        return Result.success(updated);
    }

    @Operation(summary = "归档参数组")
    @PostMapping("/{id}/archive")
    public Result<ParameterGroupResponse> archive(
            @RequireGroupAuth(Permission.PARAMETER_WRITE) GroupAuthContext context,
            @PathVariable Long id) {
        ParameterGroupResponse updated = parameterGroupService.archive(
                context.groupId(), id, context.user().id());
        SecurityAuditLogger.record(
                "GROUP_PARAM_STATUS_CHANGE",
                context.user().id(),
                "group:" + context.groupId() + "/param:" + id,
                "SUCCESS",
                "status=ARCHIVED"
        );
        return Result.success(updated);
    }

    @Operation(summary = "恢复参数组")
    @PostMapping("/{id}/restore")
    public Result<ParameterGroupResponse> restore(
            @RequireGroupAuth(Permission.PARAMETER_WRITE) GroupAuthContext context,
            @PathVariable Long id) {
        ParameterGroupResponse updated = parameterGroupService.restore(
                context.groupId(), id, context.user().id());
        SecurityAuditLogger.record(
                "GROUP_PARAM_STATUS_CHANGE",
                context.user().id(),
                "group:" + context.groupId() + "/param:" + id,
                "SUCCESS",
                "status=ACTIVE"
        );
        return Result.success(updated);
    }

    @Operation(summary = "获取参数组共享配置")
    @GetMapping("/{id}/sharing")
    public Result<ParameterGroupSharingResponse> getSharing(
            @RequireGroupAuth(Permission.PARAMETER_READ) GroupAuthContext context,
            @PathVariable Long id) {
        return Result.success(parameterGroupService.getSharing(context.groupId(), id));
    }

    @Operation(summary = "更新参数组共享配置")
    @PutMapping("/{id}/sharing")
    public Result<ParameterGroupSharingResponse> updateSharing(
            @RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
            @PathVariable Long id,
            @Valid @RequestBody UpdateParameterGroupSharingRequest request) {
        ParameterGroupSharingResponse updated = parameterGroupService.updateSharing(
                context.groupId(), id, context.user().id(), request);
        int sharedCount = request.sharedGroupIds() != null ? request.sharedGroupIds().size() : 0;
        SecurityAuditLogger.record(
                "GROUP_PARAM_SHARING_UPDATE",
                context.user().id(),
                "group:" + context.groupId() + "/param:" + id,
                "SUCCESS",
                "visibility=" + request.visibility() + " sharedGroups=" + sharedCount
        );
        return Result.success(updated);
    }

    @Operation(summary = "参数组绑定引用统计")
    @GetMapping("/{id}/references")
    public Result<ParameterGroupReferencesResponse> references(
            @RequireGroupAuth(Permission.PARAMETER_READ) GroupAuthContext context,
            @PathVariable Long id) {
        ParameterGroupResponse group = parameterGroupService.get(context.groupId(), id);
        return Result.success(parameterGroupReferencePort.findReferences(
                group.scope(), group.sourceGroupId(), group.code()));
    }

    @Operation(summary = "预览参数解析结果")
    @PostMapping("/{id}/preview")
    public Result<ParameterPreviewResponse> preview(
            @RequireGroupAuth(Permission.PARAMETER_READ) GroupAuthContext context,
            @PathVariable Long id,
            @Valid @RequestBody ParameterPreviewRequest request) {
        return Result.success(parameterGroupService.preview(context.groupId(), id, request));
    }
}
