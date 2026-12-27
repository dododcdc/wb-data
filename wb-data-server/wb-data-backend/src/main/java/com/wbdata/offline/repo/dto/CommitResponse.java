package com.wbdata.offline.repo.dto;

import java.util.List;

public record CommitResponse(
        boolean success,
        String message,
        List<String> committedFiles,
        List<String> pendingDeletions
) {
    public CommitResponse(boolean success, String message) {
        this(success, message, List.of(), List.of());
    }
}
