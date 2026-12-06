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
        OfflineExecutionService service = service(kestraClient, repoStatusService("main"));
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
