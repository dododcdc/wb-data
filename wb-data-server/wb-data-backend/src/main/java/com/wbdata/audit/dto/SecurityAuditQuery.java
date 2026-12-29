package com.wbdata.audit.dto;

public record SecurityAuditQuery(
        String event,
        String result,
        Long actorUserId,
        String keyword,
        String startTime,
        String endTime,
        int page,
        int size
) {
}
