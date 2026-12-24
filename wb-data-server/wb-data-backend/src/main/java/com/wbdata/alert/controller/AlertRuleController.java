package com.wbdata.alert.controller;

import com.wbdata.alert.dto.AlertFlowCandidateResponse;
import com.wbdata.alert.dto.AlertRuleEnabledRequest;
import com.wbdata.alert.dto.AlertRuleRequest;
import com.wbdata.alert.dto.AlertRuleResponse;
import com.wbdata.alert.service.AlertRuleService;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.Result;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping({"/api/v1/alerts/rules", "/api/v1/groups/{groupId}/alerts/rules"})
@RequiredArgsConstructor
public class AlertRuleController {

    private final AlertRuleService ruleService;

    @GetMapping
    public Result<List<AlertRuleResponse>> listRules(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Boolean enabled) {
        return Result.success(ruleService.listRules(context.groupId(), keyword, enabled));
    }

    @GetMapping("/flow-candidates")
    public Result<List<AlertFlowCandidateResponse>> listFlowCandidates(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam(required = false) String branch,
            @RequestParam(required = false) String keyword) {
        return Result.success(ruleService.listFlowCandidates(context.groupId(), branch, keyword));
    }

    @PostMapping
    public Result<AlertRuleResponse> createRule(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @Valid @RequestBody AlertRuleRequest request) {
        return Result.success(ruleService.createRule(context.groupId(), context.user().id(), request));
    }

    @PutMapping("/{ruleId}")
    public Result<AlertRuleResponse> updateRule(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @PathVariable Long ruleId,
            @Valid @RequestBody AlertRuleRequest request) {
        return Result.success(ruleService.updateRule(context.groupId(), context.user().id(), ruleId, request));
    }

    @PatchMapping("/{ruleId}/enabled")
    public Result<AlertRuleResponse> toggleEnabled(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @PathVariable Long ruleId,
            @Valid @RequestBody AlertRuleEnabledRequest request) {
        return Result.success(ruleService.toggleRuleEnabled(
                context.groupId(),
                context.user().id(),
                ruleId,
                Boolean.TRUE.equals(request.enabled())
        ));
    }

    @DeleteMapping("/{ruleId}")
    public Result<Void> deleteRule(
            @RequireGroupAuth(Permission.OFFLINE_WRITE) GroupAuthContext context,
            @PathVariable Long ruleId) {
        ruleService.deleteRule(context.groupId(), context.user().id(), ruleId);
        return Result.success(null);
    }
}
