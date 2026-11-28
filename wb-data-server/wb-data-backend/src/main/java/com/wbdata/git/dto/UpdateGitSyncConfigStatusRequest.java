package com.wbdata.git.dto;

public record UpdateGitSyncConfigStatusRequest(
        boolean enabled,
        Boolean replaceExisting
) {
    public UpdateGitSyncConfigStatusRequest(boolean enabled) {
        this(enabled, false);
    }
}
