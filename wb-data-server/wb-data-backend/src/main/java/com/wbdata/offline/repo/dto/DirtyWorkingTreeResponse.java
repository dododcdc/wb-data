package com.wbdata.offline.repo.dto;

import java.util.List;

public record DirtyWorkingTreeResponse(
        List<String> changedFlows,
        List<String> changedFiles,
        int otherFileCount,
        List<DirtyFlowChangeResponse> changedFlowDetails
) {
}
