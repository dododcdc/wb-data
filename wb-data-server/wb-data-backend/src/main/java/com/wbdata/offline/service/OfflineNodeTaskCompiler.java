package com.wbdata.offline.service;

import com.wbdata.datasource.entity.DataSource;
import com.wbdata.offline.config.OfflineShellProperties;
import com.wbdata.offline.config.OfflineTransferProperties;
import com.wbdata.offline.config.TransferDeployMode;
import com.wbdata.offline.config.TransferRunner;
import com.wbdata.offline.yaml.KestraNamespaceFiles;
import com.wbdata.offline.yaml.KestraStandardTask;
import com.wbdata.offline.yaml.KestraTaskRunner;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

final class OfflineNodeTaskCompiler {
    static final String SHELL_COMMANDS_TASK_TYPE = "io.kestra.plugin.scripts.shell.Commands";
    static final String WB_DATA_JDBC_TASK_PREFIX = "io.wbdata.kestra.jdbc.";
    static final String KESTRA_JDBC_TASK_PREFIX = "io.kestra.plugin.jdbc.";
    static final String HIVE_QUERY_TASK_TYPE = "io.wbdata.kestra.hive.Query";

    private final TransferRuntimeSettings transferRuntimeSettings;
    private final ShellRuntimeSettings shellRuntimeSettings;
    private final TaskAdapter sqlAdapter = new SqlTaskAdapter();
    private final TaskAdapter hiveSqlAdapter = new HiveSqlTaskAdapter();
    private final TaskAdapter shellAdapter = new ShellTaskAdapter();
    private final TaskAdapter transferAdapter = new TransferTaskAdapter();
    private final TaskAdapter dataQualityAdapter = new DataQualityTaskAdapter();

    OfflineNodeTaskCompiler() {
        this(new OfflineTransferProperties(), new OfflineShellProperties());
    }

    OfflineNodeTaskCompiler(OfflineTransferProperties transferProperties) {
        this(transferProperties, new OfflineShellProperties());
    }

    OfflineNodeTaskCompiler(OfflineTransferProperties transferProperties,
                            @Nullable OfflineShellProperties shellProperties) {
        OfflineShellProperties effectiveShell = shellProperties == null ? new OfflineShellProperties() : shellProperties;
        this.transferRuntimeSettings = new TransferRuntimeSettings(
                transferProperties.getSeatunnelImage(),
                transferProperties.getDockerNetwork(),
                transferProperties.getInternalBaseUrlEnv(),
                transferProperties.getInternalTokenEnv(),
                transferProperties::getInternalBaseUrl,
                transferProperties.getDockerVolumes(),
                transferProperties.getRunner(),
                transferProperties.getSeatunnelHome(),
                transferProperties.getSeatunnelDeployMode(),
                transferProperties.getHiveSqlImage(),
                transferProperties.getDockerMemoryLimit(),
                transferProperties.getDockerCpuLimit()
        );
        this.shellRuntimeSettings = new ShellRuntimeSettings(
                effectiveShell.isEnabled(),
                effectiveShell.getImage(),
                effectiveShell.getMemoryLimit(),
                effectiveShell.getCpuLimit(),
                effectiveShell.getNetworkMode()
        );
    }

    KestraStandardTask compile(@Nullable KestraStandardTask existingTask,
                               OfflineFlowNode node,
                               Map<Long, DataSource> dataSourceMap) {
        return compile(existingTask, node, dataSourceMap, null, false);
    }

    KestraStandardTask compile(@Nullable KestraStandardTask existingTask,
                               OfflineFlowNode node,
                               Map<Long, DataSource> dataSourceMap,
                               String parametersExpression,
                               boolean manageParameters) {
        KestraStandardTask task = existingTask == null
                ? new KestraStandardTask()
                : existingTask.copyPreservingExtra();
        if (task.getId() == null || task.getId().isBlank()) {
            task.setId(node.taskId());
        }
        task.setDisabled(null);
        adapterFor(node.kind()).compile(task, node, dataSourceMap);
        if ("TRANSFER".equalsIgnoreCase(node.kind())) {
            task.setInputFiles(Map.of("wb-data-transfer-parameters.json",
                    parametersExpression == null ? "{}" : parametersExpression));
        }
        if ("DATA_QUALITY".equalsIgnoreCase(node.kind()) && node.dataSourceId() != null && dataSourceMap.containsKey(node.dataSourceId())) {
            task.setInputFiles(Map.of("wb-data-quality-parameters.json",
                    parametersExpression == null ? "{}" : parametersExpression));
        }
        if (manageParameters && supportsInlineParameters(task)) {
            task.setParameters(parametersExpression);
        }
        if (manageParameters && isRenderableShellScript(node.kind(), task)) {
            if (parametersExpression == null) {
                task.setInputFiles(null);
                Map<String, String> managedEnv = buildTransferEnv();
                if (!managedEnv.isEmpty() && managedEnv.equals(task.getEnv())) {
                    task.setEnv(null);
                }
            } else {
                applyScriptParameters(task, node, parametersExpression);
            }
        }
        return task;
    }

    private static boolean supportsInlineParameters(KestraStandardTask task) {
        String type = task.getType();
        return type != null && (isJdbcQueryTaskType(type) || HIVE_QUERY_TASK_TYPE.equals(type));
    }

    private static boolean isRenderableShellScript(String kind, KestraStandardTask task) {
        return SHELL_COMMANDS_TASK_TYPE.equals(task.getType())
                && ("SHELL".equalsIgnoreCase(kind) || "HIVE_SQL".equalsIgnoreCase(kind));
    }

    private void applyScriptParameters(KestraStandardTask task,
                                       OfflineFlowNode node,
                                       String parametersExpression) {
        task.setInputFiles(Map.of("wb-data-script-parameters.json", parametersExpression));
        Map<String, String> env = buildTransferEnv();
        if (!env.isEmpty()) {
            task.setEnv(env);
        }
        // Parameterized SHELL scripts call backend /api/v1/internal/offline/script/render before running user code,
        // so attach the configured Docker network when no explicit shell network override was specified.
        if ("SHELL".equalsIgnoreCase(node.kind())
                && transferRuntimeSettings.runner() == TransferRunner.DOCKER
                && task.getTaskRunner() != null
                && (shellRuntimeSettings.networkMode() == null || shellRuntimeSettings.networkMode().isBlank())) {
            task.getTaskRunner().setNetworkMode(transferRuntimeSettings.dockerNetwork());
        }
        List<String> existingCommands = task.getCommands() == null ? List.of() : task.getCommands();
        task.setCommands(buildScriptRenderCommands(node, existingCommands));
    }

    private List<String> buildScriptRenderCommands(OfflineFlowNode node, List<String> originalCommands) {
        String renderedPath = "/tmp/wb-data-script/" + node.taskId() + scriptExtension(node.scriptPath());
        String quotedScript = shellQuote(node.scriptPath());
        String quotedRendered = shellQuote(renderedPath);
        String requestPath = "/tmp/wb-data-script/" + node.taskId() + "-request.json";
        List<String> commands = new ArrayList<>();
        commands.add("set -eu");
        commands.add("mkdir -p /tmp/wb-data-script");
        commands.add("{ printf '%s' '{\"kind\":\"" + node.kind().toUpperCase(Locale.ROOT)
                + "\",\"script\":\"'; base64 -w 0 " + quotedScript
                + "; printf '%s' '\",\"parameters\":'; cat 'wb-data-script-parameters.json'; printf '%s' '}'; } > "
                + shellQuote(requestPath));
        commands.add("curl --fail --show-error --silent -H \"X-WB-Data-Internal-Token: ${"
                + transferRuntimeSettings.internalTokenEnv() + "}\" -H 'Content-Type: application/json' --data-binary @"
                + shellQuote(requestPath) + " \"${" + transferRuntimeSettings.internalBaseUrlEnv()
                + "}/api/v1/internal/offline/script/render\" -o " + quotedRendered);
        commands.add("unset " + transferRuntimeSettings.internalTokenEnv());
        for (String command : originalCommands) {
            commands.add(command.replace(quotedScript, quotedRendered));
        }
        return commands;
    }

    private String scriptExtension(String scriptPath) {
        if (scriptPath == null) {
            return "";
        }
        int slash = Math.max(scriptPath.lastIndexOf('/'), scriptPath.lastIndexOf('\\'));
        int dot = scriptPath.lastIndexOf('.');
        if (dot > slash) {
            return scriptPath.substring(dot);
        }
        return "";
    }

    static String resolveKestraQueryTaskType(String dataSourceType) {
        String normalizedType = dataSourceType == null ? "" : dataSourceType.trim().toUpperCase();
        return switch (normalizedType) {
            case "MYSQL" -> WB_DATA_JDBC_TASK_PREFIX + "mysql.Query";
            case "POSTGRESQL" -> WB_DATA_JDBC_TASK_PREFIX + "postgresql.Query";
            case "CLICKHOUSE" -> WB_DATA_JDBC_TASK_PREFIX + "clickhouse.Query";
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "暂不支持的数据源类型: " + dataSourceType);
        };
    }

    static boolean isJdbcQueryTaskType(String type) {
        return type != null && (type.startsWith(WB_DATA_JDBC_TASK_PREFIX)
                || type.startsWith(KESTRA_JDBC_TASK_PREFIX));
    }

    private TaskAdapter adapterFor(String kind) {
        if ("TRANSFER".equalsIgnoreCase(kind)) {
            return transferAdapter;
        }
        if ("DATA_QUALITY".equalsIgnoreCase(kind)) {
            return dataQualityAdapter;
        }
        if (OfflineFlowNodeKinds.isJdbcSql(kind)) {
            return sqlAdapter;
        }
        if ("HIVE_SQL".equalsIgnoreCase(kind)) {
            return hiveSqlAdapter;
        }
        return shellAdapter;
    }

    private interface TaskAdapter {
        void compile(KestraStandardTask task,
                     OfflineFlowNode node,
                     Map<Long, DataSource> dataSourceMap);
    }

    private final class TransferTaskAdapter implements TaskAdapter {
        @Override
        public void compile(KestraStandardTask task,
                            OfflineFlowNode node,
                            Map<Long, DataSource> dataSourceMap) {
            clearTaskFields(task);
            task.setType(SHELL_COMMANDS_TASK_TYPE);
            task.setDescription(OfflineTaskMetadataCodec.mergeTransfer(
                    blankToNull(task.getDescription()),
                    node.transferConfigPath()
            ));
            task.setNamespaceFiles(KestraNamespaceFiles.includeSingle(node.transferConfigPath()));
            Map<String, String> env = buildTransferEnv();
            if (!env.isEmpty()) {
                task.setEnv(env);
            }
            if (transferRuntimeSettings.runner() == TransferRunner.DOCKER) {
                task.setContainerImage(transferRuntimeSettings.seatunnelImage());
                task.setTaskRunner(buildDockerTaskRunner(true));
            }
            task.setCommands(buildTransferCommands(node.taskId(), node.transferConfigPath()));
        }
    }

    private final class SqlTaskAdapter implements TaskAdapter {
        @Override
        public void compile(KestraStandardTask task,
                            OfflineFlowNode node,
                            Map<Long, DataSource> dataSourceMap) {
            clearTaskFields(task);
            Long dataSourceId = node.dataSourceId();
            DataSource dataSource = dataSourceId == null ? null : dataSourceMap.get(dataSourceId);
            if (dataSource == null) {
                task.setType(SHELL_COMMANDS_TASK_TYPE);
                task.setDescription(OfflineTaskMetadataCodec.mergeDataSource(
                        blankToNull(task.getDescription()),
                        null,
                        node.dataSourceType(),
                        node.kind()
                ));
                task.setNamespaceFiles(KestraNamespaceFiles.includeSingle(node.scriptPath()));
                task.setCommands(List.of("cat " + shellQuote(node.scriptPath()) + " # No data source selected"));
                return;
            }

            String type = dataSource.getType().toUpperCase();
            String requiredType = OfflineFlowNodeKinds.requiredDataSourceType(node.kind());
            if (requiredType != null && !requiredType.equals(type)) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "节点 " + node.taskId() + " 只能绑定 " + requiredType + " 数据源"
                );
            }
            OfflineRepoPaths.validateScriptPath(node.scriptPath());
            Long groupId = requireGroupId(dataSource);
            task.setType(resolveKestraQueryTaskType(type));
            task.setDescription(OfflineTaskMetadataCodec.mergeDataSource(
                    blankToNull(task.getDescription()),
                    dataSource.getId(),
                    type,
                    OfflineFlowNodeKinds.canonicalize(node.kind(), type)
            ));
            task.setDataSourceId(dataSource.getId());
            task.setGroupId(groupId);
            applyInternalCredentialRefs(task);
            task.setSql(String.format("{{ read('%s') }}", node.scriptPath()));
        }
    }

    private final class HiveSqlTaskAdapter implements TaskAdapter {
        @Override
        public void compile(KestraStandardTask task,
                            OfflineFlowNode node,
                            Map<Long, DataSource> dataSourceMap) {
            clearTaskFields(task);
            Long dataSourceId = node.dataSourceId();
            DataSource dataSource = dataSourceId == null ? null : dataSourceMap.get(dataSourceId);
            if (dataSource == null) {
                task.setType(SHELL_COMMANDS_TASK_TYPE);
                task.setDescription(OfflineTaskMetadataCodec.mergeDataSource(
                        blankToNull(task.getDescription()),
                        null,
                        "HIVE",
                        "HIVE_SQL"
                ));
                task.setNamespaceFiles(KestraNamespaceFiles.includeSingle(node.scriptPath()));
                task.setCommands(List.of("cat " + shellQuote(node.scriptPath()) + " # No data source selected"));
                return;
            }

            String type = dataSource.getType() == null ? "" : dataSource.getType().trim().toUpperCase();
            if (!"HIVE".equals(type)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "HiveSQL 节点只能绑定 Hive 数据源: " + node.taskId());
            }
            OfflineRepoPaths.validateScriptPath(node.scriptPath());
            Long groupId = requireGroupId(dataSource);
            Map<String, String> normalizedConf = OfflineHiveConfigStore.normalizeAndValidateNodeConf(
                    "HIVE_SQL", node.hiveConf());

            task.setType(HIVE_QUERY_TASK_TYPE);
            task.setDescription(OfflineTaskMetadataCodec.mergeDataSource(
                    blankToNull(task.getDescription()),
                    dataSource.getId(),
                    type,
                    "HIVE_SQL"
            ));
            task.setDataSourceId(dataSource.getId());
            task.setGroupId(groupId);
            applyInternalCredentialRefs(task);
            task.setNamespaceFiles(KestraNamespaceFiles.includeSingle(node.scriptPath()));
            task.setScriptPath(node.scriptPath());
            if (!normalizedConf.isEmpty()) {
                task.setHiveConf(normalizedConf);
            }
            if (transferRuntimeSettings.runner() == TransferRunner.DOCKER) {
                task.setContainerImage(transferRuntimeSettings.hiveSqlImage());
                task.setTaskRunner(buildDockerTaskRunner(false));
            }
        }
    }

    private final class ShellTaskAdapter implements TaskAdapter {
        @Override
        public void compile(KestraStandardTask task,
                            OfflineFlowNode node,
                            Map<Long, DataSource> dataSourceMap) {
            if (!shellRuntimeSettings.enabled()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前环境已禁用 Shell 节点");
            }
            OfflineRepoPaths.validateScriptPath(node.scriptPath());
            clearTaskFields(task);
            task.setType(SHELL_COMMANDS_TASK_TYPE);
            task.setNamespaceFiles(KestraNamespaceFiles.includeSingle(node.scriptPath()));
            if (transferRuntimeSettings.runner() == TransferRunner.DOCKER) {
                task.setContainerImage(shellRuntimeSettings.image());
                task.setTaskRunner(buildShellDockerTaskRunner());
            }
            task.setCommands(List.of("bash " + shellQuote(node.scriptPath())));
        }
    }

    private final class DataQualityTaskAdapter implements TaskAdapter {
        @Override
        public void compile(KestraStandardTask task,
                            OfflineFlowNode node,
                            Map<Long, DataSource> dataSourceMap) {
            OfflineRepoPaths.validateScriptPath(node.scriptPath());
            clearTaskFields(task);
            task.setType(SHELL_COMMANDS_TASK_TYPE);
            task.setNamespaceFiles(KestraNamespaceFiles.includeSingle(node.scriptPath()));

            Long dataSourceId = node.dataSourceId();
            DataSource dataSource = dataSourceId == null ? null : dataSourceMap.get(dataSourceId);
            if (dataSource == null) {
                task.setDescription(OfflineTaskMetadataCodec.mergeDataSource(
                        blankToNull(task.getDescription()),
                        null,
                        node.dataSourceType(),
                        "DATA_QUALITY"
                ));
                task.setCommands(List.of("cat " + shellQuote(node.scriptPath()) + " # No data source selected"));
                return;
            }

            String type = dataSource.getType().toUpperCase(Locale.ROOT);
            Long groupId = requireGroupId(dataSource);
            task.setDescription(OfflineTaskMetadataCodec.mergeDataSource(
                    blankToNull(task.getDescription()),
                    dataSource.getId(),
                    type,
                    "DATA_QUALITY"
            ));
            Map<String, String> env = buildTransferEnv();
            if (!env.isEmpty()) {
                task.setEnv(env);
            }
            KestraTaskRunner processRunner = new KestraTaskRunner();
            processRunner.setType("io.kestra.plugin.core.runner.Process");
            task.setTaskRunner(processRunner);
            task.setCommands(buildQualityCommands(groupId, node.taskId(), dataSource.getId(), node.scriptPath()));
        }
    }

    private List<String> buildQualityCommands(Long groupId, String taskId, Long dataSourceId, String configScriptPath) {
        String requestPath = ".wb-data-quality/" + taskId + "-request.json";
        String responsePath = ".wb-data-quality/" + taskId + "-response.txt";
        return List.of(
                "set -eu",
                "mkdir -p .wb-data-quality",
                "{ printf '%s' '{\"groupId\":" + groupId
                        + ",\"namespace\":\"{{ flow.namespace }}\",\"flowId\":\"{{ flow.id }}\",\"executionId\":\"{{ execution.id }}\",\"taskId\":\""
                        + taskId + "\",\"dataSourceId\":" + dataSourceId + ",\"configBase64\":\"'; base64 -w 0 "
                        + shellQuote(configScriptPath)
                        + "; printf '%s' '\",\"parameters\":'; cat 'wb-data-quality-parameters.json'; printf '%s' '}'; } > "
                        + shellQuote(requestPath),
                "HTTP_CODE=$(curl -sS -o " + shellQuote(responsePath) + " -w '%{http_code}' -H \"X-WB-Data-Internal-Token: ${"
                        + transferRuntimeSettings.internalTokenEnv() + "}\" -H 'Content-Type: application/json' "
                        + "--data-binary @" + shellQuote(requestPath) + " \"${"
                        + transferRuntimeSettings.internalBaseUrlEnv() + "}/api/v1/internal/offline/quality/execute\")",
                "cat " + shellQuote(responsePath),
                "[ \"$HTTP_CODE\" -ge 200 ] && [ \"$HTTP_CODE\" -lt 300 ]"
        );
    }

    private Long requireGroupId(DataSource dataSource) {
        if (dataSource.getGroupId() == null) {
            throw new IllegalStateException("数据源缺少所属项目组 ID: " + dataSource.getId());
        }
        return dataSource.getGroupId();
    }

    private void applyInternalCredentialRefs(KestraStandardTask task) {
        if (transferRuntimeSettings.internalBaseUrl() != null && !transferRuntimeSettings.internalBaseUrl().isBlank()) {
            task.setInternalBaseUrl(transferRuntimeSettings.internalBaseUrl());
        }
        String tokenExpr = internalTokenSecretExpression();
        if (tokenExpr != null) {
            task.setInternalToken(tokenExpr);
        }
    }

    private Map<String, String> buildTransferEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        putIfPresent(env, transferRuntimeSettings.internalBaseUrlEnv(), transferRuntimeSettings.internalBaseUrl());
        putIfPresent(env, transferRuntimeSettings.internalTokenEnv(), internalTokenSecretExpression());
        return env;
    }

    private String internalTokenSecretExpression() {
        String tokenEnv = transferRuntimeSettings.internalTokenEnv();
        if (tokenEnv == null || tokenEnv.isBlank()) {
            return null;
        }
        return "{{ secret('" + tokenEnv.trim() + "') }}";
    }

    private void putIfPresent(Map<String, String> env, String name, String value) {
        if (name != null && !name.isBlank() && value != null && !value.isBlank()) {
            env.put(name, value);
        }
    }

    private KestraTaskRunner buildShellDockerTaskRunner() {
        KestraTaskRunner runner = new KestraTaskRunner();
        runner.setType("io.kestra.plugin.scripts.runner.docker.Docker");
        String explicitNet = shellRuntimeSettings.networkMode();
        runner.setNetworkMode(explicitNet != null && !explicitNet.isBlank() ? explicitNet : "bridge");
        runner.setPullPolicy("IF_NOT_PRESENT");
        applyDockerResourceLimits(runner, shellRuntimeSettings.cpuLimit(), shellRuntimeSettings.memoryLimit());
        return runner;
    }

    private KestraTaskRunner buildDockerTaskRunner(boolean includeVolumes) {
        KestraTaskRunner runner = new KestraTaskRunner();
        runner.setType("io.kestra.plugin.scripts.runner.docker.Docker");
        runner.setNetworkMode(transferRuntimeSettings.dockerNetwork());
        runner.setPullPolicy("IF_NOT_PRESENT");
        applyDockerResourceLimits(runner, transferRuntimeSettings.dockerCpuLimit(), transferRuntimeSettings.dockerMemoryLimit());
        if (includeVolumes) {
            List<String> dockerVolumes = transferRuntimeSettings.dockerVolumes() == null
                    ? List.of()
                    : transferRuntimeSettings.dockerVolumes().stream()
                    .filter(volume -> volume != null && !volume.isBlank())
                    .toList();
            if (!dockerVolumes.isEmpty()) {
                runner.setVolumes(new ArrayList<>(dockerVolumes));
            }
        }
        return runner;
    }

    private void applyDockerResourceLimits(KestraTaskRunner runner,
                                           @Nullable Double cpuLimit,
                                           @Nullable String memoryLimit) {
        if (cpuLimit != null && cpuLimit > 0) {
            Number cpuValue;
            if (cpuLimit == Math.floor(cpuLimit) && !Double.isInfinite(cpuLimit)) {
                cpuValue = cpuLimit.intValue();
            } else {
                cpuValue = cpuLimit;
            }
            runner.setCpu(Map.of("cpus", cpuValue));
        }
        if (memoryLimit != null && !memoryLimit.isBlank()) {
            runner.setMemory(Map.of("memory", memoryLimit));
        }
    }

    private List<String> buildTransferCommands(String taskId, String transferConfigPath) {
        String renderedConfigPath = "/tmp/wb-data-transfer/" + taskId + ".conf";
        String requestPath = "/tmp/wb-data-transfer/" + taskId + "-request.json";
        return List.of(
                "set -eu",
                "mkdir -p /tmp/wb-data-transfer",
                "{ printf '%s' '{\"config\":'; cat " + shellQuote(transferConfigPath)
                        + "; printf '%s' ',\"parameters\":'; cat 'wb-data-transfer-parameters.json'; printf '%s' '}'; } > "
                        + shellQuote(requestPath),
                "curl --fail --show-error --silent -H \"X-WB-Data-Internal-Token: ${"
                        + transferRuntimeSettings.internalTokenEnv() + "}\" -H 'Content-Type: application/json' "
                        + "--data-binary @" + shellQuote(requestPath) + " \"${"
                        + transferRuntimeSettings.internalBaseUrlEnv() + "}/api/v1/internal/offline/transfer/render\" "
                        + "-o " + renderedConfigPath,
                buildTransferSqlCommand("pre-sql", requestPath),
                seatunnelBinary() + " --config " + renderedConfigPath + " -m "
                        + transferRuntimeSettings.seatunnelDeployMode().cliFlagValue(),
                buildTransferSqlCommand("post-sql", requestPath)
        );
    }

    private String buildTransferSqlCommand(String phase, String requestPath) {
        return "curl --fail --show-error --silent -H \"X-WB-Data-Internal-Token: ${"
                + transferRuntimeSettings.internalTokenEnv() + "}\" -H 'Content-Type: application/json' "
                + "--data-binary @" + shellQuote(requestPath) + " \"${"
                + transferRuntimeSettings.internalBaseUrlEnv() + "}/api/v1/internal/offline/transfer/" + phase + "\"";
    }

    private String seatunnelBinary() {
        String home = transferRuntimeSettings.seatunnelHome();
        if (home.endsWith("/")) {
            return home + "bin/seatunnel.sh";
        }
        return home + "/bin/seatunnel.sh";
    }

    private String shellQuote(String value) {
        return "'" + (value == null ? "" : value.replace("'", "'\"'\"'")) + "'";
    }

    private void clearTaskFields(KestraStandardTask task) {
        task.clearJdbcFields();
        task.clearShellFields();
        OfflineTaskMetadataCodec.cleanup(task);
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private record TransferRuntimeSettings(
            String seatunnelImage,
            String dockerNetwork,
            String internalBaseUrlEnv,
            String internalTokenEnv,
            Supplier<String> internalBaseUrlSupplier,
            List<String> dockerVolumes,
            TransferRunner runner,
            String seatunnelHome,
            TransferDeployMode seatunnelDeployMode,
            String hiveSqlImage,
            String dockerMemoryLimit,
            @Nullable Double dockerCpuLimit
    ) {
        String internalBaseUrl() {
            return internalBaseUrlSupplier.get();
        }
    }

    private record ShellRuntimeSettings(
            boolean enabled,
            String image,
            String memoryLimit,
            @Nullable Double cpuLimit,
            String networkMode
    ) {
    }
}
