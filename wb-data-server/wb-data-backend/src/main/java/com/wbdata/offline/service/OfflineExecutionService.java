package com.wbdata.offline.service;

import com.wbdata.offline.parameter.service.ExecutionParameterResolver;
import com.wbdata.offline.parameter.service.ExecutionParameterSnapshotRegistry;
import com.wbdata.offline.parameter.service.ExecutionTimeContext;
import com.wbdata.offline.parameter.service.FlowParameterSnapshotStore;
import com.wbdata.offline.repo.dto.OfflineRepoStatusResponse;
import com.wbdata.offline.repo.service.OfflineRepoStatusService;
import com.wbdata.offline.repo.service.RepoLockManager;

import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.config.OfflineKestraProperties;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.config.OfflineTransferProperties;
import com.wbdata.offline.config.TransferRunner;
import com.wbdata.offline.execution.dto.DebugExecutionRequest;
import com.wbdata.offline.parameter.dto.FlowParameterSnapshot;
import com.wbdata.offline.execution.dto.OfflineExecutionDetailResponse;
import com.wbdata.offline.execution.dto.OfflineExecutionListItem;
import com.wbdata.offline.execution.dto.ExecutionLogEntry;
import com.wbdata.offline.execution.dto.ExecutionTaskRun;
import com.wbdata.offline.execution.dto.OfflineExecutionResponse;
import com.wbdata.offline.execution.dto.OfflineExecutionScriptResponse;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionPage;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.kestra.KestraLogEntry;
import com.wbdata.offline.kestra.KestraTaskRunSnapshot;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class OfflineExecutionService {

    private static final String TRANSFER_DOCKER_TASK_RUNNER_TYPE = "io.kestra.plugin.scripts.runner.docker.Docker";
    private static final int DEBUG_EXECUTION_LIST_LIMIT = 100;
    private static final int KESTRA_IO_CONCURRENCY = 8;
    private static final String SORT_START_DATE_DESC = "state.startDate:desc";
    private static final String ACTIVE_DEBUG_STATES = "CREATED,QUEUED,RUNNING,PAUSED";

    private final KestraClient kestraClient;
    private final OfflineKestraProperties offlineKestraProperties;
    private final OfflineProperties offlineProperties;
    private final OfflineRepoStatusService offlineRepoStatusService;
    private final FlowParameterSnapshotStore parameterSnapshotStore;
    private final ExecutionParameterSnapshotRegistry executionParameterSnapshotRegistry;
    private final OfflineTransferProperties transferProperties;
    private final RepoLockManager repoLockManager;
    private final OfflineFlowYamlSupport yamlSupport = new OfflineFlowYamlSupport();
    private final OfflineFlowSecurityValidator securityValidator = new OfflineFlowSecurityValidator(new FlowYamlCodec());
    private final ExecutionParameterResolver parameterResolver = new ExecutionParameterResolver();
    private final ExecutionLogAnalyzer logAnalyzer = new ExecutionLogAnalyzer();
    @org.springframework.lang.Nullable
    private com.wbdata.environment.service.RuntimeEnvironmentService runtimeEnvironmentService;
    @org.springframework.lang.Nullable
    private com.wbdata.datasource.service.DataSourceService dataSourceService;
    @org.springframework.lang.Nullable
    private com.wbdata.offline.config.OfflineShellProperties shellProperties;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRuntimeEnvironmentService(
            @org.springframework.lang.Nullable com.wbdata.environment.service.RuntimeEnvironmentService runtimeEnvironmentService) {
        this.runtimeEnvironmentService = runtimeEnvironmentService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDataSourceService(
            @org.springframework.lang.Nullable com.wbdata.datasource.service.DataSourceService dataSourceService) {
        this.dataSourceService = dataSourceService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setShellProperties(
            @org.springframework.lang.Nullable com.wbdata.offline.config.OfflineShellProperties shellProperties) {
        this.shellProperties = shellProperties;
    }

    public OfflineExecutionResponse createDebugExecution(DebugExecutionRequest request, Long requestedBy) {
        return createDebugExecution(request, Collections.emptyMap(), requestedBy);
    }

    public OfflineExecutionResponse createDebugExecution(DebugExecutionRequest request,
                                                         Map<String, String> namespaceFileOverrides,
                                                         Long requestedBy) {
        boolean shellEnabled = shellProperties == null || shellProperties.isEnabled();
        boolean requireDockerShell = transferProperties != null
                && transferProperties.getRunner() == com.wbdata.offline.config.TransferRunner.DOCKER;
        String restrictedNetwork = transferProperties == null ? null : transferProperties.getDockerNetwork();
        securityValidator.validateForGroup(
                new OfflineFlowSecurityValidator.ValidationContext(
                        request.groupId(), dataSourceService, shellEnabled, requireDockerShell, restrictedNetwork),
                request.content());
        OfflineFlowYamlSupport.FlowIdentity identity = yamlSupport.parseIdentity(request.content());
        OfflineFlowNameRules.assertValidExecutionFlowId(identity.flowId());
        String snapshotId = yamlSupport.readLabel(
                request.content(), ExecutionParameterSnapshotRegistry.LABEL_KEY);
        LocalDebugContext localContext = repoLockManager.withBranchReadLock(request.groupId(), () -> new LocalDebugContext(
                readCurrentBranchUnlocked(request.groupId()),
                snapshotId != null ? null : readParameterSnapshotFromRepoUnlocked(request)
        ));
        FlowParameterSnapshot parameterSnapshot = snapshotId != null
                ? executionParameterSnapshotRegistry.find(request.groupId(), snapshotId)
                        .orElseThrow(() -> new ResponseStatusException(
                                HttpStatus.BAD_REQUEST, "任务引用的执行参数快照不存在"))
                : localContext.parameterSnapshot();
        Map<String, String> overrides = parameterResolver.resolveOverrides(
                parameterSnapshot, request.parameterOverrides());
        String effectiveEnvCode = resolveDebugEnvCode(request.envCode());
        Set<String> actualSelectedTaskIds = getActualSelectedTaskIds(request);
        validateSelectedTaskTypes(request, actualSelectedTaskIds);
        String sourceRevision = yamlSupport.sha256Hex(request.content());
        String branch = localContext.branch();
        String debugNamespace = offlineKestraProperties.buildDebugNamespace(request.groupId(), requestedBy, branch);
        String debugFlow = yamlSupport.buildDebugFlow(
                request.content(),
                debugNamespace,
                request.flowPath(),
                request.groupId(),
                requestedBy,
                branch,
                sourceRevision,
                request.mode(),
                new java.util.ArrayList<>(actualSelectedTaskIds),
                overrides.keySet(),
                effectiveEnvCode
        );
        Map<String, String> inputs = buildExecutionInputs(
                request, parameterSnapshot, overrides, effectiveEnvCode);

        syncNamespaceFiles(request.groupId(), request.content(), debugNamespace, namespaceFileOverrides);
        kestraClient.upsertFlow(debugFlow);
        KestraExecutionSnapshot execution = inputs.isEmpty()
                ? kestraClient.createExecution(debugNamespace, identity.flowId())
                : kestraClient.createExecution(debugNamespace, identity.flowId(), inputs);
        return new OfflineExecutionResponse(
                execution.id(),
                "DEBUG",
                request.flowPath(),
                sourceRevision,
                execution.status(),
                execution.createdAt()
        );
    }

    private FlowParameterSnapshot readParameterSnapshotFromRepoUnlocked(DebugExecutionRequest request) {
        Path repoPath = offlineProperties.resolveRepoPath(request.groupId());
        try {
            return parameterSnapshotStore.read(repoPath, request.flowPath())
                    .map(FlowParameterSnapshotStore.SnapshotFile::snapshot)
                    .orElse(null);
        } catch (IOException ex) {
            throw new IllegalStateException("读取任务参数快照失败", ex);
        }
    }

    private record LocalDebugContext(String branch, FlowParameterSnapshot parameterSnapshot) {
    }

    private Map<String, String> buildExecutionInputs(DebugExecutionRequest request,
                                                     FlowParameterSnapshot snapshot,
                                                     Map<String, String> overrides,
                                                     String effectiveEnvCode) {
        Map<String, String> inputs = new LinkedHashMap<>(overrides);
        if (hasEnvSensitiveParameters(snapshot) && effectiveEnvCode != null && !effectiveEnvCode.isBlank()) {
            inputs.put(FlowParameterCompiler.ENV_INPUT, effectiveEnvCode);
        }
        if (!requiresPlannedTimeContext(snapshot)) {
            return Collections.unmodifiableMap(inputs);
        }
        if (request.plannedTime() == null) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "当前任务 包含计划时间参数，请选择参考计划时间");
        }
        ZoneId runtimeZone = resolveRuntimeZone(snapshot);
        List<ZoneOffset> validOffsets = runtimeZone.getRules().getValidOffsets(request.plannedTime());
        if (validOffsets.size() != 1) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "参考计划时间在运行时区中不存在或不唯一，请换一个时间");
        }
        Instant plannedTime = request.plannedTime().atOffset(validOffsets.getFirst()).toInstant();
        inputs.put(ExecutionTimeContext.PLANNED_TIME_INPUT, plannedTime.toString());
        return Collections.unmodifiableMap(inputs);
    }

    private String resolveDebugEnvCode(String requestedEnvCode) {
        if (requestedEnvCode != null && !requestedEnvCode.isBlank()) {
            String trimmed = requestedEnvCode.trim();
            return runtimeEnvironmentService != null
                    ? runtimeEnvironmentService.requireActive(trimmed).getCode()
                    : trimmed;
        }
        return runtimeEnvironmentService != null
                ? runtimeEnvironmentService.getDefaultDebugCode()
                : com.wbdata.environment.service.RuntimeEnvironmentService.DEFAULT_DEV_CODE;
    }

    private boolean hasEnvSensitiveParameters(FlowParameterSnapshot snapshot) {
        if (snapshot == null || snapshot.definitions() == null) {
            return false;
        }
        return snapshot.definitions().stream()
                .anyMatch(definition -> "CONSTANT".equals(definition.valueSource())
                        && definition.envValues() != null
                        && !definition.envValues().isEmpty());
    }

    private boolean requiresPlannedTimeContext(FlowParameterSnapshot snapshot) {
        if (snapshot == null) {
            return false;
        }
        return snapshot.definitions().stream()
                .anyMatch(definition -> "SYSTEM_TIME".equals(definition.valueSource())
                        && "PLANNED_TIME".equals(
                                definition.timeBasis() == null ? "PLANNED_TIME" : definition.timeBasis()));
    }

    private ZoneId resolveRuntimeZone(FlowParameterSnapshot snapshot) {
        if (snapshot == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前任务 缺少参数快照");
        }
        if (snapshot.runtimeTimezone() == null || snapshot.runtimeTimezone().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前任务 缺少运行时区");
        }
        try {
            return ZoneId.of(snapshot.runtimeTimezone());
        } catch (RuntimeException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务运行时区不合法");
        }
    }

    private Set<String> getActualSelectedTaskIds(DebugExecutionRequest request) {
        if (!"ALL".equalsIgnoreCase(request.mode()) && request.selectedTaskIds() != null && !request.selectedTaskIds().isEmpty()) {
            return new LinkedHashSet<>(request.selectedTaskIds());
        }
        OfflineFlowYamlSupport.FlowGraph graph = yamlSupport.parseGraph(request.content());
        return graph.nodes().stream()
                .map(OfflineFlowNode::taskId)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    }

    private void validateSelectedTaskTypes(DebugExecutionRequest request, Set<String> selectedTaskIds) {
        OfflineFlowYamlSupport.FlowGraph graph = yamlSupport.parseGraph(request.content());
        for (OfflineFlowNode node : graph.nodes()) {
            if (!selectedTaskIds.contains(node.taskId())) {
                continue;
            }
            if ("TRANSFER".equalsIgnoreCase(node.kind())) {
                validateDockerTaskRunner(node.taskId(), "传输节点");
                validateTransferInternalBaseUrl(node.taskId());
                continue;
            }
            if ("HIVE_SQL".equalsIgnoreCase(node.kind())) {
                if (node.dataSourceId() != null) {
                    if (!kestraClient.supportsTaskType(OfflineNodeTaskCompiler.HIVE_QUERY_TASK_TYPE)) {
                        throw new ResponseStatusException(
                                HttpStatus.BAD_REQUEST,
                                "当前 Kestra 未安装 Hive 执行插件，节点 " + node.taskId() + " 暂时无法执行"
                        );
                    }
                    validateDockerTaskRunner(node.taskId(), "HiveSQL 节点");
                }
                continue;
            }
            if (!OfflineFlowNodeKinds.isJdbcSql(node.kind())) {
                continue;
            }
            if (node.dataSourceType() == null || node.dataSourceType().isBlank()) {
                continue;
            }
            if ("HIVE".equalsIgnoreCase(node.dataSourceType())) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "SQL 节点不再支持 Hive 数据源，节点 " + node.taskId() + " 请改用 HiveSQL 节点"
                );
            }

            String taskType = OfflineNodeTaskCompiler.resolveKestraQueryTaskType(node.dataSourceType());
            if (!kestraClient.supportsTaskType(taskType)) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "当前 Kestra 未安装 " + node.dataSourceType() + " 执行插件，节点 " + node.taskId() + " 暂时无法执行"
                );
            }
        }
    }

    private void validateDockerTaskRunner(String taskId, String nodeLabel) {
        if (transferProperties.getRunner() != TransferRunner.DOCKER) {
            return;
        }
        if (!kestraClient.supportsTaskType(TRANSFER_DOCKER_TASK_RUNNER_TYPE)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "当前 Kestra 不支持 Docker task runner，" + nodeLabel + " " + taskId + " 暂时无法执行"
            );
        }
    }

    private void validateTransferInternalBaseUrl(String taskId) {
        if (transferProperties.getRunner() != TransferRunner.DOCKER) {
            return;
        }
        String internalBaseUrl = transferProperties.getInternalBaseUrl();
        if (internalBaseUrl == null || internalBaseUrl.isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "当前服务未配置传输节点回调地址（wbdata.offline.transfer.internal-base-url / 环境变量 WB_DATA_TRANSFER_INTERNAL_BASE_URL），"
                            + "数据传输节点 " + taskId + " 无法启动，请配置 WB_DATA_TRANSFER_INTERNAL_BASE_URL 后重启服务再重试"
            );
        }
    }

    public List<OfflineExecutionListItem> listExecutions(Long groupId, String flowPath) {
        return listExecutions(groupId, flowPath, null);
    }

    public List<OfflineExecutionListItem> listExecutions(Long groupId, String flowPath, Long requestedBy) {
        String branch = readCurrentBranch(groupId);
        KestraExecutionPage page = kestraClient.searchExecutionsPage(
                buildExecutionSearchFilters(groupId, flowPath, requestedBy, branch),
                1,
                DEBUG_EXECUTION_LIST_LIMIT,
                SORT_START_DATE_DESC
        );
        List<KestraExecutionSnapshot> results = page == null ? List.of() : page.results();
        return results.stream()
                .filter(execution -> matchesRequestedBy(execution, requestedBy))
                .filter(execution -> matchesBranch(execution, branch))
                .sorted(Comparator.comparing(KestraExecutionSnapshot::createdAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .map(this::toListItem)
                .toList();
    }

    public OfflineExecutionDetailResponse getExecution(Long groupId, String executionId) {
        KestraExecutionSnapshot execution = kestraClient.getExecution(executionId);
        ensureExecutionAccessible(execution, groupId);

        boolean abnormalTerminal = logAnalyzer.isAbnormalTerminalStatus(execution.status());
        String internalToken = transferProperties == null ? null : transferProperties.getInternalToken();
        List<KestraLogEntry> executionLogs = abnormalTerminal ? loadLogsQuietly(executionId) : List.of();
        Map<String, String> taskErrorMessages = abnormalTerminal
                ? logAnalyzer.extractTaskErrorMessages(executionLogs, internalToken)
                : Map.of();

        java.util.List<ExecutionTaskRun> taskRuns = new java.util.ArrayList<>();
        Set<String> seenTaskIds = new LinkedHashSet<>();

        if (execution.taskRuns() != null) {
            for (KestraTaskRunSnapshot taskRun : execution.taskRuns()) {
                if (taskRun == null || !logAnalyzer.isUserTaskId(taskRun.taskId())) {
                    continue;
                }
                seenTaskIds.add(taskRun.taskId());
                String normalizedTaskStatus = abnormalTerminal && logAnalyzer.isUnexecutedWaitingStatus(taskRun.status())
                        ? "SKIPPED"
                        : taskRun.status();
                String errorMessage = abnormalTerminal && logAnalyzer.isAbnormalTerminalStatus(normalizedTaskStatus)
                        ? taskErrorMessages.get(taskRun.taskId())
                        : null;
                taskRuns.add(ExecutionTaskRun.of(
                        taskRun.taskId(),
                        normalizedTaskStatus,
                        taskRun.startDate(),
                        taskRun.endDate(),
                        taskRun.exitCode(),
                        errorMessage
                ));
            }
        }

        Map<String, String> labels = labels(execution);
        String targetNodesStr = labels.get("wbdataSelectedTaskIds");
        String unexecutedTaskStatus = abnormalTerminal ? "SKIPPED" : "QUEUED";
        if (targetNodesStr != null && !targetNodesStr.isBlank()) {
            for (String targetNode : targetNodesStr.split("---")) {
                String taskId = targetNode.trim();
                if (!taskId.isEmpty() && !seenTaskIds.contains(taskId) && logAnalyzer.isUserTaskId(taskId)) {
                    seenTaskIds.add(taskId);
                    taskRuns.add(ExecutionTaskRun.of(
                            taskId,
                            unexecutedTaskStatus,
                            null,
                            null
                    ));
                }
            }
        }

        String errorSummary = abnormalTerminal
                ? logAnalyzer.resolveExecutionErrorSummary(taskRuns, executionLogs, internalToken)
                : null;
        ExecutionParameterResolver.Resolution parameterResolution = resolveExecutionParameters(
                groupId, execution, labels);
        return new OfflineExecutionDetailResponse(
                execution.id(),
                labels.getOrDefault("wbdataMode", "DEBUG"),
                labels.get("wbdataFlowPath"),
                parseRequestedBy(execution),
                labels.get("wbdataBranch"),
                labels.get("wbdataSourceRevision"),
                execution.status(),
                execution.createdAt(),
                execution.startDate(),
                execution.endDate(),
                taskRuns,
                parameterResolution == null ? parameterResolutionStatus(execution) : parameterResolution.status(),
                parameterResolution == null ? List.of() : parameterResolution.parameters(),
                errorSummary
        );
    }

    private ExecutionParameterResolver.Resolution resolveExecutionParameters(Long groupId,
                                                                              KestraExecutionSnapshot execution,
                                                                              Map<String, String> executionLabels) {
        String snapshotId = executionLabels.get(ExecutionParameterSnapshotRegistry.LABEL_KEY);
        if (snapshotId == null || snapshotId.isBlank()) {
            return null;
        }
        var snapshot = executionParameterSnapshotRegistry.find(groupId, snapshotId).orElse(null);
        if (snapshot == null) {
            return null;
        }
        Set<String> overrideKeys = splitLabelValues(executionLabels.get("wbdataParameterOverrideKeys"));
        String envCode = executionLabels.get("wbdataEnv");
        return parameterResolver.resolveExecution(
                snapshot,
                execution.inputs(),
                new ExecutionTimeContext(readPlannedTime(execution), execution.startDate()),
                overrideKeys,
                envCode);
    }

    private Instant readPlannedTime(KestraExecutionSnapshot execution) {
        String input = execution.inputs() == null
                ? null
                : execution.inputs().get(ExecutionTimeContext.PLANNED_TIME_INPUT);
        if (input == null || input.isBlank()) {
            return execution.plannedAt();
        }
        try {
            return Instant.parse(input.trim());
        } catch (DateTimeParseException ex) {
            try {
                return java.time.OffsetDateTime.parse(input.trim()).toInstant();
            } catch (DateTimeParseException ignored) {
                return null;
            }
        }
    }

    private String parameterResolutionStatus(KestraExecutionSnapshot execution) {
        return execution.inputs() == null || execution.inputs().isEmpty() ? "NONE" : "UNAVAILABLE";
    }

    private Set<String> splitLabelValues(String value) {
        if (value == null || value.isBlank()) {
            return Set.of();
        }
        return java.util.Arrays.stream(value.split("---"))
                .map(String::trim)
                .filter(item -> !item.isEmpty())
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    }

    public OfflineExecutionScriptResponse getExecutionScript(Long groupId, String executionId) {
        KestraExecutionSnapshot execution = kestraClient.getExecution(executionId);
        ensureExecutionAccessible(execution, groupId);
        return new OfflineExecutionScriptResponse(
                execution.id(),
                labels(execution).get("wbdataFlowPath"),
                kestraClient.getFlowSource(execution.namespace(), execution.flowId())
        );
    }

    public List<ExecutionLogEntry> getExecutionLogs(Long groupId, String executionId, String taskId) {
        KestraExecutionSnapshot execution = kestraClient.getExecution(executionId);
        ensureExecutionAccessible(execution, groupId);
        String normalizedTaskId = blankToNull(taskId);
        if (normalizedTaskId != null && logAnalyzer.isAbnormalTerminalStatus(execution.status())) {
            return logAnalyzer.filterTaskOrFallbackErrorLogs(kestraClient.getLogs(executionId, null), normalizedTaskId);
        }
        return logAnalyzer.toExecutionLogEntries(kestraClient.getLogs(executionId, normalizedTaskId));
    }

    private List<KestraLogEntry> loadLogsQuietly(String executionId) {
        try {
            List<KestraLogEntry> logs = kestraClient.getLogs(executionId, null);
            return logs == null ? List.of() : logs;
        } catch (Exception ex) {
            log.warn("拉取执行日志提取错误摘要失败: executionId={}", executionId, ex);
            return List.of();
        }
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    String sanitizeErrorSummary(String raw) {
        String internalToken = transferProperties == null ? null : transferProperties.getInternalToken();
        return logAnalyzer.sanitizeErrorSummary(raw, internalToken);
    }

    public void stopExecution(Long groupId, String executionId) {
        ensureExecutionAccessible(kestraClient.getExecution(executionId), groupId);
        kestraClient.killExecution(executionId);
    }

    public int stopAllExecutions(Long groupId, String flowPath) {
        String branch = readCurrentBranch(groupId);
        Map<String, String> filters = buildExecutionSearchFilters(groupId, flowPath, null, branch);
        filters.put("filters[state][IN]", ACTIVE_DEBUG_STATES);
        List<String> runningIds = kestraClient.searchExecutions(filters).stream()
                .filter(execution -> isRunning(execution.status()) && matchesBranch(execution, branch))
                .map(KestraExecutionSnapshot::id)
                .toList();
        runBoundedVirtualTasks(runningIds, kestraClient::killExecution);
        return runningIds.size();
    }

    private void syncNamespaceFiles(Long groupId,
                                    String source,
                                    String debugNamespace,
                                    Map<String, String> namespaceFileOverrides) {
        java.util.Set<String> namespaceFiles = new java.util.LinkedHashSet<>(yamlSupport.collectNamespaceFiles(source));
        namespaceFiles.addAll(namespaceFileOverrides.keySet());
        if (namespaceFiles.isEmpty()) {
            return;
        }
        for (String file : namespaceFiles) {
            OfflineRepoPaths.validateNamespaceFilePath(file);
        }

        List<String> diskFilesToRead = namespaceFiles.stream()
                .filter(file -> !namespaceFileOverrides.containsKey(file))
                .toList();
        Map<String, String> diskContents = diskFilesToRead.isEmpty()
                ? Collections.emptyMap()
                : repoLockManager.withBranchReadLock(groupId, () -> readNamespaceFilesUnlocked(groupId, diskFilesToRead));

        record NamespaceUpload(String path, String content) {}
        List<NamespaceUpload> uploads = namespaceFiles.stream()
                .map(file -> new NamespaceUpload(
                        ensureLeadingSlash(file),
                        namespaceFileOverrides.containsKey(file)
                                ? namespaceFileOverrides.get(file)
                                : diskContents.get(file)))
                .toList();
        runBoundedVirtualTasks(uploads, upload ->
                kestraClient.upsertNamespaceFile(debugNamespace, upload.path(), upload.content()));
    }

    private static <T> void runBoundedVirtualTasks(List<T> items, java.util.function.Consumer<T> action) {
        if (items.isEmpty()) {
            return;
        }
        if (items.size() == 1) {
            action.accept(items.getFirst());
            return;
        }
        java.util.concurrent.Semaphore limiter = new java.util.concurrent.Semaphore(KESTRA_IO_CONCURRENCY);
        List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>(items.size());
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (T item : items) {
                futures.add(executor.submit(() -> {
                    boolean acquired = false;
                    try {
                        limiter.acquire();
                        acquired = true;
                        action.accept(item);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("并发同步任务被中断", ie);
                    } finally {
                        if (acquired) {
                            limiter.release();
                        }
                    }
                }));
            }
            for (java.util.concurrent.Future<?> future : futures) {
                try {
                    future.get();
                } catch (InterruptedException ie) {
                    futures.forEach(f -> f.cancel(true));
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("等待并发同步完成时被中断", ie);
                } catch (java.util.concurrent.ExecutionException ee) {
                    futures.forEach(f -> f.cancel(true));
                    Throwable cause = ee.getCause();
                    if (cause instanceof RuntimeException re) {
                        throw re;
                    }
                    if (cause instanceof Error err) {
                        throw err;
                    }
                    throw new IllegalStateException("并发同步失败", cause);
                }
            }
        }
    }

    private Map<String, String> readNamespaceFilesUnlocked(Long groupId, List<String> files) {
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        Map<String, String> contents = new LinkedHashMap<>();
        for (String file : files) {
            Path resolvedPath = OfflineRepoPaths.resolveNamespaceFile(repoPath, file);
            if (!Files.isRegularFile(resolvedPath)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "脚本文件不存在: " + file);
            }
            try {
                contents.put(file, Files.readString(resolvedPath, StandardCharsets.UTF_8));
            } catch (IOException ex) {
                throw new IllegalStateException("读取脚本文件失败", ex);
            }
        }
        return contents;
    }

    private String ensureLeadingSlash(String path) {
        return path.startsWith("/") ? path : "/" + path;
    }

    private OfflineExecutionListItem toListItem(KestraExecutionSnapshot execution) {
        Long durationMs = null;
        if (execution.startDate() != null && execution.endDate() != null) {
            durationMs = execution.endDate().toEpochMilli() - execution.startDate().toEpochMilli();
        }
        return new OfflineExecutionListItem(
                execution.id(),
                labels(execution).get("wbdataFlowPath"),
                readExecutionDisplayName(execution),
                parseRequestedBy(execution),
                labels(execution).getOrDefault("wbdataMode", "DEBUG"),
                execution.status(),
                "MANUAL",
                execution.startDate(),
                execution.endDate(),
                durationMs,
                labels(execution).get("wbdataSourceRevision")
        );
    }

    private String readExecutionDisplayName(KestraExecutionSnapshot execution) {
        return execution.id();
    }

    private boolean isRunning(String status) {
        return "RUNNING".equals(status)
                || "CREATED".equals(status)
                || "QUEUED".equals(status)
                || "PAUSED".equals(status);
    }

    private Map<String, String> buildExecutionSearchFilters(Long groupId, String flowPath, Long requestedBy, String branch) {
        Map<String, String> filters = new java.util.LinkedHashMap<>();
        if (requestedBy != null) {
            filters.put("filters[namespace][EQUALS]", offlineKestraProperties.buildDebugNamespace(groupId, requestedBy, branch));
        } else {
            filters.put("filters[namespace][CONTAINS]", offlineKestraProperties.buildDebugNamespacePrefix(groupId));
        }
        filters.put("filters[labels][EQUALS][wbdataMode]", "DEBUG");
        filters.put("filters[labels][EQUALS][wbdataFlowPath]", flowPath);
        filters.put("filters[labels][EQUALS][wbdataBranch]", branch);
        return filters;
    }

    private void ensureExecutionAccessible(KestraExecutionSnapshot execution, Long groupId) {
        if (!belongsToGroup(execution, groupId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "执行记录不存在");
        }
    }

    private boolean belongsToGroup(KestraExecutionSnapshot execution, Long groupId) {
        String labeledGroupId = labels(execution).get("wbdataGroupId");
        if (labeledGroupId != null && labeledGroupId.equals(String.valueOf(groupId))) {
            return true;
        }
        return execution.namespace() != null
                && execution.namespace().startsWith(offlineKestraProperties.buildDebugNamespacePrefix(groupId));
    }

    private boolean matchesRequestedBy(KestraExecutionSnapshot execution, Long requestedBy) {
        if (requestedBy == null) {
            return true;
        }
        Long executionRequestedBy = parseRequestedBy(execution);
        return requestedBy.equals(executionRequestedBy);
    }

    private Long parseRequestedBy(KestraExecutionSnapshot execution) {
        String labeledRequestedBy = labels(execution).get("wbdataRequestedBy");
        if (labeledRequestedBy != null && !labeledRequestedBy.isBlank()) {
            try {
                return Long.parseLong(labeledRequestedBy);
            } catch (NumberFormatException ignored) {
                // fall through to namespace parsing
            }
        }
        String namespace = execution.namespace();
        if (namespace == null) {
            return null;
        }
        int markerIndex = namespace.lastIndexOf("-u");
        if (markerIndex < 0 || markerIndex + 2 >= namespace.length()) {
            return null;
        }
        try {
            return Long.parseLong(namespace.substring(markerIndex + 2));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private String readCurrentBranch(Long groupId) {
        return repoLockManager.withBranchReadLock(groupId, () -> readCurrentBranchUnlocked(groupId));
    }

    private String readCurrentBranchUnlocked(Long groupId) {
        String contextBranch = OfflineBranchContext.currentBranch(groupId);
        if (contextBranch != null && !contextBranch.isBlank()) {
            return contextBranch.trim();
        }
        String branch = offlineRepoStatusService.getCurrentBranch(groupId);
        if (branch == null || branch.isBlank()) {
            OfflineRepoStatusResponse status = offlineRepoStatusService.getRepoStatus(groupId);
            branch = status == null ? null : status.branch();
        }
        return branch == null || branch.isBlank() ? "main" : branch;
    }

    private boolean matchesBranch(KestraExecutionSnapshot execution, String branch) {
        String labeledBranch = labels(execution).get("wbdataBranch");
        return labeledBranch == null || labeledBranch.equals(branch);
    }

    private Map<String, String> labels(KestraExecutionSnapshot execution) {
        return execution.labels() == null ? Map.of() : execution.labels();
    }
}
