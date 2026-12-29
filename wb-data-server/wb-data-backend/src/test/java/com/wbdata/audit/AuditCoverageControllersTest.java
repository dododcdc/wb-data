package com.wbdata.audit;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.common.observability.SecurityAuditRecord;
import com.wbdata.environment.controller.RuntimeEnvironmentController;
import com.wbdata.environment.dto.CreateRuntimeEnvironmentRequest;
import com.wbdata.environment.service.RuntimeEnvironmentService;
import com.wbdata.git.controller.GitConfigController;
import com.wbdata.git.dto.SaveGitConfigRequest;
import com.wbdata.git.service.GitConfigService;
import com.wbdata.group.controller.GroupSettingsController;
import com.wbdata.group.dto.UpdateMemberRoleRequest;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.group.service.GroupSettingsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AuditCoverageControllersTest {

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
    void gitConfigSaveAuditsWithoutLeakingPatToken() {
        GitConfigController controller = new GitConfigController(mock(GitConfigService.class));
        GroupAuthContext ctx = groupContext(10L, 7L);

        controller.saveConfig(ctx, new SaveGitConfigRequest("GITHUB", "octocat", "ghp_super_secret_token", "https://github.com"));

        assertThat(captured).singleElement().satisfies(rec -> {
            assertThat(rec.event()).isEqualTo("GIT_CONFIG_SAVE");
            assertThat(rec.actorUserId()).isEqualTo(7L);
            assertThat(rec.target()).isEqualTo("group:10");
            assertThat(rec.detail()).contains("GITHUB", "octocat").doesNotContain("ghp_super_secret_token");
        });
    }

    @Test
    void groupMemberRoleChangeAndRuntimeEnvironmentCreateEmitAuditEvents() {
        GroupSettingsController groupSettingsController = new GroupSettingsController(
                mock(GroupSettingsService.class), mock(GroupOwnerService.class));
        UpdateMemberRoleRequest roleReq = new UpdateMemberRoleRequest();
        roleReq.setRole("GROUP_ADMIN");
        groupSettingsController.updateMemberRole(groupContext(10L, 7L), 22L, roleReq);

        AuthContext.set(new AuthSession(1L, "admin", "Admin", "SYSTEM_ADMIN", Instant.now().plusSeconds(300)));
        RuntimeEnvironmentController envController = new RuntimeEnvironmentController(mock(RuntimeEnvironmentService.class));
        envController.create(new CreateRuntimeEnvironmentRequest("uat", "UAT", "验收", 50, false));

        assertThat(captured).extracting(SecurityAuditRecord::event)
                .containsExactly("GROUP_MEMBER_ROLE_CHANGE", "ENV_CREATE");
        assertThat(captured.get(0).target()).isEqualTo("group:10/member:22");
        assertThat(captured.get(1).target()).isEqualTo("env:uat");
    }

    private static GroupAuthContext groupContext(Long groupId, Long userId) {
        AuthSession session = new AuthSession(userId, "alice", "Alice", "USER", Instant.now().plusSeconds(300));
        return new GroupAuthContext(session, groupId, "alpha");
    }
}
