package com.wbdata.offline.controller;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.enums.Permission;
import com.wbdata.auth.service.AuthContextService;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.Result;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.offline.config.OfflineBranchGuard;
import com.wbdata.group.dto.AssetOwnerSummaryResponse;
import com.wbdata.group.dto.TransferOwnerResponse;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.offline.dto.DeleteOfflineFlowRequest;
import com.wbdata.offline.dto.OfflineFlowDocumentResponse;
import com.wbdata.offline.dto.OfflineFlowContentResponse;
import com.wbdata.offline.dto.OfflineFlowVersionHistoryResponse;
import com.wbdata.offline.dto.OfflineFlowVersionSnapshotResponse;
import com.wbdata.offline.dto.OfflineFlowFileSnapshot;
import com.wbdata.offline.dto.MoveOfflineFlowRequest;
import com.wbdata.offline.dto.RollbackOfflineFlowRequest;
import com.wbdata.offline.dto.RollbackOfflineFlowResponse;
import com.wbdata.offline.dto.SaveOfflineFlowDocumentRequest;
import com.wbdata.offline.dto.SaveOfflineFlowRequest;
import com.wbdata.offline.dto.TransferOfflineFlowOwnerRequest;
import com.wbdata.offline.service.OfflineFlowContentService;
import com.wbdata.offline.service.OfflineFlowDependencyService;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import com.wbdata.offline.service.OfflineFlowOwnerService;
import com.wbdata.offline.service.OfflineRecentFlowService;
import com.wbdata.offline.repo.service.OfflineFlowVersionService;
import com.wbdata.offline.repo.service.OfflineFlowSnapshotService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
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

import java.util.List;

@Tag(name = "离线开发", description = "任务内容读写")
@RestController
@RequestMapping({"/api/v1/offline/flows", "/api/v1/groups/{groupId}/offline/flows"})
public class OfflineFlowController {

    private final OfflineFlowContentService offlineFlowContentService;
    private final OfflineFlowDocumentService offlineFlowDocumentService;
    private final OfflineFlowDependencyService offlineFlowDependencyService;
    private final AuthContextService authContextService;
    private final OfflineRecentFlowService offlineRecentFlowService;
    private OfflineFlowVersionService offlineFlowVersionService;
    private OfflineFlowSnapshotService offlineFlowSnapshotService;
    private OfflineFlowOwnerService offlineFlowOwnerService;
    private GroupOwnerService groupOwnerService;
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

    public OfflineFlowController(OfflineFlowContentService offlineFlowContentService,
                                 OfflineFlowDocumentService offlineFlowDocumentService,
                                 OfflineFlowDependencyService offlineFlowDependencyService,
                                 AuthContextService authContextService) {
        this(offlineFlowContentService, offlineFlowDocumentService, offlineFlowDependencyService, authContextService,
                new OfflineRecentFlowService(null));
    }

    @Autowired
    public OfflineFlowController(OfflineFlowContentService offlineFlowContentService,
                                 OfflineFlowDocumentService offlineFlowDocumentService,
                                 OfflineFlowDependencyService offlineFlowDependencyService,
                                 AuthContextService authContextService,
                                 OfflineRecentFlowService offlineRecentFlowService) {
        this.offlineFlowContentService = offlineFlowContentService;
        this.offlineFlowDocumentService = offlineFlowDocumentService;
        this.offlineFlowDependencyService = offlineFlowDependencyService;
        this.authContextService = authContextService;
        this.offlineRecentFlowService = offlineRecentFlowService;
    }

    @Autowired
    public void setOfflineFlowVersionService(OfflineFlowVersionService offlineFlowVersionService) {
        this.offlineFlowVersionService = offlineFlowVersionService;
    }

    @Autowired(required = false)
    public void setOfflineFlowSnapshotService(OfflineFlowSnapshotService offlineFlowSnapshotService) {
        this.offlineFlowSnapshotService = offlineFlowSnapshotService;
    }

    @Autowired(required = false)
    public void setOfflineFlowOwnerService(OfflineFlowOwnerService offlineFlowOwnerService) {
        this.offlineFlowOwnerService = offlineFlowOwnerService;
    }

    @Autowired(required = false)
    public void setGroupOwnerService(GroupOwnerService groupOwnerService) {
        this.groupOwnerService = groupOwnerService;
    }

    @Operation(summary = "读取任务版本历史")
    @GetMapping("/versions")
    public Result<OfflineFlowVersionHistoryResponse> getVersions(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam String path,
            @RequestParam(defaultValue = "false") boolean onlineOnly,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int size) {
        return Result.success(offlineFlowVersionService.getVersions(context.groupId(), path, onlineOnly, keyword, page, size));
    }

    @Operation(summary = "读取任务版本快照")
    @GetMapping("/snapshot")
    public Result<OfflineFlowVersionSnapshotResponse> getSnapshot(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam String path,
            @RequestParam String rev) {
        return Result.success(offlineFlowSnapshotService.getSnapshot(context.groupId(), path, rev));
    }

    @Operation(summary = "读取任务版本中的原始文件")
    @GetMapping("/snapshot/file")
    public Result<OfflineFlowFileSnapshot> getSnapshotFile(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam String path,
            @RequestParam String rev,
            @RequestParam String filePath) {
        return Result.success(offlineFlowSnapshotService.getFile(context.groupId(), path, rev, filePath));
    }

    @Operation(summary = "读取任务内容")
    @GetMapping("/content")
    public Result<OfflineFlowContentResponse> getFlowContent(@RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
                                                             @RequestParam String path) {
        return Result.success(offlineFlowContentService.getFlowContent(context.groupId(), path));
    }

    @Operation(summary = "保存任务内容")
    @PutMapping("/content")
    public Result<OfflineFlowContentResponse> saveFlowContent(@RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
                                                              @Valid @RequestBody SaveOfflineFlowRequest request) {
        assertCanWriteCurrentBranch(context);
        SaveOfflineFlowRequest normalizedRequest = new SaveOfflineFlowRequest(
                context.groupId(),
                request.path(),
                request.content(),
                request.contentHash(),
                request.fileUpdatedAt()
        );
        return Result.success(offlineFlowContentService.saveFlowContent(normalizedRequest));
    }

    @Operation(summary = "读取结构化任务文档")
    @GetMapping("/document")
    public Result<OfflineFlowDocumentResponse> getFlowDocument(@RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
                                                               @RequestParam String path) {
        OfflineFlowDocumentResponse response = offlineFlowDocumentService.getFlowDocument(context.groupId(), path);
        if (context.user() != null) {
            offlineRecentFlowService.recordRecentFlow(
                    context.user().id(),
                    context.groupId(),
                    response != null && response.path() != null ? response.path() : path
            );
        }
        return Result.success(response);
    }

    @Operation(summary = "保存结构化任务文档")
    @PutMapping("/document")
    public Result<OfflineFlowDocumentResponse> saveFlowDocument(@RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
                                                                @Valid @RequestBody SaveOfflineFlowDocumentRequest request) {
        assertCanWriteCurrentBranch(context);
        SaveOfflineFlowDocumentRequest normalizedRequest = new SaveOfflineFlowDocumentRequest(
                context.groupId(),
                request.path(),
                request.documentHash(),
                request.documentUpdatedAt(),
                request.stages(),
                request.edges(),
                request.layout(),
                request.schedule(),
                request.parameterBinding(),
                request.parameterBindings(),
                request.runtimeTimezone(),
                request.dependencyConfig(),
                request.ownerUserId()
        );
        Long operatorUserId = context.user() != null ? context.user().id() : null;
        boolean canManageOthersOwnership = operatorUserId != null
                && groupOwnerService != null
                && groupOwnerService.canManageOthersOwnership(context.groupId(), operatorUserId);
        OfflineFlowDocumentResponse response = offlineFlowDependencyService.saveDocument(
                normalizedRequest,
                authContextService.listAccessibleGroups(context.user()),
                () -> groupOwnerService == null
                        ? offlineFlowDocumentService.saveFlowDocument(normalizedRequest)
                        : offlineFlowDocumentService.saveFlowDocument(
                                normalizedRequest, operatorUserId, canManageOthersOwnership)
        );
        if (context.user() != null) {
            offlineRecentFlowService.recordRecentFlow(
                    context.user().id(),
                    context.groupId(),
                    response != null && response.path() != null ? response.path() : request.path()
            );
        }
        return Result.success(response);
    }

    @Operation(summary = "回滚任务工作区到指定历史提交")
    @PostMapping("/rollback")
    public Result<RollbackOfflineFlowResponse> rollbackFlow(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @Valid @RequestBody RollbackOfflineFlowRequest request) {
        assertCanWriteCurrentBranch(context);
        if (offlineFlowSnapshotService == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本服务未启用");
        }
        RollbackOfflineFlowRequest normalizedRequest = new RollbackOfflineFlowRequest(
                context.groupId(),
                request.path(),
                request.revision(),
                request.documentHash(),
                request.documentUpdatedAt()
        );
        RollbackOfflineFlowResponse response = offlineFlowDependencyService.rollbackDocument(
                context.groupId(),
                normalizedRequest.path(),
                authContextService.listAccessibleGroups(context.user()),
                validator -> offlineFlowSnapshotService.rollbackFlow(normalizedRequest, validator)
        );
        if (context.user() != null) {
            String recordedPath = response != null && response.document() != null && response.document().path() != null
                    ? response.document().path()
                    : normalizedRequest.path();
            offlineRecentFlowService.recordRecentFlow(context.user().id(), context.groupId(), recordedPath);
        }
        SecurityAuditLogger.record(
                "OFFLINE_FLOW_ROLLBACK",
                context.user() != null ? context.user().id() : null,
                "group:" + context.groupId() + "/flow:" + normalizedRequest.path(),
                "SUCCESS",
                "revision=" + normalizedRequest.revision()
        );
        return Result.success(response);
    }

    @Operation(summary = "删除任务（物理删除）")
    @DeleteMapping
    public Result<Void> deleteFlow(@RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
                                   @Valid @RequestBody DeleteOfflineFlowRequest request) {
        assertCanWriteCurrentBranch(context);
        return offlineFlowDependencyService.withDependencyGraphLock(() -> {
            offlineFlowDependencyService.assertDeletionAllowed(
                    context.groupId(), request.path(), authContextService.listAccessibleGroups(context.user()));
            offlineFlowContentService.deleteFlow(context.groupId(), request.path());
            SecurityAuditLogger.record(
                    "OFFLINE_FLOW_DELETE",
                    context.user() != null ? context.user().id() : null,
                    "group:" + context.groupId() + "/flow:" + request.path(),
                    "SUCCESS",
                    "-"
            );
            return Result.success(null);
        });
    }

    @Operation(summary = "移动任务（含跨目录，重命名视为同目录移动）")
    @PostMapping("/move")
    public Result<Void> moveFlow(@RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
                                 @Valid @RequestBody MoveOfflineFlowRequest request) {
        assertCanWriteCurrentBranch(context);
        offlineFlowContentService.moveFlow(context.groupId(), request.path(), request.newPath());
        return Result.success(null);
    }

    @Operation(summary = "统计项目组内各负责人名下任务数量")
    @GetMapping("/owners")
    public Result<List<AssetOwnerSummaryResponse>> listOwners(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context) {
        if (offlineFlowOwnerService == null) {
            return Result.success(List.of());
        }
        return Result.success(offlineFlowOwnerService.listFlowOwners(context.groupId()));
    }

    @Operation(summary = "转移离线任务负责人（支持单任务与按原负责人批量移交）")
    @PostMapping("/transfer-owner")
    public Result<TransferOwnerResponse> transferOwner(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @Valid @RequestBody TransferOfflineFlowOwnerRequest request) {
        assertCanWriteCurrentBranch(context);
        if (offlineFlowOwnerService == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "负责人转移服务未启用");
        }
        TransferOwnerResponse response = offlineFlowOwnerService.transferFlowOwners(context.groupId(), request, context);
        SecurityAuditLogger.record(
                "OFFLINE_FLOW_TRANSFER_OWNER",
                context.user() != null ? context.user().id() : null,
                "group:" + context.groupId(),
                "SUCCESS",
                "to=" + request.targetOwnerUserId() + " updated=" + (response != null ? response.updatedCount() : 0)
        );
        return Result.success(response);
    }

}
