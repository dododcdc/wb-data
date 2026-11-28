package com.wbdata.parameter.dto;

import jakarta.validation.constraints.NotBlank;

import java.util.List;

public record UpdateParameterGroupSharingRequest(
        @NotBlank(message = "可见范围不能为空") String visibility,
        List<Long> sharedGroupIds
) {
}
