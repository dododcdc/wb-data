package com.wbdata.alert.dto;

import jakarta.validation.constraints.NotNull;

public record AlertRuleEnabledRequest(
        @NotNull(message = "enabled 不能为空")
        Boolean enabled
) {
}
