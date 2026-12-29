package com.wbdata.offline.controller;

import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.service.AuthContextService;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.common.observability.SecurityAuditRecord;
import com.wbdata.group.dto.TransferOwnerResponse;
import com.wbdata.offline.dto.DeleteOfflineFlowRequest;
import com.wbdata.offline.dto.RollbackOfflineFlowRequest;
import com.wbdata.offline.dto.TransferOfflineFlowOwnerRequest;
import com.wbdata.offline.repo.controller.OfflineRepoController;
import com.wbdata.offline.repo.dto.DeleteBranchRequest;
import com.wbdata.offline.repo.dto.DeleteFolderRequest;
import com.wbdata.offline.repo.dto.MergeBranchRequest;
import com.wbdata.offline.repo.dto.PushCurrentFlowRequest;
import com.wbdata.offline.repo.dto.PushRequest;
import com.wbdata.offline.repo.service.GitCommandService;
import com.wbdata.offline.repo.service.OfflineFlowSnapshotService;
import com.wbdata.offline.repo.service.OfflineRepoStatusService;
import com.wbdata.offline.service.OfflineFlowContentService;
import com.wbdata.offline.service.OfflineFlowDependencyService;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import com.wbdata.offline.service.OfflineFlowOwnerService;
import com.wbdata.offline.service.OfflineRecentFlowService;
import com.wbdata.offline.service.OfflineRepoTreeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OfflineControllersAuditTest {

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
    @SuppressWarnings("unchecked")
    void offlineFlowDestructiveAndOwnershipActionsEmitAuditEvents() {
        OfflineFlowContentService contentService = mock(OfflineFlowContentService.class);
        OfflineFlowDependencyService dependencyService = mock(OfflineFlowDependencyService.class);
        when(dependencyService.withDependencyGraphLock(any(Supplier.class)))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(0)).get());
        AuthContextService authContextService = mock(AuthContextService.class);
        when(authContextService.listAccessibleGroups(any())).thenReturn(List.of());
        OfflineFlowOwnerService ownerService = mock(OfflineFlowOwnerService.class);
        when(ownerService.transferFlowOwners(any(), any(), any()))
                .thenReturn(new TransferOwnerResponse(3, 9L, "Bob"));

        OfflineFlowController controller = new OfflineFlowController(
                contentService,
                mock(OfflineFlowDocumentService.class),
                dependencyService,
                authContextService,
                mock(OfflineRecentFlowService.class));
        controller.setOfflineFlowSnapshotService(mock(OfflineFlowSnapshotService.class));
        controller.setOfflineFlowOwnerService(ownerService);

        GroupAuthContext ctx = groupContext(10L, 7L);
        controller.rollbackFlow(ctx, new RollbackOfflineFlowRequest(10L, "etl/daily", "abc1234", null, null));
        controller.deleteFlow(ctx, new DeleteOfflineFlowRequest(10L, "etl/daily"));
        controller.transferOwner(ctx, new TransferOfflineFlowOwnerRequest(List.of("etl/daily"), 7L, 9L));

        assertThat(captured).extracting(SecurityAuditRecord::event).containsExactly(
                "OFFLINE_FLOW_ROLLBACK",
                "OFFLINE_FLOW_DELETE",
                "OFFLINE_FLOW_TRANSFER_OWNER"
        );
        assertThat(captured.get(0).detail()).isEqualTo("revision=abc1234");
        assertThat(captured.get(2).detail()).contains("to=9", "updated=3");
    }

    @Test
    @SuppressWarnings("unchecked")
    void offlineRepoPushBranchAndFolderDeleteActionsEmitAuditEvents() {
        GitCommandService gitCommandService = mock(GitCommandService.class);
        GitCommandService.PushResult okPush = new GitCommandService.PushResult(
                true, "ok", "https://git.example.com/repo.git", false, false, true, "main", "deadbeef", true, null);
        when(gitCommandService.pushCurrentFlow(10L, "etl/daily", 7L, null, false)).thenReturn(okPush);
        when(gitCommandService.push(10L, 7L)).thenReturn(okPush);
        when(gitCommandService.rebuild(10L, 7L)).thenReturn(okPush);

        OfflineFlowDependencyService dependencyService = mock(OfflineFlowDependencyService.class);
        when(dependencyService.withDependencyGraphLock(any(Supplier.class)))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(0)).get());
        AuthContextService authContextService = mock(AuthContextService.class);
        when(authContextService.listAccessibleGroups(any())).thenReturn(List.of());

        OfflineRepoController controller = new OfflineRepoController(
                mock(OfflineRepoStatusService.class),
                mock(OfflineRepoTreeService.class),
                gitCommandService,
                dependencyService,
                authContextService);

        GroupAuthContext ctx = groupContext(10L, 7L);
        controller.pushCurrentFlow(ctx, new PushCurrentFlowRequest(10L, "etl/daily"));
        controller.push(ctx, new PushRequest(10L));
        controller.rebuild(ctx);
        controller.mergeBranch(ctx, new MergeBranchRequest("dev", "main"));
        controller.deleteBranch(ctx, new DeleteBranchRequest("dev", true));
        controller.deleteFolder(ctx, new DeleteFolderRequest(10L, "etl/archive"));

        assertThat(captured).extracting(SecurityAuditRecord::event).containsExactly(
                "OFFLINE_FLOW_PUSH",
                "OFFLINE_REPO_PUSH",
                "OFFLINE_REPO_REBUILD",
                "OFFLINE_BRANCH_MERGE",
                "OFFLINE_BRANCH_DELETE",
                "OFFLINE_FOLDER_DELETE"
        );
        assertThat(captured.get(5).target()).isEqualTo("group:10/folder:etl/archive");
    }

    private static GroupAuthContext groupContext(Long groupId, Long userId) {
        AuthSession session = new AuthSession(userId, "alice", "Alice", "USER", Instant.now().plusSeconds(300));
        return new GroupAuthContext(session, groupId, "alpha");
    }
}
