package com.wbdata.git.dto;

public record UpdateGitSyncConfigStatusRequest(
        boolean enabled,
        Boolean replaceExisting
) {
}
