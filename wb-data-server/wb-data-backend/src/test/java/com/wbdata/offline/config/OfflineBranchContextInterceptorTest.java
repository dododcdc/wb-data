package com.wbdata.offline.config;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.context.GroupAccessContext;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.auth.service.GroupAuthorizationService;
import com.wbdata.offline.repo.service.GitWorktreeManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerMapping;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OfflineBranchContextInterceptorTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void cleanupContexts() {
        AuthContext.clear();
        OfflineBranchContext.clear();
    }

    @Test
    void preHandleRejectsUnauthorizedGroupBeforeAnyWorktreeLookupOrFetch() throws Exception {
        OfflineProperties properties = propertiesWithInitializedRepo(2L);
        GitWorktreeManager worktreeManager = Mockito.mock(GitWorktreeManager.class);
        GroupAuthorizationService authorizationService = Mockito.mock(GroupAuthorizationService.class);
        OfflineBranchContextInterceptor interceptor =
                new OfflineBranchContextInterceptor(properties, worktreeManager, authorizationService);

        AuthSession session = new AuthSession(10L, "alice", "Alice", "USER", java.time.Instant.now().plusSeconds(3600));
        AuthContext.set(session);
        when(authorizationService.requireGroupAccess(session, 2L))
                .thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问该项目组"));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/groups/2/offline/flows/document");
        request.addHeader(OfflineBranchContext.HEADER_NAME, "secret-branch");
        request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("groupId", "2"));

        assertThatThrownBy(() -> interceptor.preHandle(request, new MockHttpServletResponse(), new Object()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode().value())
                .isEqualTo(403);

        verify(authorizationService).requireGroupAccess(session, 2L);
        verify(worktreeManager, never()).findExistingWorktree(anyLong(), anyString());
        verify(worktreeManager, never()).resolveOrCreateWorktree(anyLong(), anyString());
        assertThat(OfflineBranchContext.currentBranch(2L)).isNull();
    }

    @Test
    void preHandleSkipsWorktreeResolutionWhenUnauthenticated() throws Exception {
        OfflineProperties properties = propertiesWithInitializedRepo(2L);
        GitWorktreeManager worktreeManager = Mockito.mock(GitWorktreeManager.class);
        GroupAuthorizationService authorizationService = Mockito.mock(GroupAuthorizationService.class);
        OfflineBranchContextInterceptor interceptor =
                new OfflineBranchContextInterceptor(properties, worktreeManager, authorizationService);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/groups/2/offline/flows/document");
        request.addHeader(OfflineBranchContext.HEADER_NAME, "feature/a");
        request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("groupId", "2"));

        boolean allowed = interceptor.preHandle(request, new MockHttpServletResponse(), new Object());

        assertThat(allowed).isTrue();
        verify(authorizationService, never()).requireGroupAccess(Mockito.any(), anyLong());
        verify(worktreeManager, never()).findExistingWorktree(anyLong(), anyString());
        verify(worktreeManager, never()).resolveOrCreateWorktree(anyLong(), anyString());
        assertThat(OfflineBranchContext.currentBranch(2L)).isNull();
    }

    @Test
    void preHandleSkipsWorktreeResolutionOnMismatchedPathAndQueryGroupId() throws Exception {
        OfflineProperties properties = propertiesWithInitializedRepo(2L);
        GitWorktreeManager worktreeManager = Mockito.mock(GitWorktreeManager.class);
        GroupAuthorizationService authorizationService = Mockito.mock(GroupAuthorizationService.class);
        OfflineBranchContextInterceptor interceptor =
                new OfflineBranchContextInterceptor(properties, worktreeManager, authorizationService);

        AuthSession session = new AuthSession(10L, "alice", "Alice", "USER", java.time.Instant.now().plusSeconds(3600));
        AuthContext.set(session);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/groups/1/offline/flows/document");
        request.addHeader(OfflineBranchContext.HEADER_NAME, "feature/a");
        request.setParameter("groupId", "2");
        request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("groupId", "1"));

        boolean allowed = interceptor.preHandle(request, new MockHttpServletResponse(), new Object());

        assertThat(allowed).isTrue();
        verify(authorizationService, never()).requireGroupAccess(Mockito.any(), anyLong());
        verify(worktreeManager, never()).findExistingWorktree(anyLong(), anyString());
        verify(worktreeManager, never()).resolveOrCreateWorktree(anyLong(), anyString());
    }

    @Test
    void preHandleBindsWorktreeAndAfterCompletionPopsWhenAuthorized() throws Exception {
        OfflineProperties properties = propertiesWithInitializedRepo(1L);
        Path worktreeDir = tempDir.resolve("wt-feature");
        Files.createDirectories(worktreeDir);
        GitWorktreeManager worktreeManager = Mockito.mock(GitWorktreeManager.class);
        GroupAuthorizationService authorizationService = Mockito.mock(GroupAuthorizationService.class);
        OfflineBranchContextInterceptor interceptor =
                new OfflineBranchContextInterceptor(properties, worktreeManager, authorizationService);

        AuthSession session = new AuthSession(10L, "alice", "Alice", "USER", java.time.Instant.now().plusSeconds(3600));
        AuthContext.set(session);
        when(authorizationService.requireGroupAccess(session, 1L))
                .thenReturn(new GroupAccessContext(session, 1L, "Group 1", "DEVELOPER", false, Set.of()));
        when(worktreeManager.findExistingWorktree(1L, "feature/a")).thenReturn(Optional.of(worktreeDir));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/groups/1/offline/flows/document");
        request.addHeader(OfflineBranchContext.HEADER_NAME, "feature/a");
        request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("groupId", "1"));

        boolean allowed = interceptor.preHandle(request, new MockHttpServletResponse(), new Object());

        assertThat(allowed).isTrue();
        assertThat(OfflineBranchContext.currentBranch(1L)).isEqualTo("feature/a");
        assertThat(OfflineBranchContext.currentWorktreePath(1L)).isEqualTo(worktreeDir);

        interceptor.afterCompletion(request, new MockHttpServletResponse(), new Object(), null);
        assertThat(OfflineBranchContext.currentBranch(1L)).isNull();
    }

    private OfflineProperties propertiesWithInitializedRepo(long groupId) throws Exception {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.toString());
        properties.setRepoDirPrefix("wb-data-");
        Path repo = properties.resolvePrimaryRepoPath(groupId);
        Files.createDirectories(repo.resolve(".git"));
        return properties;
    }
}
