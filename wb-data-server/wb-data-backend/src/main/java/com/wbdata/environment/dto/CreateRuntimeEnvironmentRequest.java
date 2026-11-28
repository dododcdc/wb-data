package com.wbdata.environment.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreateRuntimeEnvironmentRequest(
        @NotBlank(message = "环境编码不能为空") @Size(max = 32) String code,
        @NotBlank(message = "环境名称不能为空") @Size(max = 64) String name,
        @Size(max = 255) String description,
        Integer sortOrder,
        Boolean isDefaultDebug
) {
    public CreateRuntimeEnvironmentRequest(String code, String name, String description, Integer sortOrder) {
        this(code, name, description, sortOrder, false);
    }
}
