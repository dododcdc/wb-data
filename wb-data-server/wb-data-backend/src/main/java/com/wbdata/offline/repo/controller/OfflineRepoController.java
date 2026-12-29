package com.wbdata.offline.repo.controller;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.enums.Permission;
import com.wbdata.auth.service.AuthContextService;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.Result;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.config.OfflineBranchGuard;
import com.wbdata.offline.repo.dto.SyncBranchResponse;
import com.wbdata.offline.service.OfflineFlowDependencyService;
import com.wbdata.offline.repo.dto.BranchListResponse;
import com.wbdata.offline.repo.dto.CreateFolderRequest;
import com.wbdata.offline.repo.dto.DeleteFolderRequest;
import com.wbdata.offline.repo.dto.CommitCurrentFlowRequest;
import com.wbdata.offline.repo.dto.CommitRequest;
import com.wbdata.offline.repo.dto.CommitResponse;
import com.wbdata.offline.repo.dto.CreateBranchRequest;
import com.wbdata.offline.repo.dto.DeleteBranchRequest;
import com.wbdata.offline.repo.dto.MergeBranchRequest;
import com.wbdata.offline.dto.OfflineFlowCommitStatusResponse;
import com.wbdata.offline.repo.dto.OfflineRepoStatusResponse;
import com.wbdata.offline.repo.dto.OfflineRepoTreeChildrenResponse;
import com.wbdata.offline.repo.dto.OfflineRepoTreeResponse;
import com.wbdata.offline.repo.dto.OfflineRepoTreeSearchResponse;
import com.wbdata.offline.repo.dto.PushCurrentFlowRequest;
import com.wbdata.offline.repo.dto.PushRequest;
import com.wbdata.offline.repo.dto.PushResponse;
import com.wbdata.offline.repo.dto.RemoteStatusResponse;
import com.wbdata.offline.repo.dto.MoveFolderRequest;
import com.wbdata.offline.repo.dto.SwitchBranchRequest;
import com.wbdata.offline.repo.service.GitCommandService;
import com.wbdata.offline.repo.service.OfflineRepoStatusService;
import com.wbdata.offline.service.OfflineRepoTreeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@Tag(name = "离线开发", description = "离线开发模块基础能力")
@RestController
@RequestMapping({"/api/v1/offline", "/api/v1/groups/{groupId}/offline"})
@RequiredArgsConstructor
public class OfflineRepoController {

    private final OfflineRepoStatusService offlineRepoStatusService;
    private final OfflineRepoTreeService offlineRepoTreeService;
    private final GitCommandService gitCommandService;
    private final OfflineFlowDependencyService offlineFlowDependencyService;
    private final AuthContextService authContextService;
    @Nullable
    private OfflineBranchGuard offlineBranchGuard;

    @Autowired(required = false)
    public void setOfflineBranchGuard(@Nullable OfflineBranchGuard offlineBranchGuard) {
        this.offlineBranchGuard = offlineBranchGuard;
    }

    private void assertCanWriteCurrentBranch(GroupAuthContext context) {
        if (offlineBranchGuard != null) {
            offlineBranchGuard.assertCanWriteCurrentBranch(context);
        }
    }

    @Operation(summary = "获取项目组离线仓库状态")
    @GetMapping("/repo/status")
    public Result<OfflineRepoStatusResponse> getRepoStatus(@RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context) {
        return Result.success(offlineRepoStatusService.getRepoStatus(context.groupId()));
    }

    @Operation(summary = "获取项目组离线仓库目录树")
    @GetMapping("/repo/tree")
    public Result<OfflineRepoTreeResponse> getRepoTree(@RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context) {
        Long userId = context.user() != null ? context.user().id() : null;
        return Result.success(offlineRepoTreeService.getRepoTree(context.groupId(), context.groupName(), userId));
    }

    @Operation(summary = "按目录懒加载离线仓库直接子节点")
    @GetMapping("/repo/tree/children")
    public Result<OfflineRepoTreeChildrenResponse> getRepoTreeChildren(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam(defaultValue = "_flows") String parentPath,
            @RequestParam(required = false) String revealPath,
            @RequestParam(defaultValue = "false") boolean directoriesOnly,
            @RequestParam(defaultValue = "false") boolean includeRecent
    ) {
        Long userId = context.user() != null ? context.user().id() : null;
        return Result.success(offlineRepoTreeService.listChildren(
                context.groupId(),
                context.groupName(),
                userId,
                parentPath,
                revealPath,
                directoriesOnly,
                includeRecent
        ));
    }

    @Operation(summary = "在服务端搜索离线仓库目录树")
    @GetMapping("/repo/tree/search")
    public Result<OfflineRepoTreeSearchResponse> searchRepoTree(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String ownerFilter,
            @RequestParam(defaultValue = "false") boolean directoriesOnly,
            @RequestParam(defaultValue = "200") int limit
    ) {
        Long userId = context.user() != null ? context.user().id() : null;
        return Result.success(offlineRepoTreeService.searchTree(
                context.groupId(),
                context.groupName(),
                userId,
                keyword,
                ownerFilter,
                directoriesOnly,
                limit
        ));
    }

    @Operation(summary = "获取远程仓库关联状态")
    @GetMapping("/repo/remote")
    public Result<RemoteStatusResponse> getRemoteStatus(@RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context) {
        boolean hasRemote = gitCommandService.hasRemote(context.groupId());
        String remoteUrl = hasRemote ? gitCommandService.getRemoteUrl(context.groupId()) : null;
        return Result.success(new RemoteStatusResponse(hasRemote, remoteUrl));
    }

    @Operation(summary = "获取项目组离线仓库分支列表")
    @GetMapping("/repo/branches")
    public Result<BranchListResponse> listBranches(@RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context) {
        return Result.success(gitCommandService.listBranches(context.groupId()));
    }

    @Operation(summary = "创建项目组离线仓库分支")
    @PostMapping("/repo/branch")
    public Result<Void> createBranch(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @Valid @RequestBody CreateBranchRequest request
    ) {
        gitCommandService.createBranch(context.groupId(), request.name(), request.baseBranch());
        return Result.success(null);
    }

    @Operation(summary = "切换项目组离线仓库分支")
    @PutMapping("/repo/branch/switch")
    public Result<Void> switchBranch(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @Valid @RequestBody SwitchBranchRequest request
    ) {
        gitCommandService.switchBranch(context.groupId(), request.branch());
        return Result.success(null);
    }

    @Operation(summary = "从 main 分支同步最新改动到当前分支")
    @PostMapping("/repo/branch/sync-main")
    public Result<SyncBranchResponse> syncFromMain(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context
    ) {
        String targetBranch = OfflineBranchContext.currentBranch(context.groupId());
        if (targetBranch == null || targetBranch.isBlank()) {
            targetBranch = gitCommandService.getCurrentBranch(context.groupId());
        }
        return Result.success(gitCommandService.syncFromMain(context.groupId(), targetBranch));
    }

    @Operation(summary = "合并项目组离线仓库分支")
    @PostMapping("/repo/branch/merge")
    public Result<Void> mergeBranch(
            @RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
            @Valid @RequestBody MergeBranchRequest request
    ) {
        gitCommandService.mergeBranch(context.groupId(), request.source(), request.target());
        SecurityAuditLogger.record(
                "OFFLINE_BRANCH_MERGE",
                context.user() != null ? context.user().id() : null,
                "group:" + context.groupId(),
                "SUCCESS",
                "source=" + request.source() + " target=" + request.target()
        );
        return Result.success(null);
    }

    @Operation(summary = "删除项目组离线仓库分支")
    @DeleteMapping("/repo/branch")
    public Result<Void> deleteBranch(
            @RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
            @Valid @RequestBody DeleteBranchRequest request
    ) {
        gitCommandService.deleteBranch(context.groupId(), request.name(), request.force());
        SecurityAuditLogger.record(
                "OFFLINE_BRANCH_DELETE",
                context.user() != null ? context.user().id() : null,
                "group:" + context.groupId(),
                "SUCCESS",
                "branch=" + request.name() + " force=" + request.force()
        );
        return Result.success(null);
    }

    @Operation(summary = "提交当前任务 的改动打标版本")
    @PostMapping("/repo/commit/flow")
    public Result<CommitResponse> commitCurrentFlow(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @Valid @RequestBody CommitCurrentFlowRequest request
    ) {
        assertCanWriteCurrentBranch(context);
        GitCommandService.CommitResult result = gitCommandService.commitCurrentFlow(
                context.groupId(),
                request.flowPath(),
                request.message(),
                request.includePendingDeletions()
        );
        return Result.success(new CommitResponse(
                result.success(), result.message(), result.committedFiles(), result.pendingDeletions(), result.commitSha()));
    }

    @Operation(summary = "获取当前任务 的改动状态")
    @GetMapping("/repo/commit/flow/status")
    public Result<OfflineFlowCommitStatusResponse> getFlowCommitStatus(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @RequestParam String path
    ) {
        boolean dirty = gitCommandService.hasFlowChanges(context.groupId(), path);
        boolean ahead = gitCommandService.hasUnpushedFlowChanges(context.groupId(), path);
        return Result.success(new OfflineFlowCommitStatusResponse(context.groupId(), path, dirty, ahead));
    }

    @Operation(summary = "仅推送当前任务已提交改动到远程仓库")
    @PostMapping("/repo/push/flow")
    public Result<PushResponse> pushCurrentFlow(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @Valid @RequestBody PushCurrentFlowRequest request
    ) {
        assertCanWriteCurrentBranch(context);
        GitCommandService.PushResult result = gitCommandService.pushCurrentFlow(
                context.groupId(),
                request.flowPath(),
                context.user().id(),
                request.commitSha(),
                Boolean.TRUE.equals(request.includePendingDeletions())
        );
        recordPushAudit(
                "OFFLINE_FLOW_PUSH",
                context.user().id(),
                "group:" + context.groupId() + "/flow:" + request.flowPath(),
                result
        );
        return Result.success(toPushResponse(result));
    }

    @Operation(summary = "提交仓库所有改动")
    @PostMapping("/repo/commit")
    public Result<CommitResponse> commitRepo(
            @RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
            @Valid @RequestBody CommitRequest request
    ) {
        GitCommandService.CommitResult result = gitCommandService.commitRepo(
                context.groupId(),
                request.message()
        );
        return Result.success(new CommitResponse(
                result.success(), result.message(), result.committedFiles(), result.pendingDeletions(), result.commitSha()));
    }

    @Operation(summary = "推送本地仓库到远程仓库")
    @PostMapping("/repo/push")
    public Result<PushResponse> push(
            @RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
            @Valid @RequestBody PushRequest request
    ) {
        GitCommandService.PushResult result = gitCommandService.push(context.groupId(), context.user().id());
        recordPushAudit("OFFLINE_REPO_PUSH", context.user().id(), "group:" + context.groupId(), result);
        return Result.success(toPushResponse(result));
    }

    @Operation(summary = "重建远程仓库并推送")
    @PostMapping("/repo/push/rebuild")
    public Result<PushResponse> rebuild(
            @RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context
    ) {
        GitCommandService.PushResult result = gitCommandService.rebuild(context.groupId(), context.user().id());
        recordPushAudit("OFFLINE_REPO_REBUILD", context.user().id(), "group:" + context.groupId(), result);
        return Result.success(toPushResponse(result));
    }

    private static void recordPushAudit(String event, Long actorUserId, String target, GitCommandService.PushResult result) {
        SecurityAuditLogger.record(
                event,
                actorUserId,
                target,
                result != null && result.success() ? "SUCCESS" : "FAILED",
                result != null
                        ? ("branch=" + result.branch() + " sha=" + result.afterSha() + " pushed=" + result.pushed())
                        : "-"
        );
    }

    private PushResponse toPushResponse(GitCommandService.PushResult result) {
        return new PushResponse(
                result.success(),
                result.message(),
                result.remoteUrl(),
                result.remoteCreated(),
                result.remoteDeleted(),
                result.pushed(),
                result.branch(),
                result.afterSha(),
                result.syncTriggered(),
                result.warning()
        );
    }

    @Operation(summary = "在离线仓库中创建文件夹")
    @PostMapping("/repo/folder")
    public Result<Void> createFolder(@RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
                                     @Valid @RequestBody CreateFolderRequest request) {
        assertCanWriteCurrentBranch(context);
        offlineRepoTreeService.createFolder(new CreateFolderRequest(context.groupId(), request.path()));
        return Result.success(null);
    }

    @Operation(summary = "删除离线仓库中的文件夹")
    @DeleteMapping("/repo/folder")
    public Result<Void> deleteFolder(@RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
                                     @Valid @RequestBody DeleteFolderRequest request) {
        assertCanWriteCurrentBranch(context);
        return offlineFlowDependencyService.withDependencyGraphLock(() -> {
            offlineFlowDependencyService.assertFolderDeletionAllowed(
                    context.groupId(), request.path(), authContextService.listAccessibleGroups(context.user()));
            offlineRepoTreeService.deleteFolder(context.groupId(), request.path());
            SecurityAuditLogger.record(
                    "OFFLINE_FOLDER_DELETE",
                    context.user() != null ? context.user().id() : null,
                    "group:" + context.groupId() + "/folder:" + request.path(),
                    "SUCCESS",
                    "-"
            );
            return Result.success(null);
        });
    }

    @Operation(summary = "移动离线仓库中的文件夹（含跨目录，重命名视为同目录移动）")
    @PostMapping("/repo/folder/move")
    public Result<Void> moveFolder(@RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
                                   @Valid @RequestBody MoveFolderRequest request) {
        assertCanWriteCurrentBranch(context);
        offlineRepoTreeService.moveFolder(context.groupId(), request.path(), request.newPath());
        return Result.success(null);
    }

}
