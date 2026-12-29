package com.wbdata.auth.dto;

public record CurrentUserResponse(
        Long id,
        String username,
        String displayName,
        String systemRole,
        boolean mustChangePassword
) {
    public CurrentUserResponse(Long id, String username, String displayName, String systemRole) {
        this(id, username, displayName, systemRole, false);
    }
}
