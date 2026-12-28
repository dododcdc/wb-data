package com.wbdata.offline.repo.controller;

import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.service.AuthContextService;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.GlobalExceptionHandler;
import com.wbdata.offline.repo.service.GitCommandService;
import com.wbdata.offline.repo.service.OfflineRepoStatusService;
import com.wbdata.offline.service.OfflineFlowDependencyService;
import com.wbdata.offline.service.OfflineRepoTreeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OfflineRepoFlowPushContractTest {

    private GitCommandService gitCommandService;
    private OfflineRepoStatusService offlineRepoStatusService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        gitCommandService = Mockito.mock(GitCommandService.class);
        offlineRepoStatusService = Mockito.mock(OfflineRepoStatusService.class);
        OfflineRepoController controller = new OfflineRepoController(
                offlineRepoStatusService,
                Mockito.mock(OfflineRepoTreeService.class),
                gitCommandService,
                Mockito.mock(OfflineFlowDependencyService.class),
                Mockito.mock(AuthContextService.class)
        );
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                    @Override
                    public boolean supportsParameter(MethodParameter parameter) {
                        return parameter.getParameterType().equals(GroupAuthContext.class);
                    }

                    @Override
                    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                                  NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
                        String pathGroup = (String) webRequest.getAttribute(
                                "groupId", NativeWebRequest.SCOPE_REQUEST);
                        Long groupId = pathGroup != null ? Long.valueOf(pathGroup) : 7L;
                        return new GroupAuthContext(
                                new AuthSession(9L, "admin", "Admin", "SYSTEM_ADMIN", Instant.now().plusSeconds(3600)),
                                groupId,
                                "sim_uat"
                        );
                    }
                })
                .build();
    }

    @Test
    void commitCurrentFlow_parsesIncludePendingDeletionsAndReturnsPendingDeletionsAndCommittedFiles() throws Exception {
        when(gitCommandService.commitCurrentFlow(eq(7L), eq("_flows/a/flow.yaml"), eq("cleanup"), eq(true)))
                .thenReturn(new GitCommandService.CommitResult(
                        true, "当前任务版本提交成功",
                        List.of("_flows/a/flow.yaml", "_flows/b/flow.yaml"),
                        List.of("_flows/c/flow.yaml"),
                        "c".repeat(40)));

        mockMvc.perform(post("/api/v1/groups/7/offline/repo/commit/flow")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"flowPath\":\"_flows/a/flow.yaml\",\"message\":\"cleanup\",\"includePendingDeletions\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.success").value(true))
                .andExpect(jsonPath("$.data.committedFiles[0]").value("_flows/a/flow.yaml"))
                .andExpect(jsonPath("$.data.commitSha").value("c".repeat(40)))
                .andExpect(jsonPath("$.data.pendingDeletions[0]").value("_flows/c/flow.yaml"));

        when(gitCommandService.commitCurrentFlow(eq(7L), eq("_flows/a/flow.yaml"), eq("default"), eq(false)))
                .thenReturn(new GitCommandService.CommitResult(
                        true, "当前任务 版本提交成功", List.of("_flows/a/flow.yaml"), List.of("_flows/b/flow.yaml")));
        mockMvc.perform(post("/api/v1/groups/7/offline/repo/commit/flow")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"flowPath\":\"_flows/a/flow.yaml\",\"message\":\"default\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pendingDeletions[0]").value("_flows/b/flow.yaml"));

        verify(gitCommandService).commitCurrentFlow(7L, "_flows/a/flow.yaml", "default", false);
    }

    @Test
    void pushCurrentFlow_returnsRequiredContractFieldsOnSuccess() throws Exception {
        String sha = "a".repeat(40);
        when(gitCommandService.pushCurrentFlow(eq(7L), eq("_flows/a/flow.yaml"), eq(9L), any(), eq(false)))
                .thenReturn(new GitCommandService.PushResult(
                        true, "当前任务推送成功", "https://example.invalid/r.git", false, false,
                        true, "feature/x", sha, true, null));

        mockMvc.perform(post("/api/v1/groups/7/offline/repo/push/flow")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"flowPath\":\"_flows/a/flow.yaml\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data.pushed").value(true))
                .andExpect(jsonPath("$.data.branch").value("feature/x"))
                .andExpect(jsonPath("$.data.afterSha").value(sha))
                .andExpect(jsonPath("$.data.syncTriggered").value(true))
                .andExpect(jsonPath("$.data.warning").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.success").value(true));
    }

    @Test
    void pushCurrentFlow_passesCommitShaAndIncludePendingDeletionsToServiceAndRemoteDeleted200Contract() throws Exception {
        String sha = "b".repeat(40);
        when(gitCommandService.pushCurrentFlow(7L, "_flows/a/flow.yaml", 9L, sha, true))
                .thenReturn(new GitCommandService.PushResult(
                        true, "当前任务推送成功", "https://example.invalid/r.git", false, false,
                        true, "feature/x", "d".repeat(40), true, null));
        mockMvc.perform(post("/api/v1/groups/7/offline/repo/push/flow")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"flowPath\":\"_flows/a/flow.yaml\",\"commitSha\":\"" + sha
                                + "\",\"includePendingDeletions\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pushed").value(true))
                .andExpect(jsonPath("$.data.remoteDeleted").value(false));

        GitCommandService.PushResult deleted = new GitCommandService.PushResult(
                false, "远程仓库已不存在", "https://example.invalid/r.git", false, true,
                false, "feature/x", null, false, null);
        when(gitCommandService.push(7L, 9L)).thenReturn(deleted);
        when(gitCommandService.pushCurrentFlow(7L, "_flows/a/flow.yaml", 9L, null, false)).thenReturn(deleted);

        mockMvc.perform(post("/api/v1/groups/7/offline/repo/push")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"groupId\":7}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.pushed").value(false))
                .andExpect(jsonPath("$.data.success").value(false))
                .andExpect(jsonPath("$.data.remoteDeleted").value(true))
                .andExpect(jsonPath("$.data.message").value("远程仓库已不存在"));

        mockMvc.perform(post("/api/v1/groups/7/offline/repo/push/flow")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"flowPath\":\"_flows/a/flow.yaml\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.pushed").value(false))
                .andExpect(jsonPath("$.data.success").value(false))
                .andExpect(jsonPath("$.data.remoteDeleted").value(true));
    }

    @Test
    void repoStatus_returnsPendingDeletionsArrayInResultData() throws Exception {
        when(offlineRepoStatusService.getRepoStatus(7L)).thenReturn(
                new com.wbdata.offline.repo.dto.OfflineRepoStatusResponse(
                        7L, "/tmp/wb-data-7", true, true, true, false, true, true,
                        "feature/x", "b".repeat(40), "feat: test", java.time.Instant.now(),
                        List.of("_flows/旧任务/flow.yaml", ".wb-data/kestra-flows/旧任务.yaml")));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/groups/7/offline/repo/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.groupId").value(7))
                .andExpect(jsonPath("$.data.dirty").value(true))
                .andExpect(jsonPath("$.data.pendingDeletions[0]").value("_flows/旧任务/flow.yaml"))
                .andExpect(jsonPath("$.data.pendingDeletions[1]").value(".wb-data/kestra-flows/旧任务.yaml"));
    }

    @Test
    void pushCurrentFlow_failureReturnsNon2xxWithPlainChineseMessageNotDoubleEncodedJson() throws Exception {
        when(gitCommandService.pushCurrentFlow(eq(7L), eq("_flows/a/flow.yaml"), eq(9L), any(), eq(false)))
                .thenThrow(new ResponseStatusException(
                        HttpStatus.GATEWAY_TIMEOUT,
                        "无法连接远端仓库或读取分支超时，请检查网络后重试"));

        var result = mockMvc.perform(post("/api/v1/offline/repo/push/flow")
                        .param("groupId", "7")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"flowPath\":\"_flows/a/flow.yaml\"}"))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.code").value(504))
                .andExpect(jsonPath("$.message").value("无法连接远端仓库或读取分支超时，请检查网络后重试"))
                .andReturn();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("\\\"message\\\"").doesNotContain("Exception");
    }
}
