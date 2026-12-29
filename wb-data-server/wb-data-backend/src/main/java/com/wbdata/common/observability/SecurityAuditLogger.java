package com.wbdata.common.observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.time.LocalDateTime;

/**
 * 统一安全审计日志出口（独立 AUDIT logger，生产环境下由 LogstashEncoder 输出单行 JSON 并自动附带 traceId；
 * 若已注册 {@link SecurityAuditSink}，同步投递至异步落库通道）。
 * 严禁传入明文密码、访问令牌或密钥。
 */
public final class SecurityAuditLogger {

    public static final String LOGGER_NAME = "AUDIT";
    private static final Logger AUDIT_LOG = LoggerFactory.getLogger(LOGGER_NAME);
    private static final Logger INTERNAL_LOG = LoggerFactory.getLogger(SecurityAuditLogger.class);

    private static volatile SecurityAuditSink sink;

    private SecurityAuditLogger() {
    }

    public static void registerSink(SecurityAuditSink auditSink) {
        sink = auditSink;
    }

    public static void clearSink() {
        sink = null;
    }

    public static void record(String event, Long actorUserId, String target, String result, String detail) {
        String safeEvent = sanitize(event, 64);
        String safeTarget = sanitize(target, 256);
        String safeResult = sanitize(result, 32);
        String safeDetail = sanitize(detail, 512);
        String safeTraceId = sanitizeNullable(MDC.get(RequestTraceFilter.MDC_KEY), 64);

        AUDIT_LOG.info("audit event={} actorUserId={} target={} result={} detail={}",
                safeEvent,
                actorUserId == null ? "-" : actorUserId,
                safeTarget,
                safeResult,
                safeDetail);

        SecurityAuditSink activeSink = sink;
        if (activeSink != null) {
            try {
                activeSink.accept(new SecurityAuditRecord(
                        safeEvent,
                        actorUserId,
                        safeTarget,
                        safeResult,
                        safeDetail,
                        safeTraceId,
                        LocalDateTime.now()));
            } catch (Throwable ex) {
                INTERNAL_LOG.warn("安全审计日志投递失败，已回退至标准日志输出: event={}, error={}",
                        safeEvent, ex.getMessage());
            }
        }
    }

    static String sanitize(String value) {
        return sanitize(value, 256);
    }

    static String sanitize(String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        String cleaned = value
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace('\t', ' ')
                .trim();
        return cleaned.length() > maxLength ? cleaned.substring(0, maxLength) : cleaned;
    }

    private static String sanitizeNullable(String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String cleaned = value
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace('\t', ' ')
                .trim();
        return cleaned.length() > maxLength ? cleaned.substring(0, maxLength) : cleaned;
    }
}
