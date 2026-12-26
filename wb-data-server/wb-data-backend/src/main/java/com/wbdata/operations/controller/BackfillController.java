package com.wbdata.operations.controller;

import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.Result;
import com.wbdata.operations.dto.BackfillBatchDetailResponse;
import com.wbdata.operations.dto.BackfillBatchFilter;
import com.wbdata.operations.dto.BackfillBatchListResponse;
import com.wbdata.operations.dto.BackfillCandidateFlowResponse;
import com.wbdata.operations.dto.BackfillCreatorSummary;
import com.wbdata.operations.dto.BackfillPreviewRequest;
import com.wbdata.operations.dto.BackfillPreviewResponse;
import com.wbdata.operations.dto.CreateBackfillRequest;
import com.wbdata.operations.service.BackfillService;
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
@RequestMapping({"/api/v1/operations/backfills", "/api/v1/groups/{groupId}/operations/backfills"})
@RequiredArgsConstructor
public class BackfillController {

    private final BackfillService backfillService;

    @GetMapping("/candidates")
    public Result<List<BackfillCandidateFlowResponse>> listCandidates(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam String branch) {
        return Result.success(backfillService.listCandidates(context.groupId(), branch));
    }

    @PostMapping("/preview")
    public Result<BackfillPreviewResponse> preview(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestBody BackfillPreviewRequest request) {
        return Result.success(backfillService.preview(context.groupId(), request));
    }

    @GetMapping("/creators")
    public Result<List<BackfillCreatorSummary>> listCreators(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context) {
        return Result.success(backfillService.listCreators(context.groupId()));
    }

    @GetMapping
    public Result<BackfillBatchListResponse> listBatches(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String branch,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Long createdBy,
            @RequestParam(required = false) String createdFrom,
            @RequestParam(required = false) String createdTo,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize) {
        return Result.success(backfillService.listBatches(
                context.groupId(),
                new BackfillBatchFilter(status, branch, keyword, createdBy, createdFrom, createdTo),
                page,
                pageSize));
    }

    @GetMapping("/{batchId}")
    public Result<BackfillBatchDetailResponse> getBatchDetail(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @PathVariable Long batchId) {
        return Result.success(backfillService.getBatchDetail(context.groupId(), batchId));
    }

    @PostMapping
    public Result<BackfillBatchDetailResponse> createBatch(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @RequestBody CreateBackfillRequest request) {
        String displayName = context.user().displayName() != null && !context.user().displayName().isBlank()
                ? context.user().displayName()
                : context.user().username();
        Long batchId = backfillService.createBatch(context.groupId(), context.user().id(), displayName, request).getId();
        return Result.success(backfillService.triggerInitialAdvanceAndGetDetail(context.groupId(), batchId));
    }

    @PostMapping("/{batchId}/pause")
    public Result<BackfillBatchDetailResponse> pauseBatch(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @PathVariable Long batchId) {
        return Result.success(backfillService.pauseBatch(context.groupId(), batchId));
    }

    @PostMapping("/{batchId}/resume")
    public Result<BackfillBatchDetailResponse> resumeBatch(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @PathVariable Long batchId) {
        return Result.success(backfillService.resumeBatch(context.groupId(), batchId));
    }

    @PostMapping("/{batchId}/cancel")
    public Result<BackfillBatchDetailResponse> cancelBatch(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @PathVariable Long batchId) {
        return Result.success(backfillService.cancelBatch(context.groupId(), batchId));
    }

    @PostMapping("/{batchId}/retry-failed")
    public Result<BackfillBatchDetailResponse> retryFailed(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @PathVariable Long batchId) {
        return Result.success(backfillService.retryFailed(context.groupId(), batchId));
    }
}
