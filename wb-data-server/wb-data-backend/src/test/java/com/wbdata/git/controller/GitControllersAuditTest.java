package com.wbdata.git.controller;

import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.common.observability.SecurityAuditRecord;
import com.wbdata.git.dto.AddAllGitSyncConfigsResponse;
import com.wbdata.git.dto.CreateGitSyncConfigRequest;
import com.wbdata.git.dto.SaveGitConfigRequest;
import com.wbdata.git.dto.TriggerGitSyncResponse;
import com.wbdata.git.dto.UpdateGitSyncConfigEnvRequest;
import com.wbdata.git.dto.UpdateGitSyncConfigStatusRequest;
import com.wbdata.git.service.GitConfigService;
import com.wbdata.git.service.GitSyncConfigService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GitControllersAuditTest {

    private final List<SecurityAuditRecord> captured = new ArrayList<>();

    @BeforeEach
    void setUp() {
        captured.clear();
        SecurityAuditLogger.registerSink(captured::add);
    }

    @AfterEach
    void tearDown() {
        SecurityAuditLogger.clearSink();
    }

    @Test
    void gitConfigSaveAndDeleteAuditWithoutLeakingTokenOrUrlCredentials() {
        GitConfigController controller = new GitConfigController(mock(GitConfigService.class));
        GroupAuthContext ctx = groupContext(10L, 7L);

        controller.saveConfig(ctx, new SaveGitConfigRequest(
                "GITLAB", "octocat", "ghp_super_secret_token", "https://user:inline_secret@git.example.com/org"));
        controller.deleteConfig(ctx);

        assertThat(captured).extracting(SecurityAuditRecord::event)
                .containsExactly("GIT_CONFIG_SAVE", "GIT_CONFIG_DELETE");
        assertThat(captured.get(0).detail())
                .contains("GITLAB", "octocat", "https://git.example.com/org")
                .doesNotContain("ghp_super_secret_token")
                .doesNotContain("inline_secret");
    }

    @Test
    void gitSyncConfigWriteEndpointsEmitAuditEvents() {
        GitSyncConfigService syncService = mock(GitSyncConfigService.class);
        when(syncService.createAllKnownBranches(10L))
                .thenReturn(new AddAllGitSyncConfigsResponse(2, 1, List.of()));
        when(syncService.trigger(10L, 55L))
                .thenReturn(new TriggerGitSyncResponse(55L, "exec-1", "SUCCESS", LocalDateTime.now()));

        GitSyncConfigController controller = new GitSyncConfigController(syncService);
        GroupAuthContext ctx = groupContext(10L, 7L);

        controller.create(ctx, new CreateGitSyncConfigRequest("main", "prod", false));
        controller.createAllKnownBranches(ctx);
        controller.updateStatus(ctx, 55L, new UpdateGitSyncConfigStatusRequest(true, false));
        controller.updateEnv(ctx, 55L, new UpdateGitSyncConfigEnvRequest("uat", false));
        controller.trigger(ctx, 55L);
        controller.delete(ctx, 55L);

        assertThat(captured).extracting(SecurityAuditRecord::event).containsExactly(
                "GIT_SYNC_CREATE",
                "GIT_SYNC_CREATE_ALL",
                "GIT_SYNC_STATUS_CHANGE",
                "GIT_SYNC_ENV_CHANGE",
                "GIT_SYNC_TRIGGER",
                "GIT_SYNC_DELETE"
        );
        assertThat(captured.get(1).detail()).isEqualTo("created=2");
        assertThat(captured.get(4).detail()).isEqualTo("executionId=exec-1");
    }

    private static GroupAuthContext groupContext(Long groupId, Long userId) {
        AuthSession session = new AuthSession(userId, "alice", "Alice", "USER", Instant.now().plusSeconds(300));
        return new GroupAuthContext(session, groupId, "alpha");
    }
}
