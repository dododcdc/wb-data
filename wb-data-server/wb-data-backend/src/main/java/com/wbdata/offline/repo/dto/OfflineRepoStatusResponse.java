package com.wbdata.offline.repo.dto;

import java.time.Instant;
import java.util.List;

public record OfflineRepoStatusResponse(
        Long groupId,
        String repoPath,
        boolean exists,
        boolean gitInitialized,
        boolean dirty,
        boolean ahead,
        boolean hasRemote,
        boolean hasUpstream,
        String branch,
        String headCommitId,
        String headCommitMessage,
        Instant headCommitAt,
        List<String> pendingDeletions
) {
    public OfflineRepoStatusResponse(Long groupId, String repoPath, boolean exists, boolean gitInitialized,
                                     boolean dirty, boolean ahead, boolean hasRemote, boolean hasUpstream,
                                     String branch, String headCommitId, String headCommitMessage,
                                     Instant headCommitAt) {
        this(groupId, repoPath, exists, gitInitialized, dirty, ahead, hasRemote, hasUpstream,
                branch, headCommitId, headCommitMessage, headCommitAt, List.of());
    }
}
