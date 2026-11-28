package com.wbdata.parameter.dto;

import java.util.List;

public record ParameterGroupReferencesResponse(
        int totalCount,
        List<String> sampleFlows,
        List<GroupReferenceSummary> groupBreakdown
) {
    public ParameterGroupReferencesResponse(int totalCount, List<String> sampleFlows) {
        this(totalCount, sampleFlows, List.of());
    }

    public record GroupReferenceSummary(
            Long groupId,
            String groupName,
            int count,
            List<String> sampleFlows
    ) {
    }
}
