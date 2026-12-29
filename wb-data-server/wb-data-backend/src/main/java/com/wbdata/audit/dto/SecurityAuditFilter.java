package com.wbdata.audit.dto;

public record SecurityAuditFilter(
        String event,
        String result,
        Long actorUserId,
        String actorKeyword,
        String keyword,
        String startTime,
        String endTime
) {
}
