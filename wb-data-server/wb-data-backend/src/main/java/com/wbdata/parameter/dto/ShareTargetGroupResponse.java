package com.wbdata.parameter.dto;

public record ShareTargetGroupResponse(
        Long id,
        String name,
        String description,
        String status
) {
}
