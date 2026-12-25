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
        for (String field : List.of("branch", "timeoutMinutes", "slaDeadlineTime",
                "cooldownMinutes", "quietHoursStart", "quietHoursEnd", "quietHoursTimezone")) {
            assertThat(WbAlertRule.class.getDeclaredField(field).getAnnotation(TableField.class).updateStrategy())
                    .as("FieldStrategy.ALWAYS on WbAlertRule.%s", field)
                    .isEqualTo(FieldStrategy.ALWAYS);
        }
    }

    @Test
    void rejectsInvalidScopeTimeoutRecoverySlaQuietHoursAndCrossGroupChannel() {
        when(ruleMapper.exists(any())).thenReturn(false);

        assertThatThrownBy(() -> ruleService.createRule(1L, 10L, new AlertRuleRequest(
                "r1", true, "SELECTED_FLOWS", "main", List.of(),
                true, false, false, null, false, false, false, null, false,
                List.of(1L), true, null, null, null, null
        ))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("至少选择一个任务");

        assertThatThrownBy(() -> ruleService.createRule(1L, 10L, new AlertRuleRequest(
                "r2", true, "ALL_FLOWS", "main", List.of(),
                false, false, true, 0, false, false, false, null, false,
                List.of(1L), true, null, null, null, null
        ))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("运行超时阈值");

        assertThatThrownBy(() -> ruleService.createRule(1L, 10L, new AlertRuleRequest(
                "r3", true, "ALL_FLOWS", "main", List.of(),
                false, false, false, null, true, true, false, null, false,
                List.of(1L), true, null, null, null, null
        ))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("恢复通知");

        assertThatThrownBy(() -> ruleService.createRule(1L, 10L, new AlertRuleRequest(
                "r-sla", true, "ALL_FLOWS", "main", List.of(),
                false, false, false, null, false, false, true, "99:99", false,
                List.of(1L), true, null, null, null, null
        ))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("SLA 截止时间");

        assertThatThrownBy(() -> ruleService.createRule(1L, 10L, new AlertRuleRequest(
                "r-quiet", true, "ALL_FLOWS", "main", List.of(),
                true, false, false, null, false, false, false, null, false,
                List.of(1L), true, null, "23:00", "23:00", "Asia/Shanghai"
        ))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("不能相同");

        assertThatThrownBy(() -> ruleService.createRule(1L, 10L, new AlertRuleRequest(
                "r-cd", true, "ALL_FLOWS", "main", List.of(),
                true, false, false, null, false, false, false, null, false,
                List.of(1L), true, 2000, null, null, null
        ))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("冷却静默时间");

        WbAlertChannel ownChannel = new WbAlertChannel();
        ownChannel.setId(1L);
        ownChannel.setGroupId(1L);
        when(channelService.findChannelMapByGroup(1L)).thenReturn(Map.of(1L, ownChannel));

        assertThatThrownBy(() -> ruleService.createRule(1L, 10L, new AlertRuleRequest(
                "r4", true, "ALL_FLOWS", "main", List.of(),
                true, false, false, null, false, false, false, null, false,
                List.of(999L), true, null, null, null, null
        ))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("不属于当前项目组");
    }

    @Test
    void allowsGitSyncOnlyRuleAndNormalizesPhase2Settings() {
        WbAlertChannel ch = new WbAlertChannel();
        ch.setId(1L);
        ch.setGroupId(1L);
        ch.setName("运维群");
        ch.setChannelType("FEISHU");
        ch.setEnabled(true);
        when(ruleMapper.exists(any())).thenReturn(false);
        when(channelService.findChannelMapByGroup(1L)).thenReturn(Map.of(1L, ch));

        AlertRuleResponse resp = ruleService.createRule(1L, 10L, new AlertRuleRequest(
                "同步失败守卫", true, "SELECTED_FLOWS", "main", List.of(),
                false, false, false, null, false, false, false, null, true,
                List.of(1L), true, 15, "23:00", "08:00", ""
        ));

        assertThat(resp.scopeType()).isEqualTo("ALL_FLOWS");
        assertThat(resp.onGitSyncFailed()).isTrue();
        assertThat(resp.cooldownMinutes()).isEqualTo(15);
        assertThat(resp.quietHoursStart()).isEqualTo("23:00");
        assertThat(resp.quietHoursEnd()).isEqualTo("08:00");
        assertThat(resp.quietHoursTimezone()).isEqualTo("Asia/Shanghai");

        // 兼容旧调用方：未显式传 onFailed 且未开其他触发器时，默认启用 onFailed
        AlertRuleResponse legacyDefault = ruleService.createRule(1L, 10L, new AlertRuleRequest(
                "默认失败规则", true, "ALL_FLOWS", null, List.of(),
                null, false, false, null, false, false, false, null, false,
                List.of(1L), true, null, null, null, null
        ));
        assertThat(legacyDefault.onFailed()).isTrue();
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
        existing.setCooldownMinutes(20);
        existing.setQuietHoursStart("23:00");
        existing.setQuietHoursEnd("08:00");
        existing.setQuietHoursTimezone("Asia/Shanghai");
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
                true, false, false, null, false, false, false, null, false,
                List.of(1L), true, null, null, null, null
        ));
        ArgumentCaptor<WbAlertRule> captor = ArgumentCaptor.forClass(WbAlertRule.class);
        verify(ruleMapper).updateById(captor.capture());
        assertThat(captor.getValue().getBranch()).isNull();
        assertThat(captor.getValue().getTimeoutMinutes()).isNull();
        assertThat(captor.getValue().getCooldownMinutes()).isNull();
        assertThat(captor.getValue().getQuietHoursStart()).isNull();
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
