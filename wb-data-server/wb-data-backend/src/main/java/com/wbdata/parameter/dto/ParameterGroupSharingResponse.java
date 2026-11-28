package com.wbdata.parameter.dto;

import java.util.List;

public record ParameterGroupSharingResponse(
        Long parameterGroupId,
        String visibility,
        List<Long> sharedGroupIds,
        List<ShareTargetGroupResponse> sharedGroups
) {
}
