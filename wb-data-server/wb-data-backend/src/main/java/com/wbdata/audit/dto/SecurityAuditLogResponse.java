package com.wbdata.audit.dto;

import com.wbdata.audit.entity.WbSecurityAuditLog;

import java.time.LocalDateTime;

public record SecurityAuditLogResponse(
        Long id,
        String event,
        Long actorUserId,
        String actorUsername,
        String actorDisplayName,
        String target,
        String result,
        String detail,
        String traceId,
        LocalDateTime createdAt
) {
    public static SecurityAuditLogResponse from(WbSecurityAuditLog entity,
                                                String actorUsername,
                                                String actorDisplayName) {
        return new SecurityAuditLogResponse(
                entity.getId(),
                entity.getEvent(),
                entity.getActorUserId(),
                actorUsername,
                actorDisplayName,
                entity.getTarget(),
                entity.getResult(),
                entity.getDetail(),
                entity.getTraceId(),
                entity.getCreatedAt()
        );
    }
}
