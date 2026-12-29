package com.wbdata.group.controller;

import com.wbdata.group.dto.AddMemberRequest;
import com.wbdata.group.dto.AddMembersRequest;
import com.wbdata.group.dto.AvailableUserResponse;
import com.wbdata.group.dto.GroupSettingsResponse;
import com.wbdata.group.dto.MemberResponse;
import com.wbdata.group.dto.UpdateGroupSettingsRequest;
import com.wbdata.group.dto.UpdateMemberRoleRequest;

import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.Result;
import com.wbdata.common.dto.PageQuery;
import com.wbdata.common.dto.PageResult;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.group.dto.*;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.group.service.GroupSettingsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@Tag(name = "成员与设置", description = "项目组信息、成员管理")
@RestController
@RequestMapping({"/api/v1/group-settings", "/api/v1/groups/{groupId}/settings"})
@RequiredArgsConstructor
public class GroupSettingsController {

    private final GroupSettingsService groupSettingsService;
    private final GroupOwnerService groupOwnerService;

    @Operation(summary = "获取项目组信息")
    @GetMapping
    public Result<GroupSettingsResponse> getGroupInfo(
            @RequireGroupAuth(Permission.MEMBER_READ) GroupAuthContext context) {
        return Result.success(groupSettingsService.getGroupInfo(context.groupId()));
    }

    @Operation(summary = "更新项目组信息")
    @PutMapping
    public Result<GroupSettingsResponse> updateGroupInfo(
            @RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
            @Validated @RequestBody UpdateGroupSettingsRequest req) {
        GroupSettingsResponse response = groupSettingsService.updateGroupInfo(
                context.groupId(), req, context.user().id());
        SecurityAuditLogger.record(
                "GROUP_SETTINGS_UPDATE",
                context.user().id(),
                "group:" + context.groupId(),
                "SUCCESS",
                "-"
        );
        return Result.success(response);
    }

    @Operation(summary = "成员列表")
    @GetMapping("/members")
    public Result<PageResult<MemberResponse>> listMembers(
            @RequireGroupAuth(Permission.MEMBER_READ) GroupAuthContext context,
            @Validated PageQuery query) {
        return Result.success(groupSettingsService.listMembers(
                context.groupId(), query));
    }

    @Operation(summary = "可指派负责人列表")
    @GetMapping("/owners")
    public Result<List<GroupOwnerOptionResponse>> listOwnerCandidates(
            @RequireGroupAuth(Permission.MEMBER_READ) GroupAuthContext context) {
        return Result.success(groupOwnerService.listOwnerCandidates(context.groupId()));
    }

    @Operation(summary = "可添加用户列表")
    @GetMapping("/available-users")
    public Result<PageResult<AvailableUserResponse>> listAvailableUsers(
            @RequireGroupAuth(Permission.MEMBER_MANAGE) GroupAuthContext context,
            @Validated PageQuery query) {
        return Result.success(groupSettingsService.listAvailableUsers(
                context.groupId(), query));
    }

    @Operation(summary = "添加成员")
    @PostMapping("/members")
    public Result<MemberResponse> addMember(
            @RequireGroupAuth(Permission.MEMBER_MANAGE) GroupAuthContext context,
            @Validated @RequestBody AddMemberRequest req) {
        MemberResponse member = groupSettingsService.addMember(
                context.groupId(), req, context.user().id());
        SecurityAuditLogger.record(
                "GROUP_MEMBER_ADD",
                context.user().id(),
                "group:" + context.groupId() + "/user:" + req.getUserId(),
                "SUCCESS",
                "role=" + req.getRole()
        );
        return Result.success(member);
    }

    @Operation(summary = "批量添加成员")
    @PostMapping("/members/batch")
    public Result<Void> addMembers(
            @RequireGroupAuth(Permission.MEMBER_MANAGE) GroupAuthContext context,
            @Validated @RequestBody AddMembersRequest req) {
        groupSettingsService.addMembers(context.groupId(), req, context.user().id());
        int count = req.getUserIds() != null ? req.getUserIds().size() : 0;
        SecurityAuditLogger.record(
                "GROUP_MEMBER_BATCH_ADD",
                context.user().id(),
                "group:" + context.groupId(),
                "SUCCESS",
                "count=" + count + " role=" + req.getRole()
        );
        return Result.success(null);
    }

    @Operation(summary = "修改成员角色")
    @PutMapping("/members/{id}/role")
        public Result<Void> updateMemberRole(
            @RequireGroupAuth(Permission.MEMBER_MANAGE) GroupAuthContext context,
            @PathVariable Long id,
            @Validated @RequestBody UpdateMemberRoleRequest req) {
        groupSettingsService.updateMemberRole(context.groupId(), id, req, context.user().id());
        SecurityAuditLogger.record(
                "GROUP_MEMBER_ROLE_CHANGE",
                context.user().id(),
                "group:" + context.groupId() + "/member:" + id,
                "SUCCESS",
                "role=" + req.getRole()
        );
        return Result.success(null);
    }

    @Operation(summary = "移除成员")
    @DeleteMapping("/members/{id}")
    public Result<Void> removeMember(
            @RequireGroupAuth(Permission.MEMBER_MANAGE) GroupAuthContext context,
            @PathVariable Long id) {
        groupSettingsService.removeMember(context.groupId(), id, context.user().id());
        SecurityAuditLogger.record(
                "GROUP_MEMBER_REMOVE",
                context.user().id(),
                "group:" + context.groupId() + "/member:" + id,
                "SUCCESS",
                "-"
        );
        return Result.success(null);
    }

}
