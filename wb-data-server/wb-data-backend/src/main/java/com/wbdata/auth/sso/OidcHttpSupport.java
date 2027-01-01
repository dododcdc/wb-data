package com.wbdata.auth.sso;

import com.fasterxml.jackson.databind.JsonNode;
import com.wbdata.auth.config.SsoSecurityProperties;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * OIDC HTTP/JSON 共享辅助：统一 HttpClient 构造、URL 协议白名单校验与有界响应体读取。
 */
final class OidcHttpSupport {

    static final int MAX_RESPONSE_BYTES = 1_048_576; // 1 MiB

    private OidcHttpSupport() {
    }

    static HttpClient newHttpClient(SsoSecurityProperties properties) {
        int connectSec = Math.max(2, properties.getOidc().getConnectTimeoutSeconds());
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(connectSec))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    static URI requireHttpUrl(String rawUrl, String label) {
        if (!hasText(rawUrl)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, label + "未配置");
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            if (scheme == null || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label + "仅支持 http/https 协议");
            }
            if (!hasText(uri.getHost())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label + "缺少有效主机名");
            }
            return uri;
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label + "格式无效", ex);
        }
    }

    static HttpResponse<String> sendBounded(HttpClient httpClient, HttpRequest request, String errorPrefix)
            throws IOException, InterruptedException {
        HttpResponse<InputStream> raw = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        byte[] bytes;
        try (InputStream in = raw.body()) {
            bytes = readBounded(in, MAX_RESPONSE_BYTES, errorPrefix);
        }
        String body = new String(bytes, StandardCharsets.UTF_8);
        return new BoundedStringResponse(raw, body);
    }

    private static byte[] readBounded(InputStream in, int maxBytes, String errorPrefix) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(4096, maxBytes));
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, errorPrefix + "（响应体超出安全上限）");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    static String firstNonBlank(String... candidates) {
        if (candidates == null) {
            return null;
        }
        for (String candidate : candidates) {
            if (hasText(candidate)) {
                return candidate.trim();
            }
        }
        return null;
    }

    static String emailLocalPart(String email) {
        if (!hasText(email)) {
            return null;
        }
        int at = email.indexOf('@');
        if (at <= 0) {
            return null;
        }
        return email.substring(0, at).trim().toLowerCase(Locale.ROOT);
    }

    static String encodeQuery(Map<String, String> params) {
        return params.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    static String textOrNull(JsonNode node, String field) {
        JsonNode value = node != null ? node.get(field) : null;
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText().trim() : null;
    }

    static Boolean booleanOrNull(JsonNode node, String field) {
        JsonNode value = node != null ? node.get(field) : null;
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        if (value.isTextual()) {
            if ("true".equalsIgnoreCase(value.asText().trim())) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(value.asText().trim())) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    private record BoundedStringResponse(HttpResponse<InputStream> delegate, String body)
            implements HttpResponse<String> {
        @Override
        public int statusCode() {
            return delegate.statusCode();
        }

        @Override
        public HttpRequest request() {
            return delegate.request();
        }

        @Override
        public java.util.Optional<HttpResponse<String>> previousResponse() {
            return java.util.Optional.empty();
        }

        @Override
        public java.net.http.HttpHeaders headers() {
            return delegate.headers();
        }

        @Override
        public java.util.Optional<javax.net.ssl.SSLSession> sslSession() {
            return delegate.sslSession();
        }

        @Override
        public URI uri() {
            return delegate.uri();
        }

        @Override
        public HttpClient.Version version() {
            return delegate.version();
        }
    }
}
