package com.wbdata.operations.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.wbdata.datasource.mapper.DataSourceMapper;
import com.wbdata.git.dto.GitSyncConfigResponse;
import com.wbdata.git.service.GitSyncConfigService;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.parameter.dto.ExecutionParameterValueResponse;
import com.wbdata.offline.parameter.service.ExecutionParameterResolver;
import com.wbdata.offline.parameter.service.ExecutionParameterSnapshotRegistry;
import com.wbdata.offline.parameter.service.ExecutionTimeContext;
import com.wbdata.offline.repo.service.GitCommandService;
import com.wbdata.offline.service.OfflineFlowIndexService;
import com.wbdata.offline.service.OfflineFlowInspector;
import com.wbdata.operations.entity.WbOperationExecutionAction;
import com.wbdata.operations.mapper.WbOperationExecutionActionMapper;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Shared dependencies, scope lookup, parameter resolution, and execution state helpers
 * for {@link OperationsExecutionService} internal collaborators.
 */
final class OperationsExecutionContext {

    static final int DEFAULT_PAGE = 1;
    static final int DEFAULT_PAGE_SIZE = 50;
    static final int MAX_PAGE_SIZE = 200;
    static final String SORT_START_DATE_DESC = "state.startDate:desc";
    static final String ACTIVE_STATES_PARAM = "CREATED,QUEUED,RUNNING,PAUSED,RETRYING";
    static final String STOPPED_STATES_PARAM = "KILLED,CANCELLED";
    static final String REGEX_META_CHARS = "\\.^$*+?()[]{}|";
    static final Set<String> KNOWN_KESTRA_STATES = Set.of(
            "CREATED", "RUNNING", "PAUSED", "RESTARTED", "KILLING",
            "SUCCESS", "WARNING", "FAILED", "KILLED", "CANCELLED",
            "QUEUED", "RETRYING", "RETRIED", "SKIPPED", "BREAKPOINT"
    );
    static final String PARAMETER_OVERRIDE_KEYS_LABEL = "wbdataParameterOverrideKeys";
    static final String PLANNED_TIME_LABEL = "wbdataPlannedTime";
    static final String NO_PARAMETER_OVERRIDES_LABEL_VALUE = "__none__";
    static final Set<String> SYSTEM_INPUT_KEYS = Set.of(
            ExecutionTimeContext.PLANNED_TIME_INPUT,
            "wbdata_env",
            "wbdata_bypass_gate",
            OfflineFlowInspector.RERUN_TASKS_INPUT
    );

    final GitSyncConfigService gitSyncConfigService;
    final KestraClient kestraClient;
    final WbOperationExecutionActionMapper actionMapper;
    final ExecutionParameterSnapshotRegistry parameterSnapshotRegistry;
    final ExecutionParameterResolver parameterResolver = new ExecutionParameterResolver();
    final OfflineFlowInspector flowInspector = new OfflineFlowInspector();
    final Cache<String, String> executionNamespaceCache = Caffeine.newBuilder()
            .maximumSize(2000)
            .expireAfterWrite(10, TimeUnit.MINUTES)
            .build();

    @Nullable
    private OfflineFlowIndexService offlineFlowIndexService;
    @Nullable
    private GroupOwnerService groupOwnerService;
    @Nullable
    private GitCommandService gitCommandService;
    @Nullable
    private DataSourceMapper dataSourceMapper;
    @Nullable
    private ObjectMapper objectMapper;

    OperationsExecutionContext(GitSyncConfigService gitSyncConfigService,
                               KestraClient kestraClient,
                               WbOperationExecutionActionMapper actionMapper,
                               ExecutionParameterSnapshotRegistry parameterSnapshotRegistry) {
        this.gitSyncConfigService = gitSyncConfigService;
        this.kestraClient = kestraClient;
        this.actionMapper = actionMapper;
        this.parameterSnapshotRegistry = parameterSnapshotRegistry;
    }

    @Nullable
    OfflineFlowIndexService getOfflineFlowIndexService() {
        return offlineFlowIndexService;
    }

    void setOfflineFlowIndexService(@Nullable OfflineFlowIndexService offlineFlowIndexService) {
        this.offlineFlowIndexService = offlineFlowIndexService;
    }

    @Nullable
    GroupOwnerService getGroupOwnerService() {
        return groupOwnerService;
    }

    void setGroupOwnerService(@Nullable GroupOwnerService groupOwnerService) {
        this.groupOwnerService = groupOwnerService;
    }

    @Nullable
    GitCommandService getGitCommandService() {
        return gitCommandService;
    }

    void setGitCommandService(@Nullable GitCommandService gitCommandService) {
        this.gitCommandService = gitCommandService;
    }

    @Nullable
    DataSourceMapper getDataSourceMapper() {
        return dataSourceMapper;
    }

    void setDataSourceMapper(@Nullable DataSourceMapper dataSourceMapper) {
        this.dataSourceMapper = dataSourceMapper;
    }

    @Nullable
    ObjectMapper getObjectMapper() {
        return objectMapper;
    }

    void setObjectMapper(@Nullable ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    OperationsNodeSnapshotService nodeSnapshotService() {
        return new OperationsNodeSnapshotService(
                kestraClient,
                flowInspector,
                gitCommandService,
                dataSourceMapper,
                objectMapper
        );
    }

    Scope loadScope(Long groupId) {
        return new Scope(scopedNamespaces(groupId));
    }

    KestraExecutionSnapshot requireAccessibleExecution(Scope scope, String executionId) {
        KestraExecutionSnapshot execution = kestraClient.getExecution(executionId);
        if (!isBusinessExecution(execution, scope.namespaceToBranch())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "执行记录不存在");
        }
        return execution;
    }

    LinkedHashMap<String, String> scopedNamespaces(Long groupId) {
        LinkedHashMap<String, String> namespaceToBranch = new LinkedHashMap<>();
        List<GitSyncConfigResponse> configs = gitSyncConfigService.listEnabledSyncConfigs(groupId);
        if (configs == null) {
            return namespaceToBranch;
        }
        for (GitSyncConfigResponse config : configs) {
            if (config == null || isBlank(config.namespace()) || isBlank(config.branch())) {
                continue;
            }
            namespaceToBranch.put(config.namespace(), config.branch());
        }
        return namespaceToBranch;
    }

    List<String> targetNamespaces(LinkedHashMap<String, String> namespaceToBranch, @Nullable String branchFilter) {
        if (branchFilter == null) {
            return namespaceToBranch.keySet().stream().toList();
        }
        return namespaceToBranch.entrySet().stream()
                .filter(entry -> branchFilter.equals(entry.getValue()))
                .map(Map.Entry::getKey)
                .toList();
    }

    boolean isBusinessNamespace(@Nullable String namespace) {
        return namespace != null && !"system".equals(namespace) && !namespace.startsWith("wb-debug-");
    }

    boolean isBusinessExecution(@Nullable KestraExecutionSnapshot execution,
                                Map<String, String> namespaceToBranch) {
        if (execution == null || execution.namespace() == null || execution.flowId() == null) {
            return false;
        }
        if (!namespaceToBranch.containsKey(execution.namespace())) {
            return false;
        }
        if ("system".equals(execution.namespace())) {
            return false;
        }
        if (execution.namespace().startsWith("wb-debug-")) {
            return false;
        }
        return !execution.flowId().startsWith("sync-flows-");
    }

    Set<String> findRerunIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Set.of();
        }
        List<WbOperationExecutionAction> actions = actionMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<WbOperationExecutionAction>()
                        .eq(WbOperationExecutionAction::getActionType, "RERUN")
                        .in(WbOperationExecutionAction::getNewExecutionId, ids));
        if (actions == null) {
            return Set.of();
        }
        return actions.stream()
                .map(WbOperationExecutionAction::getNewExecutionId)
                .collect(Collectors.toSet());
    }

    String requireCurrentFlowSourceForRerun(String namespace, String flowId) {
        try {
            String source = kestraClient.getFlowSource(namespace, flowId);
            if (source == null || source.isBlank()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "任务已从线上分支删除，无法重跑");
            }
            return source;
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode() == HttpStatus.NOT_FOUND) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "任务已从线上分支删除，无法重跑", ex);
            }
            throw ex;
        }
    }

    ParameterDetail resolveParameterDetail(Long groupId, KestraExecutionSnapshot execution) {
        String snapshotId = labels(execution).get(ExecutionParameterSnapshotRegistry.LABEL_KEY);
        if (snapshotId == null || snapshotId.isBlank()) {
            String status = hasNonSystemInputs(execution.inputs()) ? "UNAVAILABLE" : "NONE";
            return new ParameterDetail(status, List.of());
        }
        var snapshot = parameterSnapshotRegistry.find(groupId, snapshotId).orElse(null);
        if (snapshot == null) {
            return new ParameterDetail("UNAVAILABLE", List.of());
        }
        var resolution = parameterResolver.resolveExecution(
                snapshot,
                execution.inputs(),
                new ExecutionTimeContext(readPlannedTime(execution), execution.startDate()),
                splitLabelValues(labels(execution).get(PARAMETER_OVERRIDE_KEYS_LABEL)),
                resolveExecutionEnvCode(groupId, execution)
        );
        return new ParameterDetail(resolution.status(), resolution.parameters());
    }

    private String resolveExecutionEnvCode(Long groupId, KestraExecutionSnapshot execution) {
        if (execution.inputs() != null) {
            String fromInput = execution.inputs().get("wbdata_env");
            if (fromInput != null && !fromInput.isBlank()) {
                return fromInput.trim();
            }
        }
        String fromLabel = labels(execution).get("wbdataEnv");
        if (fromLabel != null && !fromLabel.isBlank()) {
            return fromLabel.trim();
        }
        if (execution.namespace() != null && gitSyncConfigService != null && groupId != null) {
            try {
                List<GitSyncConfigResponse> configs = gitSyncConfigService.listConfigs(groupId);
                if (configs != null) {
                    for (GitSyncConfigResponse cfg : configs) {
                        if (execution.namespace().equals(cfg.namespace())
                                && cfg.envCode() != null && !cfg.envCode().isBlank()) {
                            return cfg.envCode();
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // fallback to prod if sync config lookup fails
            }
        }
        return "prod";
    }

    private boolean hasNonSystemInputs(@Nullable Map<String, String> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return false;
        }
        return inputs.keySet().stream().anyMatch(key -> !SYSTEM_INPUT_KEYS.contains(key));
    }

    @Nullable
    Instant readPlannedTime(KestraExecutionSnapshot execution) {
        String input = execution.inputs() == null
                ? null
                : execution.inputs().get(ExecutionTimeContext.PLANNED_TIME_INPUT);
        Instant parsed = parseInstant(input);
        if (parsed != null) {
            return parsed;
        }
        parsed = parseInstant(labels(execution).get(PLANNED_TIME_LABEL));
        if (parsed != null) {
            return parsed;
        }
        return execution.plannedAt();
    }

    @Nullable
    private Instant parseInstant(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            try {
                return OffsetDateTime.parse(raw.trim()).toInstant();
            } catch (DateTimeParseException ignored) {
                return null;
            }
        }
    }

    Set<String> splitLabelValues(@Nullable String value) {
        if (value == null || value.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(value.split("---"))
                .map(String::trim)
                .filter(item -> !item.isEmpty() && !NO_PARAMETER_OVERRIDES_LABEL_VALUE.equals(item))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    Map<String, String> labels(KestraExecutionSnapshot execution) {
        return execution.labels() == null ? Map.of() : execution.labels();
    }

    @Nullable
    Long durationMs(@Nullable Instant startDate, @Nullable Instant endDate) {
        if (startDate == null || endDate == null) {
            return null;
        }
        return endDate.toEpochMilli() - startDate.toEpochMilli();
    }

    boolean rerunnable(@Nullable String status) {
        if (status == null) {
            return false;
        }
        String normalized = status.toUpperCase(Locale.ROOT);
        return "FAILED".equals(normalized) || "CANCELLED".equals(normalized) || "KILLED".equals(normalized);
    }

    boolean stoppable(@Nullable String status) {
        if (status == null) {
            return false;
        }
        String normalized = status.toUpperCase(Locale.ROOT);
        return "CREATED".equals(normalized)
                || "QUEUED".equals(normalized)
                || "RUNNING".equals(normalized)
                || "PAUSED".equals(normalized)
                || "RETRYING".equals(normalized);
    }

    @Nullable
    String blankToNull(@Nullable String value) {
        return isBlank(value) ? null : value.trim();
    }

    boolean isBlank(@Nullable String value) {
        return value == null || value.isBlank();
    }

    record Scope(LinkedHashMap<String, String> namespaceToBranch) {
        @Nullable
        String branchFor(String namespace) {
            return namespaceToBranch.get(namespace);
        }
    }

    record ParameterDetail(
            String status,
            List<ExecutionParameterValueResponse> parameters
    ) {
    }
}
