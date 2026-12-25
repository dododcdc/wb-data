package com.wbdata.alert.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

public record AlertRuleRequest(
        @NotBlank(message = "规则名称不能为空")
        @Size(max = 100, message = "规则名称不能超过 100 个字符")
        String name,
        Boolean enabled,
        @NotBlank(message = "作用范围不能为空")
        String scopeType,
        String branch,
        List<String> flowPaths,
        Boolean onFailed,
        Boolean excludeGateFailed,
        Boolean onTimeout,
        Integer timeoutMinutes,
        Boolean onRecovery,
        Boolean onKilled,
        Boolean onSlaBreach,
        String slaDeadlineTime,
        Boolean onGitSyncFailed,
        @NotEmpty(message = "请至少绑定一个通知渠道")
        List<Long> channelIds,
        Boolean mentionOwner,
        Integer cooldownMinutes,
        String quietHoursStart,
        String quietHoursEnd,
        String quietHoursTimezone
) {
}
