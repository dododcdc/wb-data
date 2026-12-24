package com.wbdata.alert.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wbdata.alert.config.AlertProperties;
import com.wbdata.alert.dto.AlertDeliveryLogPageResponse;
import com.wbdata.alert.entity.WbAlertDeliveryLog;
import com.wbdata.alert.enums.AlertChannelType;
import com.wbdata.alert.enums.AlertDeliveryStatus;
import com.wbdata.alert.mapper.WbAlertDeliveryLogMapper;
import com.wbdata.alert.sender.AlertPayloadFormatter;
import com.wbdata.alert.sender.AlertSendResult;
import com.wbdata.alert.sender.AlertWebhookSender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AlertDeliveryServiceTest {

    @Mock
    private WbAlertDeliveryLogMapper deliveryLogMapper;
    @Mock
    private AlertWebhookSender webhookSender;

    private AlertDeliveryService deliveryService;

    @BeforeEach
    void setUp() {
        AlertProperties props = new AlertProperties();
        props.setMaxRetries(2);
        deliveryService = new AlertDeliveryService(deliveryLogMapper, webhookSender, props);
    }

    @AfterEach
    void tearDown() {
        deliveryService.shutdown();
    }

    @Test
    void retriesTransientFailureAndPersistsSuccess() {
        WbAlertDeliveryLog entry = new WbAlertDeliveryLog();
        entry.setId(1L);
        entry.setStatus(AlertDeliveryStatus.PENDING.name());

        AlertChannelService.DecryptedChannel channel = new AlertChannelService.DecryptedChannel(
                10L, "飞书群", AlertChannelType.FEISHU, "https://example.com/hook", null, true);
        AlertPayloadFormatter.PreparedRequest prepared = new AlertPayloadFormatter.PreparedRequest(
                "https://example.com/hook", "{}", Map.of(), "summary");

        when(webhookSender.send(AlertChannelType.FEISHU, prepared))
                .thenReturn(AlertSendResult.fail(502, "Bad Gateway"))
                .thenReturn(AlertSendResult.ok(200));

        deliveryService.deliverWithRetry(entry, channel, prepared);

        verify(webhookSender, times(2)).send(AlertChannelType.FEISHU, prepared);
        verify(deliveryLogMapper).updateById(entry);
        assertThat(entry.getStatus()).isEqualTo(AlertDeliveryStatus.SUCCESS.name());
        assertThat(entry.getRetryCount()).isEqualTo(1);
        assertThat(entry.getHttpStatus()).isEqualTo(200);
        assertThat(entry.getErrorMessage()).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void listsDeliveriesWithPagination() {
        WbAlertDeliveryLog logItem = new WbAlertDeliveryLog();
        logItem.setId(2L);
        logItem.setGroupId(1L);
        logItem.setRuleId(5L);
        logItem.setRuleNameSnapshot("核心告警");
        logItem.setEventType("FAILED");
        logItem.setStatus("SUCCESS");
        logItem.setTriggeredAt(LocalDateTime.now());

        Page<WbAlertDeliveryLog> mockPage = new Page<>(1, 20);
        mockPage.setRecords(List.of(logItem));
        mockPage.setTotal(1L);
        when(deliveryLogMapper.selectPage(any(Page.class), any())).thenReturn(mockPage);

        AlertDeliveryLogPageResponse page = deliveryService.listDeliveries(
                1L, "FAILED", "SUCCESS", 5L, "核心", null, null, 1, 20);

        assertThat(page.total()).isEqualTo(1L);
        assertThat(page.records()).hasSize(1);
        assertThat(page.records().getFirst().ruleName()).isEqualTo("核心告警");
    }
}
