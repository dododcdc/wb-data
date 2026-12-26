package com.wbdata.alert.sender;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.alert.enums.AlertChannelType;
import com.wbdata.alert.enums.AlertEventType;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class AlertPayloadFormatter {

    private static final DateTimeFormatter DISPLAY_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z")
            .withZone(ZoneId.systemDefault());

    private final ObjectMapper objectMapper;

    public AlertPayloadFormatter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record PreparedRequest(
            String url,
            String jsonBody,
            Map<String, String> headers,
            String payloadSummary
    ) {
    }

    private record MessageField(String label, String value, boolean code) {
    }

    public PreparedRequest format(AlertChannelType channelType,
                                  String endpointUrl,
                                  @Nullable String secret,
                                  AlertMessage message,
                                  Instant now) {
        Instant effectiveNow = now == null ? Instant.now() : now;
        String summary = buildPlainSummary(message);
        return switch (channelType) {
            case FEISHU -> formatFeishu(endpointUrl, secret, message, effectiveNow, summary);
            case WECOM -> formatWeCom(endpointUrl, message, summary);
            case DINGTALK -> formatDingTalk(endpointUrl, secret, message, effectiveNow, summary);
            case WEBHOOK -> formatGenericWebhook(endpointUrl, secret, message, summary);
        };
    }

    public String buildPlainSummary(AlertMessage message) {
        StringBuilder sb = new StringBuilder(message.title());
        for (MessageField field : collectDisplayFields(message)) {
            sb.append('\n').append(field.label()).append("：").append(field.value());
        }
        if (message.detailUrl() != null && !message.detailUrl().isBlank()) {
            sb.append("\n查看详情：").append(message.detailUrl());
        }
        return sb.toString();
    }

    private String buildMarkdownBody(AlertMessage message) {
        StringBuilder sb = new StringBuilder();
        for (MessageField field : collectDisplayFields(message)) {
            sb.append("- **").append(field.label()).append("**：");
            if (field.code()) {
                sb.append('`').append(field.value()).append('`');
            } else {
                sb.append(field.value());
            }
            sb.append('\n');
        }
        if (message.detailUrl() != null && !message.detailUrl().isBlank()) {
            String linkLabel = switch (message.eventType()) {
                case GIT_SYNC_FAILED -> "打开项目组调度同步";
                case SLA_BREACH -> "查看运维中心任务记录";
                default -> "打开运维实例详情";
            };
            sb.append("\n[").append(linkLabel).append("](").append(message.detailUrl()).append(')');
        }
        return sb.toString().trim();
    }

    private List<MessageField> collectDisplayFields(AlertMessage message) {
        List<MessageField> fields = new ArrayList<>();
        addIfPresent(fields, "项目组", message.groupName(), false);
        addIfPresent(fields, "任务", message.flowName(), false);
        addIfPresent(fields, "分支", message.branch(), false);
        if (message.mentionOwner()) {
            addIfPresent(fields, "负责人", message.ownerName(), false);
        }
        fields.add(new MessageField("事件", eventLabel(message.eventType()), false));
        if (message.elapsedMinutes() != null) {
            fields.add(new MessageField("已运行耗时", message.elapsedMinutes() + " 分钟", false));
        }
        addIfPresent(fields, "详情说明", message.reason(), false);
        addIfPresent(fields, "执行实例", message.executionId(), true);
        if (message.triggeredAt() != null) {
            fields.add(new MessageField("触发时间", DISPLAY_TIME.format(message.triggeredAt()), false));
        }
        return fields;
    }

    private static void addIfPresent(List<MessageField> fields, String label, @Nullable String value, boolean code) {
        if (value != null && !value.isBlank()) {
            fields.add(new MessageField(label, value, code));
        }
    }

    private PreparedRequest formatFeishu(String endpointUrl,
                                         @Nullable String secret,
                                         AlertMessage message,
                                         Instant now,
                                         String summary) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (secret != null && !secret.isBlank()) {
            String timestamp = String.valueOf(now.getEpochSecond());
            body.put("timestamp", timestamp);
            body.put("sign", computeFeishuSign(timestamp, secret));
        }

        String headerTemplate = switch (message.eventType()) {
            case RECOVERY -> "green";
            case TIMEOUT, GATE_FAILED, SLA_BREACH, QUALITY_WARN -> "orange";
            case TEST -> "blue";
            default -> "red";
        };

        Map<String, Object> card = new LinkedHashMap<>();
        card.put("header", Map.of(
                "template", headerTemplate,
                "title", Map.of("tag", "plain_text", "content", message.title())
        ));
        card.put("elements", List.of(
                Map.of(
                        "tag", "markdown",
                        "content", buildMarkdownBody(message)
                )
        ));

        body.put("msg_type", "interactive");
        body.put("card", card);
        return new PreparedRequest(endpointUrl, toJson(body), Map.of(), summary);
    }

    private PreparedRequest formatWeCom(String endpointUrl,
                                        AlertMessage message,
                                        String summary) {
        Map<String, Object> body = Map.of(
                "msgtype", "markdown",
                "markdown", Map.of(
                        "content", "### " + message.title() + "\n" + buildMarkdownBody(message)
                )
        );
        return new PreparedRequest(endpointUrl, toJson(body), Map.of(), summary);
    }

    private PreparedRequest formatDingTalk(String endpointUrl,
                                           @Nullable String secret,
                                           AlertMessage message,
                                           Instant now,
                                           String summary) {
        String targetUrl = endpointUrl;
        if (secret != null && !secret.isBlank()) {
            long timestampMs = now.toEpochMilli();
            String sign = computeDingTalkSign(timestampMs, secret);
            String sep = endpointUrl.contains("?") ? "&" : "?";
            targetUrl = endpointUrl + sep + "timestamp=" + timestampMs + "&sign=" + sign;
        }
        Map<String, Object> body = Map.of(
                "msgtype", "markdown",
                "markdown", Map.of(
                        "title", message.title(),
                        "text", "### " + message.title() + "\n\n" + buildMarkdownBody(message)
                )
        );
        return new PreparedRequest(targetUrl, toJson(body), Map.of(), summary);
    }

    private PreparedRequest formatGenericWebhook(String endpointUrl,
                                                 @Nullable String secret,
                                                 AlertMessage message,
                                                 String summary) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventType", message.eventType().name());
        body.put("title", message.title());
        body.put("summary", message.summary());
        body.put("groupName", message.groupName());
        body.put("branch", message.branch());
        body.put("flowName", message.flowName());
        body.put("flowPath", message.flowPath());
        body.put("flowId", message.flowId());
        body.put("executionId", message.executionId());
        body.put("ownerName", message.mentionOwner() ? message.ownerName() : null);
        body.put("reason", message.reason());
        body.put("elapsedMinutes", message.elapsedMinutes());
        body.put("detailUrl", message.detailUrl());
        body.put("triggeredAt", message.triggeredAt() == null ? null : message.triggeredAt().toString());
        String jsonBody = toJson(body);

        Map<String, String> headers = new LinkedHashMap<>();
        if (secret != null && !secret.isBlank()) {
            headers.put("Authorization", "Bearer " + secret);
            headers.put("X-WB-Data-Signature", "sha256=" + computeHmacSha256Hex(secret, jsonBody));
        }
        return new PreparedRequest(endpointUrl, jsonBody, headers, summary);
    }

    public static String eventLabel(AlertEventType eventType) {
        if (eventType == null) {
            return "未知事件";
        }
        return switch (eventType) {
            case FAILED -> "任务执行失败";
            case GATE_FAILED -> "上游门禁阻断失败";
            case TIMEOUT -> "任务运行超时";
            case SLA_BREACH -> "SLA 截止时间未完成";
            case QUALITY_WARN -> "数据质量校验告警";
            case GIT_SYNC_FAILED -> "Git 同步调度失败";
            case RECOVERY -> "任务恢复成功";
            case KILLED -> "执行被中止";
            case TEST -> "测试通知";
        };
    }

    static String computeFeishuSign(String timestampSeconds, String secret) {
        String stringToSign = timestampSeconds + "\n" + secret;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(stringToSign.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] signData = mac.doFinal(new byte[0]);
            return Base64.getEncoder().encodeToString(signData);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("计算飞书签名失败", ex);
        }
    }

    static String computeDingTalkSign(long timestampMs, String secret) {
        String stringToSign = timestampMs + "\n" + secret;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] signData = mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8));
            String base64 = Base64.getEncoder().encodeToString(signData);
            return URLEncoder.encode(base64, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("计算钉钉签名失败", ex);
        }
    }

    static String computeHmacSha256Hex(String secret, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] signData = mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(signData);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("计算 Webhook HMAC 签名失败", ex);
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化告警消息失败", ex);
        }
    }
}
