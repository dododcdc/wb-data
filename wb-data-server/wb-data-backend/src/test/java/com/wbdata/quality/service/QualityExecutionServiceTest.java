package com.wbdata.quality.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.alert.config.AlertProperties;
import com.wbdata.alert.entity.WbAlertChannel;
import com.wbdata.alert.entity.WbAlertDeliveryLog;
import com.wbdata.alert.enums.AlertChannelType;
import com.wbdata.alert.mapper.WbAlertDeliveryLogMapper;
import com.wbdata.alert.sender.AlertPayloadFormatter;
import com.wbdata.alert.sender.AlertSendResult;
import com.wbdata.alert.sender.AlertWebhookSender;
import com.wbdata.alert.service.AlertChannelService;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.plugin.DataSourceConnectionInfoFactory;
import com.wbdata.datasource.plugin.DataSourcePluginRegistry;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.group.entity.WbProjectGroup;
import com.wbdata.group.mapper.WbProjectGroupMapper;
import com.wbdata.offline.transfer.config.TransferInternalProperties;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.DataSourceConnectionInfo;
import com.wbdata.plugin.api.DataSourcePlugin;
import com.wbdata.plugin.api.QueryRequest;
import com.wbdata.plugin.api.QueryResult;
import com.wbdata.quality.dto.QualityExecuteRequest;
import com.wbdata.quality.dto.QualityNodeConfig;
import com.wbdata.quality.dto.QualityRuleConfig;
import com.wbdata.quality.dto.QualityTestRunRequest;
import com.wbdata.quality.entity.WbQualityCheckLog;
import com.wbdata.quality.mapper.WbQualityCheckLogMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class QualityExecutionServiceTest {

    @Mock
    private DataSourceService dataSourceService;
    @Mock
    private DataSourcePluginRegistry pluginRegistry;
    @Mock
    private DataSourceConnectionInfoFactory connectionInfoFactory;
    @Mock
    private WbQualityCheckLogMapper checkLogMapper;
    @Mock
    private AlertChannelService alertChannelService;
    @Mock
    private AlertWebhookSender alertWebhookSender;
    @Mock
    private WbAlertDeliveryLogMapper alertDeliveryLogMapper;
    @Mock
    private WbProjectGroupMapper projectGroupMapper;
    @Mock
    private DataSourcePlugin plugin;

    private QualityExecutionService service;

    @BeforeEach
    void setUp() {
        TransferInternalProperties internalProps = new TransferInternalProperties();
        internalProps.setInternalToken("secret-token");
        AlertProperties alertProps = new AlertProperties();
        alertProps.setPublicBaseUrl("https://wb.example.com");

        service = new QualityExecutionService(
                dataSourceService,
                pluginRegistry,
                connectionInfoFactory,
                internalProps,
                checkLogMapper,
                alertChannelService,
                alertWebhookSender,
                alertDeliveryLogMapper,
                alertProps,
                projectGroupMapper,
                new ObjectMapper()
        );
    }

    @Test
    void executesWeakRuleFailureSendsAlertAndAllowsDownstreamToContinue() {
        DataSource ds = new DataSource();
        ds.setId(12L);
        ds.setGroupId(4L);
        ds.setName("prod-mysql");
        ds.setType("MYSQL");
        when(dataSourceService.getById(12L)).thenReturn(ds);
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        when(connectionInfoFactory.pooled(ds, "dwd_db")).thenReturn(null);

        ColumnMetadata metricCol = new ColumnMetadata("metric_val", "BIGINT", 20, false, "", false);
        QueryResult zeroResult = new QueryResult(List.of(metricCol), List.of(Map.of("metric_val", 0)), 5L, "", false, 2);
        when(plugin.executeQuery(any(QueryRequest.class))).thenReturn(zeroResult);

        WbAlertChannel ch = new WbAlertChannel();
        ch.setId(99L);
        ch.setGroupId(4L);
        ch.setName("数仓告警群");
        ch.setChannelType("FEISHU");
        ch.setEnabled(true);
        when(alertChannelService.findChannelMapByGroup(4L)).thenReturn(Map.of(99L, ch));
        when(alertChannelService.decryptChannel(ch)).thenReturn(
                new AlertChannelService.DecryptedChannel(99L, "数仓告警群", AlertChannelType.FEISHU, "https://open.feishu.cn/hook", null, true));
        when(alertWebhookSender.prepare(eq(AlertChannelType.FEISHU), any(), any(), any()))
                .thenReturn(new AlertPayloadFormatter.PreparedRequest("https://open.feishu.cn/hook", "{}", Map.of(), "summary"));
        when(alertWebhookSender.send(eq(AlertChannelType.FEISHU), any())).thenReturn(AlertSendResult.ok(200));
        WbProjectGroup grp = new WbProjectGroup();
        grp.setId(4L);
        grp.setName("CRM");
        when(projectGroupMapper.selectById(4L)).thenReturn(grp);

        QualityNodeConfig cfg = new QualityNodeConfig(
                1, "dwd_db", "dwd_orders", "dt = '${bizdate}'", 60, List.of(99L),
                List.of(new QualityRuleConfig("r1", "行数非空", "ROW_COUNT", List.of(), null, "GT", BigDecimal.ZERO, null, null, "WARN", true))
        );
        QualityExecutionService.InternalExecutionOutcome outcome = service.executeFromKestra(
                "secret-token",
                new QualityExecuteRequest(4L, "dwd_orders_d", "exec-1", "dq_check", 12L, cfg, Map.of("bizdate", "2026-12-26"))
        );

        assertThat(outcome.blocked()).isFalse();
        assertThat(outcome.summary().overallStatus()).isEqualTo(WbQualityCheckLog.STATUS_WARNED);
        assertThat(outcome.summary().warnedRules()).isEqualTo(1);
        assertThat(outcome.summary().alertSent()).isTrue();
        verify(checkLogMapper).insert(any(WbQualityCheckLog.class));
        verify(alertDeliveryLogMapper).insert(any(WbAlertDeliveryLog.class));
    }

    @Test
    void blocksExecutionWhenStrongRuleFails() {
        DataSource ds = new DataSource();
        ds.setId(12L);
        ds.setGroupId(4L);
        ds.setName("prod-mysql");
        ds.setType("MYSQL");
        when(dataSourceService.getById(12L)).thenReturn(ds);
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        when(connectionInfoFactory.pooled(ds, "dwd_db")).thenReturn(null);

        ColumnMetadata metricCol = new ColumnMetadata("metric_val", "BIGINT", 20, false, "", false);
        QueryResult dupResult = new QueryResult(List.of(metricCol), List.of(Map.of("metric_val", 5)), 5L, "", false, 2);
        when(plugin.executeQuery(any(QueryRequest.class))).thenReturn(dupResult);

        QualityNodeConfig cfg = new QualityNodeConfig(
                1, "dwd_db", "dwd_orders", null, 60, List.of(),
                List.of(new QualityRuleConfig("r1", "主键唯一", "UNIQUE_CHECK", List.of("order_id"), null, "EQ", BigDecimal.ZERO, null, null, "BLOCK", true))
        );
        QualityExecutionService.InternalExecutionOutcome outcome = service.executeFromKestra(
                "secret-token",
                new QualityExecuteRequest(4L, "dwd_orders_d", "exec-2", "dq_check", 12L, cfg, Map.of())
        );

        assertThat(outcome.blocked()).isTrue();
        assertThat(outcome.summary().overallStatus()).isEqualTo(WbQualityCheckLog.STATUS_BLOCKED);
        assertThat(outcome.summary().blockedRules()).isEqualTo(1);
        assertThat(outcome.logOutput()).contains("主键唯一").contains("BLOCKED");
    }

    @Test
    void decodesBase64ConfigSetsReadOnlyRejectsBadTokenAndCrossGroupDataSource() throws Exception {
        // Invalid token -> 401
        assertThatThrownBy(() -> service.executeFromKestra(
                "wrong-token",
                new QualityExecuteRequest(4L, "f", "e", "t", 12L, null, "e30=", Map.of())
        )).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Internal token");

        // Cross-group datasource -> 404
        DataSource otherGroupDs = new DataSource();
        otherGroupDs.setId(99L);
        otherGroupDs.setGroupId(77L);
        otherGroupDs.setType("MYSQL");
        when(dataSourceService.getById(99L)).thenReturn(otherGroupDs);
        assertThatThrownBy(() -> service.testRun(4L, new QualityTestRunRequest(
                99L,
                new QualityNodeConfig(1, "db", "t", null, 60, List.of(),
                        List.of(new QualityRuleConfig("r1", "ok", "ROW_COUNT", List.of(), null, "GT", BigDecimal.ZERO, null, null, "BLOCK", true))),
                Map.of()
        ))).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("不属于当前项目组");

        // Valid configBase64 passes readOnly=true to plugin and does not persist on testRun
        DataSource ds = new DataSource();
        ds.setId(12L);
        ds.setGroupId(4L);
        ds.setName("prod-mysql");
        ds.setType("MYSQL");
        when(dataSourceService.getById(12L)).thenReturn(ds);
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        when(connectionInfoFactory.pooled(ds, "dwd_db")).thenReturn(null);
        ColumnMetadata metricCol = new ColumnMetadata("metric_val", "BIGINT", 20, false, "", false);
        when(plugin.executeQuery(any(QueryRequest.class)))
                .thenReturn(new QueryResult(List.of(metricCol), List.of(Map.of("metric_val", 10)), 3L, "", false, 2));

        QualityNodeConfig cfg = new QualityNodeConfig(1, "dwd_db", "dwd_orders", null, 60, List.of(),
                List.of(new QualityRuleConfig("r1", "行数非空", "ROW_COUNT", List.of(), null, "GT", BigDecimal.ZERO, null, null, "BLOCK", true)));
        String b64 = Base64.getEncoder().encodeToString(new ObjectMapper().writeValueAsBytes(cfg));

        var testRes = service.testRun(4L, new QualityTestRunRequest(12L, cfg, Map.of()));
        assertThat(testRes.overallStatus()).isEqualTo(WbQualityCheckLog.STATUS_PASSED);
        verify(checkLogMapper, never()).insert(any(WbQualityCheckLog.class));

        ArgumentCaptor<QueryRequest> qrCaptor = ArgumentCaptor.forClass(QueryRequest.class);
        verify(plugin).executeQuery(qrCaptor.capture());
        assertThat(qrCaptor.getValue().readOnly()).isTrue();
        assertThat(qrCaptor.getValue().rowLimit()).isEqualTo(2);

        var kestraRes = service.executeFromKestra(
                "secret-token",
                new QualityExecuteRequest(4L, "dwd_orders_d", "exec-b64", "dq_check", 12L, null, b64, Map.of())
        );
        assertThat(kestraRes.blocked()).isFalse();
        assertThat(kestraRes.summary().overallStatus()).isEqualTo(WbQualityCheckLog.STATUS_PASSED);
    }

    @Test
    void debugNamespaceSkipsWebhookAlertsAndFormalQualityLogPersistence() {
        DataSource ds = new DataSource();
        ds.setId(12L);
        ds.setGroupId(4L);
        ds.setName("prod-mysql");
        ds.setType("MYSQL");
        when(dataSourceService.getById(12L)).thenReturn(ds);
        when(pluginRegistry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));
        when(connectionInfoFactory.pooled(ds, "dwd_db")).thenReturn(null);

        ColumnMetadata metricCol = new ColumnMetadata("metric_val", "BIGINT", 20, false, "", false);
        when(plugin.executeQuery(any(QueryRequest.class)))
                .thenReturn(new QueryResult(List.of(metricCol), List.of(Map.of("metric_val", 0)), 4L, "", false, 2));

        QualityNodeConfig cfg = new QualityNodeConfig(
                1, "dwd_db", "dwd_orders", null, 60, List.of(99L),
                List.of(new QualityRuleConfig("r1", "行数非空", "ROW_COUNT", List.of(), null, "GT", BigDecimal.ZERO, null, null, "WARN", true))
        );
        var outcome = service.executeFromKestra(
                "secret-token",
                new QualityExecuteRequest(4L, "wb-debug-g4-bmain-f123-u1", "dwd_orders_d", "exec-dbg", "dq_check", 12L, cfg, null, Map.of())
        );

        assertThat(outcome.blocked()).isFalse();
        assertThat(outcome.summary().overallStatus()).isEqualTo(WbQualityCheckLog.STATUS_WARNED);
        assertThat(outcome.summary().alertSent()).isFalse();
        assertThat(outcome.logOutput()).contains("画布调试执行");
        verify(checkLogMapper, never()).insert(any(WbQualityCheckLog.class));
        verify(alertDeliveryLogMapper, never()).insert(any(WbAlertDeliveryLog.class));
    }
}
