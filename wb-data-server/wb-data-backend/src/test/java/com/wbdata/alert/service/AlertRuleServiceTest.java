package com.wbdata.alert.service;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.alert.dto.AlertFlowCandidateResponse;
import com.wbdata.alert.dto.AlertRuleRequest;
import com.wbdata.alert.dto.AlertRuleResponse;
import com.wbdata.alert.entity.WbAlertChannel;
import com.wbdata.alert.entity.WbAlertRule;
import com.wbdata.alert.mapper.WbAlertRuleMapper;
import com.wbdata.group.dto.GroupOwnerInfo;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AlertRuleServiceTest {

    @Mock
    private WbAlertRuleMapper ruleMapper;
    @Mock
    private AlertChannelService channelService;
    @Mock
    private WbOfflineFlowIndexMapper flowIndexMapper;
    @Mock
    private GroupOwnerService groupOwnerService;

    private AlertRuleService ruleService;

    @BeforeEach
    void setUp() {
        ruleService = new AlertRuleService(
                ruleMapper,
                channelService,
                new AlertJsonCodec(new ObjectMapper()),
                flowIndexMapper,
                groupOwnerService
        );
    }

    @Test
    void nullableEditableFieldsDeclareFieldStrategyAlwaysForMyBatisPlusUpdates() throws Exception {
        assertThat(WbAlertChannel.class.getDeclaredField("secretEnc").getAnnotation(TableField.class).updateStrategy())
                .isEqualTo(FieldStrategy.ALWAYS);
        assertThat(WbAlertRule.class.getDeclaredField("branch").getAnnotation(TableField.class).updateStrategy())
                .isEqualTo(FieldStrategy.ALWAYS);
        assertThat(WbAlertRule.class.getDeclaredField("timeoutMinutes").getAnnotation(TableField.class).updateStrategy())
                .isEqualTo(FieldStrategy.ALWAYS);
    }

    @Test
    void rejectsInvalidScopeTimeoutRecoveryAndCrossGroupChannel() {
        when(ruleMapper.exists(any())).thenReturn(false);

        assertThatThrownBy(() -> ruleService.createRule(1L, 10L, new AlertRuleRequest(
                "r1", true, "SELECTED_FLOWS", "main", List.of(),
                true, false, false, null, false, false, List.of(1L), true
        ))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("至少选择一个任务");

        assertThatThrownBy(() -> ruleService.createRule(1L, 10L, new AlertRuleRequest(
                "r2", true, "ALL_FLOWS", "main", List.of(),
                false, false, true, 0, false, false, List.of(1L), true
        ))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("运行超时阈值");

        assertThatThrownBy(() -> ruleService.createRule(1L, 10L, new AlertRuleRequest(
                "r3", true, "ALL_FLOWS", "main", List.of(),
                false, false, false, null, true, true, List.of(1L), true
        ))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("恢复通知");

        WbAlertChannel ownChannel = new WbAlertChannel();
        ownChannel.setId(1L);
        ownChannel.setGroupId(1L);
        when(channelService.findChannelMapByGroup(1L)).thenReturn(Map.of(1L, ownChannel));

        assertThatThrownBy(() -> ruleService.createRule(1L, 10L, new AlertRuleRequest(
                "r4", true, "ALL_FLOWS", "main", List.of(),
                true, false, false, null, false, false, List.of(999L), true
        ))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("不属于当前项目组");
    }

    @Test
    void updateToggleDeleteAndListFlowCandidatesWorkAsExpected() {
        WbAlertRule existing = new WbAlertRule();
        existing.setId(5L);
        existing.setGroupId(1L);
        existing.setName("原规则");
        existing.setBranch("main");
        existing.setOnTimeout(true);
        existing.setTimeoutMinutes(30);
        existing.setChannelIdsJson("[1]");

        WbAlertChannel ch = new WbAlertChannel();
        ch.setId(1L);
        ch.setGroupId(1L);
        ch.setName("飞书群");
        ch.setChannelType("FEISHU");
        ch.setEnabled(true);

        when(ruleMapper.selectOne(any())).thenReturn(existing);
        when(ruleMapper.exists(any())).thenReturn(false);
        when(channelService.findChannelMapByGroup(1L)).thenReturn(Map.of(1L, ch));

        AlertRuleResponse updated = ruleService.updateRule(1L, 10L, 5L, new AlertRuleRequest(
                "全分支失败规则", true, "ALL_FLOWS", "", List.of(),
                true, false, false, null, false, false, List.of(1L), true
        ));
        ArgumentCaptor<WbAlertRule> captor = ArgumentCaptor.forClass(WbAlertRule.class);
        verify(ruleMapper).updateById(captor.capture());
        assertThat(captor.getValue().getBranch()).isNull();
        assertThat(captor.getValue().getTimeoutMinutes()).isNull();
        assertThat(updated.branch()).isNull();

        AlertRuleResponse toggled = ruleService.toggleRuleEnabled(1L, 10L, 5L, false);
        assertThat(toggled.enabled()).isFalse();

        ruleService.deleteRule(1L, 10L, 5L);
        verify(ruleMapper).deleteById(5L);

        WbOfflineFlowIndex flow = new WbOfflineFlowIndex();
        flow.setFlowPath("_flows/ods/orders/flow.yaml");
        flow.setFlowId("ods-orders");
        flow.setBranch("main");
        flow.setOwnerUserId(7L);
        when(flowIndexMapper.findByGroupAndBranch(1L, "main")).thenReturn(List.of(flow));
        when(groupOwnerService.resolveOwners(1L, java.util.Set.of(7L)))
                .thenReturn(Map.of(7L, new GroupOwnerInfo(7L, "zhangsan", "张三", "ACTIVE")));

        List<AlertFlowCandidateResponse> candidates = ruleService.listFlowCandidates(1L, "main", "orders");
        assertThat(candidates).hasSize(1);
        assertThat(candidates.getFirst().ownerName()).isEqualTo("张三");
    }
}
