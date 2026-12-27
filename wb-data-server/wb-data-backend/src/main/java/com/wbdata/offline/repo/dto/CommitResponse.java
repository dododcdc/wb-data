package com.wbdata.offline.repo.dto;

import org.springframework.lang.Nullable;

import java.util.List;

public record CommitResponse(
        boolean success,
        String message,
        List<String> committedFiles,
        List<String> pendingDeletions,
        @Nullable String commitSha
) {
    public CommitResponse(boolean success, String message, List<String> committedFiles, List<String> pendingDeletions) {
        this(success, message, committedFiles, pendingDeletions, null);
    }

    public CommitResponse(boolean success, String message) {
        this(success, message, List.of(), List.of(), null);
    }
}
