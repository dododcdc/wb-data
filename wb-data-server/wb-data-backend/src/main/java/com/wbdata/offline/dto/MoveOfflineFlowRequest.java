package com.wbdata.offline.dto;

public record MoveOfflineFlowRequest(
        Long groupId,
        String path,
        String newPath
) {
}
