package com.wbdata.common.observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 统一安全审计日志出口（独立 AUDIT logger，生产环境下由 LogstashEncoder 输出单行 JSON 并自动附带 traceId）。
 * 严禁传入明文密码、访问令牌或密钥。
 */
public final class SecurityAuditLogger {

    public static final String LOGGER_NAME = "AUDIT";
    private static final Logger AUDIT_LOG = LoggerFactory.getLogger(LOGGER_NAME);

    private SecurityAuditLogger() {
    }

    public static void record(String event, Long actorUserId, String target, String result, String detail) {
        AUDIT_LOG.info("audit event={} actorUserId={} target={} result={} detail={}",
                sanitize(event),
                actorUserId == null ? "-" : actorUserId,
                sanitize(target),
                sanitize(result),
                sanitize(detail));
    }

    static String sanitize(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        String cleaned = value
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace('\t', ' ')
                .trim();
        return cleaned.length() > 256 ? cleaned.substring(0, 256) : cleaned;
    }
}
