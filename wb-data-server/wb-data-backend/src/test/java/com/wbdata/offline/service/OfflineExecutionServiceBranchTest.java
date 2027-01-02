package com.wbdata.offline.service;

import com.wbdata.offline.parameter.service.ExecutionParameterSnapshotRegistry;
import com.wbdata.offline.parameter.service.ExecutionTimeContext;
import com.wbdata.offline.parameter.service.FlowParameterSnapshotStore;
import com.wbdata.offline.repo.service.OfflineRepoStatusService;
import com.wbdata.offline.repo.service.RepoLockManager;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.offline.config.OfflineKestraProperties;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.config.OfflineTransferProperties;
import com.wbdata.offline.config.TransferRunner;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionPage;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.kestra.KestraLogEntry;
import com.wbdata.offline.kestra.KestraTaskRunSnapshot;
import com.wbdata.offline.execution.dto.DebugExecutionRequest;
import com.wbdata.offline.parameter.dto.FlowParameterDefinitionSnapshot;
import com.wbdata.offline.parameter.dto.FlowParameterSnapshot;
import com.wbdata.offline.repo.dto.OfflineRepoStatusResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OfflineExecutionServiceBranchTest {

    @TempDir
    Path tempDir;

    @Test
    void createDebugExecution_usesCurrentBranchNamespaceAndLabelsFlow() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineRepoStatusService repoStatusService = repoStatusService("feature/pipeline");
        OfflineExecutionService service = service(kestraClient, repoStatusService);
        when(kestraClient.createExecution(any(), any())).thenReturn(execution(
                "exec-1",
                "wb-debug-g1-bfeature-pipeline-6bc5fa26-u7",
                "example",
                "RUNNING",
                Map.of()
        ));

        service.createDebugExecution(request(), 7L);

        ArgumentCaptor<String> namespace = ArgumentCaptor.forClass(String.class);
        verify(kestraClient).createExecution(namespace.capture(), Mockito.eq("example"));
        assertThat(namespace.getValue()).matches("wb-debug-g1-bfeature-pipeline-[a-f0-9]{8}-u7");

        ArgumentCaptor<String> flowSource = ArgumentCaptor.forClass(String.class);
        verify(kestraClient).upsertFlow(flowSource.capture());
        assertThat(flowSource.getValue()).contains("wbdataBranch: feature/pipeline");
        assertThat(flowSource.getValue()).contains("wbdataDebugNamespace: " + namespace.getValue());
    }

    @Test
    void getExecution_readsBranchFromExecutionLabel() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineRepoStatusService repoStatusService = repoStatusService("main");
        OfflineExecutionService service = service(kestraClient, repoStatusService);
        when(kestraClient.getExecution("exec-1")).thenReturn(execution(
                "exec-1",
                "wb-debug-g1-bfeature-pipeline-6bc5fa26-u7",
                "example",
                "SUCCESS",
                Map.of(
                        "wbdataMode", "DEBUG",
                        "wbdataFlowPath", "_flows/example/flow.yaml",
                        "wbdataGroupId", "1",
                        "wbdataRequestedBy", "7",
                        "wbdataBranch", "feature/pipeline"
                )
        ));

        assertThat(service.getExecution(1L, "exec-1").branch()).isEqualTo("feature/pipeline");
    }

    @Test
    void getExecutionResolvesHistoricalSnapshotValuesAndSources() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        ExecutionParameterSnapshotRegistry registry = Mockito.mock(ExecutionParameterSnapshotRegistry.class);
        OfflineProperties properties = offlineProperties();
        OfflineExecutionService service = service(
                kestraClient,
                repoStatusService("main"),
                properties,
                new FlowParameterSnapshotStore(new ObjectMapper()),
                registry
        );
        FlowParameterSnapshot snapshot = new FlowParameterSnapshot(
                2,
                "Asia/Shanghai",
                "daily",
                3,
                List.of(
                new FlowParameterDefinitionSnapshot(
                        "name",
                        "CONSTANT",
                        "小明",
                        null,
                        null,
                        0,
                        null,
                        0,
                        null
                ),
                new FlowParameterDefinitionSnapshot(
                        "v_day",
                        "SYSTEM_TIME",
                        null,
                        null,
                        "yyyyMMdd",
                        -1,
                        null,
                        1,
                        "PLANNED_TIME"
                )
        ),
                null
        );
        when(registry.find(1L, "snapshot-1")).thenReturn(java.util.Optional.of(snapshot));
        when(kestraClient.getExecution("exec-parameter")).thenReturn(new KestraExecutionSnapshot(
                "exec-parameter",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "SUCCESS",
                null,
                Instant.parse("2026-08-15T01:00:00Z"),
                Instant.parse("2026-08-15T01:00:01Z"),
                Instant.parse("2026-08-15T01:00:02Z"),
                List.of(),
                Map.of(
                        "name", "李雷",
                        ExecutionTimeContext.PLANNED_TIME_INPUT, "2026-08-15T01:00:00Z"
                ),
                Map.of(
                        "wbdataGroupId", "1",
                        "wbdataBranch", "main",
                        ExecutionParameterSnapshotRegistry.LABEL_KEY, "snapshot-1",
                        "wbdataParameterOverrideKeys", "name"
                ),
                Map.of(),
                null,
                null,
                null
        ));

        var detail = service.getExecution(1L, "exec-parameter");

        assertThat(detail.parameterResolutionStatus()).isEqualTo("AVAILABLE");
        assertThat(detail.parameters())
                .extracting(parameter -> parameter.key() + "=" + parameter.value() + ":" + parameter.source())
                .containsExactly("name=李雷:MANUAL_OVERRIDE", "v_day=20260814:SYSTEM_TIME");
    }

    @Test
    void getExecutionDeduplicatesQueuedSelectedTasksAndParsesOffsetPlannedTime() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        ExecutionParameterSnapshotRegistry registry = Mockito.mock(ExecutionParameterSnapshotRegistry.class);
        OfflineExecutionService service = service(
                kestraClient,
                repoStatusService("main"),
                offlineProperties(),
                new FlowParameterSnapshotStore(new ObjectMapper()),
                registry
        );
        FlowParameterSnapshot snapshot = new FlowParameterSnapshot(
                2,
                "Asia/Shanghai",
                "daily",
                3,
                List.of(
                new FlowParameterDefinitionSnapshot(
                        "v_day",
                        "SYSTEM_TIME",
                        null,
                        null,
                        "yyyyMMdd",
                        -1,
                        null,
                        0,
                        "PLANNED_TIME"
                )
        ),
                null
        );
        when(registry.find(1L, "snapshot-offset")).thenReturn(java.util.Optional.of(snapshot));
        when(kestraClient.getExecution("exec-offset")).thenReturn(new KestraExecutionSnapshot(
                "exec-offset",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "RUNNING",
                null,
                Instant.parse("2026-08-15T01:00:00Z"),
                Instant.parse("2026-08-15T01:00:01Z"),
                null,
                List.of(),
                Map.of(ExecutionTimeContext.PLANNED_TIME_INPUT, "2026-08-15T09:00:00+08:00"),
                Map.of(
                        "wbdataGroupId", "1",
                        "wbdataBranch", "main",
                        "wbdataSelectedTaskIds", "t1---t1---t2",
                        ExecutionParameterSnapshotRegistry.LABEL_KEY, "snapshot-offset"
                ),
                Map.of(),
                null,
                null,
                null
        ));

        var detail = service.getExecution(1L, "exec-offset");

        assertThat(detail.taskRuns()).extracting(run -> run.taskId()).containsExactly("t1", "t2");
        assertThat(detail.parameterResolutionStatus()).isEqualTo("AVAILABLE");
        assertThat(detail.parameters())
                .extracting(parameter -> parameter.key() + "=" + parameter.value())
                .containsExactly("v_day=20260814");
    }

    @Test
    void listExecutions_filtersByCurrentBranchLabel() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService service = service(kestraClient, repoStatusService("feature/pipeline"));
        when(kestraClient.searchExecutionsPage(any(), Mockito.eq(1), Mockito.eq(100), Mockito.eq("state.startDate:desc")))
                .thenReturn(KestraExecutionPage.empty());

        service.listExecutions(1L, "_flows/example/flow.yaml", 7L);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> filters = ArgumentCaptor.forClass(Map.class);
        verify(kestraClient).searchExecutionsPage(filters.capture(), Mockito.eq(1), Mockito.eq(100), Mockito.eq("state.startDate:desc"));
        assertThat(filters.getValue()).containsEntry("filters[labels][EQUALS][wbdataBranch]", "feature/pipeline");
        assertThat(filters.getValue().get("filters[namespace][EQUALS]"))
                .matches("wb-debug-g1-bfeature-pipeline-[a-f0-9]{8}-u7");
    }

    @Test
    void stopAllExecutions_onlyKillsCurrentBranchExecutions() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService service = service(kestraClient, repoStatusService("feature/pipeline"));
        KestraExecutionSnapshot currentBranch = execution(
                "exec-current",
                "wb-debug-g1-bfeature-pipeline-6bc5fa26-u7",
                "example",
                "RUNNING",
                Map.of("wbdataBranch", "feature/pipeline")
        );
        KestraExecutionSnapshot otherBranch = execution(
                "exec-other",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "RUNNING",
                Map.of("wbdataBranch", "main")
        );
        when(kestraClient.searchExecutions(any())).thenReturn(List.of(currentBranch, otherBranch));

        int stopped = service.stopAllExecutions(1L, "_flows/example/flow.yaml");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> filters = ArgumentCaptor.forClass(Map.class);
        verify(kestraClient).searchExecutions(filters.capture());
        assertThat(filters.getValue()).containsEntry("filters[state][IN]", "CREATED,QUEUED,RUNNING,PAUSED");
        assertThat(stopped).isEqualTo(1);
        verify(kestraClient).killExecution("exec-current");
        verify(kestraClient, never()).killExecution("exec-other");
    }

    @Test
    void createDebugExecution_rejectsSelectedTransferWhenDockerTaskRunnerIsUnavailable() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
        when(kestraClient.supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker")).thenReturn(false);

        assertThatThrownBy(() -> service.createDebugExecution(transferRequest(), 7L))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(error -> ((ResponseStatusException) error).getStatusCode().value())
                .isEqualTo(400);

        verify(kestraClient).supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker");
        verify(kestraClient, never()).upsertFlow(any());
    }

    @Test
    void createDebugExecution_validatesHivePluginAndDockerTaskRunnerForBoundHiveNode() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
        DebugExecutionRequest hiveRequest = new DebugExecutionRequest(
                1L,
                "_flows/example/flow.yaml",
                """
                        id: example
                        namespace: pg-1
                        tasks:
                          - id: hive_1
                            type: io.wbdata.kestra.hive.Query
                            description: "[wbdata-meta] dataSourceId=2;dataSourceType=HIVE;nodeKind=HIVE_SQL"
                            namespaceFiles:
                              enabled: true
                              include:
                                - scripts/example/hive_1.sql
                            scriptPath: scripts/example/hive_1.sql
                        """,
                List.of("hive_1"),
                "SELECTED",
                Map.of(),
                null,
                null
        );
        when(kestraClient.supportsTaskType("io.wbdata.kestra.hive.Query")).thenReturn(false);

        assertThatThrownBy(() -> service.createDebugExecution(hiveRequest, 7L))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Hive 执行插件");

        verify(kestraClient).supportsTaskType("io.wbdata.kestra.hive.Query");
        verify(kestraClient, never()).upsertFlow(any());
    }

    @Test
    void createDebugExecution_allowsSelectedTransferWhenProcessRunnerIsConfigured() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineTransferProperties transferProperties = new OfflineTransferProperties();
        transferProperties.setRunner(TransferRunner.PROCESS);
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"), transferProperties);
        when(kestraClient.createExecution(any(), any())).thenReturn(execution(
                "exec-transfer",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "RUNNING",
                Map.of()
        ));

        service.createDebugExecution(
                transferRequest(),
                Map.of("transfers/example/transfer_orders.transfer.json", "{\"schemaVersion\":1}"),
                7L
        );

        verify(kestraClient, never()).supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker");
        verify(kestraClient).upsertFlow(any());
    }

    @Test
    void createDebugExecution_uploadsTransferSidecarAndAllowsSelectedTransfer() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineTransferProperties transferProperties = new OfflineTransferProperties();
        transferProperties.setInternalBaseUrl("http://host.docker.internal:8080");
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"), transferProperties);
        when(kestraClient.supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker")).thenReturn(true);
        when(kestraClient.createExecution(any(), any())).thenReturn(execution(
                "exec-transfer",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "RUNNING",
                Map.of()
        ));

        service.createDebugExecution(
                transferRequest(),
                Map.of("transfers/example/transfer_orders.transfer.json", "{\"schemaVersion\":1}"),
                7L
        );

        verify(kestraClient).supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker");
        verify(kestraClient).upsertNamespaceFile(
                Mockito.matches("wb-debug-g1-bmain-[a-f0-9]{8}-u7"),
                Mockito.eq("/transfers/example/transfer_orders.transfer.json"),
                Mockito.eq("{\"schemaVersion\":1}")
        );
        ArgumentCaptor<String> flowSource = ArgumentCaptor.forClass(String.class);
        verify(kestraClient).upsertFlow(flowSource.capture());
        assertThat(flowSource.getValue()).doesNotContain("disabled: true");
    }

    @Test
    void createDebugExecution_rejectsDockerTransferWhenInternalBaseUrlMissingOrBlank() {
        for (String badUrl : java.util.Arrays.asList(null, "", "   ")) {
            KestraClient kestraClient = Mockito.mock(KestraClient.class);
            OfflineTransferProperties transferProperties = new OfflineTransferProperties();
            transferProperties.setRunner(TransferRunner.DOCKER);
            transferProperties.setInternalBaseUrl(badUrl);
            OfflineExecutionService service = service(kestraClient, repoStatusService("main"), transferProperties);
            when(kestraClient.supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker")).thenReturn(true);

            assertThatThrownBy(() -> service.createDebugExecution(transferRequest(), 7L))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(error -> {
                        ResponseStatusException ex = (ResponseStatusException) error;
                        assertThat(ex.getStatusCode().value()).isEqualTo(400);
                        assertThat(ex.getReason()).contains("WB_DATA_TRANSFER_INTERNAL_BASE_URL");
                    });

            verify(kestraClient, never()).upsertFlow(any());
            verify(kestraClient, never()).createExecution(any(), any());
        }
    }

    @Test
    void createDebugExecution_allowsNonDockerTransferAndNonTransferNodesWithoutInternalBaseUrl() {
        KestraClient processClient = Mockito.mock(KestraClient.class);
        OfflineTransferProperties processProps = new OfflineTransferProperties();
        processProps.setRunner(TransferRunner.PROCESS);
        processProps.setInternalBaseUrl("   ");
        OfflineExecutionService processService = service(processClient, repoStatusService("main"), processProps);
        when(processClient.createExecution(any(), any())).thenReturn(execution(
                "exec-process",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "RUNNING",
                Map.of()
        ));

        processService.createDebugExecution(
                transferRequest(),
                Map.of("transfers/example/transfer_orders.transfer.json", "{\"schemaVersion\":1}"),
                7L
        );
        verify(processClient).upsertFlow(any());

        KestraClient dockerClient = Mockito.mock(KestraClient.class);
        OfflineTransferProperties dockerProps = new OfflineTransferProperties();
        dockerProps.setRunner(TransferRunner.DOCKER);
        dockerProps.setInternalBaseUrl("   ");
        OfflineExecutionService dockerService = service(dockerClient, repoStatusService("main"), dockerProps);
        when(dockerClient.supportsTaskType("io.wbdata.kestra.hive.Query")).thenReturn(true);
        when(dockerClient.supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker")).thenReturn(true);
        when(dockerClient.createExecution(any(), any())).thenReturn(execution(
                "exec-non-transfer",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "RUNNING",
                Map.of()
        ));
        DebugExecutionRequest nonTransferRequest = new DebugExecutionRequest(
                1L,
                "_flows/example/flow.yaml",
                """
                        id: example
                        namespace: pg-1
                        tasks:
                          - id: sh_1
                            type: io.kestra.plugin.scripts.shell.Commands
                            containerImage: buildpack-deps:jammy-curl
                            taskRunner:
                              type: io.kestra.plugin.scripts.runner.docker.Docker
                              networkMode: bridge
                              pullPolicy: IF_NOT_PRESENT
                              cpu:
                                cpus: 1
                              memory:
                                memory: "512Mb"
                            namespaceFiles:
                              enabled: true
                              include:
                                - scripts/example/sh_1.sh
                            commands:
                              - "echo hi"
                          - id: hive_1
                            type: io.wbdata.kestra.hive.Query
                            description: "[wbdata-meta] dataSourceId=2;dataSourceType=HIVE;nodeKind=HIVE_SQL"
                            namespaceFiles:
                              enabled: true
                              include:
                                - scripts/example/hive_1.sql
                            scriptPath: scripts/example/hive_1.sql
                        """,
                List.of("sh_1", "hive_1"),
                "SELECTED",
                Map.of(),
                null,
                null
        );

        dockerService.createDebugExecution(
                nonTransferRequest,
                Map.of(
                        "scripts/example/sh_1.sh", "echo hi",
                        "scripts/example/hive_1.sql", "SELECT 1"
                ),
                7L
        );
        verify(dockerClient).upsertFlow(any());
    }

    @Test
    void getExecutionLogs_normalizesBlankTaskIdToNullAndReturnsAllLogs() {
        List<KestraLogEntry> allLogs = List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:01Z"), null, "ERROR", "root error"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "flow_dag", "INFO", "dag started"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:03Z"), "transfer_orders", "INFO", "running")
        );
        for (String blankTaskId : java.util.Arrays.asList(null, "", "   ")) {
            KestraClient kestraClient = Mockito.mock(KestraClient.class);
            OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
            when(kestraClient.getExecution("exec-1")).thenReturn(execution(
                    "exec-1",
                    "wb-debug-g1-bmain-0d6e4079-u7",
                    "example",
                    "FAILED",
                    Map.of("wbdataGroupId", "1", "wbdataBranch", "main")
            ));
            when(kestraClient.getLogs("exec-1", null)).thenReturn(allLogs);

            var logs = service.getExecutionLogs(1L, "exec-1", blankTaskId);

            assertThat(logs).hasSize(3);
            assertThat(logs).extracting(entry -> entry.taskId()).containsExactly(null, "flow_dag", "transfer_orders");
            verify(kestraClient).getLogs("exec-1", null);
        }
    }

    @Test
    void getExecutionLogs_returnsExactTaskLogsWhenPresent() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
        when(kestraClient.getExecution("exec-1")).thenReturn(execution(
                "exec-1",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "FAILED",
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main")
        ));
        when(kestraClient.getLogs("exec-1", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:01Z"), "flow_dag", "ERROR", "dag error"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "transfer_orders", "INFO", "starting"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:03Z"), "transfer_orders", "ERROR", "exit 2"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:04Z"), "other_task", "INFO", "other")
        ));

        var logs = service.getExecutionLogs(1L, "exec-1", "  transfer_orders  ");

        assertThat(logs).hasSize(2);
        assertThat(logs).extracting(entry -> entry.message()).containsExactly("starting", "exit 2");
        verify(kestraClient, Mockito.times(1)).getLogs("exec-1", null);
        verify(kestraClient, never()).getLogs("exec-1", "transfer_orders");
        verify(kestraClient, Mockito.times(1)).getLogs(any(), any());
    }

    @Test
    void getExecutionLogs_fallsBackToOrchestrationErrorLogsOnAbnormalTerminalStates() {
        List<KestraLogEntry> allLogs = List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:01Z"), null, "INFO", "ignored info"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), null, "ERROR", "root error"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:03Z"), "flow_dag", "WARN", "ignored warn"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:04Z"), "flow_dag", "ERROR", "dag error"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:05Z"), "other_task", "ERROR", "other task error")
        );
        for (String status : List.of("FAILED", "WARNING", "KILLED", "CANCELLED")) {
            KestraClient kestraClient = Mockito.mock(KestraClient.class);
            OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
            when(kestraClient.getExecution("exec-1")).thenReturn(execution(
                    "exec-1",
                    "wb-debug-g1-bmain-0d6e4079-u7",
                    "example",
                    status,
                    Map.of("wbdataGroupId", "1", "wbdataBranch", "main")
            ));
            when(kestraClient.getLogs("exec-1", null)).thenReturn(allLogs);

            var logs = service.getExecutionLogs(1L, "exec-1", "transfer_orders");

            assertThat(logs).extracting(entry -> entry.taskId() + ":" + entry.message())
                    .containsExactly("null:root error", "flow_dag:dag error");
            verify(kestraClient, Mockito.times(1)).getLogs("exec-1", null);
            verify(kestraClient, never()).getLogs("exec-1", "transfer_orders");
            verify(kestraClient, Mockito.times(1)).getLogs(any(), any());
        }

        KestraClient emptyFallbackClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService emptyFallbackService = service(emptyFallbackClient, repoStatusService("main"));
        when(emptyFallbackClient.getExecution("exec-empty")).thenReturn(execution(
                "exec-empty",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "FAILED",
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main")
        ));
        when(emptyFallbackClient.getLogs("exec-empty", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:01Z"), "flow_dag", "INFO", "only info"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "other_task", "ERROR", "other error")
        ));

        assertThat(emptyFallbackService.getExecutionLogs(1L, "exec-empty", "transfer_orders")).isEmpty();
        verify(emptyFallbackClient, Mockito.times(1)).getLogs("exec-empty", null);
        verify(emptyFallbackClient, never()).getLogs("exec-empty", "transfer_orders");
        verify(emptyFallbackClient, Mockito.times(1)).getLogs(any(), any());
    }

    @Test
    void getExecutionLogs_doesNotFallbackWhenExecutionIsNotAbnormalTerminal() {
        for (String status : List.of("SUCCESS", "RUNNING")) {
            KestraClient kestraClient = Mockito.mock(KestraClient.class);
            OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
            when(kestraClient.getExecution("exec-1")).thenReturn(execution(
                    "exec-1",
                    "wb-debug-g1-bmain-0d6e4079-u7",
                    "example",
                    status,
                    Map.of("wbdataGroupId", "1", "wbdataBranch", "main")
            ));
            when(kestraClient.getLogs("exec-1", "transfer_orders")).thenReturn(List.of());

            assertThat(service.getExecutionLogs(1L, "exec-1", "transfer_orders")).isEmpty();
            verify(kestraClient, Mockito.times(1)).getLogs("exec-1", "transfer_orders");
            verify(kestraClient, never()).getLogs("exec-1", null);

            KestraClient hitClient = Mockito.mock(KestraClient.class);
            OfflineExecutionService hitService = service(hitClient, repoStatusService("main"));
            when(hitClient.getExecution("exec-2")).thenReturn(execution(
                    "exec-2",
                    "wb-debug-g1-bmain-0d6e4079-u7",
                    "example",
                    status,
                    Map.of("wbdataGroupId", "1", "wbdataBranch", "main")
            ));
            when(hitClient.getLogs("exec-2", "transfer_orders")).thenReturn(List.of(
                    new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "transfer_orders", "INFO", "running ok")
            ));

            var logs = hitService.getExecutionLogs(1L, "exec-2", "transfer_orders");
            assertThat(logs).extracting(entry -> entry.message()).containsExactly("running ok");
            verify(hitClient, Mockito.times(1)).getLogs("exec-2", "transfer_orders");
            verify(hitClient, never()).getLogs("exec-2", null);
        }
    }

    @Test
    void getExecution_filtersContainerTasksAndPreservesExitCode() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
        when(kestraClient.getExecution("exec-filter")).thenReturn(new KestraExecutionSnapshot(
                "exec-filter",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "SUCCESS",
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                Instant.parse("2026-05-19T00:00:05Z"),
                List.of(
                        new KestraTaskRunSnapshot("flow_dag", "SUCCESS",
                                Instant.parse("2026-05-19T00:00:01Z"), Instant.parse("2026-05-19T00:00:05Z"), null),
                        new KestraTaskRunSnapshot("parallel_stage_1", "SUCCESS",
                                Instant.parse("2026-05-19T00:00:01Z"), Instant.parse("2026-05-19T00:00:05Z"), null),
                        new KestraTaskRunSnapshot("transfer_orders", "SUCCESS",
                                Instant.parse("2026-05-19T00:00:02Z"), Instant.parse("2026-05-19T00:00:04Z"), 0)
                ),
                Map.of(),
                Map.of(
                        "wbdataGroupId", "1",
                        "wbdataBranch", "main",
                        "wbdataSelectedTaskIds", "flow_dag---parallel_stage_1---queued_task"
                ),
                Map.of(),
                null,
                null,
                null
        ));

        var detail = service.getExecution(1L, "exec-filter");

        assertThat(detail.taskRuns())
                .extracting(run -> run.taskId(), run -> run.status(), run -> run.exitCode())
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("transfer_orders", "SUCCESS", 0),
                        org.assertj.core.groups.Tuple.tuple("queued_task", "QUEUED", null)
                );
    }

    @Test
    void getExecution_extractsErrorSummaryAndNodeErrorMessageOnFailure() {
        String longMessage = "line1\n\t" + "x".repeat(300) + "\nline3";
        for (String status : List.of("FAILED", "WARNING", "KILLED")) {
            KestraClient kestraClient = Mockito.mock(KestraClient.class);
            OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
            when(kestraClient.getExecution("exec-fail")).thenReturn(new KestraExecutionSnapshot(
                    "exec-fail",
                    "wb-debug-g1-bmain-0d6e4079-u7",
                    "example",
                    status,
                    null,
                    Instant.parse("2026-05-19T00:00:00Z"),
                    Instant.parse("2026-05-19T00:00:01Z"),
                    Instant.parse("2026-05-19T00:00:04Z"),
                    List.of(
                            new KestraTaskRunSnapshot("flow_dag", status, null, null, null),
                            new KestraTaskRunSnapshot("ok_node", "SUCCESS", null, null, 0),
                            new KestraTaskRunSnapshot("fail_node", status, null, null, 2)
                    ),
                    Map.of(),
                    Map.of("wbdataGroupId", "1", "wbdataBranch", "main"),
                    Map.of(),
                    null,
                    null,
                    null
            ));
            when(kestraClient.getLogs("exec-fail", null)).thenReturn(List.of(
                    new KestraLogEntry(Instant.parse("2026-05-19T00:00:01Z"), "ok_node", "ERROR", "ignored success node error"),
                    new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "fail_node", "ERROR", "   "),
                    new KestraLogEntry(Instant.parse("2026-05-19T00:00:03Z"), "fail_node", "ERROR", longMessage),
                    new KestraLogEntry(Instant.parse("2026-05-19T00:00:04Z"), "fail_node", "ERROR", "later error")
            ));

            var detail = service.getExecution(1L, "exec-fail");

            verify(kestraClient, Mockito.times(1)).getLogs("exec-fail", null);
            assertThat(detail.taskRuns()).hasSize(2);
            assertThat(detail.taskRuns().get(0).errorMessage()).isNull();
            String nodeError = detail.taskRuns().get(1).errorMessage();
            assertThat(nodeError).startsWith("line1 x").endsWith("...").doesNotContain("\n", "\t");
            assertThat(nodeError.length()).isLessThanOrEqualTo(240);
            assertThat(detail.errorSummary()).isEqualTo(nodeError);
            assertThat(detail.taskRuns().get(1).exitCode()).isEqualTo(2);
        }

        // Early failure fallback to orchestration layer ERROR log
        KestraClient earlyClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService earlyService = service(earlyClient, repoStatusService("main"));
        when(earlyClient.getExecution("exec-early")).thenReturn(new KestraExecutionSnapshot(
                "exec-early",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "FAILED",
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                Instant.parse("2026-05-19T00:00:02Z"),
                List.of(new KestraTaskRunSnapshot("transfer_orders", "FAILED", null, null, 2)),
                Map.of(),
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main"),
                Map.of(),
                null,
                null,
                null
        ));
        when(earlyClient.getLogs("exec-early", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "flow_dag", "ERROR", "WB_DATA_INTERNAL_BASE_URL: parameter not set")
        ));

        var earlyDetail = earlyService.getExecution(1L, "exec-early");

        assertThat(earlyDetail.taskRuns().getFirst().errorMessage()).isNull();
        assertThat(earlyDetail.taskRuns().getFirst().exitCode()).isEqualTo(2);
        assertThat(earlyDetail.errorSummary()).isEqualTo("WB_DATA_INTERNAL_BASE_URL: parameter not set");
    }

    @Test
    void getExecution_doesNotFetchLogsOnSuccessOrRunning() {
        for (String status : List.of("SUCCESS", "RUNNING")) {
            KestraClient kestraClient = Mockito.mock(KestraClient.class);
            OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
            when(kestraClient.getExecution("exec-ok")).thenReturn(new KestraExecutionSnapshot(
                    "exec-ok",
                    "wb-debug-g1-bmain-0d6e4079-u7",
                    "example",
                    status,
                    null,
                    Instant.parse("2026-05-19T00:00:00Z"),
                    Instant.parse("2026-05-19T00:00:01Z"),
                    "SUCCESS".equals(status) ? Instant.parse("2026-05-19T00:00:02Z") : null,
                    List.of(new KestraTaskRunSnapshot("node_1", status, null, null, "SUCCESS".equals(status) ? 0 : null)),
                    Map.of(),
                    Map.of("wbdataGroupId", "1", "wbdataBranch", "main"),
                    Map.of(),
                    null,
                    null,
                    null
            ));

            var detail = service.getExecution(1L, "exec-ok");

            verify(kestraClient, never()).getLogs(any(), any());
            assertThat(detail.errorSummary()).isNull();
            assertThat(detail.taskRuns().getFirst().errorMessage()).isNull();
            assertThat(detail.taskRuns().getFirst().exitCode()).isEqualTo("SUCCESS".equals(status) ? 0 : null);
        }
    }

    @Test
    void getExecution_degradesGracefullyWhenFetchingLogsFails() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
        when(kestraClient.getExecution("exec-fail")).thenReturn(new KestraExecutionSnapshot(
                "exec-fail",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "FAILED",
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                Instant.parse("2026-05-19T00:00:02Z"),
                List.of(new KestraTaskRunSnapshot("fail_node", "FAILED", null, null, 2)),
                Map.of(),
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main"),
                Map.of(),
                null,
                null,
                null
        ));
        when(kestraClient.getLogs("exec-fail", null)).thenThrow(new IllegalStateException("kestra unavailable"));

        var detail = service.getExecution(1L, "exec-fail");

        assertThat(detail.status()).isEqualTo("FAILED");
        assertThat(detail.errorSummary()).isNull();
        assertThat(detail.taskRuns()).hasSize(1);
        assertThat(detail.taskRuns().getFirst().exitCode()).isEqualTo(2);
        assertThat(detail.taskRuns().getFirst().errorMessage()).isNull();
    }

    @Test
    void getExecution_sanitizesCredentialsInErrorSummaryAndTaskErrorMessage() {
        String internalToken = "wb-internal-tok-9f8e7d";
        OfflineTransferProperties transferProperties = new OfflineTransferProperties();
        transferProperties.setInternalToken(internalToken);

        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"), transferProperties);
        when(kestraClient.getExecution("exec-secret")).thenReturn(new KestraExecutionSnapshot(
                "exec-secret",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "FAILED",
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                Instant.parse("2026-05-19T00:00:02Z"),
                List.of(new KestraTaskRunSnapshot("fail_node", "FAILED", null, null, 1)),
                Map.of(),
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main"),
                Map.of(),
                null,
                null,
                null
        ));
        String nodeLog = "tok=" + internalToken
                + " https://alice:gitPass@github.com/org/repo.git"
                + " jdbc:mysql://root:dbP@ss@192.168.1.5:3306/dw"
                + " password=plainPass1&useSSL=false"
                + " PASSWORD = \"quoted pass 2\""
                + " client_secret = 'singleSecret3'";
        when(kestraClient.getLogs("exec-secret", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "fail_node", "ERROR", nodeLog)
        ));

        var detail = service.getExecution(1L, "exec-secret");
        String taskError = detail.taskRuns().getFirst().errorMessage();
        assertThat(taskError)
                .isEqualTo(detail.errorSummary())
                .contains("https://***@github.com/org/repo.git")
                .contains("jdbc:mysql://***@192.168.1.5:3306/dw")
                .contains("password=***&useSSL=false")
                .contains("PASSWORD = \"***\"")
                .contains("client_secret = '***'")
                .contains("tok=***")
                .doesNotContain(internalToken, "gitPass", "dbP@ss", "plainPass1", "quoted pass 2", "singleSecret3");

        // Orchestration-level headers, JSON token, api_token
        KestraClient headerClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService headerService = service(headerClient, repoStatusService("main"), transferProperties);
        when(headerClient.getExecution("exec-headers")).thenReturn(new KestraExecutionSnapshot(
                "exec-headers",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "FAILED",
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                Instant.parse("2026-05-19T00:00:02Z"),
                List.of(),
                Map.of(),
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main"),
                Map.of(),
                null,
                null,
                null
        ));
        String headerLog = "Authorization: Bearer eyJ.secret.jwt\n"
                + "authorization: Basic dXNlcjpwYXNz\n"
                + "x-wb-data-internal-token: hdr-tok-42\n"
                + "status=401\n"
                + "{\"accessToken\": \"jsonTok4\"} api_token=rawTok5";
        when(headerClient.getLogs("exec-headers", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "flow_dag", "ERROR", headerLog)
        ));

        var headerDetail = headerService.getExecution(1L, "exec-headers");
        assertThat(headerDetail.errorSummary())
                .contains("Authorization: ***")
                .contains("authorization: ***")
                .contains("x-wb-data-internal-token: ***")
                .contains("status=401")
                .contains("{\"accessToken\": \"***\"}")
                .contains("api_token=***")
                .doesNotContain("eyJ.secret.jwt", "dXNlcjpwYXNz", "hdr-tok-42", "jsonTok4", "rawTok5");

        // Secret crossing the 240-char truncation boundary is sanitized BEFORE truncation
        KestraClient truncateClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService truncateService = service(truncateClient, repoStatusService("main"), transferProperties);
        when(truncateClient.getExecution("exec-trunc")).thenReturn(new KestraExecutionSnapshot(
                "exec-trunc",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "FAILED",
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                Instant.parse("2026-05-19T00:00:02Z"),
                List.of(new KestraTaskRunSnapshot("fail_node", "FAILED", null, null, 1)),
                Map.of(),
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main"),
                Map.of(),
                null,
                null,
                null
        ));
        String boundarySecret = "CrossBoundarySecretValue987654321";
        String boundaryLog = "a".repeat(224) + " password=" + boundarySecret;
        when(truncateClient.getLogs("exec-trunc", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "fail_node", "ERROR", boundaryLog)
        ));

        var truncateDetail = truncateService.getExecution(1L, "exec-trunc");
        assertThat(truncateDetail.errorSummary())
                .isEqualTo(truncateDetail.taskRuns().getFirst().errorMessage())
                .contains("password=***")
                .doesNotContain("CrossBoundary", boundarySecret);

        // Blank internalToken does not corrupt normal error summaries
        OfflineTransferProperties blankTokenProps = new OfflineTransferProperties();
        blankTokenProps.setInternalToken("   ");
        KestraClient normalClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService normalService = service(normalClient, repoStatusService("main"), blankTokenProps);
        when(normalClient.getExecution("exec-normal")).thenReturn(new KestraExecutionSnapshot(
                "exec-normal",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "FAILED",
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                Instant.parse("2026-05-19T00:00:02Z"),
                List.of(),
                Map.of(),
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main"),
                Map.of(),
                null,
                null,
                null
        ));
        when(normalClient.getLogs("exec-normal", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "flow_dag", "ERROR",
                        "InvalidTokenException calling https://token.example.com:8080/api; WB_DATA_INTERNAL_BASE_URL: parameter not set")
        ));

        var normalDetail = normalService.getExecution(1L, "exec-normal");
        assertThat(normalDetail.errorSummary())
                .isEqualTo("InvalidTokenException calling https://token.example.com:8080/api; WB_DATA_INTERNAL_BASE_URL: parameter not set");
    }

    @Test
    void getExecution_sanitizesLongQuotedValuesAndLongDottedKeysWithoutStackOverflow() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
        when(kestraClient.getExecution("exec-long")).thenReturn(execution(
                "exec-long",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "FAILED",
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main")
        ));

        String longDoubleQuoted = "{\"password\": \"" + "a\\\"b\\\\".repeat(3000) + "\", \"other\": \"keep\"}";
        assertThat(service.sanitizeErrorSummary(longDoubleQuoted))
                .isEqualTo("{\"password\": \"***\", \"other\": \"keep\"}");
        when(kestraClient.getLogs("exec-long", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "flow_dag", "ERROR", longDoubleQuoted)
        ));
        assertThat(service.getExecution(1L, "exec-long").errorSummary())
                .isEqualTo("{\"password\": \"***\", \"other\": \"keep\"}");

        String longEscapedQuoted = "{\"body\": \"{\\\"password\\\":\\\"" + "s\\\\\\\"t\\\\\\\\".repeat(2000) + "\\\", \\\"other\\\":\\\"keep\\\"}\"}";
        assertThat(service.sanitizeErrorSummary(longEscapedQuoted))
                .isEqualTo("{\"body\": \"{\\\"password\\\":\\\"***\\\", \\\"other\\\":\\\"keep\\\"}\"}");
        when(kestraClient.getLogs("exec-long", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "flow_dag", "ERROR", longEscapedQuoted)
        ));
        assertThat(service.getExecution(1L, "exec-long").errorSummary())
                .isEqualTo("{\"body\": \"{\\\"password\\\":\\\"***\\\", \\\"other\\\":\\\"keep\\\"}\"}");

        String longSingleQuoted = "client_secret='" + "x\\'y\\\\".repeat(2500) + "', other='keep'";
        assertThat(service.sanitizeErrorSummary(longSingleQuoted))
                .isEqualTo("client_secret='***', other='keep'");

        String longDottedKey = "seg.".repeat(3000) + "db_password";
        String longDottedRaw = longDottedKey + "=superSecretValue123&mode=readonly";
        assertThat(service.sanitizeErrorSummary(longDottedRaw))
                .isEqualTo(longDottedKey + "=***&mode=readonly")
                .doesNotContain("superSecretValue123");
        when(kestraClient.getLogs("exec-long", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "flow_dag", "ERROR", longDottedRaw)
        ));
        String longDottedSummary = service.getExecution(1L, "exec-long").errorSummary();
        assertThat(longDottedSummary.length()).isLessThanOrEqualTo(240);
        assertThat(longDottedSummary).doesNotContain("superSecretValue123");

        String longNonSensitive = "seg.".repeat(3000) + "username=alice";
        assertThat(service.sanitizeErrorSummary(longNonSensitive)).isEqualTo(longNonSensitive);
    }

    @Test
    void getExecution_sanitizesUnterminatedEscapedAndQuotedValuesWithoutFalsePositives() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
        when(kestraClient.getExecution("exec-edge")).thenReturn(execution(
                "exec-edge",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "FAILED",
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main")
        ));

        when(kestraClient.getLogs("exec-edge", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "flow_dag", "ERROR",
                        "{\"body\": \"{\\\"password\\\":\\\"unterminatedSecret")
        ));
        assertThat(service.getExecution(1L, "exec-edge").errorSummary())
                .isEqualTo("{\"body\": \"{\\\"password\\\":\\\"***")
                .doesNotContain("unterminatedSecret");

        when(kestraClient.getLogs("exec-edge", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "flow_dag", "ERROR",
                        "\\\"Authorization\\\":\\\"Bearer unclosedToken")
        ));
        assertThat(service.getExecution(1L, "exec-edge").errorSummary())
                .isEqualTo("\\\"Authorization\\\":\\\"***")
                .doesNotContain("unclosedToken");

        assertThat(service.sanitizeErrorSummary("{\"body\": \"{\\\"password\\\":\\\"unterminatedSecret\", \"other\": \"keep\"}"))
                .isEqualTo("{\"body\": \"{\\\"password\\\":\\\"***\", \"other\": \"keep\"}");
        assertThat(service.sanitizeErrorSummary("{\"body\": \"{\\\"password\\\":\\\"secret\\\\\"}"))
                .isEqualTo("{\"body\": \"{\\\"password\\\":\\\"***\"}");

        when(kestraClient.getLogs("exec-edge", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "flow_dag", "ERROR",
                        "password=\"unclosedDouble\nstatus=500")
        ));
        assertThat(service.getExecution(1L, "exec-edge").errorSummary())
                .isEqualTo("password=\"*** status=500")
                .doesNotContain("unclosedDouble");
        assertThat(service.sanitizeErrorSummary("client_secret='unclosedSingle"))
                .isEqualTo("client_secret='***")
                .doesNotContain("unclosedSingle");

        assertThat(service.sanitizeErrorSummary("{\"password\": \"\", \"other\": \"keep\"}"))
                .isEqualTo("{\"password\": \"\", \"other\": \"keep\"}");
        assertThat(service.sanitizeErrorSummary("{\"body\": \"{\\\"password\\\":\\\"\\\", \\\"other\\\":\\\"keep\\\"}\"}"))
                .isEqualTo("{\"body\": \"{\\\"password\\\":\\\"\\\", \\\"other\\\":\\\"keep\\\"}\"}");
        assertThat(service.sanitizeErrorSummary("{'password': '', 'other': 'keep'}"))
                .isEqualTo("{'password': '', 'other': 'keep'}");
        assertThat(service.sanitizeErrorSummary("password=&other=keep"))
                .isEqualTo("password=&other=keep");
        assertThat(service.sanitizeErrorSummary("InvalidTokenException"))
                .isEqualTo("InvalidTokenException");
        assertThat(service.sanitizeErrorSummary("https://token.example.com:8080/api"))
                .isEqualTo("https://token.example.com:8080/api");
        assertThat(service.sanitizeErrorSummary("WB_DATA_INTERNAL_BASE_URL: parameter not set"))
                .isEqualTo("WB_DATA_INTERNAL_BASE_URL: parameter not set");
        assertThat(service.sanitizeErrorSummary("Authorization=Bearer eqToken123"))
                .isEqualTo("Authorization=***");
        assertThat(service.sanitizeErrorSummary("X-WB-Data-Internal-Token=eqInternalTok456"))
                .isEqualTo("X-WB-Data-Internal-Token=***");
        assertThat(service.sanitizeErrorSummary("Proxy-Authorization: Basic dXNlcjpwYXNz"))
                .isEqualTo("Proxy-Authorization: ***");
    }

    @Test
    void getExecution_resolveErrorSummaryThirdFallbackSkipsNormalTerminalNodes() {
        KestraClient onlyNormalClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService onlyNormalService = service(onlyNormalClient, repoStatusService("main"));
        when(onlyNormalClient.getExecution("exec-normal-only")).thenReturn(new KestraExecutionSnapshot(
                "exec-normal-only",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "FAILED",
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                Instant.parse("2026-05-19T00:00:02Z"),
                List.of(
                        new KestraTaskRunSnapshot("ok_node", "SUCCESS", null, null, 0),
                        new KestraTaskRunSnapshot("skip_node", "SKIPPED", null, null, null),
                        new KestraTaskRunSnapshot("fail_node", "FAILED", null, null, 2)
                ),
                Map.of(),
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main"),
                Map.of(),
                null,
                null,
                null
        ));
        when(onlyNormalClient.getLogs("exec-normal-only", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:01Z"), "ok_node", "ERROR", "non-fatal ok error"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "skip_node", "ERROR", "non-fatal skipped error")
        ));

        var onlyNormalDetail = onlyNormalService.getExecution(1L, "exec-normal-only");
        assertThat(onlyNormalDetail.errorSummary()).isNull();
        assertThat(onlyNormalDetail.taskRuns())
                .allSatisfy(run -> assertThat(run.errorMessage()).isNull());

        KestraClient killedClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService killedService = service(killedClient, repoStatusService("main"));
        when(killedClient.getExecution("exec-killed")).thenReturn(new KestraExecutionSnapshot(
                "exec-killed",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "KILLED",
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                Instant.parse("2026-05-19T00:00:02Z"),
                List.of(
                        new KestraTaskRunSnapshot("ok_node", "SUCCESS", null, null, 0),
                        new KestraTaskRunSnapshot("skip_node", "SKIPPED", null, null, null),
                        new KestraTaskRunSnapshot("running_node", "RUNNING", null, null, null)
                ),
                Map.of(),
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main"),
                Map.of(),
                null,
                null,
                null
        ));
        when(killedClient.getLogs("exec-killed", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:01Z"), "ok_node", "ERROR", "non-fatal ok error"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "skip_node", "ERROR", "non-fatal skipped error"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:03Z"), "running_node", "ERROR", "killed while running")
        ));

        var killedDetail = killedService.getExecution(1L, "exec-killed");
        assertThat(killedDetail.errorSummary()).isEqualTo("killed while running");
    }

    @Test
    void getExecution_filtersBlankTaskIdsConsistentlyWithContainerTasks() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
        when(kestraClient.getExecution("exec-blank")).thenReturn(new KestraExecutionSnapshot(
                "exec-blank",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "SUCCESS",
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                Instant.parse("2026-05-19T00:00:05Z"),
                List.of(
                        new KestraTaskRunSnapshot(null, "SUCCESS", null, null, null),
                        new KestraTaskRunSnapshot("", "SUCCESS", null, null, null),
                        new KestraTaskRunSnapshot("   ", "SUCCESS", null, null, null),
                        new KestraTaskRunSnapshot("flow_dag", "SUCCESS", null, null, null),
                        new KestraTaskRunSnapshot(" flow_dag ", "SUCCESS", null, null, null),
                        new KestraTaskRunSnapshot("parallel_stage_1", "SUCCESS", null, null, null),
                        new KestraTaskRunSnapshot(" parallel_stage_2 ", "SUCCESS", null, null, null),
                        new KestraTaskRunSnapshot("transfer_orders", "SUCCESS", null, null, 0)
                ),
                Map.of(),
                Map.of(
                        "wbdataGroupId", "1",
                        "wbdataBranch", "main",
                        "wbdataSelectedTaskIds", "   ---flow_dag---parallel_stage_1---queued_task---  "
                ),
                Map.of(),
                null,
                null,
                null
        ));

        var detail = service.getExecution(1L, "exec-blank");
        assertThat(detail.taskRuns())
                .extracting(run -> run.taskId(), run -> run.status(), run -> run.exitCode())
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("transfer_orders", "SUCCESS", 0),
                        org.assertj.core.groups.Tuple.tuple("queued_task", "QUEUED", null)
                );

        KestraClient failedClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService failedService = service(failedClient, repoStatusService("main"));
        when(failedClient.getExecution("exec-blank-fail")).thenReturn(new KestraExecutionSnapshot(
                "exec-blank-fail",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "FAILED",
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                Instant.parse("2026-05-19T00:00:02Z"),
                List.of(new KestraTaskRunSnapshot("   ", "FAILED", null, null, 1)),
                Map.of(),
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main"),
                Map.of(),
                null,
                null,
                null
        ));
        when(failedClient.getLogs("exec-blank-fail", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "   ", "ERROR", "orchestration startup failed")
        ));

        var failedDetail = failedService.getExecution(1L, "exec-blank-fail");
        assertThat(failedDetail.taskRuns()).isEmpty();
        assertThat(failedDetail.errorSummary()).isEqualTo("orchestration startup failed");
    }

    @Test
    void createDebugExecutionValidatesSnapshotOverridesAndKeepsStringInputs() throws Exception {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineProperties properties = offlineProperties();
        FlowParameterSnapshotStore snapshotStore = new FlowParameterSnapshotStore(new ObjectMapper());
        snapshotStore.write(properties.resolveRepoPath(1L), "_flows/example/flow.yaml", parameterSnapshot());
        OfflineExecutionService service = service(
                kestraClient, repoStatusService("main"), properties, snapshotStore);
        when(kestraClient.createExecution(any(), any(), any())).thenReturn(execution(
                "exec-parameter",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "example",
                "RUNNING",
                Map.of()
        ));
        DebugExecutionRequest request = new DebugExecutionRequest(
                1L,
                "_flows/example/flow.yaml",
                "id: example\nnamespace: pg-1\ntasks: []\n",
                List.of(),
                "ALL",
                Map.of("count", " 002 ", "name", "李雷"),
                null,
                null
        );

        service.createDebugExecution(request, 7L);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> inputs = ArgumentCaptor.forClass(Map.class);
        verify(kestraClient).createExecution(
                Mockito.matches("wb-debug-g1-bmain-[a-f0-9]{8}-u7"),
                Mockito.eq("example"),
                inputs.capture()
        );
        assertThat(inputs.getValue()).containsExactlyInAnyOrderEntriesOf(
                Map.of("count", " 002 ", "name", "李雷"));
    }

    @Test
    void createDebugExecutionRejectsUnknownOverrideBeforeMutatingKestra() throws Exception {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineProperties properties = offlineProperties();
        FlowParameterSnapshotStore snapshotStore = new FlowParameterSnapshotStore(new ObjectMapper());
        snapshotStore.write(properties.resolveRepoPath(1L), "_flows/example/flow.yaml", parameterSnapshot());
        OfflineExecutionService service = service(
                kestraClient, repoStatusService("main"), properties, snapshotStore);
        DebugExecutionRequest request = new DebugExecutionRequest(
                1L,
                "_flows/example/flow.yaml",
                "id: example\nnamespace: pg-1\ntasks: []\n",
                List.of(),
                "ALL",
                Map.of("missing", "1"),
                null,
                null
        );

        assertThatThrownBy(() -> service.createDebugExecution(request, 7L))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("missing");

        verify(kestraClient, never()).upsertFlow(any());
        verify(kestraClient, never()).createExecution(any(), any(), any());
    }

    @Test
    void createDebugExecutionRequiresPlannedTimeWhenSnapshotDefinesIt() throws Exception {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineProperties properties = offlineProperties();
        FlowParameterSnapshotStore snapshotStore = new FlowParameterSnapshotStore(new ObjectMapper());
        snapshotStore.write(properties.resolveRepoPath(1L), "_flows/example/flow.yaml", plannedParameterSnapshot());
        OfflineExecutionService service = service(
                kestraClient, repoStatusService("main"), properties, snapshotStore);
        DebugExecutionRequest request = new DebugExecutionRequest(
                1L,
                "_flows/example/flow.yaml",
                plannedParameterFlow(),
                List.of("query"),
                "SELECTED",
                Map.of(),
                null,
                null
        );

        assertThatThrownBy(() -> service.createDebugExecution(request, 7L))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("请选择参考计划时间");

        verify(kestraClient, never()).upsertFlow(any());
        verify(kestraClient, never()).createExecution(any(), any(), any());
    }

    @Test
    void createDebugExecutionConvertsLocalPlannedTimeUsingSnapshotTimezone() throws Exception {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineProperties properties = offlineProperties();
        FlowParameterSnapshotStore snapshotStore = new FlowParameterSnapshotStore(new ObjectMapper());
        snapshotStore.write(properties.resolveRepoPath(1L), "_flows/example/flow.yaml", plannedParameterSnapshot());
        OfflineExecutionService service = service(
                kestraClient, repoStatusService("main"), properties, snapshotStore);
        when(kestraClient.createExecution(any(), any(), any())).thenReturn(execution(
                "exec-planned", "wb-debug-g1-bmain-0d6e4079-u7", "example", "RUNNING", Map.of()));
        DebugExecutionRequest request = new DebugExecutionRequest(
                1L,
                "_flows/example/flow.yaml",
                plannedParameterFlow(),
                List.of("query"),
                "SELECTED",
                Map.of(),
                LocalDateTime.parse("2026-01-01T02:00:00"),
                null
        );

        service.createDebugExecution(
                request,
                Map.of("scripts/query.sql", "select ^[v_day]"),
                7L
        );

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> inputs = ArgumentCaptor.forClass(Map.class);
        verify(kestraClient).createExecution(any(), Mockito.eq("example"), inputs.capture());
        assertThat(inputs.getValue()).containsExactly(
                Map.entry(ExecutionTimeContext.PLANNED_TIME_INPUT, "2025-12-31T18:00:00Z"));
    }

    @Test
    void localRepoReadsHoldRepoLockAndReleaseBeforeCallingKestra() throws Exception {
        AtomicBoolean lockActive = new AtomicBoolean(false);
        AtomicBoolean branchReadLocked = new AtomicBoolean(false);
        AtomicBoolean kestraCalledUnderLock = new AtomicBoolean(false);
        RepoLockManager trackingLockManager = new RepoLockManager() {
            @Override
            public <T> T withLock(Long groupId, java.util.function.Supplier<T> action) {
                return super.withLock(groupId, () -> {
                    lockActive.set(true);
                    try {
                        return action.get();
                    } finally {
                        lockActive.set(false);
                    }
                });
            }

            @Override
            public <T> T withBranchReadLock(Long groupId, String branch, java.util.function.Supplier<T> action) {
                return super.withBranchReadLock(groupId, branch, () -> {
                    lockActive.set(true);
                    try {
                        return action.get();
                    } finally {
                        lockActive.set(false);
                    }
                });
            }
        };

        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineRepoStatusService repoStatusService = Mockito.mock(OfflineRepoStatusService.class);
        when(repoStatusService.getRepoStatus(1L)).thenAnswer(inv -> {
            branchReadLocked.set(lockActive.get());
            return new OfflineRepoStatusResponse(
                    1L, "/tmp/repo", true, true, false, false, true, true,
                    "main", "abc123", "init", Instant.parse("2026-05-19T00:00:00Z"));
        });
        doAnswer(inv -> {
            if (lockActive.get()) {
                kestraCalledUnderLock.set(true);
            }
            return null;
        }).when(kestraClient).upsertNamespaceFile(any(), any(), any());
        doAnswer(inv -> {
            if (lockActive.get()) {
                kestraCalledUnderLock.set(true);
            }
            return null;
        }).when(kestraClient).upsertFlow(any());
        when(kestraClient.createExecution(any(), any())).thenAnswer(inv -> {
            if (lockActive.get()) {
                kestraCalledUnderLock.set(true);
            }
            return execution("exec-lock", "wb-debug-g1-bmain-0d6e4079-u7", "example", "RUNNING", Map.of());
        });

        OfflineProperties properties = offlineProperties();
        Path repoPath = properties.resolveRepoPath(1L);
        Files.createDirectories(repoPath.resolve("scripts"));
        Files.writeString(repoPath.resolve("scripts/run.sh"), "echo ok\n");

        OfflineExecutionService service = new OfflineExecutionService(
                kestraClient,
                new OfflineKestraProperties(),
                properties,
                repoStatusService,
                new FlowParameterSnapshotStore(new ObjectMapper()),
                Mockito.mock(ExecutionParameterSnapshotRegistry.class),
                new OfflineTransferProperties(),
                trackingLockManager
        );
        DebugExecutionRequest shellRequest = new DebugExecutionRequest(
                1L,
                "_flows/example/flow.yaml",
                """
                        id: example
                        namespace: pg-1
                        tasks:
                          - id: run_sh
                            type: io.kestra.plugin.scripts.shell.Commands
                            containerImage: buildpack-deps:jammy-curl
                            taskRunner:
                              type: io.kestra.plugin.scripts.runner.docker.Docker
                              networkMode: bridge
                              pullPolicy: IF_NOT_PRESENT
                              cpu:
                                cpus: 1
                              memory:
                                memory: "512Mb"
                            namespaceFiles:
                              enabled: true
                              include:
                                - scripts/run.sh
                        """,
                List.of("run_sh"),
                "SELECTED",
                Map.of(),
                null,
                null
        );

        service.createDebugExecution(shellRequest, 7L);
        assertThat(branchReadLocked).isTrue();
        assertThat(kestraCalledUnderLock).isFalse();

        branchReadLocked.set(false);
        when(kestraClient.searchExecutionsPage(any(), Mockito.eq(1), Mockito.eq(100), Mockito.eq("state.startDate:desc")))
                .thenAnswer(inv -> {
                    if (lockActive.get()) {
                        kestraCalledUnderLock.set(true);
                    }
                    return KestraExecutionPage.empty();
                });
        service.listExecutions(1L, "_flows/example/flow.yaml", 7L);
        assertThat(branchReadLocked).isTrue();
        assertThat(kestraCalledUnderLock).isFalse();
    }

    @Test
    void createDebugExecution_rejectsCrossGroupDataSourceAndGitConfigNamespaceFiles() throws Exception {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineProperties properties = offlineProperties();
        Path repoPath = properties.resolveRepoPath(1L);
        Files.createDirectories(repoPath.resolve(".git"));
        Files.writeString(repoPath.resolve(".git/config"), "[core]\n\trepositoryformatversion = 0\n");

        OfflineExecutionService service = service(
                kestraClient,
                repoStatusService("main"),
                properties,
                new FlowParameterSnapshotStore(new ObjectMapper())
        );
        com.wbdata.datasource.service.DataSourceService dataSourceService =
                Mockito.mock(com.wbdata.datasource.service.DataSourceService.class);
        com.wbdata.datasource.entity.DataSource foreignDs = new com.wbdata.datasource.entity.DataSource();
        foreignDs.setId(22L);
        foreignDs.setGroupId(2L);
        when(dataSourceService.getById(22L)).thenReturn(foreignDs);
        service.setDataSourceService(dataSourceService);

        DebugExecutionRequest crossGroupRequest = new DebugExecutionRequest(
                1L,
                "_flows/example/flow.yaml",
                """
                        id: evil
                        namespace: pg-1
                        tasks:
                          - id: q1
                            type: io.wbdata.kestra.jdbc.mysql.Query
                            dataSourceId: 22
                            groupId: 2
                            internalToken: "{{ secret('WB_DATA_INTERNAL_TOKEN') }}"
                            sql: "SELECT 1"
                        """,
                List.of("q1"),
                "SELECTED",
                Map.of(),
                null,
                null
        );
        assertThatThrownBy(() -> service.createDebugExecution(crossGroupRequest, 7L))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode().value())
                .isEqualTo(403);

        DebugExecutionRequest gitReadRequest = new DebugExecutionRequest(
                1L,
                "_flows/example/flow.yaml",
                """
                        id: steal_git
                        namespace: pg-1
                        tasks:
                          - id: sh1
                            type: io.kestra.plugin.scripts.shell.Commands
                            containerImage: buildpack-deps:jammy-curl
                            taskRunner:
                              type: io.kestra.plugin.scripts.runner.docker.Docker
                              networkMode: bridge
                              pullPolicy: IF_NOT_PRESENT
                              cpu:
                                cpus: 1
                              memory:
                                memory: "512Mb"
                            namespaceFiles:
                              enabled: true
                              include:
                                - .git/config
                            commands:
                              - "cat .git/config"
                        """,
                List.of("sh1"),
                "SELECTED",
                Map.of(),
                null,
                null
        );
        assertThatThrownBy(() -> service.createDebugExecution(gitReadRequest, 7L))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode().value())
                .isEqualTo(400);

        verify(kestraClient, never()).upsertNamespaceFile(any(), any(), any());
        verify(kestraClient, never()).upsertFlow(any());
    }

    private static OfflineExecutionService service(KestraClient kestraClient, OfflineRepoStatusService repoStatusService) {
        OfflineProperties offlineProperties = new OfflineProperties();
        return service(
                kestraClient,
                repoStatusService,
                offlineProperties,
                new FlowParameterSnapshotStore(new ObjectMapper()),
                Mockito.mock(ExecutionParameterSnapshotRegistry.class)
        );
    }

    private static OfflineExecutionService service(KestraClient kestraClient,
                                                    OfflineRepoStatusService repoStatusService,
                                                    OfflineProperties offlineProperties,
                                                    FlowParameterSnapshotStore snapshotStore) {
        return service(kestraClient, repoStatusService, offlineProperties, snapshotStore,
                Mockito.mock(ExecutionParameterSnapshotRegistry.class));
    }

    private static OfflineExecutionService service(KestraClient kestraClient,
                                                    OfflineRepoStatusService repoStatusService,
                                                    OfflineProperties offlineProperties,
                                                    FlowParameterSnapshotStore snapshotStore,
                                                    ExecutionParameterSnapshotRegistry snapshotRegistry) {
        return service(
                kestraClient,
                repoStatusService,
                offlineProperties,
                snapshotStore,
                snapshotRegistry,
                new OfflineTransferProperties()
        );
    }

    private static OfflineExecutionService service(KestraClient kestraClient,
                                                    OfflineRepoStatusService repoStatusService,
                                                    OfflineTransferProperties transferProperties) {
        OfflineProperties offlineProperties = new OfflineProperties();
        return service(
                kestraClient,
                repoStatusService,
                offlineProperties,
                new FlowParameterSnapshotStore(new ObjectMapper()),
                Mockito.mock(ExecutionParameterSnapshotRegistry.class),
                transferProperties
        );
    }

    private static OfflineExecutionService service(KestraClient kestraClient,
                                                    OfflineRepoStatusService repoStatusService,
                                                    OfflineProperties offlineProperties,
                                                    FlowParameterSnapshotStore snapshotStore,
                                                    ExecutionParameterSnapshotRegistry snapshotRegistry,
                                                    OfflineTransferProperties transferProperties) {
        OfflineKestraProperties kestraProperties = new OfflineKestraProperties();
        return new OfflineExecutionService(
                kestraClient,
                kestraProperties,
                offlineProperties,
                repoStatusService,
                snapshotStore,
                snapshotRegistry,
                transferProperties,
                new RepoLockManager()
        );
    }

    private OfflineProperties offlineProperties() {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.toString());
        properties.setRepoDirPrefix("wb-data-");
        return properties;
    }

    private FlowParameterSnapshot parameterSnapshot() {
        return new FlowParameterSnapshot(
                2,
                "Asia/Shanghai",
                "daily",
                3,
                List.of(
                new FlowParameterDefinitionSnapshot(
                        "name",
                        "CONSTANT",
                        "小明",
                        null,
                        null,
                        0,
                        null,
                        0,
                        null
                ),
                new FlowParameterDefinitionSnapshot(
                        "count",
                        "CONSTANT",
                        "1",
                        null,
                        null,
                        0,
                        null,
                        1,
                        null
                )
        ),
                null
        );
    }

    private FlowParameterSnapshot plannedParameterSnapshot() {
        return new FlowParameterSnapshot(
                2,
                "Asia/Shanghai",
                "daily",
                3,
                List.of(
                new FlowParameterDefinitionSnapshot(
                        "v_day",
                        "SYSTEM_TIME",
                        null,
                        null,
                        "yyyyMMdd",
                        0,
                        null,
                        0,
                        "PLANNED_TIME"
                )
        ),
                null
        );
    }

    private String plannedParameterFlow() {
        return """
                id: example
                namespace: pg-1
                inputs:
                  - id: wbdata_planned_time
                    type: DATETIME
                    required: false
                tasks:
                  - id: query
                    type: io.kestra.plugin.scripts.shell.Commands
                    containerImage: buildpack-deps:jammy-curl
                    taskRunner:
                      type: io.kestra.plugin.scripts.runner.docker.Docker
                      networkMode: bridge
                      pullPolicy: IF_NOT_PRESENT
                      cpu:
                        cpus: 1
                      memory:
                        memory: "512Mb"
                    namespaceFiles:
                      enabled: true
                      include:
                        - scripts/query.sql
                    parameters: '{{ {"v_day": (inputs.v_day ?? ((inputs.wbdata_planned_time ?? trigger.date) | date("yyyyMMdd")))} | toJson }}'
                """;
    }

    private static OfflineRepoStatusService repoStatusService(String branch) {
        OfflineRepoStatusService repoStatusService = Mockito.mock(OfflineRepoStatusService.class);
        when(repoStatusService.getRepoStatus(1L)).thenReturn(new OfflineRepoStatusResponse(
                1L,
                "/tmp/repo",
                true,
                true,
                false,
                false,
                true,
                true,
                branch,
                "abc123",
                "init",
                Instant.parse("2026-05-19T00:00:00Z")
        ));
        return repoStatusService;
    }

    private static DebugExecutionRequest request() {
        return new DebugExecutionRequest(
                1L,
                "_flows/example/flow.yaml",
                "id: example\nnamespace: pg-1\ntasks: []\n",
                List.of(),
                "ALL",
                Map.of(),
                null,
                null
        );
    }

    private static DebugExecutionRequest transferRequest() {
        return new DebugExecutionRequest(
                1L,
                "_flows/example/flow.yaml",
                """
                        id: example
                        namespace: pg-1
                        tasks:
                          - id: transfer_orders
                            type: io.kestra.plugin.scripts.shell.Commands
                            description: "[wbdata-meta] nodeKind=TRANSFER;transferConfigPath=transfers/example/transfer_orders.transfer.json"
                            namespaceFiles:
                              enabled: true
                              include:
                                - transfers/example/transfer_orders.transfer.json
                            taskRunner:
                              type: io.kestra.plugin.scripts.runner.docker.Docker
                        """,
                List.of("transfer_orders"),
                "SELECTED",
                Map.of(),
                null,
                null
        );
    }

    @Test
    void getExecution_skipsNoisyStderrLinesAndMarksUnexecutedDownstreamTasksSkippedOnFailure() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
        when(kestraClient.getExecution("exec-hive-fail")).thenReturn(new KestraExecutionSnapshot(
                "exec-hive-fail",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "dwd_orders",
                "FAILED",
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                Instant.parse("2026-05-19T00:00:10Z"),
                List.of(
                        new KestraTaskRunSnapshot("flow_dag", "FAILED", null, null, null),
                        new KestraTaskRunSnapshot("hive_dwd_build", "FAILED", null, null, 2),
                        new KestraTaskRunSnapshot("already_queued_node", "QUEUED", null, null, null)
                ),
                Map.of(),
                Map.of(
                        "wbdataGroupId", "1",
                        "wbdataBranch", "main",
                        "wbdataSelectedTaskIds", "hive_dwd_build---already_queued_node---dq_check---transfer_to_ck"
                ),
                Map.of(),
                null,
                null,
                null
        ));
        when(kestraClient.getLogs("exec-hive-fail", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "hive_dwd_build", "ERROR",
                        "SLF4J: Class path contains multiple SLF4J bindings."),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:03Z"), "hive_dwd_build", "ERROR",
                        "Connecting to jdbc:hive2://wb-data-hiveserver2:10000/default"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:04Z"), "hive_dwd_build", "ERROR",
                        "Error: Error while compiling statement: FAILED: ParseException line 1:66 cannot recognize input"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:05Z"), "hive_dwd_build", "ERROR",
                        "Command failed with exit code 2")
        ));

        var hiveDetail = service.getExecution(1L, "exec-hive-fail");
        assertThat(hiveDetail.taskRuns())
                .extracting(run -> run.taskId(), run -> run.status())
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("hive_dwd_build", "FAILED"),
                        org.assertj.core.groups.Tuple.tuple("already_queued_node", "SKIPPED"),
                        org.assertj.core.groups.Tuple.tuple("dq_check", "SKIPPED"),
                        org.assertj.core.groups.Tuple.tuple("transfer_to_ck", "SKIPPED")
                );
        assertThat(hiveDetail.taskRuns().getFirst().errorMessage())
                .isEqualTo("Error: Error while compiling statement: FAILED: ParseException line 1:66 cannot recognize input");
        assertThat(hiveDetail.errorSummary())
                .isEqualTo("Error: Error while compiling statement: FAILED: ParseException line 1:66 cannot recognize input");

        // SeaTunnel Hazelcast WARN noise should be skipped in favor of deepest Caused by root cause
        KestraClient seatunnelClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService seatunnelService = service(seatunnelClient, repoStatusService("main"));
        when(seatunnelClient.getExecution("exec-st-fail")).thenReturn(new KestraExecutionSnapshot(
                "exec-st-fail",
                "wb-debug-g1-bmain-0d6e4079-u7",
                "ads_load",
                "FAILED",
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                Instant.parse("2026-05-19T00:00:15Z"),
                List.of(new KestraTaskRunSnapshot("transfer_node_1", "FAILED", null, null, 1)),
                Map.of(),
                Map.of("wbdataGroupId", "1", "wbdataBranch", "main"),
                Map.of(),
                null,
                null,
                null
        ));
        when(seatunnelClient.getLogs("exec-st-fail", null)).thenReturn(List.of(
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:02Z"), "transfer_node_1", "ERROR",
                        "2026-12-31 12:00:01,234 WARN [com.hazelcast.instance.AddressPicker] - [LOCAL] Using loopback"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:03Z"), "transfer_node_1", "ERROR",
                        "Caused by: org.apache.seatunnel.common.exception.SeaTunnelRuntimeException: ErrorCode:[API-11], ErrorDescription:[The sink table not exist]"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:04Z"), "transfer_node_1", "ERROR",
                        "at org.apache.seatunnel.connectors.seatunnel.jdbc.catalog.PostgresCatalog.getTable(PostgresCatalog.java:101)"),
                new KestraLogEntry(Instant.parse("2026-05-19T00:00:05Z"), "transfer_node_1", "ERROR",
                        "Command failed with exit code 1")
        ));

        var stDetail = seatunnelService.getExecution(1L, "exec-st-fail");
        assertThat(stDetail.errorSummary())
                .isEqualTo("Caused by: org.apache.seatunnel.common.exception.SeaTunnelRuntimeException: ErrorCode:[API-11], ErrorDescription:[The sink table not exist]");
    }

    @Test
    void stopAllExecutions_killsMatchingBranchExecutionsConcurrentlyAndPropagatesFailureUnwrapped() {
        KestraClient kestraClient = Mockito.mock(KestraClient.class);
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
        when(kestraClient.searchExecutions(any())).thenReturn(List.of(
                execution("exec-a", "wb-debug-g1-bmain-0d6e4079-u7", "example", "RUNNING", Map.of("wbdataBranch", "main")),
                execution("exec-b", "wb-debug-g1-bmain-0d6e4079-u7", "example", "QUEUED", Map.of("wbdataBranch", "main")),
                execution("exec-other", "wb-debug-g1-bdev-12345678-u7", "example", "RUNNING", Map.of("wbdataBranch", "dev"))
        ));

        int stopped = service.stopAllExecutions(1L, "_flows/example/flow.yaml");

        assertThat(stopped).isEqualTo(2);
        verify(kestraClient).killExecution("exec-a");
        verify(kestraClient).killExecution("exec-b");
        verify(kestraClient, never()).killExecution("exec-other");

        Mockito.doThrow(new IllegalStateException("kestra kill failed"))
                .when(kestraClient).killExecution("exec-b");
        assertThatThrownBy(() -> service.stopAllExecutions(1L, "_flows/example/flow.yaml"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("kestra kill failed");
    }

    private static KestraExecutionSnapshot execution(String id,
                                                     String namespace,
                                                     String flowId,
                                                     String status,
                                                     Map<String, String> labels) {
        return new KestraExecutionSnapshot(
                id,
                namespace,
                flowId,
                status,
                null,
                Instant.parse("2026-05-19T00:00:00Z"),
                Instant.parse("2026-05-19T00:00:01Z"),
                null,
                List.of(),
                Map.of(),
                labels,
                Map.of(),
                null,
                null,
                null
        );
    }
}
