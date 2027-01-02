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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class OfflineExecutionService {

    private static final String TRANSFER_DOCKER_TASK_RUNNER_TYPE = "io.kestra.plugin.scripts.runner.docker.Docker";
    private static final String FLOW_DAG_TASK_ID = "flow_dag";
    private static final String PARALLEL_TASK_PREFIX = "parallel_";
    private static final Set<String> ABNORMAL_TERMINAL_STATES = Set.of("FAILED", "WARNING", "KILLED", "CANCELLED");
    private static final Set<String> NORMAL_TERMINAL_STATES = Set.of("SUCCESS", "SKIPPED");
    private static final String REDACTED = "***";
    private static final Pattern URL_CREDENTIAL_PATTERN =
            Pattern.compile("(://)([^/\\s\"'<>]+)@");
    private static final String SENSITIVE_HEADER_NAMES =
            "(?:(?<![a-zA-Z0-9_/])Authorization|(?<![a-zA-Z0-9_/-])X-WB-Data-Internal-Token)";
    private static final String SENSITIVE_KEY_NAME =
            "(?<![a-zA-Z0-9_./:-])[a-zA-Z0-9_.-]*"
                    + "(?:password|passwd|secret|token)(?:[_-]?(?:key|value|val|str|id|hash|\\d+))?"
                    + "(?![a-zA-Z0-9_.-])";
    private static final Pattern SENSITIVE_PREFIX_PATTERN = Pattern.compile(
            "(?i)(?:(" + SENSITIVE_HEADER_NAMES + ")|(" + SENSITIVE_KEY_NAME + "))(?:\\\\\"|[\"'])?[ \\t]*[=:][ \\t]*");
    private static final String[] AUTH_SCHEMES = {
            "Bearer", "Basic", "Digest", "Token", "Api-Key", "Api_Key", "ApiKey", "OAuth"
    };
    private static final int MAX_ERROR_SUMMARY_LENGTH = 240;
    private static final Set<String> UNEXECUTED_WAITING_STATES = Set.of("QUEUED", "CREATED");
    private static final Pattern NOISE_ERROR_LINE_PATTERN = Pattern.compile(
            "(?i)(?:^(?:"
                    + "SLF4J:|log4j:|WARNING:|Connecting to jdbc:|Connected to:|Closing:|Driver:|Transaction isolation:"
                    + "|Picked up JAVA_TOOL_OPTIONS|OpenJDK\\b|at\\s+[A-Za-z0-9_.$]+\\(|\\.\\.\\.\\s+\\d+\\s+more\\b"
                    + "|Command failed with exit code\\b|Process exited with\\b"
                    + "|\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d+)?\\s+(?:\\[[^\\]]*\\]\\s+)?(?:WARN|INFO|DEBUG|TRACE)\\b"
                    + "|\\[(?:WARN|INFO|DEBUG|TRACE)\\]"
                    + ")|\\b(?:WARN|WARNING)\\s+\\[)");
    private static final Pattern ROOT_CAUSE_ERROR_PATTERN = Pattern.compile(
            "(?i)(?:^|\\b)(?:Caused by:|ErrorDescription:|FAILED:|Error:)");
    private static final Pattern SPECIFIC_EXCEPTION_PATTERN = Pattern.compile(
            "(?i)(?:ParseException|SemanticException|PSQLException|SQLException|ClickHouseException|SeaTunnelRuntimeException|SeaTunnelException|RuntimeException:|IllegalStateException:|IllegalArgumentException:)");

    private enum ErrorSummaryPriority {
        NOISE,
        GENERIC,
        SPECIFIC_EXCEPTION,
        ROOT_CAUSE
    }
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

        boolean abnormalTerminal = isAbnormalTerminalStatus(execution.status());
        List<KestraLogEntry> executionLogs = abnormalTerminal ? loadLogsQuietly(executionId) : List.of();
        Map<String, String> taskErrorMessages = abnormalTerminal ? extractTaskErrorMessages(executionLogs) : Map.of();

        java.util.List<ExecutionTaskRun> taskRuns = new java.util.ArrayList<>();
        Set<String> seenTaskIds = new LinkedHashSet<>();

        if (execution.taskRuns() != null) {
            for (KestraTaskRunSnapshot taskRun : execution.taskRuns()) {
                if (taskRun == null || !isUserTaskId(taskRun.taskId())) {
                    continue;
                }
                seenTaskIds.add(taskRun.taskId());
                String normalizedTaskStatus = abnormalTerminal && isUnexecutedWaitingStatus(taskRun.status())
                        ? "SKIPPED"
                        : taskRun.status();
                String errorMessage = abnormalTerminal && isAbnormalTerminalStatus(normalizedTaskStatus)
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
                if (!taskId.isEmpty() && !seenTaskIds.contains(taskId) && isUserTaskId(taskId)) {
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

        String errorSummary = abnormalTerminal ? resolveExecutionErrorSummary(taskRuns, executionLogs) : null;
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
        if (normalizedTaskId != null && isAbnormalTerminalStatus(execution.status())) {
            List<KestraLogEntry> allLogs = kestraClient.getLogs(executionId, null);
            if (allLogs == null || allLogs.isEmpty()) {
                return List.of();
            }
            List<ExecutionLogEntry> matched = allLogs.stream()
                    .filter(entry -> entry != null && normalizedTaskId.equals(entry.taskId()))
                    .map(this::toExecutionLogEntry)
                    .toList();
            if (!matched.isEmpty()) {
                return matched;
            }
            return allLogs.stream()
                    .filter(this::isFallbackOrchestrationErrorLog)
                    .map(this::toExecutionLogEntry)
                    .toList();
        }
        return toExecutionLogEntries(kestraClient.getLogs(executionId, normalizedTaskId));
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

    private Map<String, String> extractTaskErrorMessages(List<KestraLogEntry> logs) {
        Map<String, List<String>> candidatesByTask = new LinkedHashMap<>();
        for (KestraLogEntry entry : logs) {
            if (entry == null || !isErrorLevel(entry.level()) || entry.taskId() == null || entry.taskId().isBlank()) {
                continue;
            }
            String summary = normalizeErrorSummary(entry.message());
            if (summary != null) {
                candidatesByTask.computeIfAbsent(entry.taskId(), ignored -> new java.util.ArrayList<>()).add(summary);
            }
        }
        Map<String, String> messages = new LinkedHashMap<>();
        candidatesByTask.forEach((taskId, candidates) -> {
            String best = selectBestErrorSummary(candidates);
            if (best != null) {
                messages.put(taskId, best);
            }
        });
        return messages;
    }

    private String resolveExecutionErrorSummary(List<ExecutionTaskRun> taskRuns, List<KestraLogEntry> executionLogs) {
        for (ExecutionTaskRun run : taskRuns) {
            if (run.errorMessage() != null && !run.errorMessage().isBlank()) {
                return run.errorMessage();
            }
        }
        List<String> orchestrationCandidates = new java.util.ArrayList<>();
        for (KestraLogEntry entry : executionLogs) {
            if (entry != null
                    && isErrorLevel(entry.level())
                    && !isUserTaskId(entry.taskId())) {
                String summary = normalizeErrorSummary(entry.message());
                if (summary != null) {
                    orchestrationCandidates.add(summary);
                }
            }
        }
        String orchestrationSummary = selectBestErrorSummary(orchestrationCandidates);
        if (orchestrationSummary != null) {
            return orchestrationSummary;
        }
        Map<String, String> latestTaskStatusById = new LinkedHashMap<>();
        for (ExecutionTaskRun run : taskRuns) {
            if (run != null && run.taskId() != null && !run.taskId().isBlank()) {
                latestTaskStatusById.put(run.taskId().trim(), run.status());
            }
        }
        List<String> fallbackCandidates = new java.util.ArrayList<>();
        for (KestraLogEntry entry : executionLogs) {
            if (entry != null && isErrorLevel(entry.level())) {
                String taskId = entry.taskId();
                if (taskId != null && !taskId.isBlank()
                        && isNormalTerminalStatus(latestTaskStatusById.get(taskId.trim()))) {
                    continue;
                }
                String summary = normalizeErrorSummary(entry.message());
                if (summary != null) {
                    fallbackCandidates.add(summary);
                }
            }
        }
        return selectBestErrorSummary(fallbackCandidates);
    }

    private String selectBestErrorSummary(List<String> candidates) {
        String best = null;
        ErrorSummaryPriority bestPriority = null;
        for (String candidate : candidates) {
            ErrorSummaryPriority priority = classifyErrorSummaryPriority(candidate);
            boolean preferLaterDeepCause = priority == ErrorSummaryPriority.ROOT_CAUSE
                    && bestPriority == ErrorSummaryPriority.ROOT_CAUSE
                    && candidate.regionMatches(true, 0, "Caused by:", 0, "Caused by:".length());
            if (bestPriority == null || priority.ordinal() > bestPriority.ordinal() || preferLaterDeepCause) {
                best = candidate;
                bestPriority = priority;
            }
        }
        return best;
    }

    private ErrorSummaryPriority classifyErrorSummaryPriority(String summary) {
        if (NOISE_ERROR_LINE_PATTERN.matcher(summary).find()) {
            return ErrorSummaryPriority.NOISE;
        }
        if (ROOT_CAUSE_ERROR_PATTERN.matcher(summary).find()) {
            return ErrorSummaryPriority.ROOT_CAUSE;
        }
        if (SPECIFIC_EXCEPTION_PATTERN.matcher(summary).find()) {
            return ErrorSummaryPriority.SPECIFIC_EXCEPTION;
        }
        return ErrorSummaryPriority.GENERIC;
    }

    private boolean isUnexecutedWaitingStatus(String status) {
        return status != null && UNEXECUTED_WAITING_STATES.contains(status.trim().toUpperCase(Locale.ROOT));
    }

    private List<ExecutionLogEntry> toExecutionLogEntries(List<KestraLogEntry> logs) {
        if (logs == null || logs.isEmpty()) {
            return List.of();
        }
        return logs.stream()
                .filter(Objects::nonNull)
                .map(this::toExecutionLogEntry)
                .toList();
    }

    private ExecutionLogEntry toExecutionLogEntry(KestraLogEntry entry) {
        return new ExecutionLogEntry(entry.timestamp(), entry.taskId(), entry.level(), entry.message());
    }

    private boolean isUserTaskId(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        String normalized = taskId.trim();
        return !FLOW_DAG_TASK_ID.equals(normalized)
                && !normalized.startsWith(PARALLEL_TASK_PREFIX);
    }

    private boolean isAbnormalTerminalStatus(String status) {
        return status != null && ABNORMAL_TERMINAL_STATES.contains(status.trim().toUpperCase(Locale.ROOT));
    }

    private boolean isNormalTerminalStatus(String status) {
        return status != null && NORMAL_TERMINAL_STATES.contains(status.trim().toUpperCase(Locale.ROOT));
    }

    private boolean isErrorLevel(String level) {
        return level != null && "ERROR".equalsIgnoreCase(level.trim());
    }

    private boolean isFallbackOrchestrationErrorLog(KestraLogEntry entry) {
        if (entry == null || !isErrorLevel(entry.level())) {
            return false;
        }
        String entryTaskId = entry.taskId();
        return entryTaskId == null || entryTaskId.isBlank() || FLOW_DAG_TASK_ID.equals(entryTaskId.trim());
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String normalizeErrorSummary(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String sanitized = sanitizeErrorSummary(raw);
        String singleLine = sanitized.replaceAll("[\\r\\n\\t]+", " ")
                .replaceAll(" {2,}", " ")
                .trim();
        if (singleLine.isEmpty()) {
            return null;
        }
        if (singleLine.length() <= MAX_ERROR_SUMMARY_LENGTH) {
            return singleLine;
        }
        int cut = MAX_ERROR_SUMMARY_LENGTH - 3;
        if (cut > 0 && Character.isHighSurrogate(singleLine.charAt(cut - 1))) {
            cut--;
        }
        return singleLine.substring(0, cut).stripTrailing() + "...";
    }

    String sanitizeErrorSummary(String raw) {
        String sanitized = raw;
        String internalToken = transferProperties == null ? null : transferProperties.getInternalToken();
        if (internalToken != null && !internalToken.isBlank()) {
            sanitized = sanitized.replace(internalToken, REDACTED);
            String trimmedToken = internalToken.trim();
            if (!trimmedToken.equals(internalToken)) {
                sanitized = sanitized.replace(trimmedToken, REDACTED);
            }
        }
        sanitized = URL_CREDENTIAL_PATTERN.matcher(sanitized).replaceAll("$1" + REDACTED + "@");
        return redactSensitiveValues(sanitized);
    }

    private String redactSensitiveValues(String text) {
        int length = text.length();
        Matcher matcher = SENSITIVE_PREFIX_PATTERN.matcher(text);
        StringBuilder result = null;
        int cursor = 0;
        while (cursor < length && matcher.find(cursor)) {
            int valueStart = matcher.end();
            boolean isHeader = matcher.start(1) >= 0;
            if (result == null) {
                result = new StringBuilder(length);
            }
            result.append(text, cursor, valueStart);
            cursor = scanAndAppendRedactedValue(text, valueStart, isHeader, result);
        }
        if (result == null) {
            return text;
        }
        result.append(text, cursor, length);
        return result.toString();
    }

    private int scanAndAppendRedactedValue(String text, int valueStart, boolean isHeader, StringBuilder out) {
        int length = text.length();
        if (valueStart >= length) {
            return length;
        }
        char first = text.charAt(valueStart);
        if (first == '\\' && valueStart + 1 < length && text.charAt(valueStart + 1) == '"') {
            return scanEscapedDoubleQuotedValue(text, valueStart, out);
        }
        if (first == '"' || first == '\'') {
            return scanQuotedValue(text, valueStart, first, out);
        }
        return scanUnquotedValue(text, valueStart, isHeader, out);
    }

    private int scanEscapedDoubleQuotedValue(String text, int valueStart, StringBuilder out) {
        int length = text.length();
        int contentStart = valueStart + 2;
        int i = contentStart;
        int contentEnd = length;
        int afterValue = length;
        boolean closed = false;

        while (i < length) {
            char c = text.charAt(i);
            if (c == '\r' || c == '\n' || c == '"') {
                contentEnd = i;
                afterValue = i;
                break;
            }
            if (c == '\\') {
                int bsStart = i;
                while (i < length && text.charAt(i) == '\\') {
                    i++;
                }
                int bsCount = i - bsStart;
                if (i < length && text.charAt(i) == '"') {
                    if (bsCount % 2 == 0) {
                        contentEnd = i;
                        afterValue = i;
                        break;
                    }
                    if (bsCount % 4 == 1) {
                        contentEnd = i - 1;
                        afterValue = i + 1;
                        closed = true;
                        break;
                    }
                    i++;
                }
                continue;
            }
            i++;
        }

        if (contentEnd == contentStart) {
            out.append(text, valueStart, afterValue);
        } else {
            out.append("\\\"").append(REDACTED);
            if (closed) {
                out.append("\\\"");
            }
        }
        return afterValue;
    }

    private int scanQuotedValue(String text, int valueStart, char quoteChar, StringBuilder out) {
        int length = text.length();
        int contentStart = valueStart + 1;
        int i = contentStart;
        int contentEnd = length;
        int afterValue = length;
        boolean closed = false;

        while (i < length) {
            char c = text.charAt(i);
            if (c == '\r' || c == '\n') {
                contentEnd = i;
                afterValue = i;
                break;
            }
            if (c == '\\') {
                if (i + 1 < length && text.charAt(i + 1) != '\r' && text.charAt(i + 1) != '\n') {
                    i += 2;
                } else {
                    i++;
                }
                continue;
            }
            if (c == quoteChar) {
                contentEnd = i;
                afterValue = i + 1;
                closed = true;
                break;
            }
            i++;
        }

        if (contentEnd == contentStart) {
            out.append(text, valueStart, afterValue);
        } else {
            out.append(quoteChar).append(REDACTED);
            if (closed) {
                out.append(quoteChar);
            }
        }
        return afterValue;
    }

    private int scanUnquotedValue(String text, int valueStart, boolean isHeader, StringBuilder out) {
        int length = text.length();
        int scanStart = valueStart;
        if (isHeader) {
            int afterScheme = matchAuthSchemeEnd(text, valueStart);
            if (afterScheme > valueStart && afterScheme < length) {
                char afterChar = text.charAt(afterScheme);
                if (afterChar == '\\' && afterScheme + 1 < length && text.charAt(afterScheme + 1) == '"') {
                    out.append(text, valueStart, afterScheme);
                    return scanEscapedDoubleQuotedValue(text, afterScheme, out);
                }
                if (afterChar == '"' || afterChar == '\'') {
                    out.append(text, valueStart, afterScheme);
                    return scanQuotedValue(text, afterScheme, afterChar, out);
                }
                if (!isUnquotedValueStop(afterChar, true)) {
                    scanStart = afterScheme;
                }
            }
        }
        int end = scanStart;
        while (end < length && !isUnquotedValueStop(text.charAt(end), isHeader)) {
            end++;
        }
        if (end == scanStart) {
            return valueStart;
        }
        out.append(REDACTED);
        return end;
    }

    private static int matchAuthSchemeEnd(String text, int start) {
        int length = text.length();
        for (String scheme : AUTH_SCHEMES) {
            int schemeLen = scheme.length();
            if (start + schemeLen < length && text.regionMatches(true, start, scheme, 0, schemeLen)) {
                int pos = start + schemeLen;
                if (text.charAt(pos) == ' ' || text.charAt(pos) == '\t') {
                    while (pos < length && (text.charAt(pos) == ' ' || text.charAt(pos) == '\t')) {
                        pos++;
                    }
                    return pos;
                }
            }
        }
        return -1;
    }

    private static boolean isUnquotedValueStop(char c, boolean isHeader) {
        if (Character.isWhitespace(c)) {
            return true;
        }
        return switch (c) {
            case ',', ';', '\'', '"', ']', '}', ')' -> true;
            case '&' -> !isHeader;
            default -> false;
        };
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
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("等待并发同步完成时被中断", ie);
                } catch (java.util.concurrent.ExecutionException ee) {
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
