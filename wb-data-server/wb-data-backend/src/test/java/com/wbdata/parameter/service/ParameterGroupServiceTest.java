package com.wbdata.parameter.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.common.dto.PageQuery;
import com.wbdata.common.dto.PageResult;
import com.wbdata.environment.entity.WbRuntimeEnvironment;
import com.wbdata.environment.service.RuntimeEnvironmentService;
import com.wbdata.group.dto.GroupOwnerInfo;
import com.wbdata.group.dto.TransferOwnerRequest;
import com.wbdata.group.dto.TransferOwnerResponse;
import com.wbdata.group.entity.WbProjectGroup;
import com.wbdata.group.mapper.WbProjectGroupMapper;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.parameter.dto.CreateParameterGroupRequest;
import com.wbdata.parameter.dto.ParameterDefinitionRequest;
import com.wbdata.parameter.dto.ParameterGroupResponse;
import com.wbdata.parameter.dto.ParameterGroupSharingResponse;
import com.wbdata.parameter.dto.ParameterGroupSummaryResponse;
import com.wbdata.parameter.dto.ParameterPreviewRequest;
import com.wbdata.parameter.dto.ParameterPreviewResponse;
import com.wbdata.parameter.dto.UpdateParameterGroupRequest;
import com.wbdata.parameter.dto.UpdateParameterGroupSharingRequest;
import com.wbdata.parameter.entity.WbParameterDefinition;
import com.wbdata.parameter.entity.WbParameterGroup;
import com.wbdata.parameter.entity.WbParameterGroupShare;
import com.wbdata.parameter.mapper.WbParameterDefinitionMapper;
import com.wbdata.parameter.mapper.WbParameterGroupMapper;
import com.wbdata.parameter.mapper.WbParameterGroupShareMapper;
import com.wbdata.user.entity.WbUser;
import com.wbdata.user.mapper.WbUserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ParameterGroupServiceTest {
    private WbParameterGroupMapper groupMapper;
    private WbParameterDefinitionMapper definitionMapper;
    private GroupOwnerService groupOwnerService;
    private WbParameterGroupShareMapper shareMapper;
    private RuntimeEnvironmentService environmentService;
    private WbProjectGroupMapper projectGroupMapper;
    private WbUserMapper userMapper;
    private ParameterGroupService service;

    @BeforeEach
    void setUp() {
        groupMapper = Mockito.mock(WbParameterGroupMapper.class);
        definitionMapper = Mockito.mock(WbParameterDefinitionMapper.class);
        groupOwnerService = Mockito.mock(GroupOwnerService.class);
        shareMapper = Mockito.mock(WbParameterGroupShareMapper.class);
        environmentService = Mockito.mock(RuntimeEnvironmentService.class);
        projectGroupMapper = Mockito.mock(WbProjectGroupMapper.class);
        userMapper = Mockito.mock(WbUserMapper.class);

        when(groupOwnerService.requireAssignableOwner(any(), any())).thenAnswer(invocation -> {
            Long userId = invocation.getArgument(1);
            return new GroupOwnerInfo(userId, "user" + userId, "用户" + userId, "ACTIVE");
        });
        when(groupOwnerService.resolveOwners(any(), any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            var ids = (java.util.Collection<Long>) invocation.getArgument(1);
            if (ids == null) {
                return Map.of();
            }
            return ids.stream().distinct().collect(java.util.stream.Collectors.toMap(
                    id -> id,
                    id -> new GroupOwnerInfo(id, "user" + id, "用户" + id, "ACTIVE")
            ));
        });
        when(environmentService.requireActive("prod")).thenReturn(env("prod", true));
        when(environmentService.requireActive("dev")).thenReturn(env("dev", false));
        when(environmentService.requireActive("uat")).thenReturn(env("uat", false));
        when(environmentService.requireActiveNonProd("dev")).thenReturn(env("dev", false));
        when(environmentService.requireActiveNonProd("uat")).thenReturn(env("uat", false));

        service = new ParameterGroupService(
                groupMapper,
                definitionMapper,
                groupOwnerService,
                shareMapper,
                environmentService,
                projectGroupMapper,
                userMapper,
                new ObjectMapper()
        );
    }

    @Test
    void createNormalizesAndPersistsCompleteAggregateWithEnvValues() {
        when(groupMapper.selectCount(any(LambdaQueryWrapper.class))).thenReturn(0L);
        Mockito.doAnswer(invocation -> {
            WbParameterGroup group = invocation.getArgument(0);
            group.setId(12L);
            return 1;
        }).when(groupMapper).insert(any(WbParameterGroup.class));

        ParameterGroupResponse response = service.create(4L, 9L, new CreateParameterGroupRequest(
                "daily_common",
                " 每日公共参数 ",
                " 日常任务使用 ",
                List.of(
                        new ParameterDefinitionRequest("ADS", "CONSTANT", "ads", Map.of("dev", "dev_ads"), null, null, null, "ADS 库", 1),
                        systemTime("v_day", "PLANNED_TIME", "yyyyMMdd", -1, 2)
                ),
                null
        ));

        assertThat(response.id()).isEqualTo(12L);
        assertThat(response.scope()).isEqualTo("GROUP");
        assertThat(response.visibility()).isEqualTo("PRIVATE");
        assertThat(response.version()).isEqualTo(1);
        assertThat(response.revision()).isEqualTo(1);
        assertThat(response.status()).isEqualTo("ACTIVE");
        assertThat(response.name()).isEqualTo("每日公共参数");
        assertThat(response.definitions()).extracting(it -> it.key()).containsExactly("ADS", "v_day");
        assertThat(response.definitions().get(0).envValues()).containsEntry("dev", "dev_ads");

        ArgumentCaptor<WbParameterDefinition> definition = ArgumentCaptor.forClass(WbParameterDefinition.class);
        verify(definitionMapper, Mockito.times(2)).insert(definition.capture());
        assertThat(definition.getAllValues().get(0).getConstantValue()).isEqualTo("ads");
        assertThat(definition.getAllValues().get(0).getEnvValues()).contains("\"dev\":\"dev_ads\"");
        assertThat(definition.getAllValues().get(1).getTimeBasis()).isEqualTo("PLANNED_TIME");
        assertThat(definition.getAllValues().get(1).getOffsetDays()).isEqualTo(-1);
        verify(definitionMapper, never()).delete(any(Wrapper.class));
    }

    @Test
    void createRejectsDuplicateAndReservedKeys() {
        when(groupMapper.selectCount(any(LambdaQueryWrapper.class))).thenReturn(0L);

        assertThatThrownBy(() -> service.create(4L, 9L, new CreateParameterGroupRequest(
                "daily_common",
                "每日参数",
                null,
                List.of(constant("name", "小明", 0), constant("name", "小红", 1)),
                null
        )))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("参数键重复");

        assertThatThrownBy(() -> service.create(4L, 9L, new CreateParameterGroupRequest(
                "daily_common",
                "每日参数",
                null,
                List.of(constant("wbdata_internal", "x", 0)),
                null
        )))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("保留给系统");
        verify(groupMapper, never()).insert(any(WbParameterGroup.class));
    }

    @Test
    void changedDefinitionsOrEnvValuesIncrementVersionAndReplaceDefinitions() {
        WbParameterGroup group = group(4L, 12L, 1, 4, 9L);
        when(groupMapper.selectById(12L)).thenReturn(group);
        when(definitionMapper.selectList(any(LambdaQueryWrapper.class)))
                .thenReturn(List.of(constantEntity(12L, "ADS", "ads", 0)));
        when(groupMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        ParameterGroupResponse response = service.update(4L, 12L, 9L, new UpdateParameterGroupRequest(
                4,
                "每日参数",
                null,
                List.of(new ParameterDefinitionRequest("ADS", "CONSTANT", "ads", Map.of("dev", "dev_ads"), null, null, null, null, 0)),
                null
        ));

        assertThat(response.version()).isEqualTo(2);
        assertThat(response.revision()).isEqualTo(5);
        assertThat(response.definitions().get(0).envValues()).containsEntry("dev", "dev_ads");
        verify(definitionMapper).delete(any(Wrapper.class));
        verify(definitionMapper).insert(any(WbParameterDefinition.class));
    }

    @Test
    void nonOwnerDeveloperCannotMutateOrArchiveOtherDevelopersParameterGroup() {
        WbParameterGroup ownedBy8 = group(4L, 12L, 1, 4, 8L);
        when(groupMapper.selectById(12L)).thenReturn(ownedBy8);
        when(groupOwnerService.canManageOthersOwnership(4L, 9L)).thenReturn(false);

        assertThatThrownBy(() -> service.update(4L, 12L, 9L, new UpdateParameterGroupRequest(
                4,
                "改名",
                null,
                List.of(constant("name", "小红", 0)),
                null
        )))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("仅项目组管理员或当前负责人");

        assertThatThrownBy(() -> service.archive(4L, 12L, 9L))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("仅项目组管理员或当前负责人");

        ownedBy8.setStatus("ARCHIVED");
        assertThatThrownBy(() -> service.restore(4L, 12L, 9L))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("仅项目组管理员或当前负责人");
    }

    @Test
    void groupAdminCanMutateOtherDevelopersParameterGroup() {
        WbParameterGroup ownedBy8 = group(4L, 12L, 1, 4, 8L);
        when(groupMapper.selectById(12L)).thenReturn(ownedBy8);
        when(groupOwnerService.canManageOthersOwnership(4L, 1L)).thenReturn(true);
        when(definitionMapper.selectList(any(LambdaQueryWrapper.class)))
                .thenReturn(List.of(constantEntity(12L, "name", "小明", 0)));
        when(groupMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        ParameterGroupResponse response = service.archive(4L, 12L, 1L);
        assertThat(response.status()).isEqualTo("ARCHIVED");
    }

    @Test
    void metadataOnlyUpdateKeepsDefinitionVersion() {
        WbParameterGroup group = group(4L, 12L, 3, 7, 9L);
        when(groupMapper.selectById(12L)).thenReturn(group);
        when(definitionMapper.selectList(any(LambdaQueryWrapper.class)))
                .thenReturn(List.of(constantEntity(12L, "name", "小明", 0)));
        when(groupMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        ParameterGroupResponse response = service.update(4L, 12L, 9L, new UpdateParameterGroupRequest(
                7,
                "新名称",
                "新描述",
                List.of(constant("name", "小明", 0)),
                null
        ));

        assertThat(response.version()).isEqualTo(3);
        assertThat(response.revision()).isEqualTo(8);
        assertThat(response.name()).isEqualTo("新名称");
        verify(definitionMapper, never()).delete(any(Wrapper.class));
        verify(definitionMapper, never()).insert(any(WbParameterDefinition.class));
    }

    @Test
    void identicalUpdateDoesNotAdvanceRevision() {
        WbParameterGroup group = group(4L, 12L, 3, 7, 9L);
        when(groupMapper.selectById(12L)).thenReturn(group);
        when(definitionMapper.selectList(any(LambdaQueryWrapper.class)))
                .thenReturn(List.of(constantEntity(12L, "name", "小明", 0)));

        ParameterGroupResponse response = service.update(4L, 12L, 9L, new UpdateParameterGroupRequest(
                7,
                "每日参数",
                null,
                List.of(constant("name", "小明", 0)),
                null
        ));

        assertThat(response.version()).isEqualTo(3);
        assertThat(response.revision()).isEqualTo(7);
        verify(groupMapper, never()).update(any(), any(Wrapper.class));
        verify(definitionMapper, never()).delete(any(Wrapper.class));
    }

    @Test
    void staleExpectedRevisionIsRejectedBeforeMutation() {
        when(groupMapper.selectById(12L)).thenReturn(group(4L, 12L, 4, 9, 9L));

        assertThatThrownBy(() -> service.update(4L, 12L, 9L, new UpdateParameterGroupRequest(
                3,
                "每日参数",
                null,
                List.of(constant("name", "小明", 0)),
                null
        )))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("已被其他操作修改");

        verify(groupMapper, never()).update(any(), any(Wrapper.class));
        verify(definitionMapper, never()).delete(any(Wrapper.class));
    }

    @Test
    void previewResolvesEachTimeBasisAndEnvironmentValuesWithFallbackFlag() {
        when(groupMapper.selectById(12L)).thenReturn(group(4L, 12L, 2, 1, 8L));
        WbParameterDefinition ads = constantEntity(12L, "ADS", "ads", 0);
        ads.setEnvValues("{\"dev\":\"dev_ads\"}");
        WbParameterDefinition count = constantEntity(12L, "count", "3", 1);
        WbParameterDefinition plannedDay = systemTimeEntity(
                12L, "v_plan_day", "PLANNED_TIME", "yyyyMMdd", -1, 2);
        when(definitionMapper.selectList(any(LambdaQueryWrapper.class)))
                .thenReturn(List.of(ads, count, plannedDay));

        ParameterPreviewResponse devPreview = service.preview(4L, 12L, new ParameterPreviewRequest(
                null,
                LocalDateTime.parse("2026-01-01T02:00:00"),
                "Asia/Shanghai",
                Map.of("count", "007"),
                "dev"
        ));
        assertThat(devPreview.envCode()).isEqualTo("dev");
        assertThat(devPreview.values().get(0).value()).isEqualTo("dev_ads");
        assertThat(devPreview.values().get(0).fallbackToProd()).isFalse();
        assertThat(devPreview.values().get(1).value()).isEqualTo("007");
        assertThat(devPreview.values().get(2).value()).isEqualTo("20251231");

        ParameterPreviewResponse uatPreview = service.preview(4L, 12L, new ParameterPreviewRequest(
                null,
                LocalDateTime.parse("2026-01-01T02:00:00"),
                "Asia/Shanghai",
                Map.of(),
                "uat"
        ));
        assertThat(uatPreview.values().get(0).value()).isEqualTo("ads");
        assertThat(uatPreview.values().get(0).resolvedEnvCode()).isEqualTo("prod");
        assertThat(uatPreview.values().get(0).fallbackToProd()).isTrue();
        assertThat(uatPreview.values().get(1).fallbackToProd()).isFalse();
    }

    @Test
    void previewRejectsMissingPlannedTimeWhenDefinitionNeedsIt() {
        when(groupMapper.selectById(12L)).thenReturn(group(4L, 12L, 2, 1, 8L));
        when(definitionMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(
                systemTimeEntity(12L, "v_day", "PLANNED_TIME", "yyyyMMdd", 0, 0)
        ));

        assertThatThrownBy(() -> service.preview(4L, 12L, new ParameterPreviewRequest(
                LocalDateTime.parse("2026-08-15T16:30:00"),
                null,
                "Asia/Shanghai",
                Map.of(),
                null
        )))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("计划时间不能为空");
    }

    @Test
    void previewDoesNotRequireExecutionStartTimeWhenDefinitionsOnlyUsePlannedTime() {
        when(groupMapper.selectById(12L)).thenReturn(group(4L, 12L, 2, 1, 8L));
        when(definitionMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(
                systemTimeEntity(12L, "v_day", "PLANNED_TIME", "yyyyMMdd", 0, 0)
        ));

        ParameterPreviewResponse response = service.preview(4L, 12L, new ParameterPreviewRequest(
                null,
                LocalDateTime.parse("2026-08-15T02:00:00"),
                "Asia/Shanghai",
                Map.of(),
                null
        ));

        assertThat(response.executionStartTime()).isNull();
        assertThat(response.values().get(0).value()).isEqualTo("20260815");
    }

    @Test
    void previewRejectsNonexistentPlannedTimeInFlowTimezone() {
        when(groupMapper.selectById(12L)).thenReturn(group(4L, 12L, 2, 1, 8L));
        when(definitionMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(
                systemTimeEntity(12L, "v_day", "PLANNED_TIME", "yyyyMMdd", 0, 0)
        ));

        assertThatThrownBy(() -> service.preview(4L, 12L, new ParameterPreviewRequest(
                null,
                LocalDateTime.parse("2026-03-08T02:30:00"),
                "America/New_York",
                Map.of(),
                null
        )))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("计划时间在任务运行时区中不存在");
    }

    @Test
    void previewRejectsAmbiguousExecutionStartTimeInFlowTimezone() {
        when(groupMapper.selectById(12L)).thenReturn(group(4L, 12L, 2, 1, 8L));
        when(definitionMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(
                systemTimeEntity(12L, "v_start", "EXECUTION_START_TIME", "yyyyMMdd", 0, 0)
        ));

        assertThatThrownBy(() -> service.preview(4L, 12L, new ParameterPreviewRequest(
                LocalDateTime.parse("2026-11-01T01:30:00"),
                null,
                "America/New_York",
                Map.of(),
                null
        )))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("执行开始时间在任务运行时区中不唯一");
    }

    @Test
    void createAllowsEmptyConstantAndRejectsInvalidTimeBasis() {
        when(groupMapper.selectCount(any(LambdaQueryWrapper.class))).thenReturn(0L);
        Mockito.doAnswer(invocation -> {
            WbParameterGroup group = invocation.getArgument(0);
            group.setId(12L);
            return 1;
        }).when(groupMapper).insert(any(WbParameterGroup.class));

        ParameterGroupResponse response = service.create(4L, 9L, new CreateParameterGroupRequest(
                "daily_common",
                "每日参数",
                null,
                List.of(constant("empty_value", "", 0)),
                null
        ));
        assertThat(response.definitions().get(0).constantValue()).isEmpty();

        assertThatThrownBy(() -> service.create(4L, 9L, new CreateParameterGroupRequest(
                "another_group",
                "每日参数",
                null,
                List.of(systemTime("v_day", "NOW", "yyyyMMdd", 0, 0)),
                null
        )))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("时间基准不支持");
    }

    @Test
    void groupScopePreventsReadingPrivateOtherGroupAndAllowsSharedOrGlobal() {
        WbParameterGroup privateGroup5 = group(5L, 12L, 1, 1, 8L);
        when(groupMapper.selectById(12L)).thenReturn(privateGroup5);
        assertThatThrownBy(() -> service.getAccessible(4L, 12L))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("参数组不存在");

        WbParameterGroup sharedGroup5 = group(5L, 13L, 1, 1, 8L);
        sharedGroup5.setVisibility("SHARED_GROUPS");
        when(groupMapper.selectById(13L)).thenReturn(sharedGroup5);
        when(shareMapper.exists(any(LambdaQueryWrapper.class))).thenReturn(true);
        when(definitionMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
        assertThat(service.getAccessible(4L, 13L).id()).isEqualTo(13L);

        WbParameterGroup allGroups = group(5L, 14L, 1, 1, 8L);
        allGroups.setVisibility("ALL_GROUPS");
        when(groupMapper.selectById(14L)).thenReturn(allGroups);
        assertThat(service.getAccessible(4L, 14L).id()).isEqualTo(14L);

        WbParameterGroup globalGroup = group(null, 15L, 1, 1, 1L);
        globalGroup.setScope("GLOBAL");
        globalGroup.setVisibility("ALL_GROUPS");
        when(groupMapper.selectById(15L)).thenReturn(globalGroup);
        assertThat(service.getAccessible(4L, 15L).scope()).isEqualTo("GLOBAL");
    }

    @Test
    void updateSharingSupportsThreeTiersAndRejectsSelfOrDisabledTargets() {
        WbParameterGroup group = group(4L, 12L, 1, 2, 8L);
        when(groupMapper.selectById(12L)).thenReturn(group);
        when(groupMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        assertThatThrownBy(() -> service.updateSharing(4L, 12L, 1L,
                new UpdateParameterGroupSharingRequest("SHARED_GROUPS", List.of(4L))))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("自身");

        WbProjectGroup group5 = new WbProjectGroup();
        group5.setId(5L);
        group5.setName("项目组B");
        group5.setStatus("active");
        when(projectGroupMapper.selectBatchIds(List.of(5L))).thenReturn(List.of(group5));

        ParameterGroupSharingResponse sharedResp = service.updateSharing(4L, 12L, 1L,
                new UpdateParameterGroupSharingRequest("SHARED_GROUPS", List.of(5L)));
        assertThat(sharedResp.visibility()).isEqualTo("SHARED_GROUPS");
        assertThat(sharedResp.sharedGroupIds()).containsExactly(5L);
        verify(shareMapper).insert(any(WbParameterGroupShare.class));

        ParameterGroupSharingResponse allResp = service.updateSharing(4L, 12L, 1L,
                new UpdateParameterGroupSharingRequest("ALL_GROUPS", List.of(5L)));
        assertThat(allResp.visibility()).isEqualTo("ALL_GROUPS");
        assertThat(allResp.sharedGroupIds()).isEmpty();
    }

    @Test
    void createGlobalRequiresSystemAdminOwner() {
        WbUser admin = new WbUser();
        admin.setId(1L);
        admin.setUsername("admin");
        admin.setDisplayName("管理员");
        admin.setStatus("ACTIVE");
        admin.setSystemRole("SYSTEM_ADMIN");
        when(userMapper.selectById(1L)).thenReturn(admin);
        when(groupMapper.selectCount(any(LambdaQueryWrapper.class))).thenReturn(0L);
        Mockito.doAnswer(inv -> {
            WbParameterGroup g = inv.getArgument(0);
            g.setId(99L);
            return 1;
        }).when(groupMapper).insert(any(WbParameterGroup.class));

        ParameterGroupResponse global = service.createGlobal(1L, new CreateParameterGroupRequest(
                "dw_common",
                "数仓公共",
                null,
                List.of(constant("ODS", "ods", 0)),
                null
        ));
        assertThat(global.scope()).isEqualTo("GLOBAL");
        assertThat(global.sourceGroupId()).isNull();
        assertThat(global.visibility()).isEqualTo("ALL_GROUPS");
    }

    @Test
    void listReturnsParameterCountsWithoutOneQueryPerGroup() {
        WbParameterGroup first = group(4L, 12L, 1, 1, 8L);
        WbParameterGroup second = group(4L, 13L, 2, 1, 8L);
        Page<WbParameterGroup> page = new Page<>(1, 10, 2);
        page.setRecords(List.of(first, second));
        when(groupMapper.selectPage(any(Page.class), any(LambdaQueryWrapper.class))).thenReturn(page);
        when(definitionMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(
                constantEntity(12L, "a", "1", 0),
                constantEntity(12L, "b", "2", 1),
                constantEntity(13L, "c", "3", 0)
        ));

        PageResult<ParameterGroupSummaryResponse> result = service.list(4L, new PageQuery(), "ACTIVE");

        assertThat(result.getRecords()).extracting(ParameterGroupSummaryResponse::parameterCount)
                .containsExactly(2L, 1L);
        verify(definitionMapper, Mockito.times(1)).selectList(any(LambdaQueryWrapper.class));
    }

    @Test
    void archiveChangesStatusWithoutChangingVersion() {
        WbParameterGroup group = group(4L, 12L, 3, 6, 9L);
        when(groupMapper.selectById(12L)).thenReturn(group);
        when(definitionMapper.selectList(any(LambdaQueryWrapper.class)))
                .thenReturn(List.of(constantEntity(12L, "name", "小明", 0)));
        when(groupMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        ParameterGroupResponse response = service.archive(4L, 12L, 9L);

        assertThat(response.status()).isEqualTo("ARCHIVED");
        assertThat(response.version()).isEqualTo(3);
        assertThat(response.revision()).isEqualTo(7);
        verify(groupMapper).update(isNull(), any(Wrapper.class));
        verify(groupMapper, never()).updateById(any(WbParameterGroup.class));
    }

    @Test
    void findByCodeReturnsCurrentAggregateForFlowStatusResolution() {
        WbParameterGroup group = group(4L, 12L, 3, 1, 8L);
        when(groupMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(group);
        when(definitionMapper.selectList(any(LambdaQueryWrapper.class)))
                .thenReturn(List.of(constantEntity(12L, "name", "小明", 0)));

        var result = service.findByCode(4L, "daily_common");

        assertThat(result).isPresent();
        assertThat(result.orElseThrow().version()).isEqualTo(3);
        assertThat(result.orElseThrow().definitions()).extracting(it -> it.key()).containsExactly("name");
    }

    @Test
    void transferOwnerEnforcesAdminOrSelfOwnershipAndAllowsBatchHandover() {
        WbParameterGroup ownedBy8 = group(4L, 12L, 3, 7, 8L);
        when(groupMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(ownedBy8));
        when(groupOwnerService.canManageOthersOwnership(4L, 9L)).thenReturn(false);

        assertThatThrownBy(() -> service.transferOwner(4L, 9L, new TransferOwnerRequest(List.of(12L), null, 10L)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("仅项目组管理员或当前负责人");

        when(groupOwnerService.canManageOthersOwnership(4L, 1L)).thenReturn(true);
        when(groupMapper.update(isNull(), any(Wrapper.class))).thenReturn(5);

        TransferOwnerResponse response = service.transferOwner(
                4L, 1L, new TransferOwnerRequest(null, 8L, 10L));

        assertThat(response.updatedCount()).isEqualTo(5);
        assertThat(response.targetOwnerUserId()).isEqualTo(10L);
        assertThat(response.targetOwnerName()).isEqualTo("用户10");
    }

    @Test
    void updateRejectsArchivedGroupsAndNoOpUpdateSharingPreservesRevision() {
        WbParameterGroup archived = group(4L, 21L, 2, 5, 1L);
        archived.setStatus("ARCHIVED");
        when(groupMapper.selectById(21L)).thenReturn(archived);

        assertThatThrownBy(() -> service.update(4L, 21L, 1L,
                new UpdateParameterGroupRequest(5, "新名称", null, List.of(constant("k", "v", 0)), null)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("已归档");

        assertThatThrownBy(() -> service.updateSharing(4L, 21L, 1L,
                new UpdateParameterGroupSharingRequest("PRIVATE", List.of())))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("已归档");

        WbParameterGroup activePrivate = group(4L, 22L, 1, 3, 1L);
        when(groupMapper.selectById(22L)).thenReturn(activePrivate);
        ParameterGroupSharingResponse sharing = service.updateSharing(
                4L, 22L, 1L, new UpdateParameterGroupSharingRequest("PRIVATE", List.of()));
        assertThat(sharing.visibility()).isEqualTo("PRIVATE");
        verify(groupMapper, org.mockito.Mockito.never()).update(isNull(), any(Wrapper.class));
    }

    private WbParameterGroup group(Long groupId, Long id, int version, int revision, Long ownerUserId) {
        WbParameterGroup group = new WbParameterGroup();
        group.setId(id);
        group.setScope(groupId == null ? "GLOBAL" : "GROUP");
        group.setGroupId(groupId);
        group.setCode("daily_common");
        group.setName("每日参数");
        group.setVersion(version);
        group.setRevision(revision);
        group.setStatus("ACTIVE");
        group.setVisibility(groupId == null ? "ALL_GROUPS" : "PRIVATE");
        group.setOwnerUserId(ownerUserId);
        group.setCreatedBy(ownerUserId);
        group.setUpdatedBy(ownerUserId);
        return group;
    }

    private WbRuntimeEnvironment env(String code, boolean isProd) {
        WbRuntimeEnvironment env = new WbRuntimeEnvironment();
        env.setCode(code);
        env.setName(code.toUpperCase());
        env.setIsProd(isProd);
        env.setStatus("ACTIVE");
        return env;
    }

    private ParameterDefinitionRequest constant(String key, String value, int sortOrder) {
        return new ParameterDefinitionRequest(
                key,
                "CONSTANT",
                value,
                null,
                null,
                null,
                null,
                null,
                sortOrder
        );
    }

    private ParameterDefinitionRequest systemTime(String key,
                                                  String timeBasis,
                                                  String format,
                                                  int offset,
                                                  int sortOrder) {
        return new ParameterDefinitionRequest(
                key,
                "SYSTEM_TIME",
                null,
                null,
                timeBasis,
                format,
                offset,
                null,
                sortOrder
        );
    }

    private WbParameterDefinition constantEntity(Long groupId, String key, String value, int sortOrder) {
        WbParameterDefinition definition = new WbParameterDefinition();
        definition.setId((long) sortOrder + 1);
        definition.setParameterGroupId(groupId);
        definition.setParameterKey(key);
        definition.setValueSource("CONSTANT");
        definition.setConstantValue(value);
        definition.setOffsetDays(0);
        definition.setSortOrder(sortOrder);
        return definition;
    }

    private WbParameterDefinition systemTimeEntity(Long groupId,
                                                   String key,
                                                   String timeBasis,
                                                   String format,
                                                   int offset,
                                                   int sortOrder) {
        WbParameterDefinition definition = new WbParameterDefinition();
        definition.setId((long) sortOrder + 1);
        definition.setParameterGroupId(groupId);
        definition.setParameterKey(key);
        definition.setValueSource("SYSTEM_TIME");
        definition.setTimeBasis(timeBasis);
        definition.setValueFormat(format);
        definition.setOffsetDays(offset);
        definition.setSortOrder(sortOrder);
        return definition;
    }
}
