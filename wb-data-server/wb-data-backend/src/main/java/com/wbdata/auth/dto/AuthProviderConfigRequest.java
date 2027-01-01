package com.wbdata.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.Map;

public record AuthProviderConfigRequest(
        @Size(max = 64, message = "认证源标识不能超过 64 个字符")
        String providerKey,
        @NotBlank(message = "请选择认证协议类型")
        String protocol,
        @NotBlank(message = "请填写登录页展示名称")
        @Size(max = 128, message = "展示名称不能超过 128 个字符")
        String displayName,
        Boolean enabled,
        Integer sortOrder,
        @Size(max = 255, message = "Client ID / App ID 不能超过 255 个字符")
        String clientId,
        @Size(max = 1024, message = "Client Secret / App Secret 长度过长")
        String clientSecret,
        @Size(max = 512, message = "回调地址不能超过 512 个字符")
        String redirectUri,
        Map<String, String> config,
        Boolean autoLinkByUsername,
        Boolean autoCreateUser
) {
}
