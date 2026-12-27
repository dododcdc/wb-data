package com.wbdata.offline.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.service.AuthContextService;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.GlobalExceptionHandler;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.offline.config.OfflineKestraProperties;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.config.OfflineTransferProperties;
import com.wbdata.offline.controller.OfflineFlowController;
import com.wbdata.offline.dto.SaveOfflineFlowDocumentRequest;
import com.wbdata.offline.dto.SaveOfflineFlowRequest;
import com.wbdata.offline.execution.dto.DebugExecutionRequest;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.parameter.service.ExecutionParameterSnapshotRegistry;
import com.wbdata.offline.parameter.service.FlowParameterBindingAssembler;
import com.wbdata.offline.parameter.service.FlowParameterSnapshotStore;
import com.wbdata.offline.repo.service.OfflineRepoStatusService;
import com.wbdata.offline.repo.service.RepoLockManager;
import com.wbdata.offline.transfer.service.TransferConfigFileService;
import com.wbdata.offline.yaml.FlowYamlMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OfflineFlowTaskNameConsistencyTest {

    private static final String NAME_RULE_MESSAGE =
            "任务名称需以字母或数字开头，仅包含字母、数字、点、下划线和短横线";
    private static final String TOO_LONG_MESSAGE = "任务名称长度不能超过 100 个字符";
    private static final String CONSECUTIVE_DOTS_MESSAGE = "任务名称不能包含连续的点（..）";
    private static final String LEGACY_INVALID_ID_MESSAGE =
            "当前任务名称包含调度引擎不支持的字符，请将任务重命名为以字母或数字开头的英文标识后再执行";
    private static final String DUPLICATE_TASK_MESSAGE = "同名任务已存在，请更换任务名称";
    private static final String ID_MISMATCH_MESSAGE = "任务标识需与任务名称一致";
    private static final String TARGET_CONFLICT_MESSAGE = "目标位置已存在同名任务或目录，请更换名称";

    @org.junit.jupiter.api.io.TempDir
    Path tempDir;

    @Test
    void taskNameRuleMatchesKestraRegexHundredLimitConsecutiveDotsAndOrder() {
        for (String valid : List.of("daily_user_stats", "A1", "a.b", "a.b-c_1", "a".repeat(100))) {
            assertThat(OfflineFlowNameRules.isValidTaskName(valid)).as(valid).isTrue();
            assertThat(OfflineFlowNameRules.taskNameErrorMessage(valid)).as(valid).isNull();
        }
        for (String invalid : new String[]{
                null, "", " ", "用户日汇总统计", "-abc", ".abc", "a b", "_abc", "a".repeat(101), "abc\n",
                " leading", "trailing ", "a..b", "a..b..c"}) {
            assertThat(OfflineFlowNameRules.isValidTaskName(invalid)).as(String.valueOf(invalid)).isFalse();
        }
        assertThat(OfflineFlowNameRules.taskNameErrorMessage("a".repeat(101))).isEqualTo(TOO_LONG_MESSAGE);
        assertThat(OfflineFlowNameRules.taskNameErrorMessage("a".repeat(99) + ".."))
                .as("101 chars containing .. must hit length branch first")
                .isEqualTo(TOO_LONG_MESSAGE);
        assertThat(OfflineFlowNameRules.taskNameErrorMessage("a".repeat(98) + ".."))
                .as("100 chars containing .. must hit consecutive dots branch")
                .isEqualTo(CONSECUTIVE_DOTS_MESSAGE);
        assertThat(OfflineFlowNameRules.taskNameErrorMessage("a..b")).isEqualTo(CONSECUTIVE_DOTS_MESSAGE);
        assertThat(OfflineFlowNameRules.taskNameErrorMessage("")).isEqualTo(NAME_RULE_MESSAGE);
        assertThat(OfflineFlowNameRules.taskNameErrorMessage(" leading")).isEqualTo(NAME_RULE_MESSAGE);
    }

    static Stream<Arguments> invalidLeafNamesAndMessages() {
        return Stream.of(
                Arguments.of("用户日汇总统计", NAME_RULE_MESSAGE),
                Arguments.of("-abc", NAME_RULE_MESSAGE),
                Arguments.of(".abc", NAME_RULE_MESSAGE),
                Arguments.of("a b", NAME_RULE_MESSAGE),
                Arguments.of(" ", NAME_RULE_MESSAGE),
                Arguments.of("_abc", NAME_RULE_MESSAGE),
                Arguments.of("task$name", NAME_RULE_MESSAGE),
                Arguments.of(" leading", NAME_RULE_MESSAGE),
                Arguments.of("trailing ", NAME_RULE_MESSAGE),
                Arguments.of("a..b", CONSECUTIVE_DOTS_MESSAGE),
                Arguments.of("a..b..c", CONSECUTIVE_DOTS_MESSAGE),
                Arguments.of("a".repeat(101), TOO_LONG_MESSAGE),
                Arguments.of("a".repeat(99) + "..", TOO_LONG_MESSAGE)
        );
    }

    @ParameterizedTest
    @MethodSource("invalidLeafNamesAndMessages")
    void createDocumentRejectsInvalidNamesWith400ExactMessageAndZeroDiskOrIndexWrites(
            String name, String expectedMessage) throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        Map<String, String> before = filesSnapshot();

        assertThatThrownBy(() -> fixture.saveDocument(name))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(expectedMessage);
                });
        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(fixture.indexFixture.flows).isEmpty();

        String body = new ObjectMapper().writeValueAsString(Map.of(
                "path", "_flows/" + name + "/flow.yaml",
                "documentHash", "", "documentUpdatedAt", 0,
                "stages", List.of(), "edges", List.of(), "layout", Map.of(),
                "runtimeTimezone", "Asia/Shanghai"));
        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(expectedMessage));

        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(fixture.indexFixture.flows).isEmpty();
        assertThat(fixture.properties.resolveRepoPath(1L)).doesNotExist();
    }

    @Test
    void createDocumentAcceptsSingleDotAndHundredCharBoundaryNames() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();

        for (String valid : List.of("daily_user_stats", "A1", "a.b-c_1", "a.b", "a".repeat(100))) {
            String body = new ObjectMapper().writeValueAsString(Map.of(
                    "path", "_flows/" + valid + "/flow.yaml",
                    "documentHash", "", "documentUpdatedAt", 0,
                    "stages", List.of(), "edges", List.of(), "layout", Map.of(),
                    "runtimeTimezone", "Asia/Shanghai"));
            mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(200))
                    .andExpect(jsonPath("$.data.flowId").value(valid));
            Path yaml = fixture.properties.resolveRepoPath(1L).resolve("_flows/" + valid + "/flow.yaml");
            assertThat(yaml).isRegularFile();
            assertThat(Files.readString(yaml)).contains("id: " + valid);
        }
        assertThat(fixture.indexFixture.flows).hasSize(5)
                .allSatisfy(row -> assertThat(row.getFlowId())
                        .isIn("daily_user_stats", "A1", "a.b-c_1", "a.b", "a".repeat(100)));
    }

    @ParameterizedTest
    @MethodSource("invalidLeafNamesAndMessages")
    void moveFlowRejectsInvalidNewLeafNameWith400WithoutMovingFilesOrIndexWrites(
            String newName, String expectedMessage) throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        Path repo = fixture.properties.resolveRepoPath(1L);
        String sourceYaml = "id: old_name\nnamespace: pg-1\ntasks: []\n";
        writeFile(repo.resolve("_flows/old_name/flow.yaml"), sourceYaml);
        writeFile(repo.resolve("scripts/old_name/run.sh"), "echo 1\n");
        new OfflineKestraFlowFileService(fixture.properties).syncFlowFile(repo, "_flows/old_name/flow.yaml");
        fixture.indexFixture.indexService.onFlowSaved(
                1L, "_flows/old_name/flow.yaml", sourceYaml, repo.resolve("_flows/old_name/flow.yaml"));

        Map<String, String> before = filesSnapshot();
        List<String> indexBefore = indexSnapshot(fixture);
        clearInvocations(fixture.indexFixture.indexMapper);

        assertThatThrownBy(() -> fixture.contentService.moveFlow(
                1L, "_flows/old_name/flow.yaml", "_flows/" + newName + "/flow.yaml"))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(expectedMessage);
                });
        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(indexSnapshot(fixture)).isEqualTo(indexBefore);

        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(new ObjectMapper().writeValueAsString(Map.of(
                                "path", "_flows/old_name/flow.yaml",
                                "newPath", "_flows/" + newName + "/flow.yaml"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(expectedMessage));
        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(indexSnapshot(fixture)).isEqualTo(indexBefore);
        verify(fixture.indexFixture.indexMapper, never())
                .insert(any(com.wbdata.offline.entity.WbOfflineFlowIndex.class));
        assertThat(repo.resolve("_flows/old_name/flow.yaml")).isRegularFile();
    }

    @Test
    void consecutiveDotsOverHttpExactMessageLengthFirstAndSingleDotAllowed() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();

        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/a..b/flow.yaml","documentHash":"","documentUpdatedAt":0,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(CONSECUTIVE_DOTS_MESSAGE));
        assertThat(fixture.properties.resolveRepoPath(1L)).doesNotExist();
        assertThat(fixture.indexFixture.flows).isEmpty();

        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/a.b/flow.yaml","documentHash":"","documentUpdatedAt":0,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.flowId").value("a.b"));

        Path repo = fixture.properties.resolveRepoPath(1L);
        Map<String, String> beforeFailedMoves = filesSnapshot();
        List<String> indexBeforeFailedMoves = indexSnapshot(fixture);

        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/a.b/flow.yaml","newPath":"_flows/c..d/flow.yaml"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("任务名称不能包含连续的点（..）"));

        String overlongWithDots = "a".repeat(99) + "..";
        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(new ObjectMapper().writeValueAsString(Map.of(
                                "path", "_flows/" + overlongWithDots + "/flow.yaml",
                                "documentHash", "", "documentUpdatedAt", 0,
                                "stages", List.of(), "edges", List.of(), "layout", Map.of()))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(TOO_LONG_MESSAGE));
        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(new ObjectMapper().writeValueAsString(Map.of(
                                "path", "_flows/a.b/flow.yaml",
                                "newPath", "_flows/" + overlongWithDots + "/flow.yaml"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(TOO_LONG_MESSAGE));

        assertThat(filesSnapshot()).isEqualTo(beforeFailedMoves);
        assertThat(indexSnapshot(fixture)).isEqualTo(indexBeforeFailedMoves);

        // 单点 a.b 正常通过重命名
        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/a.b/flow.yaml","newPath":"_flows/a.b-c/flow.yaml"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
        assertThat(Files.readString(repo.resolve("_flows/a.b-c/flow.yaml"))).contains("id: 'a.b-c'");
        assertThat(Files.readString(repo.resolve(".wb-data/kestra-flows/a.b-c.yaml"))).contains("id: 'a.b-c'");

        // 真正的路径穿越仍拒绝，不落盘到仓库外
        Map<String, String> beforeTraversal = filesSnapshot();
        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/a.b-c/flow.yaml\",\"newPath\":\"../escaped_flow/flow.yaml\"}"))
                .andExpect(status().isBadRequest());
        assertThat(filesSnapshot()).isEqualTo(beforeTraversal);
        assertThat(tempDir.resolve("escaped_flow")).doesNotExist();
    }

    @Test
    void emptyLeafPathsRejectedBeforeNormalizationAndNeverWriteIntoParentDir() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        Path repo = fixture.properties.resolveRepoPath(1L);

        for (String badPath : List.of("_flows//flow.yaml", "_flows/parent//flow.yaml", "_flows/ /flow.yaml", "_flows/flow.yaml")) {
            String body = "{\"path\":\"" + badPath + "\",\"stages\":[],\"edges\":[],\"layout\":{},\"runtimeTimezone\":\"Asia/Shanghai\"}";
            mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(400))
                    .andExpect(jsonPath("$.message").value(NAME_RULE_MESSAGE));
            mvc.perform(put("/api/v1/groups/1/offline/flows/content")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"path\":\"" + badPath + "\",\"content\":\"id: x\\nnamespace: pg-1\\ntasks: []\\n\",\"contentHash\":\"h\",\"fileUpdatedAt\":0}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value(NAME_RULE_MESSAGE));
        }

        for (String badNewPath : List.of("", " ", "_flows//flow.yaml", "_flows/dir//flow.yaml", "_flows/flow.yaml")) {
            writeFile(repo.resolve("_flows/src_ok/flow.yaml"), "id: src_ok\nnamespace: pg-1\ntasks: []\n");
            Map<String, String> before = filesSnapshot();
            String json = new ObjectMapper().writeValueAsString(Map.of("path", "_flows/src_ok/flow.yaml", "newPath", badNewPath));
            mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                            .contentType(MediaType.APPLICATION_JSON).content(json))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value(NAME_RULE_MESSAGE));
            assertThat(filesSnapshot()).isEqualTo(before);
            assertThat(repo.resolve("_flows/flow.yaml")).doesNotExist();
            assertThat(repo.resolve("_flows/parent/flow.yaml")).doesNotExist();
            assertThat(repo.resolve("_flows/dir/flow.yaml")).doesNotExist();
        }
        assertThat(repo.resolve("_flows/flow.yaml")).doesNotExist();
        assertThat(repo.resolve("_flows/parent/flow.yaml")).doesNotExist();
        assertThat(fixture.indexFixture.flows).allSatisfy(row ->
                assertThat(row.getFlowPath()).isNotEqualTo("_flows/flow.yaml"));
    }

    @Test
    void blankTopLevelMovePathsAlsoReturnNameRuleMessageOverHttp() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        for (String body : List.of(
                "{\"path\":\"_flows/a/flow.yaml\",\"newPath\":\"\"}",
                "{\"path\":\"_flows/a/flow.yaml\",\"newPath\":\"   \"}",
                "{\"path\":\"_flows/a/flow.yaml\",\"newPath\":null}")) {
            mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(400))
                    .andExpect(jsonPath("$.message").value(NAME_RULE_MESSAGE));
        }
        for (String blankTarget : new String[]{"", null, "   "}) {
            assertThatThrownBy(() -> fixture.contentService.moveFlow(1L, "_flows/old/flow.yaml", blankTarget))
                    .satisfies(ex -> {
                        if (ex instanceof ResponseStatusException rse) {
                            assertThat(rse.getStatusCode().value()).isEqualTo(400);
                            assertThat(rse.getReason()).isEqualTo(NAME_RULE_MESSAGE);
                        } else {
                            assertThat(ex).isInstanceOf(IllegalArgumentException.class).hasMessage(NAME_RULE_MESSAGE);
                        }
                    });
        }
    }

    @Test
    void duplicateCreateWithFrontendCreateShapeRejected409WithoutOverwritingWhileSaveAndAutosaveWork() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        String createJson = """
                {"path":"_flows/dup_task/flow.yaml","documentHash":"","documentUpdatedAt":0,
                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai",
                 "dependencyConfig":{"dependencies":[],"failurePolicy":"CONTINUE","crossGroupDependency":"DENY"}}
                """;

        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON).content(createJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.flowId").value("dup_task"));

        Path repo = fixture.properties.resolveRepoPath(1L);
        Map<String, String> filesAfterFirstCreate = filesSnapshot();
        List<String> indexAfterFirst = indexSnapshot(fixture);
        clearInvocations(fixture.indexFixture.indexMapper);

        String secondCreateDifferentContent = """
                {"path":"_flows/dup_task/flow.yaml","documentHash":"","documentUpdatedAt":0,
                 "stages":[{"stageId":"s1","nodes":[{"taskId":"n1","scriptContent":"echo should_not_write","kind":"SHELL","scriptPath":"scripts/dup_task/n1.sh"}]}],
                 "edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai"}
                """;
        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON).content(secondCreateDifferentContent))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value(DUPLICATE_TASK_MESSAGE));

        assertThat(filesSnapshot()).isEqualTo(filesAfterFirstCreate);
        assertThat(repo.resolve(".wb-data/kestra-flows/dup_task.yaml")).isRegularFile();
        assertThat(Files.readString(repo.resolve(".wb-data/kestra-flows/dup_task.yaml")))
                .isEqualTo(Files.readString(repo.resolve("_flows/dup_task/flow.yaml")));
        assertThat(repo.resolve("scripts/dup_task/n1.sh")).doesNotExist();
        assertThat(fixture.indexFixture.flows).hasSize(1);
        assertThat(indexSnapshot(fixture)).isEqualTo(indexAfterFirst);
        verifyNoInteractions(fixture.indexFixture.indexMapper);

        String docJson = mvc.perform(get("/api/v1/groups/1/offline/flows/document")
                        .param("path", "_flows/dup_task/flow.yaml"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        var mapper = new ObjectMapper();
        String hash1 = mapper.readTree(docJson).path("data").path("documentHash").asText();
        long ts1 = mapper.readTree(docJson).path("data").path("documentUpdatedAt").asLong();
        assertThat(hash1).isNotBlank();

        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/dup_task/flow.yaml","documentHash":"%s","documentUpdatedAt":%d,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai",
                                 "dependencyConfig":{"dependencies":[],"failurePolicy":"PAUSE","crossGroupDependency":"ALLOW"}}
                                """.formatted(hash1, ts1)))
                .andExpect(status().isOk());

        String docJson2 = mvc.perform(get("/api/v1/groups/1/offline/flows/document")
                        .param("path", "_flows/dup_task/flow.yaml"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String hash2 = mapper.readTree(docJson2).path("data").path("documentHash").asText();
        long ts2 = mapper.readTree(docJson2).path("data").path("documentUpdatedAt").asLong();
        assertThat(hash2).isNotEqualTo(hash1);

        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/dup_task/flow.yaml","documentHash":"%s","documentUpdatedAt":%d,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai",
                                 "dependencyConfig":{"dependencies":[],"failurePolicy":"CONTINUE","crossGroupDependency":"ALLOW"}}
                                """.formatted(hash2, ts2)))
                .andExpect(status().isOk());

        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/dup_task/flow.yaml","documentHash":"%s","documentUpdatedAt":%d,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai",
                                 "dependencyConfig":{"dependencies":[],"failurePolicy":"PAUSE","crossGroupDependency":"ALLOW"}}
                                """.formatted(hash2, ts2)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("检测到文件已被修改，请先加载最新内容"));
    }

    @Test
    void rawYamlNewSaveRejectsMismatchedOrInvalidFlowIdAndInvalidLeafWithoutDiskWrites() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        Map<String, String> before = filesSnapshot();

        mvc.perform(put("/api/v1/groups/1/offline/flows/content")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/valid_leaf/flow.yaml\",\"content\":\"id: other_id\\nnamespace: pg-1\\ntasks: []\\n\",\"contentHash\":\"h1\",\"fileUpdatedAt\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(ID_MISMATCH_MESSAGE));
        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(fixture.indexFixture.flows).isEmpty();

        mvc.perform(put("/api/v1/groups/1/offline/flows/content")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/ok_name/flow.yaml\",\"content\":\"id: 中文id\\nnamespace: pg-1\\ntasks: []\\n\",\"contentHash\":\"h1\",\"fileUpdatedAt\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(NAME_RULE_MESSAGE));
        mvc.perform(put("/api/v1/groups/1/offline/flows/content")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/ok_name/flow.yaml\",\"content\":\"id: a..b\\nnamespace: pg-1\\ntasks: []\\n\",\"contentHash\":\"h1\",\"fileUpdatedAt\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(CONSECUTIVE_DOTS_MESSAGE));
        mvc.perform(put("/api/v1/groups/1/offline/flows/content")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/中文任务/flow.yaml\",\"content\":\"id: valid_id\\nnamespace: pg-1\\ntasks: []\\n\",\"contentHash\":\"h1\",\"fileUpdatedAt\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(NAME_RULE_MESSAGE));
        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(fixture.indexFixture.flows).isEmpty();

        mvc.perform(put("/api/v1/groups/1/offline/flows/content")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/valid_leaf/flow.yaml\",\"content\":\"id: valid_leaf\\nnamespace: pg-1\\ntasks: []\\n\",\"contentHash\":\"h1\",\"fileUpdatedAt\":0}"))
                .andExpect(status().isOk());

        Path flowFile = fixture.properties.resolveRepoPath(1L).resolve("_flows/valid_leaf/flow.yaml");
        var current = fixture.contentService.getFlowContent(1L, "_flows/valid_leaf/flow.yaml");
        mvc.perform(put("/api/v1/groups/1/offline/flows/content")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(new ObjectMapper().writeValueAsString(Map.of(
                                "path", "_flows/valid_leaf/flow.yaml",
                                "content", "id: valid_leaf\nnamespace: pg-1\ndescription: updated\n",
                                "contentHash", current.contentHash(),
                                "fileUpdatedAt", current.fileUpdatedAt()))))
                .andExpect(status().isOk());
        assertThat(flowFile).isRegularFile();
    }

    @Test
    void saveExistingLegacyInvalidIdYamlRejectedBeforeDiskMutation() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        var saved = fixture.saveDocument("valid_before");
        Path repo = fixture.properties.resolveRepoPath(1L);
        Path flowFile = repo.resolve("_flows/valid_before/flow.yaml");
        String originalContent = Files.readString(flowFile);
        String legacyContent = originalContent.replaceFirst("id: valid_before", "id: 旧中文id");
        Files.writeString(flowFile, legacyContent);
        Map<String, String> before = filesSnapshot();
        List<String> indexBefore = indexSnapshot(fixture);

        assertThatThrownBy(() -> fixture.contentService.saveFlowContent(
                new SaveOfflineFlowRequest(1L, "_flows/valid_before/flow.yaml", legacyContent, null, 0L)))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(LEGACY_INVALID_ID_MESSAGE);
                });
        assertThat(filesSnapshot()).isEqualTo(before);

        // 正常保存/自动保存（非空 documentHash）携带非法存量 id 也在落盘前拒绝
        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/valid_before/flow.yaml","documentHash":"nonempty-hash","documentUpdatedAt":1,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(LEGACY_INVALID_ID_MESSAGE));
        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(indexSnapshot(fixture)).isEqualTo(indexBefore);
        assertThat(saved.flowId()).isEqualTo("valid_before");
    }

    @Test
    void moveFlowConflictReturnsPureChineseWithoutInternalEnglishTerms() throws Exception {
        Fixture fixture = new Fixture(tempDir, false);
        MockMvc mvc = fixture.mvc();
        Path repo = fixture.properties.resolveRepoPath(1L);
        writeFile(repo.resolve("_flows/source_task/flow.yaml"), "id: source_task\nnamespace: pg-1\ntasks: []\n");
        writeFile(repo.resolve("_flows/taken_task/flow.yaml"), "id: taken_task\nnamespace: pg-1\ntasks: []\n");
        Map<String, String> before = filesSnapshot();

        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/source_task/flow.yaml\",\"newPath\":\"_flows/taken_task/flow.yaml\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(TARGET_CONFLICT_MESSAGE));
        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(TARGET_CONFLICT_MESSAGE).doesNotContain("scripts", "Kestra", "mirror", "transfers");

        writeFile(repo.resolve("_flows/other/dest_task/flow.yaml"), "id: other_task\nnamespace: pg-1\ntasks: []\n");
        Map<String, String> beforeMirrorConflict = filesSnapshot();
        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/source_task/flow.yaml\",\"newPath\":\"_flows/sub/dest_task/flow.yaml\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("目标任务标识与其他任务冲突，请更换任务名称"));
        assertThat(filesSnapshot()).isEqualTo(beforeMirrorConflict);
    }

    @Test
    void chineseParentFolderWithEnglishLeafSaveAndAutosaveSucceedWhileChineseLeafRejected() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        String parentCnPath = "_flows/中文目录/valid_task/flow.yaml";

        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"" + parentCnPath + "\",\"documentHash\":\"\",\"documentUpdatedAt\":0,"
                                + "\"stages\":[],\"edges\":[],\"layout\":{},\"runtimeTimezone\":\"Asia/Shanghai\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.flowId").value("valid_task"))
                .andExpect(jsonPath("$.data.path").value(parentCnPath));

        var current = fixture.documentService.getFlowDocument(1L, parentCnPath);
        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(new ObjectMapper().writeValueAsString(Map.of(
                                "path", parentCnPath,
                                "documentHash", current.documentHash(),
                                "documentUpdatedAt", current.documentUpdatedAt(),
                                "stages", List.of(), "edges", List.of(), "layout", Map.of(),
                                "runtimeTimezone", "Asia/Shanghai"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.flowId").value("valid_task"));

        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/中文目录/中文新任务/flow.yaml\",\"documentHash\":\"\",\"documentUpdatedAt\":0,"
                                + "\"stages\":[],\"edges\":[],\"layout\":{},\"runtimeTimezone\":\"Asia/Shanghai\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(NAME_RULE_MESSAGE));

        assertThatThrownBy(() -> fixture.contentService.moveFlow(1L, parentCnPath, "_flows/中文目录/中文叶子/flow.yaml"))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(NAME_RULE_MESSAGE);
                });
        assertThat(fixture.properties.resolveRepoPath(1L).resolve(parentCnPath)).isRegularFile();
        assertThat(fixture.properties.resolveRepoPath(1L).resolve("_flows/中文目录/中文叶子")).doesNotExist();
        assertThat(fixture.properties.resolveRepoPath(1L).resolve("_flows/中文目录/中文新任务")).doesNotExist();

        fixture.contentService.moveFlow(1L, parentCnPath, "_flows/中文目录/valid_task_2/flow.yaml");
        Path repo = fixture.properties.resolveRepoPath(1L);
        assertThat(Files.readString(repo.resolve("_flows/中文目录/valid_task_2/flow.yaml")))
                .contains("id: 'valid_task_2'");
        assertThat(Files.readString(repo.resolve(".wb-data/kestra-flows/valid_task_2.yaml")))
                .contains("id: 'valid_task_2'");
        assertThat(repo.resolve(".wb-data/kestra-flows/valid_task.yaml")).doesNotExist();
        assertThat(fixture.documentService.getFlowDocument(1L, "_flows/中文目录/valid_task_2/flow.yaml").flowId())
                .isEqualTo("valid_task_2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"lf", "crlf"})
    void legacyChineseFlowRenameRewritesBothYamlIdsAndPreservesEveryOtherByte(String lineEnding) throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        String nl = "crlf".equals(lineEnding) ? "\r\n" : "\n";
        String original = String.join(nl, List.of(
                "# 顶部注释 😀 中文保留",
                "---",
                "namespace: pg-1",
                "id: '旧中文名'  # 行尾注释也要保留",
                "description: \"中文描述：不要重排\"",
                "labels:",
                "  owner: 张三",
                "tasks:",
                "  - id: node_1",
                "    type: io.kestra.plugin.scripts.shell.Commands",
                "    namespaceFiles:",
                "      enabled: true",
                "      include:",
                "        - scripts/旧中文名/node_1.sh",
                "    commands:",
                "      - 'echo \"id: nested_not_top\"'",
                ""
        ));
        Path repo = fixture.properties.resolveRepoPath(1L);
        writeFile(repo.resolve("_flows/旧中文名/flow.yaml"), original);
        writeFile(repo.resolve("_flows/旧中文名/.layout.json"), "{\"node_1\": {\"x\": 1, \"y\": 2}}\n");
        writeFile(repo.resolve("scripts/旧中文名/node_1.sh"), "echo 'id: script内容不变'\n");
        new OfflineKestraFlowFileService(fixture.properties).syncFlowFile(repo, "_flows/旧中文名/flow.yaml");
        fixture.indexFixture.indexService.onFlowSaved(
                1L, "_flows/旧中文名/flow.yaml", original, repo.resolve("_flows/旧中文名/flow.yaml"));
        assertThat(fixture.indexFixture.flows).anySatisfy(row -> assertThat(row.getFlowId()).isEqualTo("旧中文名"));

        fixture.contentService.moveFlow(1L, "_flows/旧中文名/flow.yaml", "_flows/valid_task_1/flow.yaml");

        String expected = original.replace("id: '旧中文名'", "id: 'valid_task_1'")
                .replace("scripts/旧中文名/", "scripts/valid_task_1/");
        Path newFlowFile = repo.resolve("_flows/valid_task_1/flow.yaml");
        assertThat(Files.readString(newFlowFile, StandardCharsets.UTF_8)).isEqualTo(expected);
        assertThat(Files.readString(repo.resolve(".wb-data/kestra-flows/valid_task_1.yaml"), StandardCharsets.UTF_8))
                .isEqualTo(expected);
        assertThat(repo.resolve(".wb-data/kestra-flows/旧中文名.yaml")).doesNotExist();
        assertThat(repo.resolve("_flows/旧中文名")).doesNotExist();
        assertThat(Files.readString(repo.resolve("_flows/valid_task_1/.layout.json")))
                .isEqualTo("{\"node_1\": {\"x\": 1, \"y\": 2}}\n");
        assertThat(Files.readString(repo.resolve("scripts/valid_task_1/node_1.sh")))
                .isEqualTo("echo 'id: script内容不变'\n");

        assertThat(fixture.indexFixture.flows).hasSize(1).allSatisfy(row -> {
            assertThat(row.getFlowPath()).isEqualTo("_flows/valid_task_1/flow.yaml");
            assertThat(row.getFlowId()).isEqualTo("valid_task_1");
        });
        assertThat(fixture.indexFixture.indexService.findByGroupAndFlowId(1L, "旧中文名")).isNull();
        assertThat(fixture.documentService.getFlowDocument(1L, "_flows/valid_task_1/flow.yaml").flowId())
                .isEqualTo("valid_task_1");
        assertThat(fixture.contentService.getFlowContent(1L, "_flows/valid_task_1/flow.yaml").content())
                .isEqualTo(expected);
    }

    @Test
    void renameWithDoubleQuotedIdAndNumericLikeNewNameStaysString() throws Exception {
        Fixture fixture = new Fixture(tempDir, false);
        Path repo = fixture.properties.resolveRepoPath(1L);
        writeFile(repo.resolve("_flows/old_dir/flow.yaml"), "id: \"old-id\"\nnamespace: pg-1\ntasks: []\n");
        fixture.contentService.moveFlow(1L, "_flows/old_dir/flow.yaml", "_flows/123/flow.yaml");
        assertThat(Files.readString(repo.resolve("_flows/123/flow.yaml")))
                .isEqualTo("id: '123'\nnamespace: pg-1\ntasks: []\n");

        fixture.contentService.moveFlow(1L, "_flows/123/flow.yaml", "_flows/plain_id-1.x/flow.yaml");
        assertThat(Files.readString(repo.resolve("_flows/plain_id-1.x/flow.yaml")))
                .isEqualTo("id: 'plain_id-1.x'\nnamespace: pg-1\ntasks: []\n");

        writeFile(repo.resolve("_flows/old_plain/flow.yaml"), "id: old_plain\nnamespace: pg-1\ntasks: []\n");
        fixture.contentService.moveFlow(1L, "_flows/old_plain/flow.yaml", "_flows/12345/flow.yaml");
        String numericYaml = Files.readString(repo.resolve("_flows/12345/flow.yaml"));
        assertThat(numericYaml).isEqualTo("id: '12345'\nnamespace: pg-1\ntasks: []\n");
        assertThat(FlowYamlMapper.parse(numericYaml).requireId()).isEqualTo("12345");
    }

    @Test
    void legacyInvalidChineseIdBlockedBeforeKestraAndSelfRescuesAfterRename() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        Path repo = fixture.properties.resolveRepoPath(1L);
        String legacyYaml = """
                id: 用户日汇总统计
                namespace: pg-1
                tasks:
                  - id: node_1
                    type: io.kestra.plugin.scripts.shell.Commands
                    namespaceFiles:
                      enabled: true
                      include:
                        - scripts/用户日汇总统计/node_1.sh
                    commands:
                      - bash scripts/用户日汇总统计/node_1.sh
                """;
        writeFile(repo.resolve("_flows/用户日汇总统计/flow.yaml"), legacyYaml);
        writeFile(repo.resolve("scripts/用户日汇总统计/node_1.sh"), "echo hello\n");
        new OfflineKestraFlowFileService(fixture.properties).syncFlowFile(repo, "_flows/用户日汇总统计/flow.yaml");
        fixture.indexFixture.indexService.onFlowSaved(
                1L, "_flows/用户日汇总统计/flow.yaml", legacyYaml, repo.resolve("_flows/用户日汇总统计/flow.yaml"));

        KestraClient kestraClient = mock(KestraClient.class);
        OfflineExecutionService executionService = executionService(fixture.properties, kestraClient);
        DebugExecutionRequest legacyDebugRequest = new DebugExecutionRequest(
                1L, "_flows/用户日汇总统计/flow.yaml", legacyYaml,
                List.of(), "ALL", Map.of(), null, null);

        assertThatThrownBy(() -> executionService.createDebugExecution(legacyDebugRequest, 7L))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(LEGACY_INVALID_ID_MESSAGE);
                    assertThat(ex.getReason()).doesNotContain("Flow", "flow.yaml", "{");
                });
        verifyNoKestraMutations(kestraClient);

        fixture.contentService.moveFlow(1L, "_flows/用户日汇总统计/flow.yaml", "_flows/valid_task_1/flow.yaml");

        Path movedFile = repo.resolve("_flows/valid_task_1/flow.yaml");
        String movedYaml = Files.readString(movedFile, StandardCharsets.UTF_8);
        assertThat(FlowYamlMapper.parseTree(movedYaml).get("id").asText()).isEqualTo("valid_task_1");
        assertThat(Files.readString(repo.resolve(".wb-data/kestra-flows/valid_task_1.yaml"), StandardCharsets.UTF_8))
                .contains("id: 'valid_task_1'");
        assertThat(fixture.indexFixture.flows).anySatisfy(row -> {
            assertThat(row.getFlowId()).isEqualTo("valid_task_1");
            assertThat(row.getFlowPath()).isEqualTo("_flows/valid_task_1/flow.yaml");
        }).allSatisfy(row -> assertThat(row.getFlowId()).isEqualTo("valid_task_1"));

        KestraExecutionSnapshot execStub = new KestraExecutionSnapshot(
                "exec-legacy-1", "ns", "valid_task_1", "RUNNING", null,
                Instant.now(), null, null, List.of(), Map.of(), Map.of(), Map.of(), null, null, null);
        when(kestraClient.createExecution(anyString(), anyString())).thenReturn(execStub);

        var response = executionService.createDebugExecution(
                new DebugExecutionRequest(1L, "_flows/valid_task_1/flow.yaml", movedYaml,
                        List.of(), "ALL", Map.of(), null, null),
                7L);
        assertThat(response.executionId()).isEqualTo("exec-legacy-1");

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(kestraClient).upsertFlow(payload.capture());
        assertThat(FlowYamlMapper.parseTree(payload.getValue()).get("id").asText()).isEqualTo("valid_task_1");
        assertThat(payload.getValue()).doesNotContain("用户日汇总统计");
        verify(kestraClient).createExecution(anyString(), org.mockito.ArgumentMatchers.eq("valid_task_1"));
    }

    @Test
    void httpEndpointsReturn400WithExactChineseMessageAndMoveSuccessKeepsResultShape() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();

        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/用户日汇总统计/flow.yaml","documentHash":"","documentUpdatedAt":0,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(NAME_RULE_MESSAGE));
        assertThat(fixture.properties.resolveRepoPath(1L)).doesNotExist();
        assertThat(fixture.indexFixture.flows).isEmpty();

        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/daily_user_stats/flow.yaml","documentHash":"","documentUpdatedAt":0,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.flowId").value("daily_user_stats"));

        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/daily_user_stats/flow.yaml\",\"newPath\":\"_flows/-bad/flow.yaml\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(NAME_RULE_MESSAGE));

        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/daily_user_stats/flow.yaml\",\"newPath\":\"_flows/A1/flow.yaml\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
    }

    static Stream<Arguments> p11InvalidCreateRawPaths() {
        return Stream.of(
                Arguments.of("_flows/pfalse/q/../flow.yaml", CONSECUTIVE_DOTS_MESSAGE),
                Arguments.of("_flows/check1/sub/./flow.yaml", NAME_RULE_MESSAGE),
                Arguments.of("_flows/a//flow.yaml", NAME_RULE_MESSAGE),
                Arguments.of("_flows/parent/./child/flow.yaml", "任务路径不合法"),
                Arguments.of("_flows/parent/../child/flow.yaml", "任务路径不合法"),
                Arguments.of("_flows//parent/child/flow.yaml", "任务路径不合法"),
                Arguments.of("_flows/中文目录/", "任务路径不合法"),
                Arguments.of("_flows/中文目录", "任务路径不合法"),
                Arguments.of("_flows\\win\\flow.yaml", "任务路径不合法"),
                Arguments.of("_flows/" + " ".repeat(101) + "/flow.yaml", TOO_LONG_MESSAGE),
                Arguments.of("_flows/a..b /flow.yaml", CONSECUTIVE_DOTS_MESSAGE),
                Arguments.of("_flows/../flow.yaml", CONSECUTIVE_DOTS_MESSAGE),
                Arguments.of("_flows/./flow.yaml", NAME_RULE_MESSAGE),
                Arguments.of("../flow.yaml", CONSECUTIVE_DOTS_MESSAGE)
        );
    }

    @ParameterizedTest
    @MethodSource("p11InvalidCreateRawPaths")
    void createAndContentSaveRejectRawDotSegmentsWithExactMessageAndZeroWrites(String rawPath, String expectedMessage)
            throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        fixture.saveDocument("seed_task");
        Map<String, String> before = filesSnapshot();
        List<String> indexBefore = indexSnapshot(fixture);
        clearInvocations(fixture.indexFixture.indexMapper);
        ObjectMapper mapper = new ObjectMapper();

        String docBody = mapper.writeValueAsString(Map.of(
                "path", rawPath, "documentHash", "", "documentUpdatedAt", 0,
                "stages", List.of(), "edges", List.of(), "layout", Map.of(), "runtimeTimezone", "Asia/Shanghai"));
        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON).content(docBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(expectedMessage));

        String contentBody = mapper.writeValueAsString(Map.of(
                "path", rawPath, "content", "id: seed_task\nnamespace: pg-1\ntasks: []\n",
                "contentHash", "abc", "fileUpdatedAt", 1));
        mvc.perform(put("/api/v1/groups/1/offline/flows/content")
                        .contentType(MediaType.APPLICATION_JSON).content(contentBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(expectedMessage));

        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(indexSnapshot(fixture)).isEqualTo(indexBefore);
        verifyNoInteractions(fixture.indexFixture.indexMapper);
    }

    static Stream<Arguments> p11InvalidMoveTargets() {
        return Stream.of(
                Arguments.of("_flows/new_target/../flow.yaml", CONSECUTIVE_DOTS_MESSAGE),
                Arguments.of("_flows/new_target/./flow.yaml", NAME_RULE_MESSAGE),
                Arguments.of("../flow.yaml", CONSECUTIVE_DOTS_MESSAGE),
                Arguments.of("./flow.yaml", NAME_RULE_MESSAGE),
                Arguments.of("/../flow.yaml", CONSECUTIVE_DOTS_MESSAGE),
                Arguments.of("/./flow.yaml", NAME_RULE_MESSAGE),
                Arguments.of("_flows/" + " ".repeat(101) + "/flow.yaml", TOO_LONG_MESSAGE),
                Arguments.of("_flows/a..b /flow.yaml", CONSECUTIVE_DOTS_MESSAGE),
                Arguments.of("_flows/parent/../ok_name/flow.yaml", "任务路径不合法"),
                Arguments.of("_flows/", "任务路径不合法")
        );
    }

    @ParameterizedTest
    @MethodSource("p11InvalidMoveTargets")
    void moveNewPathRejectsRawDotSegmentsBeforeNormalizationAndPreservesSource(String newPath, String expectedMessage)
            throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        fixture.saveDocument("src_ok");
        Map<String, String> before = filesSnapshot();
        List<String> indexBefore = indexSnapshot(fixture);
        clearInvocations(fixture.indexFixture.indexMapper);
        ObjectMapper mapper = new ObjectMapper();

        String body = mapper.writeValueAsString(Map.of("path", "_flows/src_ok/flow.yaml", "newPath", newPath));
        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(expectedMessage));

        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(indexSnapshot(fixture)).isEqualTo(indexBefore);
        verifyNoInteractions(fixture.indexFixture.indexMapper);
    }

    @Test
    void moveSourceLegacyChinesePathSelfRescuesWhilePunctuationChineseParentCreateSave200() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        Path repo = fixture.properties.resolveRepoPath(1L);
        String legacyYaml = "# 顶部注释\nid: '历史中文任务'\nnamespace: pg-1\ndescription: \"保留\"\ntasks: []\n";
        Path legacyFile = repo.resolve("_flows/历史中文任务/flow.yaml");
        Path legacyMirror = repo.resolve(".wb-data/kestra-flows/历史中文任务.yaml");
        writeFile(legacyFile, legacyYaml);
        writeFile(legacyMirror, legacyYaml);
        fixture.indexFixture.indexService.onFlowSaved(1L, "_flows/历史中文任务/flow.yaml", legacyYaml, legacyFile);

        ObjectMapper mapper = new ObjectMapper();
        String moveBody = mapper.writeValueAsString(Map.of(
                "path", "_flows/历史中文任务/flow.yaml", "newPath", "_flows/rescued_from_chinese/flow.yaml"));
        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON).content(moveBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        Path rescuedMain = repo.resolve("_flows/rescued_from_chinese/flow.yaml");
        Path rescuedMirror = repo.resolve(".wb-data/kestra-flows/rescued_from_chinese.yaml");
        assertThat(legacyFile).doesNotExist();
        assertThat(legacyMirror).doesNotExist();
        assertThat(Files.readString(rescuedMain)).isEqualTo(Files.readString(rescuedMirror));
        assertThat(FlowYamlMapper.parse(Files.readString(rescuedMain)).getId()).isEqualTo("rescued_from_chinese");

        String punctPath = "_flows/模拟验收(组).甲-乙/daily_stats/flow.yaml";
        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/模拟验收(组).甲-乙/daily_stats/flow.yaml","documentHash":"","documentUpdatedAt":0,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai",
                                 "dependencyConfig":{"dependencies":[],"failurePolicy":"PAUSE","crossGroupDependency":"ALLOW"}}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.flowId").value("daily_stats"));

        String docJson = mvc.perform(get("/api/v1/groups/1/offline/flows/document").param("path", punctPath))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String hash1 = mapper.readTree(docJson).path("data").path("documentHash").asText();
        long ts1 = mapper.readTree(docJson).path("data").path("documentUpdatedAt").asLong();
        assertThat(hash1).isNotBlank();

        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/模拟验收(组).甲-乙/daily_stats/flow.yaml","documentHash":"%s","documentUpdatedAt":%d,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai",
                                 "dependencyConfig":{"dependencies":[],"failurePolicy":"CONTINUE","crossGroupDependency":"ALLOW"}}
                                """.formatted(hash1, ts1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }

    static Stream<Arguments> blockScalarRenameCases() {
        return Stream.of(
                Arguments.of("id: |-", List.of("  block_old"), "\n"),
                Arguments.of("id: >-", List.of("  block_old"), "\n"),
                Arguments.of("id: |", List.of("  block_old"), "\n"),
                Arguments.of("id: |", List.of("  block_old"), "\r\n"),
                Arguments.of("id: | # 行内注释", List.of("  block_old"), "\n"),
                Arguments.of("id: | # 行内注释", List.of("  block_old"), "\r\n"),
                Arguments.of("id: |-", List.of("  block_old"), "\r\n"),
                Arguments.of("id: >-", List.of("  block_old"), "\r\n")
        );
    }

    @ParameterizedTest
    @MethodSource("blockScalarRenameCases")
    void blockScalarAndInlineIdRenameProducesSingleQuotedStringIdAndPreservesBytes(
            String idHeader, List<String> blockValueLines, String lineSep) throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        String prefix = "# 顶部注释 😀 保留" + lineSep;
        List<String> suffixLines = List.of("namespace: review.dprobe", "description: \"原描述不改\"", "tasks: []");
        String original = prefix + idHeader + lineSep
                + String.join(lineSep, blockValueLines) + lineSep
                + String.join(lineSep, suffixLines) + lineSep;
        String newName = "block_new_name";
        String expectedCommentSuffix = idHeader.contains(" #") ? idHeader.substring(idHeader.indexOf(" #")) : "";
        String expected = prefix + "id: '" + newName + "'" + expectedCommentSuffix + lineSep
                + String.join(lineSep, suffixLines) + lineSep;

        Path repo = fixture.properties.resolveRepoPath(1L);
        Path oldFile = repo.resolve("_flows/old_block_task/flow.yaml");
        writeFile(oldFile, original);
        writeFile(repo.resolve(".wb-data/kestra-flows/old_block_task.yaml"), original);

        ObjectMapper mapper = new ObjectMapper();
        String moveBody = mapper.writeValueAsString(Map.of(
                "path", "_flows/old_block_task/flow.yaml", "newPath", "_flows/" + newName + "/flow.yaml"));
        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON).content(moveBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        Path newMain = repo.resolve("_flows/" + newName + "/flow.yaml");
        Path newMirror = repo.resolve(".wb-data/kestra-flows/" + newName + ".yaml");
        String mainText = Files.readString(newMain, StandardCharsets.UTF_8);
        String mirrorText = Files.readString(newMirror, StandardCharsets.UTF_8);
        assertThat(mainText).isEqualTo(expected);
        assertThat(mirrorText).isEqualTo(expected);
        assertThat(FlowYamlMapper.parse(mainText).getId()).isEqualTo(newName);
        assertThat(FlowYamlMapper.parse(mirrorText).getId()).isEqualTo(newName);
        assertThat(FlowYamlMapper.parseTree(mainText).get("id").isTextual()).isTrue();
        assertThat(FlowYamlMapper.parseTree(mainText).get("namespace").asText()).isEqualTo("review.dprobe");
        if (lineSep.equals("\n")) {
            assertThat(mainText).doesNotContain("\r");
        } else {
            assertThat(mainText.replace("\r\n", "")).doesNotContain("\n");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"12345", "true", "on", "yes", "null"})
    void specialScalarLikeNewNamesAlwaysSingleQuotedAndStringTyped(String special) throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        Path repo = fixture.properties.resolveRepoPath(1L);
        String original = "# 注释保留\nid: old_task\nnamespace: pg-1\ntasks: []\n";
        writeFile(repo.resolve("_flows/old_task/flow.yaml"), original);

        ObjectMapper mapper = new ObjectMapper();
        String moveBody = mapper.writeValueAsString(Map.of(
                "path", "_flows/old_task/flow.yaml", "newPath", "_flows/" + special + "/flow.yaml"));
        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON).content(moveBody))
                .andExpect(status().isOk());

        Path newMain = repo.resolve("_flows/" + special + "/flow.yaml");
        Path newMirror = repo.resolve(".wb-data/kestra-flows/" + special + ".yaml");
        String expected = "# 注释保留\nid: '" + special + "'\nnamespace: pg-1\ntasks: []\n";
        String mainText = Files.readString(newMain, StandardCharsets.UTF_8);
        assertThat(mainText).isEqualTo(expected);
        assertThat(Files.readString(newMirror, StandardCharsets.UTF_8)).isEqualTo(expected);
        assertThat(FlowYamlMapper.parse(mainText).getId()).isEqualTo(special);
        assertThat(FlowYamlMapper.parseTree(mainText).get("id").isTextual()).isTrue();
        assertThat(FlowYamlMapper.parseTree(mainText).get("id").asText()).isEqualTo(special);
    }

    @Test
    void moveVerificationFailureRollsBackAllFilesMirrorsAndKeepsOldIndexViaHttp() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        Path repo = fixture.properties.resolveRepoPath(1L);
        String dupIdYaml = "# dup id 测试\nid: first_legacy\nnamespace: pg-1\nid: second_legacy\ntasks: []\n";
        Path oldFile = repo.resolve("_flows/dup_old/flow.yaml");
        writeFile(oldFile, dupIdYaml);
        writeFile(repo.resolve(".wb-data/kestra-flows/dup_old.yaml"), dupIdYaml);
        fixture.indexFixture.indexService.onFlowSaved(1L, "_flows/dup_old/flow.yaml", dupIdYaml, oldFile);

        Map<String, String> before = filesSnapshot();
        List<String> indexBefore = indexSnapshot(fixture);
        assertThat(indexBefore).isNotEmpty();
        clearInvocations(fixture.indexFixture.indexMapper);

        ObjectMapper mapper = new ObjectMapper();
        String moveBody = mapper.writeValueAsString(Map.of(
                "path", "_flows/dup_old/flow.yaml", "newPath", "_flows/dup_new/flow.yaml"));
        var result = mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON).content(moveBody))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isNotEqualTo(200);
        assertThat(mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("code").asInt()).isNotEqualTo(200);

        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(indexSnapshot(fixture)).isEqualTo(indexBefore);
        verifyNoInteractions(fixture.indexFixture.indexMapper);
        assertThat(indexBefore.stream().anyMatch(s -> s.contains("dup_old"))).isTrue();
    }

    @Test
    void indexProjectorOnFlowMovedRejectsUnparseableYamlWithoutMutatingIndex() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        fixture.saveDocument("old_task");
        List<String> indexBefore = indexSnapshot(fixture);
        Path badFile = tempDir.resolve("outside_bad_flow.yaml");
        writeFile(badFile, "id: [unclosed\n  - broken\n");

        assertThatThrownBy(() -> fixture.indexFixture.indexService.onFlowMoved(
                1L, "_flows/old_task/flow.yaml", "_flows/new_task/flow.yaml", badFile))
                .isInstanceOf(RuntimeException.class);

        assertThat(indexSnapshot(fixture)).isEqualTo(indexBefore);
    }

    @Test
    void selfPathReplacementOnlyChangesRelativeSelfRefsAndNeverCommentsDescriptionsOrAbsPaths() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        Path repo = fixture.properties.resolveRepoPath(1L);
        List<String> originalLines = List.of(
                "# scripts/old_path/n.sh 顶部注释保留",
                "id: old_path",
                "namespace: pg-1",
                "description: \"外部描述 /opt/scripts/old_path/n.sh 和相对提及 scripts/old_path/desc.sh\"",
                "tasks:",
                "  - id: n1",
                "    type: io.kestra.plugin.scripts.shell.Commands",
                "    description: \"任务描述 /home/user/scripts/old_path/n.sh\"",
                "    namespaceFiles:",
                "      enabled: true",
                "      include:",
                "        - scripts/old_path/n.sh",
                "        - \"_flows/old_path/extra.yaml\"",
                "    commands:",
                "      - \"bash scripts/old_path/n.sh && cat /opt/scripts/old_path/n.sh\""
        );
        String original = String.join("\n", originalLines) + "\n";
        writeFile(repo.resolve("_flows/old_path/flow.yaml"), original);
        writeFile(repo.resolve("scripts/old_path/n.sh"), "echo relative_hi\n");

        ObjectMapper mapper = new ObjectMapper();
        String moveBody = mapper.writeValueAsString(Map.of(
                "path", "_flows/old_path/flow.yaml", "newPath", "_flows/new_path/flow.yaml"));
        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON).content(moveBody))
                .andExpect(status().isOk());

        List<String> expectedLines = List.of(
                "# scripts/old_path/n.sh 顶部注释保留",
                "id: 'new_path'",
                "namespace: pg-1",
                "description: \"外部描述 /opt/scripts/old_path/n.sh 和相对提及 scripts/old_path/desc.sh\"",
                "tasks:",
                "  - id: n1",
                "    type: io.kestra.plugin.scripts.shell.Commands",
                "    description: \"任务描述 /home/user/scripts/old_path/n.sh\"",
                "    namespaceFiles:",
                "      enabled: true",
                "      include:",
                "        - scripts/new_path/n.sh",
                "        - \"_flows/new_path/extra.yaml\"",
                "    commands:",
                "      - \"bash scripts/new_path/n.sh && cat /opt/scripts/old_path/n.sh\""
        );
        String expected = String.join("\n", expectedLines) + "\n";
        Path newMain = repo.resolve("_flows/new_path/flow.yaml");
        Path newMirror = repo.resolve(".wb-data/kestra-flows/new_path.yaml");
        assertThat(Files.readString(newMain, StandardCharsets.UTF_8)).isEqualTo(expected);
        assertThat(Files.readString(newMirror, StandardCharsets.UTF_8)).isEqualTo(expected);
        assertThat(Files.readString(repo.resolve("scripts/new_path/n.sh"))).isEqualTo("echo relative_hi\n");
        assertThat(repo.resolve("scripts/old_path")).doesNotExist();
        assertThat(FlowYamlMapper.parse(Files.readString(newMain, StandardCharsets.UTF_8)).getId()).isEqualTo("new_path");
    }

    @Test
    void rawContentUpdateCannotChangeExistingFlowIdWhileSameIdWithDifferentLeafAllowed() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        fixture.saveDocument("src");
        Path flowFile = fixture.properties.resolveRepoPath(1L).resolve("_flows/src/flow.yaml");
        var current = fixture.contentService.getFlowContent(1L, "_flows/src/flow.yaml");
        String changedId = current.content().replaceFirst("id: src", "id: not_src");
        assertThat(changedId).isNotEqualTo(current.content());

        Map<String, String> before = filesSnapshot();
        List<String> indexBefore = indexSnapshot(fixture);
        ObjectMapper mapper = new ObjectMapper();

        mvc.perform(put("/api/v1/groups/1/offline/flows/content")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "path", "_flows/src/flow.yaml", "content", changedId,
                                "contentHash", current.contentHash(), "fileUpdatedAt", current.fileUpdatedAt()))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("已有任务不支持直接修改内部标识，请使用任务重命名功能"));
        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(indexSnapshot(fixture)).isEqualTo(indexBefore);

        String historicalDisk = current.content().replaceFirst("id: src", "id: historical_other_id");
        Files.writeString(flowFile, historicalDisk, StandardCharsets.UTF_8);
        var fresh = fixture.contentService.getFlowContent(1L, "_flows/src/flow.yaml");
        String updatedKeepingId = historicalDisk + "# 新增注释但保持历史 id 不变\n";

        mvc.perform(put("/api/v1/groups/1/offline/flows/content")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "path", "_flows/src/flow.yaml", "content", updatedKeepingId,
                                "contentHash", fresh.contentHash(), "fileUpdatedAt", fresh.fileUpdatedAt()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        assertThat(Files.readString(flowFile, StandardCharsets.UTF_8)).isEqualTo(updatedKeepingId);
        Path mirror = fixture.properties.resolveRepoPath(1L).resolve(".wb-data/kestra-flows/src.yaml");
        assertThat(Files.readString(mirror, StandardCharsets.UTF_8)).isEqualTo(updatedKeepingId);
    }

    @Test
    void lateSaveToMovedOrDeletedPathWithNonEmptyHashReturns409AndNeverRecreatesGhostDir() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        ObjectMapper mapper = new ObjectMapper();
        String ghostMsg = "目标任务文件不存在或已被移动，请刷新任务列表后重试";

        // 1) move 后迟到/重试旧路径保存
        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/ghost_src/flow.yaml","documentHash":"","documentUpdatedAt":0,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai",
                                 "dependencyConfig":{"dependencies":[],"failurePolicy":"PAUSE","crossGroupDependency":"ALLOW"}}
                                """))
                .andExpect(status().isOk());
        String docJson = mvc.perform(get("/api/v1/groups/1/offline/flows/document").param("path", "_flows/ghost_src/flow.yaml"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String oldHash = mapper.readTree(docJson).path("data").path("documentHash").asText();
        long oldTs = mapper.readTree(docJson).path("data").path("documentUpdatedAt").asLong();
        assertThat(oldHash).isNotBlank();

        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/ghost_src/flow.yaml\",\"newPath\":\"_flows/ghost_moved/flow.yaml\"}"))
                .andExpect(status().isOk());

        Map<String, String> afterMoveFiles = filesSnapshot();
        List<String> afterMoveIndex = indexSnapshot(fixture);
        clearInvocations(fixture.indexFixture.indexMapper);

        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "path", "_flows/ghost_src/flow.yaml", "documentHash", oldHash, "documentUpdatedAt", oldTs,
                                "stages", List.of(), "edges", List.of(), "layout", Map.of(), "runtimeTimezone", "Asia/Shanghai"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value(ghostMsg));
        assertThat(filesSnapshot()).isEqualTo(afterMoveFiles);
        assertThat(fixture.properties.resolveRepoPath(1L).resolve("_flows/ghost_src")).doesNotExist();
        assertThat(fixture.properties.resolveRepoPath(1L).resolve(".wb-data/kestra-flows/ghost_src.yaml")).doesNotExist();
        assertThat(indexSnapshot(fixture)).isEqualTo(afterMoveIndex);
        verifyNoInteractions(fixture.indexFixture.indexMapper);

        // 2) 删除后带旧非空 hash 的迟到保存同样 409 不重建
        fixture.saveDocument("del_src");
        String delDoc = mvc.perform(get("/api/v1/groups/1/offline/flows/document").param("path", "_flows/del_src/flow.yaml"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String delHash = mapper.readTree(delDoc).path("data").path("documentHash").asText();
        long delTs = mapper.readTree(delDoc).path("data").path("documentUpdatedAt").asLong();
        fixture.contentService.deleteFlow(1L, "_flows/del_src/flow.yaml");
        Map<String, String> afterDeleteFiles = filesSnapshot();
        List<String> afterDeleteIndex = indexSnapshot(fixture);

        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "path", "_flows/del_src/flow.yaml", "documentHash", delHash, "documentUpdatedAt", delTs,
                                "stages", List.of(), "edges", List.of(), "layout", Map.of(), "runtimeTimezone", "Asia/Shanghai"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value(ghostMsg));
        assertThat(filesSnapshot()).isEqualTo(afterDeleteFiles);
        assertThat(indexSnapshot(fixture)).isEqualTo(afterDeleteIndex);

        // 3) 对照：documentHash="" 新建 200；已有文件最新非空 hash 正常保存 200
        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/fresh_after_guard/flow.yaml","documentHash":"","documentUpdatedAt":0,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai",
                                 "dependencyConfig":{"dependencies":[],"failurePolicy":"PAUSE","crossGroupDependency":"ALLOW"}}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.flowId").value("fresh_after_guard"));
        String freshDoc = mvc.perform(get("/api/v1/groups/1/offline/flows/document").param("path", "_flows/fresh_after_guard/flow.yaml"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String fh = mapper.readTree(freshDoc).path("data").path("documentHash").asText();
        long fts = mapper.readTree(freshDoc).path("data").path("documentUpdatedAt").asLong();
        assertThat(fh).isNotBlank();
        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/fresh_after_guard/flow.yaml","documentHash":"%s","documentUpdatedAt":%d,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai",
                                 "dependencyConfig":{"dependencies":[],"failurePolicy":"CONTINUE","crossGroupDependency":"ALLOW"}}
                                """.formatted(fh, fts)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }

    @Test
    void missingFileWithNullHashStillCreatesWhileServiceDirectNonEmptyHashRejected409() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        String ghostMsg = "目标任务文件不存在或已被移动，请刷新任务列表后重试";

        var nullHashReq = new SaveOfflineFlowDocumentRequest(
                1L, "_flows/null_compat_new/flow.yaml", null, 0L,
                List.of(), List.of(), Map.of(), null, null, null, "Asia/Shanghai", null, null);
        var created = fixture.documentService.saveFlowDocument(nullHashReq);
        assertThat(created.flowId()).isEqualTo("null_compat_new");

        Path missingFile = fixture.properties.resolveRepoPath(1L).resolve("_flows/missing_direct/flow.yaml");
        var directReq = new SaveOfflineFlowDocumentRequest(
                1L, "_flows/missing_direct/flow.yaml", "non-empty-update-hash", 1L,
                List.of(), List.of(), Map.of(), null, null, null, "Asia/Shanghai", null, null);
        assertThatThrownBy(() -> fixture.documentService.saveFlowDocument(directReq))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(409);
                    assertThat(ex.getReason()).isEqualTo(ghostMsg);
                });
        assertThat(missingFile).doesNotExist();
        assertThat(fixture.properties.resolveRepoPath(1L).resolve("_flows/missing_direct")).doesNotExist();
        assertThat(fixture.indexFixture.flows.stream().noneMatch(r -> String.valueOf(r.getFlowPath()).contains("missing_direct")))
                .isTrue();
    }

    @Test
    void moveSourceWithDoubleDotSubstringAllowsSelfRescueWhileWholeDotSegmentsRejected() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        Path repo = fixture.properties.resolveRepoPath(1L);

        // 1) 历史 a..b 目录与内部 id 自救
        String legacyDotsYaml = "# 历史双点注释保留\nid: 'a..b'\nnamespace: pg-1\ntasks: []\n";
        writeFile(repo.resolve("_flows/a..b/flow.yaml"), legacyDotsYaml);
        writeFile(repo.resolve(".wb-data/kestra-flows/a..b.yaml"), legacyDotsYaml);
        fixture.indexFixture.indexService.onFlowSaved(1L, "_flows/a..b/flow.yaml", legacyDotsYaml, repo.resolve("_flows/a..b/flow.yaml"));

        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/a..b/flow.yaml\",\"newPath\":\"_flows/rescued_dots_ok/flow.yaml\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        Path newMain = repo.resolve("_flows/rescued_dots_ok/flow.yaml");
        Path newMirror = repo.resolve(".wb-data/kestra-flows/rescued_dots_ok.yaml");
        assertThat(repo.resolve("_flows/a..b")).doesNotExist();
        assertThat(repo.resolve(".wb-data/kestra-flows/a..b.yaml")).doesNotExist();
        assertThat(Files.readString(newMain, StandardCharsets.UTF_8))
                .isEqualTo("# 历史双点注释保留\nid: 'rescued_dots_ok'\nnamespace: pg-1\ntasks: []\n");
        assertThat(Files.readString(newMirror, StandardCharsets.UTF_8)).isEqualTo(Files.readString(newMain, StandardCharsets.UTF_8));
        assertThat(FlowYamlMapper.parse(Files.readString(newMain, StandardCharsets.UTF_8)).getId()).isEqualTo("rescued_dots_ok");

        // 父目录段含 a..b 子串但不是 . / .. 整段，源路径同样放行
        writeFile(repo.resolve("_flows/parent..x/task_leaf/flow.yaml"), "id: task_leaf\nnamespace: pg-1\ntasks: []\n");
        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/parent..x/task_leaf/flow.yaml\",\"newPath\":\"_flows/moved_from_dot_parent/flow.yaml\"}"))
                .andExpect(status().isOk());

        // 目标 newPath 仍执行完整三条规则：含 a..b 依然 400 DOTS
        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"_flows/rescued_dots_ok/flow.yaml\",\"newPath\":\"_flows/new..bad/flow.yaml\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(CONSECUTIVE_DOTS_MESSAGE));

        // 2) 源路径含真实整段 . / .. / 空段拒绝 HTTP 400 且零移动
        Map<String, String> beforeBadSource = filesSnapshot();
        List<String> beforeBadIndex = indexSnapshot(fixture);
        for (String badSrc : List.of("_flows/a/../flow.yaml", "_flows/a/./flow.yaml", "_flows/../flow.yaml",
                "_flows/./flow.yaml", "_flows/a//flow.yaml", "_flows/pfalse/q/../flow.yaml")) {
            mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"path\":\"" + badSrc + "\",\"newPath\":\"_flows/should_not_exist_dst/flow.yaml\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(400));
        }
        assertThat(filesSnapshot()).isEqualTo(beforeBadSource);
        assertThat(indexSnapshot(fixture)).isEqualTo(beforeBadIndex);
        assertThat(repo.resolve("_flows/should_not_exist_dst")).doesNotExist();
    }

    static Stream<Arguments> inlineCommentIdCases() {
        return Stream.of(
                Arguments.of("id: 'old_plain'  # 行尾注释也要保留", List.of(), "  # 行尾注释也要保留"),
                Arguments.of("id: old_plain # 单空格注释", List.of(), " # 单空格注释"),
                Arguments.of("id: |- # note", List.of("  block_old"), " # note"),
                Arguments.of("id: |-   # 多空格块头注释", List.of("  block_old"), "   # 多空格块头注释"),
                Arguments.of("id: >- # folded", List.of("  block_folded"), " # folded"),
                Arguments.of("id: |", List.of("  block_old"), "")
        );
    }

    @ParameterizedTest
    @MethodSource("inlineCommentIdCases")
    void idInlineCommentAndLeadingGapPreservedForPlainAndBlockScalarLfAndCrlf(
            String idLine, List<String> blockLines, String expectedSuffixComment) throws Exception {
        for (String lineSep : new String[]{"\n", "\r\n"}) {
            Fixture fixture = new Fixture(tempDir.resolve("sep_" + lineSep.length()), true);
            MockMvc mvc = fixture.mvc();
            String newName = "comment_keep_ok";
            String topComments = "# 顶部注释 1" + lineSep + "# 顶部注释 2" + lineSep;
            String betweenComment = "# id 块后相邻注释保留" + lineSep;
            String tailLines = String.join(lineSep, List.of("namespace: review.dprobe", "description: \"原描述\"", "tasks: []")) + lineSep;

            String original = topComments + idLine + lineSep
                    + (blockLines.isEmpty() ? "" : String.join(lineSep, blockLines) + lineSep)
                    + betweenComment + tailLines;
            String expected = topComments + "id: '" + newName + "'" + expectedSuffixComment + lineSep
                    + betweenComment + tailLines;

            Path repo = fixture.properties.resolveRepoPath(1L);
            writeFile(repo.resolve("_flows/old_comment_task/flow.yaml"), original);
            writeFile(repo.resolve(".wb-data/kestra-flows/old_comment_task.yaml"), original);

            ObjectMapper mapper = new ObjectMapper();
            String moveBody = mapper.writeValueAsString(Map.of(
                    "path", "_flows/old_comment_task/flow.yaml", "newPath", "_flows/" + newName + "/flow.yaml"));
            mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                            .contentType(MediaType.APPLICATION_JSON).content(moveBody))
                    .andExpect(status().isOk());

            Path main = repo.resolve("_flows/" + newName + "/flow.yaml");
            Path mirror = repo.resolve(".wb-data/kestra-flows/" + newName + ".yaml");
            String mainText = Files.readString(main, StandardCharsets.UTF_8);
            String mirrorText = Files.readString(mirror, StandardCharsets.UTF_8);
            assertThat(mainText).as("lineSep len " + lineSep.length()).isEqualTo(expected);
            assertThat(mirrorText).isEqualTo(expected);
            assertThat(FlowYamlMapper.parse(mainText).getId()).isEqualTo(newName);
            assertThat(FlowYamlMapper.parseTree(mainText).get("namespace").asText()).isEqualTo("review.dprobe");
            if (lineSep.equals("\n")) {
                assertThat(mainText).doesNotContain("\r");
            } else {
                assertThat(mainText.replace("\r\n", "")).doesNotContain("\n");
            }
        }
    }

    @Test
    void selfPathReplacementRestrictedToReferenceFieldsNotLabelsNotesOrFreeText() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        MockMvc mvc = fixture.mvc();
        Path repo = fixture.properties.resolveRepoPath(1L);
        List<String> originalLines = List.of(
                "# scripts/old_ref/n.sh 注释不动",
                "id: old_ref",
                "namespace: pg-1",
                "script: scripts/old_ref/n.sh",
                "description: \"备注描述 scripts/old_ref/n.sh 不动\"",
                "notes: scripts/old_ref/n.sh",
                "remark: \"备注见 scripts/old_ref/n.sh 不改\"",
                "labels:",
                "  note: scripts/old_ref/n.sh",
                "  memo: scripts/old_ref/n.sh",
                "tasks:",
                "  - id: n1",
                "    type: io.kestra.plugin.scripts.shell.Commands",
                "    namespaceFiles:",
                "      enabled: true",
                "      include:",
                "        - scripts/old_ref/n.sh",
                "    commands:",
                "      - \"bash scripts/old_ref/n.sh && cat /opt/scripts/old_ref/n.sh\""
        );
        String original = String.join("\n", originalLines) + "\n";
        writeFile(repo.resolve("_flows/old_ref/flow.yaml"), original);
        writeFile(repo.resolve("scripts/old_ref/n.sh"), "echo ok\n");

        ObjectMapper mapper = new ObjectMapper();
        String moveBody = mapper.writeValueAsString(Map.of(
                "path", "_flows/old_ref/flow.yaml", "newPath", "_flows/new_ref/flow.yaml"));
        mvc.perform(post("/api/v1/groups/1/offline/flows/move")
                        .contentType(MediaType.APPLICATION_JSON).content(moveBody))
                .andExpect(status().isOk());

        List<String> expectedLines = List.of(
                "# scripts/old_ref/n.sh 注释不动",
                "id: 'new_ref'",
                "namespace: pg-1",
                "script: scripts/new_ref/n.sh",
                "description: \"备注描述 scripts/old_ref/n.sh 不动\"",
                "notes: scripts/old_ref/n.sh",
                "remark: \"备注见 scripts/old_ref/n.sh 不改\"",
                "labels:",
                "  note: scripts/old_ref/n.sh",
                "  memo: scripts/old_ref/n.sh",
                "tasks:",
                "  - id: n1",
                "    type: io.kestra.plugin.scripts.shell.Commands",
                "    namespaceFiles:",
                "      enabled: true",
                "      include:",
                "        - scripts/new_ref/n.sh",
                "    commands:",
                "      - \"bash scripts/new_ref/n.sh && cat /opt/scripts/old_ref/n.sh\""
        );
        String expected = String.join("\n", expectedLines) + "\n";
        Path main = repo.resolve("_flows/new_ref/flow.yaml");
        Path mirror = repo.resolve(".wb-data/kestra-flows/new_ref.yaml");
        assertThat(Files.readString(main, StandardCharsets.UTF_8)).isEqualTo(expected);
        assertThat(Files.readString(mirror, StandardCharsets.UTF_8)).isEqualTo(expected);
        assertThat(FlowYamlMapper.parse(Files.readString(main, StandardCharsets.UTF_8)).getId()).isEqualTo("new_ref");
    }

    private static List<String> indexSnapshot(Fixture fixture) {
        return fixture.indexFixture.flows.stream()
                .map(r -> r.getFlowPath() + "|" + r.getFlowId() + "|" + r.getFileMtimeMs() + "|" + r.getFileSize())
                .sorted()
                .toList();
    }

    private static void verifyNoKestraMutations(KestraClient kestraClient) {
        verify(kestraClient, never()).upsertFlow(anyString());
        verify(kestraClient, never()).createExecution(anyString(), anyString());
        verify(kestraClient, never()).createExecution(anyString(), anyString(), any());
        verify(kestraClient, never()).upsertNamespaceFile(anyString(), anyString(), anyString());
    }

    private static OfflineExecutionService executionService(OfflineProperties properties, KestraClient kestraClient) {
        OfflineRepoStatusService repoStatusService = mock(OfflineRepoStatusService.class);
        when(repoStatusService.getCurrentBranch(1L)).thenReturn("qa/batch-d-unit");
        return new OfflineExecutionService(
                kestraClient,
                new OfflineKestraProperties(),
                properties,
                repoStatusService,
                new FlowParameterSnapshotStore(new ObjectMapper()),
                mock(ExecutionParameterSnapshotRegistry.class),
                new OfflineTransferProperties(),
                new RepoLockManager()
        );
    }

    private static void writeFile(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        FileTime fixed = FileTime.fromMillis(1_700_000_000_000L);
        Files.setLastModifiedTime(file, fixed);
    }

    private Map<String, String> filesSnapshot() throws Exception {
        Map<String, String> snapshot = new TreeMap<>();
        if (!Files.exists(tempDir)) {
            return snapshot;
        }
        try (var paths = Files.walk(tempDir)) {
            for (Path path : paths.sorted().toList()) {
                String key = tempDir.relativize(path).toString();
                if (Files.isRegularFile(path)) {
                    snapshot.put(key, Files.getLastModifiedTime(path).toMillis() + ":" + Files.readString(path, StandardCharsets.UTF_8));
                } else if (Files.isDirectory(path)) {
                    snapshot.put(key, "<DIR>");
                }
            }
        }
        return snapshot;
    }

    private static final class Fixture {
        final OfflineFlowIndexServiceTest.InMemoryIndexFixture indexFixture;
        final OfflineProperties properties;
        final RepoLockManager locks;
        final OfflineFlowContentService contentService;
        final OfflineFlowDocumentService documentService;
        final OfflineFlowController controller;

        Fixture(Path tempDir, boolean withIndex) {
            this.indexFixture = new OfflineFlowIndexServiceTest.InMemoryIndexFixture(tempDir, true);
            this.properties = indexFixture.properties;
            this.locks = indexFixture.repoLockManager;
            OfflineFlowIndexService indexService = withIndex ? indexFixture.indexService : null;
            OfflineKestraFlowFileService mirrors = new OfflineKestraFlowFileService(properties);
            this.contentService = new OfflineFlowContentService(
                    properties, locks, mirrors, new OfflineRecentFlowService(null), indexService);
            ObjectMapper objectMapper = new ObjectMapper();
            FlowParameterSnapshotStore snapshotStore = new FlowParameterSnapshotStore(objectMapper);
            TransferConfigFileService transferConfigFileService = new TransferConfigFileService(objectMapper);
            DataSourceService dataSourceService = mock(DataSourceService.class);
            ExecutionParameterSnapshotRegistry registry = mock(ExecutionParameterSnapshotRegistry.class);
            this.documentService = new OfflineFlowDocumentService(
                    properties,
                    contentService,
                    locks,
                    mirrors,
                    transferConfigFileService,
                    snapshotStore,
                    new FlowParameterBindingAssembler(mock(com.wbdata.parameter.service.ParameterGroupService.class), snapshotStore),
                    new FlowGraphDraftBuilder(dataSourceService, transferConfigFileService),
                    registry,
                    new OfflineTransferProperties(),
                    new OfflineHiveConfigStore(objectMapper),
                    indexService
            );
            OfflineFlowDependencyService dependencyService = new OfflineFlowDependencyService(
                    properties, contentService, locks, new com.wbdata.auth.service.PermissionService(),
                    indexService != null ? indexService : indexFixture.indexService);
            AuthContextService authContextService = mock(AuthContextService.class);
            this.controller = new OfflineFlowController(
                    contentService, documentService, dependencyService, authContextService);
        }

        MockMvc mvc() {
            GroupAuthContext groupContext = new GroupAuthContext(
                    new AuthSession(1L, "test", "test", "ADMIN", Instant.now().plusSeconds(3600)), 1L, "group-1");
            return MockMvcBuilders.standaloneSetup(controller)
                    .setControllerAdvice(new GlobalExceptionHandler())
                    .setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                        @Override
                        public boolean supportsParameter(org.springframework.core.MethodParameter parameter) {
                            return parameter.getParameterType().equals(GroupAuthContext.class);
                        }

                        @Override
                        public Object resolveArgument(org.springframework.core.MethodParameter parameter,
                                                      ModelAndViewContainer mavContainer,
                                                      NativeWebRequest webRequest,
                                                      WebDataBinderFactory binderFactory) {
                            return groupContext;
                        }
                    })
                    .build();
        }

        com.wbdata.offline.dto.OfflineFlowDocumentResponse saveDocument(String name) {
            SaveOfflineFlowDocumentRequest request = new SaveOfflineFlowDocumentRequest(
                    1L, "_flows/" + name + "/flow.yaml", "", 0L,
                    List.of(), List.of(), Map.of(), null, null, null, "Asia/Shanghai", null, null);
            return documentService.saveFlowDocument(request);
        }
    }
}
