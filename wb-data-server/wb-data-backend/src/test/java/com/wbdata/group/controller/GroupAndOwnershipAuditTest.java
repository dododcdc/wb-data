package com.wbdata.group.controller;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.common.observability.SecurityAuditRecord;
import com.wbdata.group.dto.AddMemberRequest;
import com.wbdata.group.dto.AddMembersRequest;
import com.wbdata.group.dto.CreateGroupRequest;
import com.wbdata.group.dto.GroupDetailResponse;
import com.wbdata.group.dto.UpdateGroupRequest;
import com.wbdata.group.dto.UpdateGroupSettingsRequest;
import com.wbdata.group.dto.UpdateMemberRoleRequest;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.group.service.GroupService;
import com.wbdata.group.service.GroupSettingsService;
import com.wbdata.ownership.controller.AssetHandoverController;
import com.wbdata.ownership.dto.GroupAssetHandoverRequest;
import com.wbdata.ownership.dto.UserAssetHandoverRequest;
import com.wbdata.ownership.service.AssetOwnershipHandoverService;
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

class GroupAndOwnershipAuditTest {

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
    void groupLifecycleEndpointsEmitAuditEvents() {
        AuthContext.set(new AuthSession(1L, "admin", "Admin", "SYSTEM_ADMIN", Instant.now().plusSeconds(300)));
        GroupService groupService = mock(GroupService.class);
        GroupDetailResponse created = new GroupDetailResponse();
        created.setId(42L);
        when(groupService.createGroup(any(), eq(1L))).thenReturn(created);

        GroupController controller = new GroupController(groupService);
        CreateGroupRequest createReq = new CreateGroupRequest();
        createReq.setName("analytics");
        controller.create(createReq);
        controller.update(42L, new UpdateGroupRequest("analytics_v2", "desc"));
        controller.disable(42L);
        controller.enable(42L);
        controller.delete(42L);

        assertThat(captured).extracting(SecurityAuditRecord::event).containsExactly(
                "GROUP_CREATE",
                "GROUP_UPDATE",
                "GROUP_STATUS_CHANGE",
                "GROUP_STATUS_CHANGE",
                "GROUP_DELETE"
        );
        assertThat(captured.get(0).target()).isEqualTo("group:42");
    }

    @Test
    void groupSettingsAndHandoverEndpointsEmitAuditEvents() {
        GroupSettingsController settingsController = new GroupSettingsController(
                mock(GroupSettingsService.class), mock(GroupOwnerService.class));
        GroupAuthContext ctx = groupContext(10L, 7L);

        settingsController.updateGroupInfo(ctx, new UpdateGroupSettingsRequest());
        AddMemberRequest addReq = new AddMemberRequest();
        addReq.setUserId(20L);
        addReq.setRole("DEVELOPER");
        settingsController.addMember(ctx, addReq);

        AddMembersRequest batchReq = new AddMembersRequest();
        batchReq.setUserIds(List.of(21L, 22L));
        batchReq.setRole("DEVELOPER");
        settingsController.addMembers(ctx, batchReq);

        UpdateMemberRoleRequest roleReq = new UpdateMemberRoleRequest();
        roleReq.setRole("GROUP_ADMIN");
        settingsController.updateMemberRole(ctx, 20L, roleReq);
        settingsController.removeMember(ctx, 20L);

        AssetHandoverController handoverController = new AssetHandoverController(mock(AssetOwnershipHandoverService.class));
        handoverController.handoverGroupMemberAssets(ctx, 20L, new GroupAssetHandoverRequest(7L));

        AuthContext.set(new AuthSession(1L, "admin", "Admin", "SYSTEM_ADMIN", Instant.now().plusSeconds(300)));
        handoverController.handoverUserAssets(20L, new UserAssetHandoverRequest(
                List.of(new UserAssetHandoverRequest.GroupTransferTarget(10L, 7L))));

        assertThat(captured).extracting(SecurityAuditRecord::event).containsExactly(
                "GROUP_SETTINGS_UPDATE",
                "GROUP_MEMBER_ADD",
                "GROUP_MEMBER_BATCH_ADD",
                "GROUP_MEMBER_ROLE_CHANGE",
                "GROUP_MEMBER_REMOVE",
                "ASSET_HANDOVER_GROUP",
                "ASSET_HANDOVER_USER"
        );
    }

    private static GroupAuthContext groupContext(Long groupId, Long userId) {
        AuthSession session = new AuthSession(userId, "alice", "Alice", "USER", Instant.now().plusSeconds(300));
        return new GroupAuthContext(session, groupId, "alpha");
    }
}
