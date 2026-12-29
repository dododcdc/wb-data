package com.wbdata.parameter.controller;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.common.observability.SecurityAuditRecord;
import com.wbdata.environment.controller.RuntimeEnvironmentController;
import com.wbdata.environment.dto.CreateRuntimeEnvironmentRequest;
import com.wbdata.environment.dto.UpdateRuntimeEnvironmentRequest;
import com.wbdata.environment.service.RuntimeEnvironmentService;
import com.wbdata.group.dto.TransferOwnerRequest;
import com.wbdata.group.dto.TransferOwnerResponse;
import com.wbdata.parameter.dto.CreateParameterGroupRequest;
import com.wbdata.parameter.dto.UpdateParameterGroupRequest;
import com.wbdata.parameter.dto.UpdateParameterGroupSharingRequest;
import com.wbdata.parameter.service.ParameterGroupReferencePort;
import com.wbdata.parameter.service.ParameterGroupService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ParameterAndEnvAuditTest {

    private final List<SecurityAuditRecord> captured = new ArrayList<>();

    @BeforeEach
    void setUp() {
        captured.clear();
        SecurityAuditLogger.registerSink(captured::add);
    }

    @AfterEach
    void tearDown() {
        SecurityAuditLogger.clearSink();
        AuthContext.clear();
    }

    @Test
    void runtimeEnvironmentAndSystemParameterActionsEmitAuditEvents() {
        AuthContext.set(new AuthSession(1L, "admin", "Admin", "SYSTEM_ADMIN", Instant.now().plusSeconds(300)));

        RuntimeEnvironmentController envController = new RuntimeEnvironmentController(mock(RuntimeEnvironmentService.class));
        envController.create(new CreateRuntimeEnvironmentRequest("uat", "UAT", "验收", 50, false));
        envController.update(3L, new UpdateRuntimeEnvironmentRequest("UAT-2", "验收2", 60, false));
        envController.archive(3L);
        envController.restore(3L);

        SystemParameterGroupController sysParamController = new SystemParameterGroupController(
                mock(ParameterGroupService.class), mock(ParameterGroupReferencePort.class));
        sysParamController.create(new CreateParameterGroupRequest("biz_date", "业务日期", "desc", List.of(), null));
        sysParamController.update(8L, new UpdateParameterGroupRequest(1, "业务日期2", "desc", List.of(), null));
        sysParamController.archive(8L);
        sysParamController.restore(8L);

        assertThat(captured).extracting(SecurityAuditRecord::event).containsExactly(
                "ENV_CREATE",
                "ENV_UPDATE",
                "ENV_STATUS_CHANGE",
                "ENV_STATUS_CHANGE",
                "SYSTEM_PARAM_CREATE",
                "SYSTEM_PARAM_UPDATE",
                "SYSTEM_PARAM_STATUS_CHANGE",
                "SYSTEM_PARAM_STATUS_CHANGE"
        );
    }

    @Test
    void groupParameterActionsIncludingSharingAndTransferOwnerEmitAuditEvents() {
        ParameterGroupService paramService = mock(ParameterGroupService.class);
        when(paramService.transferOwner(eq(10L), eq(7L), any()))
                .thenReturn(new TransferOwnerResponse(4, 9L, "Bob"));
        ParameterGroupController controller = new ParameterGroupController(
                paramService, mock(ParameterGroupReferencePort.class));
        GroupAuthContext ctx = new GroupAuthContext(
                new AuthSession(7L, "alice", "Alice", "USER", Instant.now().plusSeconds(300)),
                10L,
                "alpha");

        controller.create(ctx, new CreateParameterGroupRequest("etl_cfg", "ETL配置", "desc", List.of(), 7L));
        controller.update(ctx, 12L, new UpdateParameterGroupRequest(1, "ETL配置2", "desc", List.of(), 7L));
        controller.archive(ctx, 12L);
        controller.restore(ctx, 12L);
        controller.updateSharing(ctx, 12L, new UpdateParameterGroupSharingRequest("SHARED", List.of(11L, 12L)));
        controller.transferOwner(ctx, new TransferOwnerRequest(List.of(12L), 7L, 9L));

        assertThat(captured).extracting(SecurityAuditRecord::event).containsExactly(
                "GROUP_PARAM_CREATE",
                "GROUP_PARAM_UPDATE",
                "GROUP_PARAM_STATUS_CHANGE",
                "GROUP_PARAM_STATUS_CHANGE",
                "GROUP_PARAM_SHARING_UPDATE",
                "GROUP_PARAM_TRANSFER_OWNER"
        );
        assertThat(captured.get(4).detail()).isEqualTo("visibility=SHARED sharedGroups=2");
        assertThat(captured.get(5).detail()).isEqualTo("to=9 updated=4");
    }
}
