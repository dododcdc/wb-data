package com.wbdata.git.controller;

import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.Result;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.git.dto.AddAllGitSyncConfigsResponse;
import com.wbdata.git.dto.CreateGitSyncConfigRequest;
import com.wbdata.git.dto.GitSyncConfigListResponse;
import com.wbdata.git.dto.GitSyncConfigResponse;
import com.wbdata.git.dto.TriggerGitSyncResponse;
import com.wbdata.git.dto.UpdateGitSyncConfigEnvRequest;
import com.wbdata.git.dto.UpdateGitSyncConfigStatusRequest;
import com.wbdata.git.service.GitSyncConfigService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping({"/api/v1/git/sync-config", "/api/v1/groups/{groupId}/git/sync-config"})
@RequiredArgsConstructor
public class GitSyncConfigController {

    private final GitSyncConfigService gitSyncConfigService;

    @GetMapping
    public Result<GitSyncConfigListResponse> list(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam(name = "includeBranches", defaultValue = "true") boolean includeBranches) {
        return Result.success(gitSyncConfigService.list(context.groupId(), includeBranches));
    }

    @PostMapping
    public Result<GitSyncConfigResponse> create(@RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
                                                @Valid @RequestBody CreateGitSyncConfigRequest request) {
        GitSyncConfigResponse response = gitSyncConfigService.create(
                context.groupId(),
                request.branch(),
                request.envCode(),
                Boolean.TRUE.equals(request.replaceExisting())
        );
        SecurityAuditLogger.record(
                "GIT_SYNC_CREATE",
                context.user() != null ? context.user().id() : null,
                "group:" + context.groupId() + "/branch:" + request.branch(),
                "SUCCESS",
                "env=" + (request.envCode() != null ? request.envCode() : "-")
        );
        return Result.success(response);
    }

    @PostMapping("/all-known-branches")
    public Result<AddAllGitSyncConfigsResponse> createAllKnownBranches(@RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context) {
        AddAllGitSyncConfigsResponse response = gitSyncConfigService.createAllKnownBranches(context.groupId());
        SecurityAuditLogger.record(
                "GIT_SYNC_CREATE_ALL",
                context.user() != null ? context.user().id() : null,
                "group:" + context.groupId(),
                "SUCCESS",
                response != null ? "created=" + response.created() : "-"
        );
        return Result.success(response);
    }

    @PatchMapping("/{id}/status")
    public Result<GitSyncConfigResponse> updateStatus(@RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
                                                      @PathVariable Long id,
                                                      @Valid @RequestBody UpdateGitSyncConfigStatusRequest request) {
        GitSyncConfigResponse response = gitSyncConfigService.setEnabled(
                context.groupId(),
                id,
                request.enabled(),
                Boolean.TRUE.equals(request.replaceExisting())
        );
        SecurityAuditLogger.record(
                "GIT_SYNC_STATUS_CHANGE",
                context.user() != null ? context.user().id() : null,
                "group:" + context.groupId() + "/sync:" + id,
                "SUCCESS",
                "enabled=" + request.enabled()
        );
        return Result.success(response);
    }

    @PatchMapping("/{id}/env")
    public Result<GitSyncConfigResponse> updateEnv(@RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
                                                   @PathVariable Long id,
                                                   @Valid @RequestBody UpdateGitSyncConfigEnvRequest request) {
        GitSyncConfigResponse response = gitSyncConfigService.updateEnv(
                context.groupId(),
                id,
                request.envCode(),
                Boolean.TRUE.equals(request.replaceExisting())
        );
        SecurityAuditLogger.record(
                "GIT_SYNC_ENV_CHANGE",
                context.user() != null ? context.user().id() : null,
                "group:" + context.groupId() + "/sync:" + id,
                "SUCCESS",
                "env=" + request.envCode()
        );
        return Result.success(response);
    }

    @PostMapping("/{id}/trigger")
    public Result<TriggerGitSyncResponse> trigger(@RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
                                                  @PathVariable Long id) {
        TriggerGitSyncResponse response = gitSyncConfigService.trigger(context.groupId(), id);
        SecurityAuditLogger.record(
                "GIT_SYNC_TRIGGER",
                context.user() != null ? context.user().id() : null,
                "group:" + context.groupId() + "/sync:" + id,
                "SUCCESS",
                response != null && response.executionId() != null ? "executionId=" + response.executionId() : "-"
        );
        return Result.success(response);
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
                               @PathVariable Long id) {
        gitSyncConfigService.delete(context.groupId(), id);
        SecurityAuditLogger.record(
                "GIT_SYNC_DELETE",
                context.user() != null ? context.user().id() : null,
                "group:" + context.groupId() + "/sync:" + id,
                "SUCCESS",
                "-"
        );
        return Result.success(null);
    }
}
