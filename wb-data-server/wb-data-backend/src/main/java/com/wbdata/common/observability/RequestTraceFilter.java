package com.wbdata.common.observability;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 为每个 HTTP 请求分配或校验透传 traceId（X-Request-Id），写入 MDC 并在响应头回传，
 * 同时为 /api/** 请求输出精简访问日志（跳过健康探针与 OPTIONS 预检）。
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RequestTraceFilter extends OncePerRequestFilter {

    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String MDC_KEY = "traceId";

    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String traceId = resolveTraceId(request.getHeader(REQUEST_ID_HEADER));
        MDC.put(MDC_KEY, traceId);
        response.setHeader(REQUEST_ID_HEADER, traceId);

        long startNanos = System.nanoTime();
        try {
            filterChain.doFilter(request, response);
        } finally {
            String path = request.getRequestURI();
            if (shouldLogRequest(request.getMethod(), path)) {
                long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
                log.info("http method={} path={} status={} durationMs={}",
                        request.getMethod(), path, response.getStatus(), durationMs);
            }
            MDC.remove(MDC_KEY);
        }
    }

    static String resolveTraceId(String incoming) {
        if (incoming != null) {
            String trimmed = incoming.trim();
            if (SAFE_REQUEST_ID.matcher(trimmed).matches()) {
                return trimmed;
            }
        }
        return UUID.randomUUID().toString();
    }

    private static boolean shouldLogRequest(String method, String path) {
        return path != null
                && path.startsWith("/api/")
                && !"OPTIONS".equalsIgnoreCase(method);
    }
}
