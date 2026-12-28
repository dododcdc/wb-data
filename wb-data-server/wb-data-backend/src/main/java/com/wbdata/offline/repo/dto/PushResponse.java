package com.wbdata.offline.repo.dto;

public record PushResponse(
    boolean success,
    String message,
    String remoteUrl,
    boolean remoteCreated,
    boolean remoteDeleted,
    boolean pushed,
    String branch,
    String afterSha,
    boolean syncTriggered,
    String warning
) {
    public PushResponse(boolean success, String message, String remoteUrl, boolean remoteCreated, boolean remoteDeleted) {
        this(success, message, remoteUrl, remoteCreated, remoteDeleted, success, null, null, false, null);
    }
}
