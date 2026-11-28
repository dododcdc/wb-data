package com.wbdata.offline.parameter.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.offline.parameter.dto.FlowParameterBindingRequest;
import com.wbdata.offline.parameter.dto.FlowParameterBindingResponse;
import com.wbdata.offline.parameter.dto.FlowParameterDefinitionSnapshot;
import com.wbdata.offline.parameter.dto.FlowParameterGroupBindingSnapshot;
import com.wbdata.offline.parameter.dto.FlowParameterSnapshot;
import com.wbdata.parameter.dto.ParameterDefinitionResponse;
import com.wbdata.parameter.dto.ParameterGroupResponse;
import com.wbdata.parameter.entity.WbParameterGroup;
import com.wbdata.parameter.service.ParameterGroupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

class FlowParameterBindingAssemblerTest {

    private ParameterGroupService parameterGroupService;
    private FlowParameterBindingAssembler assembler;

    @BeforeEach
    void setUp() {
        parameterGroupService = Mockito.mock(ParameterGroupService.class);
        assembler = new FlowParameterBindingAssembler(
                parameterGroupService,
                new FlowParameterSnapshotStore(new ObjectMapper())
        );
    }

    @Test
    void prepareBuildsSchemaVersionThreeSnapshotForGlobalAndSharedGroups() {
        ParameterGroupResponse sharedA = new ParameterGroupResponse(
                10L, "GROUP", 1L, "项目组A", "a_exports", "A导出库", null,
                2, 3, "ACTIVE", "SHARED_GROUPS", 1, List.of(2L),
                8L, null, null, null, 8L, 8L, LocalDateTime.now(), LocalDateTime.now(),
                List.of(new ParameterDefinitionResponse(
                        1L, "ADS", "CONSTANT", "ads", Map.of("dev", "dev_ads"), null, null, 0, null, 0))
        );
        ParameterGroupResponse global = new ParameterGroupResponse(
                20L, "GLOBAL", null, "系统公共", "dw_common", "公共参数", null,
                1, 1, "ACTIVE", "ALL_GROUPS", 0, List.of(),
                1L, null, null, null, 1L, 1L, LocalDateTime.now(), LocalDateTime.now(),
                List.of(new ParameterDefinitionResponse(
                        2L, "ODS", "CONSTANT", "ods", Map.of("dev", "dev_ods"), null, null, 0, null, 0))
        );
        when(parameterGroupService.getAccessible(2L, 10L)).thenReturn(sharedA);
        when(parameterGroupService.getAccessible(2L, 20L)).thenReturn(global);

        var update = assembler.prepareParameterSnapshotUpdate(
                2L,
                null,
                List.of(new FlowParameterBindingRequest(10L, 2), new FlowParameterBindingRequest(20L, 1)),
                "Asia/Shanghai"
        );

        assertThat(update.requested()).isTrue();
        assertThat(update.snapshot().schemaVersion()).isEqualTo(3);
        assertThat(update.snapshot().groups()).hasSize(2);
        assertThat(update.snapshot().groups().get(0).scope()).isEqualTo("GROUP");
        assertThat(update.snapshot().groups().get(0).sourceGroupId()).isEqualTo(1L);
        assertThat(update.snapshot().groups().get(1).scope()).isEqualTo("GLOBAL");
        assertThat(update.snapshot().definitions().get(0).envValues()).containsEntry("dev", "dev_ads");
    }

    @Test
    void resolveMarksRevokedCrossGroupBindingWithoutLeakingNewVersion() {
        WbParameterGroup revokedEntity = new WbParameterGroup();
        revokedEntity.setId(10L);
        revokedEntity.setScope("GROUP");
        revokedEntity.setGroupId(1L);
        revokedEntity.setCode("a_exports");
        revokedEntity.setName("A导出库");
        revokedEntity.setVersion(5);
        revokedEntity.setVisibility("PRIVATE");

        when(parameterGroupService.findEntityByScopeAndCode("GROUP", 1L, "a_exports"))
                .thenReturn(Optional.of(revokedEntity));
        when(parameterGroupService.isAccessibleByGroup(2L, revokedEntity)).thenReturn(false);

        FlowParameterSnapshot snapshot = new FlowParameterSnapshot(
                3,
                "Asia/Shanghai",
                "a_exports",
                2,
                List.of(new FlowParameterDefinitionSnapshot("ADS", "CONSTANT", "ads", Map.of("dev", "dev_ads"), null, 0, null, 0, null)),
                List.of(new FlowParameterGroupBindingSnapshot("GROUP", 1L, "项目组A", "a_exports", 2,
                        List.of(new FlowParameterDefinitionSnapshot("ADS", "CONSTANT", "ads", Map.of("dev", "dev_ads"), null, 0, null, 0, null))))
        );

        FlowParameterBindingResponse resolved = assembler.resolveParameterBinding(2L, snapshot);
        assertThat(resolved.status()).isEqualTo("REVOKED");
        assertThat(resolved.bindings()).hasSize(1);
        assertThat(resolved.bindings().get(0).status()).isEqualTo("REVOKED");
        assertThat(resolved.bindings().get(0).currentVersion()).isNull();
    }
}
