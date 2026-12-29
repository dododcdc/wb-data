package com.wbdata.audit.dto;

public record SecurityAuditQuery(
        String event,
        String result,
        Long actorUserId,
        String actorKeyword,
        String keyword,
        String startTime,
        String endTime,
        int page,
        int size
) {
    public SecurityAuditQuery(
            String event,
            String result,
            Long actorUserId,
            String keyword,
            String startTime,
            String endTime,
            int page,
            int size) {
        this(event, result, actorUserId, null, keyword, startTime, endTime, page, size);
    }

    public SecurityAuditFilter toFilter() {
        return new SecurityAuditFilter(event, result, actorUserId, actorKeyword, keyword, startTime, endTime);
    }
}
