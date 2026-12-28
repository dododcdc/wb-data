package com.wbdata.offline.repo.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.service.AuthContextService;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.GlobalExceptionHandler;
import com.wbdata.offline.repo.controller.OfflineRepoController;
import com.wbdata.offline.service.OfflineFlowDependencyService;
import com.wbdata.offline.service.OfflineRepoTreeService;
import org.mockito.Mockito;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 包 A 返工测试公共基建：真实 git CLI + 本地裸库 + 真实 GitCommandService 的 standalone MockMvc。
 * 所有 HTTP 请求体用 Map 序列化，新字段（commitSha 等）走 JSON 字符串断言，
 * 确保测试文件在 b91c51a 未改 DTO/方法签名时也能编译并对原实现跑出真实行为红灯。
 */
final class OfflineGitTestSupport {

    static final ObjectMapper JSON = new ObjectMapper();

    private OfflineGitTestSupport() {
    }

    record GitResult(int exitCode, byte[] stdout, byte[] stderr) {
        String stdoutUtf8() {
            return new String(stdout, StandardCharsets.UTF_8);
        }

        String trimmed() {
            return stdoutUtf8().trim();
        }
    }

    static GitResult gitResult(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        if (dir != null) {
            cmd.add("-C");
            cmd.add(dir.toString());
        }
        cmd.addAll(List.of(args));
        Process process = new ProcessBuilder(cmd).start();
        AtomicReference<byte[]> errBytes = new AtomicReference<>(new byte[0]);
        Thread errReader = Thread.ofVirtual().start(() -> {
            try {
                errBytes.set(process.getErrorStream().readAllBytes());
            } catch (IOException ignored) {
                // test helper best-effort stderr drain
            }
        });
        byte[] out = process.getInputStream().readAllBytes();
        int exit = process.waitFor();
        errReader.join(5_000);
        return new GitResult(exit, out, errBytes.get());
    }

    static String git(Path repo, String... args) throws Exception {
        GitResult r = gitResult(repo, args);
        if (r.exitCode() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " failed (" + r.exitCode() + "): "
                    + r.stdoutUtf8() + new String(r.stderr(), StandardCharsets.UTF_8));
        }
        return r.trimmed();
    }

    static void write(Path repo, String relative, String content) throws Exception {
        Path file = repo.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    static boolean isAncestor(Path repo, String ancestor, String descendant) throws Exception {
        return gitResult(repo, "merge-base", "--is-ancestor", ancestor, descendant).exitCode() == 0;
    }

    static List<String> nulPaths(Path repo, String... args) throws Exception {
        GitResult r = gitResult(repo, args);
        if (r.exitCode() != 0) {
            throw new IllegalStateException("git failed: " + r.stdoutUtf8() + new String(r.stderr(), StandardCharsets.UTF_8));
        }
        String raw = r.stdoutUtf8();
        List<String> paths = new ArrayList<>();
        for (String token : raw.split("\u0000", -1)) {
            if (!token.isEmpty()) {
                paths.add(token);
            }
        }
        return paths;
    }

    static String remoteBranchSha(Path remoteGitDir, String branch) throws Exception {
        GitResult r = gitResult(remoteGitDir, "rev-parse", "--verify", "refs/heads/" + branch);
        return r.exitCode() == 0 ? r.trimmed() : null;
    }

    static MockMvc newMockMvc(GitCommandService gitService, OfflineRepoStatusService statusService) {
        OfflineRepoController controller = new OfflineRepoController(
                statusService,
                Mockito.mock(OfflineRepoTreeService.class),
                gitService,
                Mockito.mock(OfflineFlowDependencyService.class),
                Mockito.mock(AuthContextService.class)
        );
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                    @Override
                    public boolean supportsParameter(MethodParameter parameter) {
                        return parameter.getParameterType().equals(GroupAuthContext.class);
                    }

                    @Override
                    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                                  NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
                        String pathGroup = (String) webRequest.getAttribute("groupId", NativeWebRequest.SCOPE_REQUEST);
                        Long groupId = pathGroup != null ? Long.valueOf(pathGroup) : 1L;
                        return new GroupAuthContext(
                                new AuthSession(9L, "admin", "Admin", "SYSTEM_ADMIN", Instant.now().plusSeconds(3600)),
                                groupId,
                                "group1"
                        );
                    }
                })
                .build();
    }

    record HttpResp(int status, String rawBody, JsonNode json) {
        JsonNode data() {
            return json == null ? null : json.path("data");
        }

        boolean is2xx() {
            return status >= 200 && status < 300;
        }

        String message() {
            return json == null ? rawBody : json.path("message").asText("");
        }
    }

    static HttpResp postJson(MockMvc mvc, String url, Map<String, ?> body) throws Exception {
        String payload = JSON.writeValueAsString(body);
        try {
            MvcResult result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .post(url)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andReturn();
            String raw = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode tree = raw.isBlank() ? null : JSON.readTree(raw);
            return new HttpResp(result.getResponse().getStatus(), raw, tree);
        } catch (AssertionError err) {
            throw err;
        } catch (Exception ex) {
            throw new AssertionError("HTTP POST " + url + " 抛出未预期异常（期望正常 HTTP 响应）: " + ex, ex);
        }
    }

    static HttpResp getJson(MockMvc mvc, String url) throws Exception {
        MvcResult result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url))
                .andReturn();
        String raw = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode tree = raw.isBlank() ? null : JSON.readTree(raw);
        return new HttpResp(result.getResponse().getStatus(), raw, tree);
    }

    static HttpResp deleteJson(MockMvc mvc, String url, Map<String, ?> body) throws Exception {
        String payload = JSON.writeValueAsString(body);
        MvcResult result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .delete(url)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andReturn();
        String raw = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return new HttpResp(result.getResponse().getStatus(), raw, raw.isBlank() ? null : JSON.readTree(raw));
    }

    static HttpResp flowPushHttp(MockMvc mvc, String flowPath, String commitSha, Boolean includePendingDeletions) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("flowPath", flowPath);
        if (commitSha != null) {
            body.put("commitSha", commitSha);
        }
        if (includePendingDeletions != null) {
            body.put("includePendingDeletions", includePendingDeletions);
        }
        return postJson(mvc, "/api/v1/groups/1/offline/repo/push/flow", body);
    }

    static HttpResp flowCommitHttp(MockMvc mvc, String flowPath, String message, boolean includePendingDeletions) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("flowPath", flowPath);
        body.put("message", message);
        body.put("includePendingDeletions", includePendingDeletions);
        return postJson(mvc, "/api/v1/groups/1/offline/repo/commit/flow", body);
    }

    static void setPropertyIfPresent(Object target, String propertyName, Object value) throws Exception {
        String suffix = propertyName.substring(0, 1).toUpperCase() + propertyName.substring(1);
        String setterName = "set" + suffix;
        try {
            var method = target.getClass().getMethod(setterName, value.getClass());
            method.invoke(target, value);
            return;
        } catch (NoSuchMethodException missingSetter) {
            // b91c51a 尚无 gitPushBudgetSeconds setter：忽略设置，让行为断言自然跑出红灯
        }
        try {
            var method = target.getClass().getMethod(setterName, long.class);
            method.invoke(target, ((Number) value).longValue());
        } catch (NoSuchMethodException ignored) {
            // b91c51a 未提供该配置项
        }
    }

    static AssertionError unexpectedStatus(HttpResp resp) {
        return new AssertionError("非预期 HTTP 状态: " + resp.status() + ", body=" + resp.rawBody());
    }

    static void require2xx(HttpResp resp) {
        if (!resp.is2xx()) {
            throw unexpectedStatus(resp);
        }
    }

    static void requireStatus(HttpResp resp, int expected) {
        if (resp.status() != expected) {
            throw unexpectedStatus(resp);
        }
    }

    static ResponseStatusException rse(int status, String reason) {
        return new ResponseStatusException(org.springframework.http.HttpStatus.valueOf(status), reason);
    }
}
