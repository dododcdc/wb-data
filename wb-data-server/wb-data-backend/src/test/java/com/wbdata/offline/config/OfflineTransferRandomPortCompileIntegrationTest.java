package com.wbdata.offline.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.offline.dto.NodePosition;
import com.wbdata.offline.dto.SaveOfflineFlowDocumentRequest;
import com.wbdata.offline.dto.SaveOfflineFlowEdgeRequest;
import com.wbdata.offline.dto.SaveOfflineFlowNodeRequest;
import com.wbdata.offline.dto.SaveOfflineFlowStageRequest;
import com.wbdata.offline.execution.dto.DebugDocumentExecutionRequest;
import com.wbdata.offline.execution.dto.DebugExecutionRequest;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.parameter.service.ExecutionParameterSnapshotRegistry;
import com.wbdata.offline.parameter.service.FlowParameterBindingAssembler;
import com.wbdata.offline.parameter.service.FlowParameterSnapshotStore;
import com.wbdata.offline.repo.service.OfflineRepoStatusService;
import com.wbdata.offline.repo.service.RepoLockManager;
import com.wbdata.offline.service.FlowGraphDraftBuilder;
import com.wbdata.offline.service.OfflineExecutionService;
import com.wbdata.offline.service.OfflineFlowContentService;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import com.wbdata.offline.service.OfflineHiveConfigStore;
import com.wbdata.offline.service.OfflineKestraFlowFileService;
import com.wbdata.offline.transfer.dto.TransferConfig;
import com.wbdata.offline.transfer.dto.TransferEndpointConfig;
import com.wbdata.offline.transfer.dto.TransferFieldMapping;
import com.wbdata.offline.transfer.dto.TransferMappingKind;
import com.wbdata.offline.transfer.dto.TransferWriteMode;
import com.wbdata.offline.transfer.service.TransferConfigFileService;
import com.wbdata.offline.yaml.FlowYamlMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OfflineTransferRandomPortCompileIntegrationTest {

    @org.junit.jupiter.api.io.TempDir
    Path tempDir;

    private static InetAddress fixedIpv4() throws Exception {
        return InetAddress.getByAddress(new byte[]{(byte) 192, (byte) 168, 1, 4});
    }

    @Test
    void randomPortLongLivedServicesUseLocalServerPortForSqlSaveTransferSaveDraftAndPrecheck() throws Exception {
        MockEnvironment env = new MockEnvironment().withProperty("server.port", "0");
        loadDevYml(env);
        env.setActiveProfiles("dev");

        OfflineTransferProperties props = Binder.get(env)
                .bind("wbdata.offline.transfer", OfflineTransferProperties.class)
                .orElseGet(OfflineTransferProperties::new);
        props.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((h, p) -> fixedIpv4(), List::of));
        props.setEnvironment(env);
        props.afterPropertiesSet();
        assertThat(props.getInternalBaseUrl()).isEqualTo("http://192.168.1.4:8080");

        OfflineProperties offlineProperties = new OfflineProperties();
        offlineProperties.setRepoBaseDir(tempDir.toString());
        offlineProperties.setRepoDirPrefix("wb-data-");
        RepoLockManager locks = new RepoLockManager();
        OfflineKestraFlowFileService mirrors = new OfflineKestraFlowFileService(offlineProperties);
        OfflineFlowContentService contentService = new OfflineFlowContentService(offlineProperties, locks, mirrors);
        ObjectMapper objectMapper = new ObjectMapper();
        FlowParameterSnapshotStore snapshotStore = new FlowParameterSnapshotStore(objectMapper);
        TransferConfigFileService transferConfigFileService = new TransferConfigFileService(objectMapper);
        ExecutionParameterSnapshotRegistry registry = mock(ExecutionParameterSnapshotRegistry.class);
        DataSourceService dataSourceService = mock(DataSourceService.class);
        when(dataSourceService.getById(1L)).thenReturn(mysqlDs(1L));
        when(dataSourceService.getById(2L)).thenReturn(mysqlDs(2L));

        // 关键：在 local.server.port 写入之前构造长期复用的真实文档编译服务（内含长期复用的 nodeTaskCompiler）
        OfflineFlowDocumentService documentService = new OfflineFlowDocumentService(
                offlineProperties, contentService, locks, mirrors, transferConfigFileService, snapshotStore,
                new FlowParameterBindingAssembler(mock(com.wbdata.parameter.service.ParameterGroupService.class), snapshotStore),
                new FlowGraphDraftBuilder(dataSourceService, transferConfigFileService),
                registry, props, new OfflineHiveConfigStore(objectMapper), null
        );

        KestraClient kestraClient = mock(KestraClient.class);
        when(kestraClient.supportsTaskType(anyString())).thenReturn(true);
        OfflineRepoStatusService repoStatusService = mock(OfflineRepoStatusService.class);
        when(repoStatusService.getCurrentBranch(1L)).thenReturn("qa/random-port");
        KestraExecutionSnapshot execStub = new KestraExecutionSnapshot(
                "exec-random-1", "ns", "live_port_flow", "RUNNING", null,
                Instant.now(), null, null, List.of(), Map.of(), Map.of(), Map.of(), null, null, null);
        when(kestraClient.createExecution(anyString(), anyString())).thenReturn(execStub);
        OfflineExecutionService executionService = new OfflineExecutionService(
                kestraClient, new OfflineKestraProperties(), offlineProperties, repoStatusService,
                snapshotStore, mock(ExecutionParameterSnapshotRegistry.class), props, locks);

        // 构造完成后 WebServer 才写入真实监听端口
        env.setProperty("local.server.port", "18765");

        String flowPath = "_flows/live_port_flow/flow.yaml";
        List<SaveOfflineFlowStageRequest> stages = List.of(
                new SaveOfflineFlowStageRequest("s_sql", List.of(new SaveOfflineFlowNodeRequest(
                        "sql_1", "SELECT 1", "SQL", "scripts/live_port_flow/sql_1.sql", 1L, "MYSQL", null, null))),
                new SaveOfflineFlowStageRequest("s_tr", List.of(new SaveOfflineFlowNodeRequest(
                        "transfer_1", null, "TRANSFER", null, null, null, mysqlTransfer(), null)))
        );
        List<SaveOfflineFlowEdgeRequest> edges = List.of(new SaveOfflineFlowEdgeRequest("sql_1", "transfer_1"));
        SaveOfflineFlowDocumentRequest saveRequest = new SaveOfflineFlowDocumentRequest(
                1L, flowPath, "", 0L, stages, edges, Map.of("sql_1", new NodePosition(10, 20)),
                null, null, null, "Asia/Shanghai", null, null);

        documentService.saveFlowDocument(saveRequest);
        Path repo = offlineProperties.resolveRepoPath(1L);
        String savedMain = Files.readString(repo.resolve(flowPath), StandardCharsets.UTF_8);
        String savedMirror = Files.readString(repo.resolve(".wb-data/kestra-flows/live_port_flow.yaml"), StandardCharsets.UTF_8);

        // SQL 保存编译与传输保存编译
        assertSqlAndTransferBaseUrls(savedMain, "http://192.168.1.4:18765");
        assertSqlAndTransferBaseUrls(savedMirror, "http://192.168.1.4:18765");

        // 草稿编译（不重建 documentService / writer / compiler）
        var currentDoc = documentService.getFlowDocument(1L, flowPath);
        var compiled = documentService.compileFlowDraft(new DebugDocumentExecutionRequest(
                1L, flowPath, currentDoc.documentHash(), currentDoc.documentUpdatedAt(),
                stages, edges, currentDoc.layout(), List.of("sql_1", "transfer_1"), "SELECTED", Map.of(), null, null
        ));
        assertSqlAndTransferBaseUrls(compiled.content(), "http://192.168.1.4:18765");

        // 前置校验通过 + 下发到 Kestra 的执行 payload 同样为 :18765
        var response = executionService.createDebugExecution(new DebugExecutionRequest(
                1L, flowPath, compiled.content(), List.of("sql_1", "transfer_1"), "SELECTED", Map.of(), null, null), 7L);
        assertThat(response.executionId()).isEqualTo("exec-random-1");
        ArgumentCaptor<String> flowCaptor = ArgumentCaptor.forClass(String.class);
        verify(kestraClient).upsertFlow(flowCaptor.capture());
        assertSqlAndTransferBaseUrls(flowCaptor.getValue(), "http://192.168.1.4:18765");
        assertThat(props.getInternalBaseUrl()).isEqualTo("http://192.168.1.4:18765");
    }

    @Test
    void explicitOverrideAndDevPlusProdRemainUnaffectedForLongLivedCompilerAndPrecheck() throws Exception {
        // 显式覆盖优先于 local.server.port
        MockEnvironment explicitEnv = new MockEnvironment()
                .withProperty("server.port", "0")
                .withProperty("wbdata.offline.transfer.internal-base-url", "http://192.168.1.99:19000");
        loadDevYml(explicitEnv);
        explicitEnv.setActiveProfiles("dev");
        OfflineTransferProperties explicitProps = Binder.get(explicitEnv)
                .bind("wbdata.offline.transfer", OfflineTransferProperties.class)
                .orElseGet(OfflineTransferProperties::new);
        explicitProps.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((h, p) -> {
            throw new AssertionError("显式配置存在时不得探测");
        }, List::of));
        explicitProps.setEnvironment(explicitEnv);
        explicitProps.afterPropertiesSet();

        OfflineProperties offlineProperties = new OfflineProperties();
        offlineProperties.setRepoBaseDir(tempDir.toString());
        offlineProperties.setRepoDirPrefix("wb-data-");
        RepoLockManager locks = new RepoLockManager();
        OfflineKestraFlowFileService mirrors = new OfflineKestraFlowFileService(offlineProperties);
        OfflineFlowContentService contentService = new OfflineFlowContentService(offlineProperties, locks, mirrors);
        ObjectMapper objectMapper = new ObjectMapper();
        FlowParameterSnapshotStore snapshotStore = new FlowParameterSnapshotStore(objectMapper);
        TransferConfigFileService transferConfigFileService = new TransferConfigFileService(objectMapper);
        OfflineFlowDocumentService explicitDocService = new OfflineFlowDocumentService(
                offlineProperties, contentService, locks, mirrors, transferConfigFileService, snapshotStore,
                new FlowParameterBindingAssembler(mock(com.wbdata.parameter.service.ParameterGroupService.class), snapshotStore),
                new FlowGraphDraftBuilder(mock(DataSourceService.class), transferConfigFileService),
                mock(ExecutionParameterSnapshotRegistry.class), explicitProps, new OfflineHiveConfigStore(objectMapper), null
        );
        explicitEnv.setProperty("local.server.port", "18765");
        assertThat(explicitProps.getInternalBaseUrl()).isEqualTo("http://192.168.1.99:19000");

        String explicitPath = "_flows/explicit_flow/flow.yaml";
        explicitDocService.saveFlowDocument(new SaveOfflineFlowDocumentRequest(
                1L, explicitPath, "", 0L,
                List.of(new SaveOfflineFlowStageRequest("s", List.of(new SaveOfflineFlowNodeRequest(
                        "transfer_1", null, "TRANSFER", null, null, null, mysqlTransfer(), null)))),
                List.of(), Map.of(), null, null, null, "Asia/Shanghai", null, null));
        String explicitSaved = Files.readString(offlineProperties.resolveRepoPath(1L).resolve(explicitPath), StandardCharsets.UTF_8);
        assertTransferEnvBaseUrl(explicitSaved, "http://192.168.1.99:19000");

        // dev + prod 同时激活：不自动推导，前置校验仍 400 中文拦截，不触达 Kestra
        MockEnvironment prodMixEnv = new MockEnvironment()
                .withProperty("server.port", "0")
                .withProperty("local.server.port", "18765");
        loadDevYml(prodMixEnv);
        prodMixEnv.setActiveProfiles("dev", "prod");
        OfflineTransferProperties prodMixProps = Binder.get(prodMixEnv)
                .bind("wbdata.offline.transfer", OfflineTransferProperties.class)
                .orElseGet(OfflineTransferProperties::new);
        prodMixProps.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((h, p) -> {
            throw new AssertionError("dev+prod 不得探测");
        }, List::of));
        prodMixProps.setEnvironment(prodMixEnv);
        prodMixProps.afterPropertiesSet();
        assertThat(prodMixProps.getInternalBaseUrl()).isNullOrEmpty();

        KestraClient kestraClient = mock(KestraClient.class);
        when(kestraClient.supportsTaskType(anyString())).thenReturn(true);
        OfflineRepoStatusService repoStatusService = mock(OfflineRepoStatusService.class);
        when(repoStatusService.getCurrentBranch(1L)).thenReturn("qa/random-port");
        OfflineExecutionService prodMixExecService = new OfflineExecutionService(
                kestraClient, new OfflineKestraProperties(), offlineProperties, repoStatusService,
                snapshotStore, mock(ExecutionParameterSnapshotRegistry.class), prodMixProps, locks);

        assertThatThrownBy(() -> prodMixExecService.createDebugExecution(new DebugExecutionRequest(
                1L, explicitPath, explicitSaved, List.of("transfer_1"), "SELECTED", Map.of(), null, null), 7L))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).contains("当前服务未配置传输节点回调地址");
                });
        verify(kestraClient, never()).upsertFlow(anyString());
        verify(kestraClient, never()).createExecution(anyString(), anyString());
    }

    private static void loadDevYml(MockEnvironment env) throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application-dev.yml", new ClassPathResource("application-dev.yml"));
        sources.forEach(ps -> env.getPropertySources().addLast(ps));
    }

    private static DataSource mysqlDs(long id) {
        DataSource ds = new DataSource();
        ds.setId(id);
        ds.setGroupId(1L);
        ds.setType("MYSQL");
        ds.setHost("192.168.1.5");
        ds.setPort(3306);
        ds.setDatabaseName("transfer_demo");
        ds.setUsername("test_user");
        ds.setPassword("test_fixture_password");
        return ds;
    }

    private static TransferConfig mysqlTransfer() {
        return new TransferConfig(
                new TransferEndpointConfig(1L, "MYSQL", "transfer_demo", "sim_src_users", null,
                        TransferWriteMode.APPEND, null, null),
                new TransferEndpointConfig(2L, "MYSQL", "transfer_demo", "target_tbl", null,
                        TransferWriteMode.OVERWRITE_TABLE, null, null),
                List.of(new TransferFieldMapping("id", TransferMappingKind.SOURCE_FIELD, "id", null, null)),
                List.of()
        );
    }

    private static void assertSqlAndTransferBaseUrls(String yaml, String expectedBaseUrl) throws Exception {
        JsonNode root = FlowYamlMapper.parseTree(yaml);
        JsonNode sqlTask = findNodeById(root, "sql_1");
        assertThat(sqlTask).isNotNull();
        assertThat(sqlTask.path("internalBaseUrl").asText()).isEqualTo(expectedBaseUrl);
        assertTransferEnvBaseUrl(yaml, expectedBaseUrl);
    }

    private static void assertTransferEnvBaseUrl(String yaml, String expectedBaseUrl) throws Exception {
        JsonNode task = findNodeById(FlowYamlMapper.parseTree(yaml), "transfer_1");
        assertThat(task).isNotNull();
        assertThat(task.path("env").path("WB_DATA_INTERNAL_BASE_URL").asText()).isEqualTo(expectedBaseUrl);
    }

    private static JsonNode findNodeById(JsonNode node, String id) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isObject()) {
            if (id.equals(node.path("id").asText(null)) && node.has("type")) {
                return node;
            }
            for (var it = node.fields(); it.hasNext(); ) {
                JsonNode found = findNodeById(it.next().getValue(), id);
                if (found != null) {
                    return found;
                }
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                JsonNode found = findNodeById(child, id);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}
