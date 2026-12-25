package com.wbdata.alert.sender;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.alert.config.AlertProperties;
import com.wbdata.alert.enums.AlertChannelType;
import com.wbdata.alert.enums.AlertEventType;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class AlertPayloadFormatterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AlertPayloadFormatter formatter = new AlertPayloadFormatter(objectMapper);

    private AlertMessage sampleMessage(AlertEventType eventType) {
        return new AlertMessage(
                eventType,
                "【WB Data 告警】任务执行失败 · ods_orders",
                "失败节点：load_orders",
                "核心数仓",
                "main",
                "ods_orders",
                "_flows/ods/ods_orders/flow.yaml",
                "ods-orders",
                "exec-1001",
                "张三",
                true,
                "https://data.example.com/operations/executions/exec-1001",
                "失败节点：load_orders",
                12L,
                Instant.parse("2026-12-24T10:00:00Z")
        );
    }

    @Test
    void formatsFeishuInteractiveCardWithSignature() throws Exception {
        AlertPayloadFormatter.PreparedRequest prepared = formatter.format(
                AlertChannelType.FEISHU,
                "https://open.feishu.cn/open-apis/bot/v2/hook/abc",
                "feishu-secret",
                sampleMessage(AlertEventType.FAILED),
                Instant.ofEpochSecond(1700000000L)
        );
        JsonNode root = objectMapper.readTree(prepared.jsonBody());
        assertThat(root.path("msg_type").asText()).isEqualTo("interactive");
        assertThat(root.path("timestamp").asText()).isEqualTo("1700000000");
        assertThat(root.path("sign").asText()).isNotBlank();
        assertThat(root.path("card").path("header").path("template").asText()).isEqualTo("red");
    }

    @Test
    void formatsDingTalkWithSignedQueryParams() throws Exception {
        AlertPayloadFormatter.PreparedRequest prepared = formatter.format(
                AlertChannelType.DINGTALK,
                "https://oapi.dingtalk.com/robot/send?access_token=xyz",
                "SEC123456",
                sampleMessage(AlertEventType.TIMEOUT),
                Instant.ofEpochMilli(1700000000123L)
        );
        assertThat(prepared.url()).contains("&timestamp=1700000000123&sign=");
        JsonNode root = objectMapper.readTree(prepared.jsonBody());
        assertThat(root.path("msgtype").asText()).isEqualTo("markdown");
        assertThat(root.path("markdown").path("text").asText()).contains("ods_orders");
    }

    @Test
    void formatsGenericWebhookWithBearerAndHmacHeader() throws Exception {
        AlertPayloadFormatter.PreparedRequest prepared = formatter.format(
                AlertChannelType.WEBHOOK,
                "https://hooks.example.com/wb-alert",
                "my-webhook-token",
                sampleMessage(AlertEventType.RECOVERY),
                Instant.parse("2026-12-24T10:00:00Z")
        );
        assertThat(prepared.headers()).containsEntry("Authorization", "Bearer my-webhook-token");
        assertThat(prepared.headers().get("X-WB-Data-Signature")).startsWith("sha256=");
        JsonNode root = objectMapper.readTree(prepared.jsonBody());
        assertThat(root.path("eventType").asText()).isEqualTo("RECOVERY");
        assertThat(root.path("detailUrl").asText()).endsWith("/operations/executions/exec-1001");
    }

    @Test
    void detectsPlatformErrorsEvenOnHttp200() {
        AlertWebhookSender sender = new AlertWebhookSender(new AlertProperties(), formatter, objectMapper);
        assertThat(sender.inspectPlatformError(AlertChannelType.FEISHU, "{\"code\":19021,\"msg\":\"sign match fail\"}"))
                .contains("飞书返回错误(19021)");
        assertThat(sender.inspectPlatformError(AlertChannelType.WECOM, "{\"errcode\":93000,\"errmsg\":\"invalid webhook\"}"))
                .contains("企业微信返回错误(93000)");
        assertThat(sender.inspectPlatformError(AlertChannelType.DINGTALK, "{\"errcode\":310000,\"errmsg\":\"sign not match\"}"))
                .contains("钉钉返回错误(310000)");
        assertThat(sender.inspectPlatformError(AlertChannelType.FEISHU, "{\"code\":0,\"msg\":\"ok\"}")).isNull();
        assertThat(sender.inspectPlatformError(AlertChannelType.WEBHOOK, "{\"code\":1}")).isNull();
    }

    @Test
    void usesContextAwareLinkLabelsForSlaAndGitSyncEvents() throws Exception {
        AlertPayloadFormatter.PreparedRequest slaReq = formatter.format(
                AlertChannelType.WECOM,
                "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=abc",
                null,
                sampleMessage(AlertEventType.SLA_BREACH),
                Instant.parse("2026-12-26T00:40:00Z")
        );
        assertThat(slaReq.jsonBody()).contains("查看运维中心任务记录");

        AlertPayloadFormatter.PreparedRequest gitReq = formatter.format(
                AlertChannelType.WECOM,
                "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=abc",
                null,
                sampleMessage(AlertEventType.GIT_SYNC_FAILED),
                Instant.parse("2026-12-26T00:40:00Z")
        );
        assertThat(gitReq.jsonBody()).contains("打开项目组调度同步");
    }
}
