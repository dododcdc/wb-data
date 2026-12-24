package com.wbdata.alert.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record AlertChannelRequest(
        @NotBlank(message = "渠道名称不能为空")
        @Size(max = 100, message = "渠道名称不能超过 100 个字符")
        String name,
        @NotBlank(message = "渠道类型不能为空")
        String channelType,
        String endpointUrl,
        String secret,
        Boolean clearSecret,
        Boolean enabled
) {
}
