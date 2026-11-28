package com.wbdata.environment.dto;

import java.time.LocalDateTime;

public record RuntimeEnvironmentResponse(
        Long id,
        String code,
        String name,
        String description,
        boolean isProd,
        boolean isDefaultDebug,
        boolean isBuiltin,
        String status,
        int sortOrder,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
