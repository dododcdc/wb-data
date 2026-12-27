package com.wbdata.offline.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.service.AuthContextService;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.common.GlobalExceptionHandler;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.config.OfflineKestraProperties;
import com.wbdata.offline.config.OfflineTransferProperties;
import com.wbdata.offline.controller.OfflineFlowController;
import com.wbdata.offline.dto.SaveOfflineFlowDocumentRequest;
import com.wbdata.offline.dto.SaveOfflineFlowNodeRequest;
import com.wbdata.offline.dto.SaveOfflineFlowStageRequest;
import com.wbdata.offline.execution.dto.DebugExecutionRequest;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.parameter.service.ExecutionParameterSnapshotRegistry;
import com.wbdata.offline.parameter.service.FlowParameterBindingAssembler;
import com.wbdata.offline.parameter.service.FlowParameterSnapshotStore;
import com.wbdata.offline.repo.dto.OfflineRepoStatusResponse;
import com.wbdata.offline.repo.service.OfflineRepoStatusService;
import com.wbdata.offline.repo.service.RepoLockManager;
import com.wbdata.offline.transfer.service.TransferConfigFileService;
import com.wbdata.offline.yaml.FlowYamlMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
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

    @org.junit.jupiter.api.io.TempDir
    Path tempDir;

    @Test
    void taskNameRuleMatchesKestraRegexAndHundredCharLimit() {
        for (String valid : List.of("daily_user_stats", "A1", "a.b", "a.b-c_1", "a".repeat(100))) {
            assertThat(OfflineFlowNameRules.isValidTaskName(valid)).as(valid).isTrue();
        }
        for (String invalid : new String[]{
                null, "", " ", "用户日汇总统计", "-abc", ".abc", "a b", "_abc", "a".repeat(101), "abc\n", " leading", "trailing ", "a..b", "a..b..c"}) {
            assertThat(OfflineFlowNameRules.isValidTaskName(invalid)).as(String.valueOf(invalid)).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"用户日汇总统计", "-abc", ".abc", "a b", " ", "_abc", "task$name"})
    void createDocumentRejectsInvalidNamesWith400ChineseMessageAndZeroDiskOrIndexWrites(String name) throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        Map<String, String> before = filesSnapshot();

        assertThatThrownBy(() -> fixture.saveDocument(name))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(NAME_RULE_MESSAGE);
                });

        Map<String, String> unchanged = filesSnapshot();
        assertThatThrownBy(() -> fixture.saveDocument(" a"))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(NAME_RULE_MESSAGE);
                });
        assertThat(filesSnapshot()).isEqualTo(unchanged);

        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(fixture.indexFixture.flows).isEmpty();
        assertThat(fixture.properties.resolveRepoPath(1L)).doesNotExist();
    }

    @Test
    void consecutiveDotsRejectedWithExactMessageLengthFirstAndSingleDotAllowed() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        Map<String, String> before = filesSnapshot();

        assertThatThrownBy(() -> fixture.saveDocument("a..b"))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(CONSECUTIVE_DOTS_MESSAGE);
                });
        // 先判长度再判 ..（length=101 且含 .. 时返回超长文案）
        String overlongWithDots = "a".repeat(99) + "..";
        assertThat(overlongWithDots.length()).isEqualTo(101);
        assertThatThrownBy(() -> fixture.saveDocument(overlongWithDots))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(TOO_LONG_MESSAGE);
                });
        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(fixture.indexFixture.flows).isEmpty();

        OfflineFlowContentService content = contentService(fixture.properties, fixture.locks);
        Path repo = fixture.properties.resolveRepoPath(1L);
        writeFile(repo.resolve("_flows/old_name/flow.yaml"), "id: old_name\nnamespace: pg-1\ntasks: []\n");
        Map<String, String> beforeMove = filesSnapshot();
        assertThatThrownBy(() -> content.moveFlow(1L, "_flows/old_name/flow.yaml", "_flows/a..b/flow.yaml"))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(CONSECUTIVE_DOTS_MESSAGE);
                });
        assertThat(filesSnapshot()).isEqualTo(beforeMove);

        // 单点 a.b 正常通过新建与重命名
        var savedSingleDot = fixture.saveDocument("a.b");
        assertThat(savedSingleDot.flowId()).isEqualTo("a.b");
        content.moveFlow(1L, "_flows/a.b/flow.yaml", "_flows/a.b-c/flow.yaml");
        assertThat(Files.readString(repo.resolve("_flows/a.b-c/flow.yaml"))).contains("id: a.b-c");
        assertThat(Files.readString(repo.resolve(".wb-data/kestra-flows/a.b-c.yaml"))).contains("id: a.b-c");

        // HTTP 层断言 a..b 返回 400 且 message 精确
        GroupAuthContext groupContext = new GroupAuthContext(
                new AuthSession(1L, "test", "test", "ADMIN", Instant.now().plusSeconds(3600)), 1L, "group-1");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(fixture.controller)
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
        mvc.perform(put("/api/v1/groups/1/offline/flows/document")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"path":"_flows/a..b/flow.yaml","documentHash":"","documentUpdatedAt":0,
                                 "stages":[],"edges":[],"layout":{},"runtimeTimezone":"Asia/Shanghai"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(CONSECUTIVE_DOTS_MESSAGE));
    }

    @Test
    void createDocumentRejectsOverlongNameAndAcceptsBoundaryNames() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        String tooLong = "a".repeat(101);
        Map<String, String> before = filesSnapshot();
        assertThatThrownBy(() -> fixture.saveDocument(tooLong))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(TOO_LONG_MESSAGE);
                });
        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(fixture.indexFixture.flows).isEmpty();

        for (String valid : List.of("daily_user_stats", "A1", "a.b-c_1", "a".repeat(100))) {
            var saved = fixture.saveDocument(valid);
            assertThat(saved.flowId()).isEqualTo(valid);
            Path yaml = fixture.properties.resolveRepoPath(1L).resolve("_flows/" + valid + "/flow.yaml");
            assertThat(yaml).isRegularFile();
            assertThat(Files.readString(yaml)).contains("id: " + valid);
        }
        assertThat(fixture.indexFixture.flows).hasSize(4)
                .allSatisfy(row -> assertThat(row.getFlowId()).isIn("daily_user_stats", "A1", "a.b-c_1", "a".repeat(100)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"用户日汇总统计", "-abc", ".abc", "a b", " ", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void moveFlowRejectsInvalidNewLeafNameWith400WithoutMovingFiles(String newName) throws Exception {
        OfflineProperties properties = properties();
        RepoLockManager locks = new RepoLockManager();
        OfflineFlowContentService service = contentService(properties, locks);
        Path repo = properties.resolveRepoPath(1L);
        writeFile(repo.resolve("_flows/old_name/flow.yaml"), "id: old_name\nnamespace: pg-1\ntasks: []\n");
        writeFile(repo.resolve("scripts/old_name/run.sh"), "echo 1\n");
        new OfflineKestraFlowFileService(properties).syncFlowFile(repo, "_flows/old_name/flow.yaml");
        Map<String, String> before = filesSnapshot();

        String targetPath = "_flows/" + newName + "/flow.yaml";
        assertThatThrownBy(() -> service.moveFlow(1L, "_flows/old_name/flow.yaml", targetPath))
                .satisfies(ex -> {
                    int status = ex instanceof ResponseStatusException rse
                            ? rse.getStatusCode().value()
                            : (ex instanceof IllegalArgumentException ? 400 : -1);
                    String message = ex instanceof ResponseStatusException rse ? rse.getReason() : ex.getMessage();
                    assertThat(status).isEqualTo(400);
                    String expectedMessage = newName.length() > 100 ? TOO_LONG_MESSAGE : NAME_RULE_MESSAGE;
                    assertThat(message).isEqualTo(expectedMessage);
                });
        assertThat(filesSnapshot()).isEqualTo(before);
    }

    @Test
    void moveFlowRejectsEmptyStringDestinationWithSpecifiedMessage() {
        OfflineProperties properties = properties();
        OfflineFlowContentService service = contentService(properties, new RepoLockManager());
        assertThatThrownBy(() -> service.moveFlow(1L, "_flows/old/flow.yaml", ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(NAME_RULE_MESSAGE);
        assertThatThrownBy(() -> service.moveFlow(1L, "_flows/old/flow.yaml", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(NAME_RULE_MESSAGE);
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

        // 索引与详情读取均无旧 id / 旧路径缓存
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
                .isEqualTo("id: \"123\"\nnamespace: pg-1\ntasks: []\n");

        fixture.contentService.moveFlow(1L, "_flows/123/flow.yaml", "_flows/plain_id-1.x/flow.yaml");
        assertThat(Files.readString(repo.resolve("_flows/plain_id-1.x/flow.yaml")))
                .isEqualTo("id: \"plain_id-1.x\"\nnamespace: pg-1\ntasks: []\n");

        writeFile(repo.resolve("_flows/old_plain/flow.yaml"), "id: old_plain\nnamespace: pg-1\ntasks: []\n");
        fixture.contentService.moveFlow(1L, "_flows/old_plain/flow.yaml", "_flows/12345/flow.yaml");
        String numericYaml = Files.readString(repo.resolve("_flows/12345/flow.yaml"));
        assertThat(numericYaml).isEqualTo("id: '12345'\nnamespace: pg-1\ntasks: []\n");
        assertThat(FlowYamlMapper.parse(numericYaml).requireId()).isEqualTo("12345");
    }

    @Test
    void moveFlowConflictReturnsChineseErrorAndPreservesSourceAndTargetData() throws Exception {
        OfflineProperties properties = properties();
        OfflineFlowContentService service = contentService(properties, new RepoLockManager());
        Path repo = properties.resolveRepoPath(1L);
        writeFile(repo.resolve("_flows/source_task/flow.yaml"), "id: source_task\nnamespace: pg-1\ntasks: []\n");
        writeFile(repo.resolve("_flows/taken_task/flow.yaml"), "id: taken_task\nnamespace: pg-1\ntasks: []\n");
        new OfflineKestraFlowFileService(properties).syncFlowFile(repo, "_flows/source_task/flow.yaml");
        Map<String, String> before = filesSnapshot();

        assertThatThrownBy(() -> service.moveFlow(1L, "_flows/source_task/flow.yaml", "_flows/taken_task/flow.yaml"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("已存在");
        assertThat(filesSnapshot()).isEqualTo(before);
    }

    @Test
    void legacyInvalidChineseIdBlockedBeforeKestraAndSelfRescuesAfterRename() throws Exception {
        Fixture fixture = new Fixture(tempDir, false);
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
                .contains("id: valid_task_1");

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
    void saveExistingLegacyInvalidIdYamlRejectedBeforeDiskMutation() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        var saved = fixture.saveDocument("valid_before");
        Path repo = fixture.properties.resolveRepoPath(1L);
        Path flowFile = repo.resolve("_flows/valid_before/flow.yaml");
        String originalContent = Files.readString(flowFile);
        String legacyContent = originalContent.replaceFirst("id: valid_before", "id: 旧中文id");
        Files.writeString(flowFile, legacyContent);
        Map<String, String> before = filesSnapshot();

        assertThatThrownBy(() -> fixture.contentService.saveFlowContent(
                new com.wbdata.offline.dto.SaveOfflineFlowRequest(
                        1L, "_flows/valid_before/flow.yaml", legacyContent, null, 0L)))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(LEGACY_INVALID_ID_MESSAGE);
                });
        assertThat(filesSnapshot()).isEqualTo(before);

        assertThatThrownBy(() -> fixture.saveDocument("valid_before"))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(LEGACY_INVALID_ID_MESSAGE);
                });
        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(saved.flowId()).isEqualTo("valid_before");
    }

    @Test
    void chineseParentFolderWithEnglishLeafSaveAndAutosaveSucceedWhileChineseLeafRejected() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        String parentCnPath = "_flows/中文目录/valid_task/flow.yaml";
        SaveOfflineFlowDocumentRequest createReq = new SaveOfflineFlowDocumentRequest(
                1L, parentCnPath, null, 0L,
                List.of(), List.of(), Map.of(), null, null, null, "Asia/Shanghai", null, null);
        var created = fixture.documentService.saveFlowDocument(createReq);
        assertThat(created.flowId()).isEqualTo("valid_task");
        assertThat(created.path()).isEqualTo(parentCnPath);

        // 自动保存已有英文叶子任务（父文件夹为中文）必须 200 通过
        var current = fixture.documentService.getFlowDocument(1L, parentCnPath);
        var autosave = fixture.documentService.saveFlowDocument(new SaveOfflineFlowDocumentRequest(
                1L, parentCnPath, current.documentHash(), current.documentUpdatedAt(),
                List.of(), List.of(), Map.of(), null, null, null, "Asia/Shanghai", null, null));
        assertThat(autosave.flowId()).isEqualTo("valid_task");

        // 重命名为中文叶子名 -> 400 精确文案且不移动
        assertThatThrownBy(() -> fixture.contentService.moveFlow(1L, parentCnPath, "_flows/中文目录/中文叶子/flow.yaml"))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(NAME_RULE_MESSAGE);
                });
        assertThat(fixture.properties.resolveRepoPath(1L).resolve(parentCnPath)).isRegularFile();
        assertThat(fixture.properties.resolveRepoPath(1L).resolve("_flows/中文目录/中文叶子")).doesNotExist();

        // 中文父目录下重命名为新英文叶子名 -> 200 且两份 YAML id 同步
        fixture.contentService.moveFlow(1L, parentCnPath, "_flows/中文目录/valid_task_2/flow.yaml");
        Path repo = fixture.properties.resolveRepoPath(1L);
        assertThat(Files.readString(repo.resolve("_flows/中文目录/valid_task_2/flow.yaml")))
                .contains("id: valid_task_2");
        assertThat(Files.readString(repo.resolve(".wb-data/kestra-flows/valid_task_2.yaml")))
                .contains("id: valid_task_2");
        assertThat(repo.resolve(".wb-data/kestra-flows/valid_task.yaml")).doesNotExist();
    }

    @Test
    void createRawYamlContentRejectsInvalidLeafAndFlowIdWithoutDiskWrites() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        Map<String, String> before = filesSnapshot();

        assertThatThrownBy(() -> fixture.contentService.saveFlowContent(
                new com.wbdata.offline.dto.SaveOfflineFlowRequest(
                        1L, "_flows/中文任务/flow.yaml", "id: valid_id\nnamespace: pg-1\ntasks: []\n", null, 0L)))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(NAME_RULE_MESSAGE);
                });
        assertThatThrownBy(() -> fixture.contentService.saveFlowContent(
                new com.wbdata.offline.dto.SaveOfflineFlowRequest(
                        1L, "_flows/ok_name/flow.yaml", "id: 中文id\nnamespace: pg-1\ntasks: []\n", null, 0L)))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).isEqualTo(NAME_RULE_MESSAGE);
                });
        assertThat(filesSnapshot()).isEqualTo(before);
        assertThat(fixture.indexFixture.flows).isEmpty();
    }

    @Test
    void httpEndpointsReturn400WithExactChineseMessageAndMoveSuccessKeepsResultShape() throws Exception {
        Fixture fixture = new Fixture(tempDir, true);
        GroupAuthContext groupContext = new GroupAuthContext(
                new AuthSession(1L, "test", "test", "ADMIN", Instant.now().plusSeconds(3600)), 1L, "group-1");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(fixture.controller)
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

    private static void verifyNoKestraMutations(KestraClient kestraClient) {
        verify(kestraClient, never()).upsertFlow(anyString());
        verify(kestraClient, never()).createExecution(anyString(), anyString());
        verify(kestraClient, never()).createExecution(anyString(), anyString(), any());
        verify(kestraClient, never()).upsertNamespaceFile(anyString(), anyString(), anyString());
    }

    private OfflineProperties properties() {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.toString());
        properties.setRepoDirPrefix("wb-data-");
        return properties;
    }

    private OfflineFlowContentService contentService(OfflineProperties properties, RepoLockManager locks) {
        return new OfflineFlowContentService(
                properties, locks, new OfflineKestraFlowFileService(properties));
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

        Fixture(Path tempDir, boolean withIndex) throws Exception {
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

        com.wbdata.offline.dto.OfflineFlowDocumentResponse saveDocument(String name) {
            SaveOfflineFlowDocumentRequest request = new SaveOfflineFlowDocumentRequest(
                    1L,
                    "_flows/" + name + "/flow.yaml",
                    null,
                    0L,
                    List.of(),
                    List.of(),
                    Map.of(),
                    null,
                    null,
                    null,
                    "Asia/Shanghai",
                    null,
                    null
            );
            return documentService.saveFlowDocument(request);
        }
    }
}
