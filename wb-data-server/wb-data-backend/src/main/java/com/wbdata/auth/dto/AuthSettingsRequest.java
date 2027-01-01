package com.wbdata.auth.dto;

import jakarta.validation.constraints.NotNull;

public record AuthSettingsRequest(
        @NotNull(message = "请指定是否允许本地账号密码登录")
        Boolean allowLocalLogin
) {
}
