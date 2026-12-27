package com.wbdata.offline.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.offline.config.OfflineKestraProperties;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.config.OfflineTransferBaseUrlResolver;
import com.wbdata.offline.config.OfflineTransferProperties;
import com.wbdata.offline.dto.NodePosition;
import com.wbdata.offline.dto.SaveOfflineFlowDocumentRequest;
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
import com.wbdata.offline.transfer.dto.TransferConfig;
import com.wbdata.offline.transfer.dto.TransferEndpointConfig;
import com.wbdata.offline.transfer.dto.TransferFieldMapping;
import com.wbdata.offline.transfer.dto.TransferMappingKind;
import com.wbdata.offline.transfer.dto.TransferWriteMode;
import com.wbdata.offline.transfer.service.TransferConfigFileService;
import com.wbdata.offline.yaml.FlowYamlMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.boot.context.properties.bind.Binder;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OfflineTransferDevEnvIntegrationTest {

    @org.junit.jupiter.api.io.TempDir
    Path tempDir;

    @Test
    void devDebugCompileSaveCompileAndPrecheckAllShareResolvedBaseUrlAndToken() throws Exception {
        List<PropertySource<?>> yamlSources = new YamlPropertySourceLoader()
                .load("application-dev.yml", new ClassPathResource("application-dev.yml"));
        MockEnvironment env = new MockEnvironment().withProperty("server.port", "18082");
        yamlSources.forEach(ps -> env.getPropertySources().addLast(ps));
        env.setActiveProfiles("dev");

        OfflineTransferProperties props = Binder.get(env)
                .bind("wbdata.offline.transfer", OfflineTransferProperties.class)
                .orElseGet(OfflineTransferProperties::new);
        InetAddress fixedIp = InetAddress.getByAddress(new byte[]{(byte) 192, (byte) 168, 1, 4});
        OfflineTransferBaseUrlResolver resolver = new OfflineTransferBaseUrlResolver((host, port) -> fixedIp, List::of);
        props.setInternalBaseUrl(resolver.resolve(props, env));

        assertThat(props.getInternalBaseUrl()).isEqualTo("http://192.168.1.4:18082");
        assertThat(props.getDockerVolumes()).containsExactly("wb-data_hive-warehouse:/opt/hive/data/warehouse");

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
        OfflineFlowDocumentService documentService = new OfflineFlowDocumentService(
                offlineProperties,
                contentService,
                locks,
                mirrors,
                transferConfigFileService,
                snapshotStore,
                new FlowParameterBindingAssembler(mock(com.wbdata.parameter.service.ParameterGroupService.class), snapshotStore),
                new FlowGraphDraftBuilder(mock(DataSourceService.class), transferConfigFileService),
                registry,
                props,
                new OfflineHiveConfigStore(objectMapper),
                null
        );

        TransferConfig transfer = new TransferConfig(
                new TransferEndpointConfig(1L, "MYSQL", "transfer_demo", "sim_src_users", null,
                        TransferWriteMode.APPEND, null, null),
                new TransferEndpointConfig(2L, "MYSQL", "transfer_demo", "target_tbl", null,
                        TransferWriteMode.OVERWRITE_TABLE, null, null),
                List.of(new TransferFieldMapping("id", TransferMappingKind.SOURCE_FIELD, "id", null, null)),
                List.of()
        );
        String flowPath = "_flows/transfer_check/flow.yaml";
        SaveOfflineFlowDocumentRequest saveRequest = new SaveOfflineFlowDocumentRequest(
                1L, flowPath, null, 0L,
                List.of(new SaveOfflineFlowStageRequest("main", List.of(new SaveOfflineFlowNodeRequest(
                        "transfer_1", null, "TRANSFER", null, null, null, transfer, null)))),
                List.of(),
                Map.of("transfer_1", new NodePosition(10, 20)),
                null, null, null, "Asia/Shanghai", null, null
        );
        var savedDoc = documentService.saveFlowDocument(saveRequest);

        Path repo = offlineProperties.resolveRepoPath(1L);
        assertTransferEnvAndVolumes(Files.readString(repo.resolve(flowPath)), "http://192.168.1.4:18082",
                "wb-data_hive-warehouse:/opt/hive/data/warehouse");
        assertTransferEnvAndVolumes(Files.readString(repo.resolve(".wb-data/kestra-flows/transfer_check.yaml")),
                "http://192.168.1.4:18082", "wb-data_hive-warehouse:/opt/hive/data/warehouse");

        var currentDoc = documentService.getFlowDocument(1L, flowPath);
        var compiled = documentService.compileFlowDraft(new DebugDocumentExecutionRequest(
                1L, flowPath, currentDoc.documentHash(), currentDoc.documentUpdatedAt(),
                saveRequest.stages(), saveRequest.edges(), currentDoc.layout(),
                List.of("transfer_1"), "SELECTED", Map.of(), null, null
        ));
        assertTransferEnvAndVolumes(compiled.content(), "http://192.168.1.4:18082",
                "wb-data_hive-warehouse:/opt/hive/data/warehouse");

        KestraClient kestraClient = mock(KestraClient.class);
        when(kestraClient.supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker")).thenReturn(true);
        OfflineRepoStatusService repoStatusService = mock(OfflineRepoStatusService.class);
        when(repoStatusService.getCurrentBranch(1L)).thenReturn("qa/batch-d-unit");
        KestraExecutionSnapshot execStub = new KestraExecutionSnapshot(
                "exec-sim013", "ns", "transfer_check", "RUNNING", null,
                Instant.now(), null, null, List.of(), Map.of(), Map.of(), Map.of(), null, null, null);
        when(kestraClient.createExecution(anyString(), anyString())).thenReturn(execStub);
        OfflineExecutionService executionService = new OfflineExecutionService(
                kestraClient,
                new OfflineKestraProperties(),
                offlineProperties,
                repoStatusService,
                snapshotStore,
                mock(ExecutionParameterSnapshotRegistry.class),
                props,
                locks
        );

        var response = executionService.createDebugExecution(new DebugExecutionRequest(
                1L, flowPath, compiled.content(), List.of("transfer_1"), "SELECTED", Map.of(), null, null), 7L);
        assertThat(response.executionId()).isEqualTo("exec-sim013");
        ArgumentCaptor<String> flowCaptor = ArgumentCaptor.forClass(String.class);
        verify(kestraClient).upsertFlow(flowCaptor.capture());
        assertTransferEnvAndVolumes(flowCaptor.getValue(), "http://192.168.1.4:18082",
                "wb-data_hive-warehouse:/opt/hive/data/warehouse");
        assertThat(savedDoc.flowId()).isEqualTo("transfer_check");
        assertThat(FlowYamlMapper.parse(flowCaptor.getValue()).requireId()).isEqualTo("transfer_check");
    }

    private static void assertTransferEnvAndVolumes(String yaml, String expectedBaseUrl, String expectedVolume) {
        JsonNode task = findNodeById(FlowYamlMapper.parseTree(yaml), "transfer_1");
        assertThat(task).as("must contain transfer_1 task in " + yaml).isNotNull();
        JsonNode env = task.get("env");
        assertThat(env).as("transfer task env").isNotNull();
        assertThat(env.path("WB_DATA_INTERNAL_BASE_URL").asText()).isEqualTo(expectedBaseUrl);
        assertThat(env.path("WB_DATA_INTERNAL_BASE_URL").asText())
                .doesNotContain("host.docker.internal", "omarchy.local");
        assertThat(env.path("WB_DATA_INTERNAL_TOKEN").asText())
                .isEqualTo("{{ secret('WB_DATA_INTERNAL_TOKEN') }}");
        JsonNode volumes = task.path("taskRunner").path("volumes");
        assertThat(volumes.isArray()).isTrue();
        assertThat(volumes.get(0).asText()).isEqualTo(expectedVolume);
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
