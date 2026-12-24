package com.wbdata.alert.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.alert.config.AlertProperties;
import com.wbdata.alert.dto.AlertChannelRequest;
import com.wbdata.alert.dto.AlertChannelResponse;
import com.wbdata.alert.dto.AlertChannelTestResponse;
import com.wbdata.alert.entity.WbAlertChannel;
import com.wbdata.alert.entity.WbAlertDeliveryLog;
import com.wbdata.alert.entity.WbAlertRule;
import com.wbdata.alert.enums.AlertChannelType;
import com.wbdata.alert.mapper.WbAlertChannelMapper;
import com.wbdata.alert.mapper.WbAlertDeliveryLogMapper;
import com.wbdata.alert.mapper.WbAlertRuleMapper;
import com.wbdata.alert.sender.AlertPayloadFormatter;
import com.wbdata.alert.sender.AlertSendResult;
import com.wbdata.alert.sender.AlertWebhookSender;
import com.wbdata.common.crypto.SecretCryptoService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AlertChannelServiceTest {

    @Mock
    private WbAlertChannelMapper channelMapper;
    @Mock
    private WbAlertRuleMapper ruleMapper;
    @Mock
    private WbAlertDeliveryLogMapper deliveryLogMapper;
    @Mock
    private AlertWebhookSender webhookSender;

    private SecretCryptoService cryptoService;
    private AlertChannelService service;

    @BeforeEach
    void setUp() {
        cryptoService = new SecretCryptoService("unit-test-secret-key-32-bytes-minimum", null);
        AlertJsonCodec jsonCodec = new AlertJsonCodec(new ObjectMapper());
        service = new AlertChannelService(
                channelMapper,
                ruleMapper,
                deliveryLogMapper,
                cryptoService,
                new AlertProperties(),
                webhookSender,
                jsonCodec
        );
    }

    @Test
    void createChannelEncryptsCredentialsAndMasksEndpointInResponse() {
        when(channelMapper.exists(any())).thenReturn(false);
        doAnswer(inv -> {
            WbAlertChannel entity = inv.getArgument(0);
            entity.setId(11L);
            return 1;
        }).when(channelMapper).insert(any(WbAlertChannel.class));

        AlertChannelResponse response = service.createChannel(1L, 100L, new AlertChannelRequest(
                "数仓值班飞书群",
                "FEISHU",
                "https://open.feishu.cn/open-apis/bot/v2/hook/1234567890abcd",
                "my-feishu-sign-secret",
                false,
                true
        ));

        ArgumentCaptor<WbAlertChannel> captor = ArgumentCaptor.forClass(WbAlertChannel.class);
        verify(channelMapper).insert(captor.capture());
        WbAlertChannel saved = captor.getValue();
        assertThat(cryptoService.isEncrypted(saved.getEndpointUrlEnc())).isTrue();
        assertThat(cryptoService.isEncrypted(saved.getSecretEnc())).isTrue();
        assertThat(response.endpointUrlMasked()).isEqualTo("https://open.feishu.cn/open-apis/bot/v2/hook/****abcd");
        assertThat(response.hasSecret()).isTrue();
    }

    @Test
    void deleteChannelBlockedWhenReferencedByRule() {
        WbAlertChannel existing = new WbAlertChannel();
        existing.setId(5L);
        existing.setGroupId(1L);
        existing.setName("核心群");
        when(channelMapper.selectOne(any())).thenReturn(existing);

        WbAlertRule rule = new WbAlertRule();
        rule.setId(20L);
        rule.setGroupId(1L);
        rule.setName("核心任务失败告警");
        rule.setChannelIdsJson("[5, 6]");
        when(ruleMapper.selectList(any())).thenReturn(List.of(rule));

        assertThatThrownBy(() -> service.deleteChannel(1L, 100L, 5L))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("核心任务失败告警");
    }

    @Test
    void testChannelSendsAndRecordsTestDeliveryLog() {
        WbAlertChannel existing = new WbAlertChannel();
        existing.setId(7L);
        existing.setGroupId(1L);
        existing.setName("值班群");
        existing.setChannelType("WECOM");
        existing.setEndpointUrlEnc(cryptoService.encrypt("https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=abcdef1234"));
        existing.setEnabled(true);
        when(channelMapper.selectOne(any())).thenReturn(existing);

        AlertPayloadFormatter.PreparedRequest prepared = new AlertPayloadFormatter.PreparedRequest(
                "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=abcdef1234",
                "{}",
                Map.of(),
                "测试摘要"
        );
        when(webhookSender.prepare(any(), any(), any(), any())).thenReturn(prepared);
        when(webhookSender.send(AlertChannelType.WECOM, prepared)).thenReturn(AlertSendResult.ok(200));
        doAnswer(inv -> {
            WbAlertDeliveryLog log = inv.getArgument(0);
            log.setId(99L);
            return 1;
        }).when(deliveryLogMapper).insert(any(WbAlertDeliveryLog.class));

        AlertChannelTestResponse result = service.testChannel(1L, 100L, "核心数仓", 7L);
        assertThat(result.success()).isTrue();
        assertThat(result.httpStatus()).isEqualTo(200);
        assertThat(result.deliveryLogId()).isEqualTo(99L);
    }
}
