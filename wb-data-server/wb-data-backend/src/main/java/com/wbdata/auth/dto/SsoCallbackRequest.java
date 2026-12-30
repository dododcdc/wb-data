package com.wbdata.auth.dto;

import jakarta.validation.constraints.NotBlank;

public record SsoCallbackRequest(
        @NotBlank(message = "缺少授权码 code") String code,
        @NotBlank(message = "缺少状态参数 state") String state
) {
}
