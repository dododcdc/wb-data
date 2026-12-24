package com.wbdata.alert.sender;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.alert.config.AlertProperties;
import com.wbdata.alert.enums.AlertChannelType;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

@Component
public class AlertWebhookSender {

    private final AlertProperties properties;
    private final AlertPayloadFormatter formatter;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public AlertWebhookSender(AlertProperties properties,
                              AlertPayloadFormatter formatter,
                              ObjectMapper objectMapper) {
        this.properties = properties;
        this.formatter = formatter;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(1, properties.getConnectTimeoutSeconds())))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public AlertPayloadFormatter.PreparedRequest prepare(AlertChannelType channelType,
                                                         String endpointUrl,
                                                         @Nullable String secret,
                                                         AlertMessage message) {
        return formatter.format(channelType, endpointUrl, secret, message, Instant.now());
    }

    public AlertSendResult send(AlertChannelType channelType, AlertPayloadFormatter.PreparedRequest prepared) {
        try {
            AlertEndpointValidator.validateAndParse(prepared.url(), properties.isAllowPrivateNetwork(), true);
        } catch (RuntimeException ex) {
            return AlertSendResult.fail(null, truncate(ex.getMessage()));
        }

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(prepared.url()))
                .timeout(Duration.ofSeconds(Math.max(1, properties.getReadTimeoutSeconds())))
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("User-Agent", "WB-Data-Alert/1.0")
                .POST(HttpRequest.BodyPublishers.ofString(prepared.jsonBody(), StandardCharsets.UTF_8));
        prepared.headers().forEach(reqBuilder::header);

        try {
            HttpResponse<String> response = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                return AlertSendResult.fail(status, truncate("HTTP " + status + ": " + response.body()));
            }
            String platformError = inspectPlatformError(channelType, response.body());
            if (platformError != null) {
                return AlertSendResult.fail(status, truncate(platformError));
            }
            return AlertSendResult.ok(status);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return AlertSendResult.fail(null, "告警发送被中断");
        } catch (IOException | RuntimeException ex) {
            return AlertSendResult.fail(null, truncate("请求失败: " + ex.getMessage()));
        }
    }

    @Nullable
    String inspectPlatformError(AlertChannelType channelType, @Nullable String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }
        if (channelType == AlertChannelType.WEBHOOK) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            if (!root.isObject()) {
                return null;
            }
            if (channelType == AlertChannelType.FEISHU) {
                if (root.has("code") && root.path("code").asInt(0) != 0) {
                    return "飞书返回错误(" + root.path("code").asInt() + "): " + root.path("msg").asText("");
                }
                if (root.has("StatusCode") && root.path("StatusCode").asInt(0) != 0) {
                    return "飞书返回错误(" + root.path("StatusCode").asInt() + "): " + root.path("StatusMessage").asText("");
                }
            } else if (channelType == AlertChannelType.WECOM || channelType == AlertChannelType.DINGTALK) {
                if (root.has("errcode") && root.path("errcode").asInt(0) != 0) {
                    String platform = channelType == AlertChannelType.WECOM ? "企业微信" : "钉钉";
                    return platform + "返回错误(" + root.path("errcode").asInt() + "): " + root.path("errmsg").asText("");
                }
            }
        } catch (IOException ignored) {
            // 非 JSON 响应且 HTTP 2xx 视为发送成功
        }
        return null;
    }

    private static String truncate(@Nullable String text) {
        if (text == null) {
            return null;
        }
        String cleaned = text.replace('\r', ' ').replace('\n', ' ').trim();
        return cleaned.length() > 480 ? cleaned.substring(0, 480) : cleaned;
    }
}
