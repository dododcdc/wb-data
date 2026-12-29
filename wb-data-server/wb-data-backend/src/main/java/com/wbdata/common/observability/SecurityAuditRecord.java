package com.wbdata.common.observability;

import java.time.LocalDateTime;

/**
 * 脱敏后的安全审计事件快照，用于异步持久化与查询。
 */
public record SecurityAuditRecord(
        String event,
        Long actorUserId,
        String target,
        String result,
        String detail,
        String traceId,
        LocalDateTime createdAt
) {
}
