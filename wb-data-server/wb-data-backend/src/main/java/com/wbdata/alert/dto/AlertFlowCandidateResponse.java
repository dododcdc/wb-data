package com.wbdata.alert.dto;

public record AlertFlowCandidateResponse(
        String flowPath,
        String flowId,
        String branch,
        Long ownerUserId,
        String ownerName
) {
}
