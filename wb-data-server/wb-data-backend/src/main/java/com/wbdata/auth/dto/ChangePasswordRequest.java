package com.wbdata.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record ChangePasswordRequest(
        @NotBlank(message = "请输入当前密码")
        String currentPassword,

        @NotBlank(message = "请输入新密码")
        @Size(min = 8, max = 64, message = "新密码需 8-64 位，至少包含字母和数字")
        @Pattern(regexp = "^(?=.*[a-zA-Z])(?=.*\\d).+$", message = "新密码需 8-64 位，至少包含字母和数字")
        String newPassword
) {}
