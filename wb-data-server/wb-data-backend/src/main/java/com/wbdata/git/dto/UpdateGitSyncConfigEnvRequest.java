package com.wbdata.git.dto;

import jakarta.validation.constraints.NotBlank;

public record UpdateGitSyncConfigEnvRequest(
        @NotBlank(message = "运行环境不能为空") String envCode,
        Boolean replaceExisting
) {
    public UpdateGitSyncConfigEnvRequest(String envCode) {
        this(envCode, false);
    }
}
