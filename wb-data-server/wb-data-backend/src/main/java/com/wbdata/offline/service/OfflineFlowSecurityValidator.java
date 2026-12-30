package com.wbdata.offline.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.offline.yaml.KestraDagTask;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.server.ResponseStatusException;

import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 校验原始/待执行的 Flow YAML 的项目组隔离与 Shell 沙箱安全边界（基于 Jackson {@link JsonNode} 全树扫描）：
 * <ul>
 *     <li>任务显式声明的 {@code groupId}、{@code dataSourceId} 与 {@code [wbdata-meta]} 中的 {@code dataSourceId} 必须属于当前授权项目组；</li>
 *     <li>禁止任意节点、变量、输入、未知扩展字段或脚本注入自定义 {@code {{ secret(...) }}} 凭据表达式或调用内部凭据接口；</li>
 *     <li>按配置强制执行 Shell 节点总开关与 Docker 沙箱约束（禁止绕过退回 Process、挂载宿主机卷、使用 host 网络或移除资源限额）。</li>
 * </ul>
 */
final class OfflineFlowSecurityValidator {

    private static final Pattern SECRET_CALL_PATTERN = Pattern.compile("\\bsecret\\s*\\(", Pattern.CASE_INSENSITIVE);
    private static final String INTERNAL_CREDENTIALS_PATH = "/api/v1/internal/offline/credentials";
    private static final String SHELL_SCRIPT_TASK_TYPE = "io.kestra.plugin.scripts.shell.Script";
    private static final String DOCKER_TASK_RUNNER_TYPE = "io.kestra.plugin.scripts.runner.docker.Docker";

    private static final Set<String> WB_QUERY_ALLOWED_SECRET_FIELDS = Set.of("internalToken");
    private static final Set<String> FORBIDDEN_SHELL_RUNNER_FIELDS = Set.of(
            "privileged", "capAdd", "devices", "pidMode", "ipcMode", "networkModeHost"
    );
    private static final Pattern ENV_VAR_NAME_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final Pattern PLACEHOLDER_NO_DATASOURCE_COMMAND = Pattern.compile(
            "^cat '([^'\\r\\n]+)' # No data source selected$");
    private static final Pattern TRANSFER_PRINTF_COMMAND = Pattern.compile(
            "^\\{ printf '%s' '\\{\"config\":'; cat '[^'\\r\\n]+'; printf '%s' ',\"parameters\":'; "
                    + "cat 'wb-data-transfer-parameters\\.json'; printf '%s' '\\}'; \\} > "
                    + "'/tmp/wb-data-transfer/[a-zA-Z0-9_]+-request\\.json'$");
    private static final Pattern SCRIPT_PRINTF_COMMAND = Pattern.compile(
            "^\\{ printf '%s' '\\{\"kind\":\"(?:SHELL|HIVE_SQL)\",\"script\":\"'; base64 -w 0 '[^'\\r\\n]+'; "
                    + "printf '%s' '\",\"parameters\":'; cat 'wb-data-script-parameters\\.json'; printf '%s' '\\}'; \\} > "
                    + "'/tmp/wb-data-script/[a-zA-Z0-9_]+-request\\.json'$");
    private static final Pattern TRANSFER_INTERNAL_CURL_COMMAND = Pattern.compile(
            "^curl --fail --show-error --silent -H \"X-WB-Data-Internal-Token: \\$\\{[A-Za-z_][A-Za-z0-9_]*\\}\" "
                    + "-H 'Content-Type: application/json' --data-binary @'/tmp/wb-data-transfer/[a-zA-Z0-9_]+-request\\.json' "
                    + "\"\\$\\{[A-Za-z_][A-Za-z0-9_]*\\}/api/v1/internal/offline/transfer/(?:render|pre-sql|post-sql)\""
                    + "(?: -o '?/tmp/wb-data-transfer/[^'\\s;\"`$&|<>\\r\\n]+'?)?$");
    private static final Pattern SCRIPT_INTERNAL_CURL_COMMAND = Pattern.compile(
            "^curl --fail --show-error --silent -H \"X-WB-Data-Internal-Token: \\$\\{[A-Za-z_][A-Za-z0-9_]*\\}\" "
                    + "-H 'Content-Type: application/json' --data-binary @'/tmp/wb-data-script/[a-zA-Z0-9_]+-request\\.json' "
                    + "\"\\$\\{[A-Za-z_][A-Za-z0-9_]*\\}/api/v1/internal/offline/script/render\""
                    + "(?: -o '?/tmp/wb-data-script/[^'\\s;\"`$&|<>\\r\\n]+'?)?$");
    private static final Pattern UNSET_COMMAND = Pattern.compile("^unset [A-Za-z_][A-Za-z0-9_]*$");
    private static final Pattern SEATUNNEL_COMMAND = Pattern.compile(
            "^[^\\s;'\"`$&|<>\\r\\n]+/bin/seatunnel\\.sh --config /tmp/wb-data-transfer/[a-zA-Z0-9_]+\\.conf -m (?:local|cluster)$");
    private static final Pattern RENDERED_BASH_COMMAND = Pattern.compile(
            "^bash '/tmp/wb-data-script/[a-zA-Z0-9_]+(?:\\.[A-Za-z0-9_-]+)?'$");
    private static final Pattern QUALITY_PRINTF_COMMAND = Pattern.compile(
            "^\\{ printf '%s' '\\{\"groupId\":(\\d+)(?:,\"namespace\":\"\\{\\{ flow\\.namespace }}\")?,\"flowId\":\"\\{\\{ flow\\.id }}\",\"executionId\":\"\\{\\{ execution\\.id }}\","
                    + "\"taskId\":\"[a-zA-Z0-9_]+\",\"dataSourceId\":(\\d+),\"configBase64\":\"'; base64 -w 0 '[^'\\r\\n]+'; "
                    + "printf '%s' '\",\"parameters\":'; cat 'wb-data-quality-parameters\\.json'; printf '%s' '\\}'; \\} > "
                    + "'(?:\\.wb-data-quality|/tmp/wb-data-quality)/[a-zA-Z0-9_]+-request\\.json'$");
    private static final Pattern QUALITY_CURL_COMMAND = Pattern.compile(
            "^HTTP_CODE=\\$\\(curl -sS -o '(?:\\.wb-data-quality|/tmp/wb-data-quality)/[a-zA-Z0-9_]+-response\\.txt' -w '%\\{http_code}' "
                    + "-H \"X-WB-Data-Internal-Token: \\$\\{[A-Za-z_][A-Za-z0-9_]*}\" "
                    + "-H 'Content-Type: application/json' --data-binary @'(?:\\.wb-data-quality|/tmp/wb-data-quality)/[a-zA-Z0-9_]+-request\\.json' "
                    + "\"\\$\\{[A-Za-z_][A-Za-z0-9_]*}/api/v1/internal/offline/quality/execute\"\\)$");
    private static final Pattern QUALITY_CAT_COMMAND = Pattern.compile(
            "^cat '(?:\\.wb-data-quality|/tmp/wb-data-quality)/[a-zA-Z0-9_]+-response\\.txt'$");
    private static final String QUALITY_STATUS_CHECK_COMMAND =
            "[ \"$HTTP_CODE\" -ge 200 ] && [ \"$HTTP_CODE\" -lt 300 ]";

    private final FlowYamlCodec yaml;

    OfflineFlowSecurityValidator(FlowYamlCodec yaml) {
        this.yaml = yaml;
    }

    record ValidationContext(
            Long authorizedGroupId,
            @Nullable DataSourceService dataSourceService,
            boolean shellEnabled,
            boolean requireDockerShellSandbox,
            @Nullable String restrictedDockerNetwork
    ) {
    }

    void validateForGroup(Long authorizedGroupId,
                          String yamlContent,
                          @Nullable DataSourceService dataSourceService) {
        validateForGroup(new ValidationContext(authorizedGroupId, dataSourceService, true, false, null), yamlContent);
    }

    void validateForGroup(Long authorizedGroupId,
                          String yamlContent,
                          @Nullable DataSourceService dataSourceService,
                          boolean shellEnabled) {
        validateForGroup(new ValidationContext(authorizedGroupId, dataSourceService, shellEnabled, false, null), yamlContent);
    }

    void validateForGroup(ValidationContext ctx, String yamlContent) {
        if (ctx.authorizedGroupId() == null || ctx.authorizedGroupId() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少有效的项目组 ID");
        }
        JsonNode root = yaml.parseTree(yamlContent);
        Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            rejectSecretsInText(key);
            if ("tasks".equals(key) || "errors".equals(key) || "finally".equals(key)) {
                continue;
            }
            rejectSecretsInNode(entry.getValue());
        }

        validateTaskList(ctx, root.get("tasks"));
        validateOptionalTaskList(ctx, root.get("errors"));
        validateOptionalTaskList(ctx, root.get("finally"));
    }

    private void validateOptionalTaskList(ValidationContext ctx, @Nullable JsonNode rawTasks) {
        if (rawTasks != null && !rawTasks.isNull()) {
            validateTaskList(ctx, rawTasks);
        }
    }

    private void validateTaskList(ValidationContext ctx, @Nullable JsonNode rawTasks) {
        if (rawTasks == null || rawTasks.isNull()) {
            return;
        }
        if (!rawTasks.isArray()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML tasks 定义不合法");
        }
        for (JsonNode item : rawTasks) {
            if (item == null || !item.isObject()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML tasks 定义不合法");
            }
            validateTask(ctx, item);
        }
    }

    private void validateTask(ValidationContext ctx, JsonNode task) {
        String taskType = readOptionalString(task, "type");
        validateTaskOwnership(ctx, task, taskType);
        validateTaskSecretsAndCommands(ctx, task, taskType);

        JsonNode childTasks = task.get("tasks");
        if (childTasks != null && !childTasks.isNull()) {
            if (KestraDagTask.TYPE.equals(taskType)) {
                if (!childTasks.isArray()) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML tasks 定义不合法");
                }
                for (JsonNode wrapper : childTasks) {
                    if (wrapper == null || !wrapper.isObject()) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML tasks 定义不合法");
                    }
                    Iterator<Map.Entry<String, JsonNode>> wrapperFields = wrapper.fields();
                    while (wrapperFields.hasNext()) {
                        Map.Entry<String, JsonNode> entry = wrapperFields.next();
                        rejectSecretsInText(entry.getKey());
                        if (!"task".equals(entry.getKey())) {
                            rejectSecretsInNode(entry.getValue());
                        }
                    }
                    JsonNode inner = wrapper.get("task");
                    if (inner != null && inner.isObject()) {
                        validateTask(ctx, inner);
                    }
                }
            } else {
                validateTaskList(ctx, childTasks);
            }
        }
        validateOptionalTaskList(ctx, task.get("errors"));
        validateOptionalTaskList(ctx, task.get("finally"));
    }

    private void validateTaskOwnership(ValidationContext ctx, JsonNode task, @Nullable String taskType) {
        Long authorizedGroupId = ctx.authorizedGroupId();
        Long explicitGroupId = parseOptionalLong(task.get("groupId"), "任务 groupId 不合法");
        if (explicitGroupId != null && !authorizedGroupId.equals(explicitGroupId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "任务引用的项目组与当前项目组不一致");
        }

        Long explicitDataSourceId = parseOptionalLong(task.get("dataSourceId"), "任务 dataSourceId 不合法");
        if (explicitDataSourceId != null) {
            if (isWbDataQueryTaskType(taskType) && explicitGroupId == null) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "查询节点缺少有效的项目组归属");
            }
            assertDataSourceOwnedByGroup(ctx, explicitDataSourceId);
        }

        String description = readOptionalString(task, "description");
        if (description != null) {
            OfflineTaskMetadataCodec.ParsedTaskMetadata meta = OfflineTaskMetadataCodec.parse(description);
            if (meta.dataSourceId() != null) {
                assertDataSourceOwnedByGroup(ctx, meta.dataSourceId());
            }
        }
    }

    private void assertDataSourceOwnedByGroup(ValidationContext ctx, Long dataSourceId) {
        if (ctx.dataSourceService() == null) {
            return;
        }
        DataSource dataSource = ctx.dataSourceService().getById(dataSourceId);
        if (dataSource == null || !ctx.authorizedGroupId().equals(dataSource.getGroupId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "任务引用的数据源不属于当前项目组");
        }
    }

    private void validateTaskSecretsAndCommands(ValidationContext ctx, JsonNode task, @Nullable String taskType) {
        if (isUserShellTask(ctx, task, taskType)) {
            if (!ctx.shellEnabled()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前环境已禁用 Shell 节点");
            }
            if (ctx.requireDockerShellSandbox()) {
                validateDockerShellSandbox(ctx, task);
            }
        }
        boolean queryTask = isWbDataQueryTaskType(taskType);
        boolean compilerShellCommands = isAllowedCompilerCommandsTask(ctx, task, taskType);

        Iterator<Map.Entry<String, JsonNode>> fields = task.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String field = entry.getKey();
            rejectSecretsInText(field);
            if ("tasks".equals(field) || "errors".equals(field) || "finally".equals(field)) {
                continue;
            }
            if (queryTask && WB_QUERY_ALLOWED_SECRET_FIELDS.contains(field)) {
                Long explicitGroupId = parseOptionalLong(task.get("groupId"), "任务 groupId 不合法");
                if (!ctx.authorizedGroupId().equals(explicitGroupId)) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "任务引用的项目组与当前项目组不一致");
                }
                continue;
            }
            if (compilerShellCommands && "env".equals(field) && isValidEnvSecretMap(entry.getValue())) {
                continue;
            }
            rejectSecretsInNode(entry.getValue());
        }

        rejectInternalCredentialCalls(task.get("commands"));
    }

    private boolean isUserShellTask(ValidationContext ctx, JsonNode task, @Nullable String taskType) {
        if (taskType == null) {
            return false;
        }
        if (SHELL_SCRIPT_TASK_TYPE.equals(taskType)) {
            return true;
        }
        if (!OfflineNodeTaskCompiler.SHELL_COMMANDS_TASK_TYPE.equals(taskType)) {
            return false;
        }
        JsonNode commands = task.get("commands");
        if (commands == null || !commands.isArray() || commands.isEmpty()) {
            return !isManagedTransferMetadataOnlyStub(task);
        }
        if (isAllowedQualityCommandsTask(ctx, commands)) {
            return false;
        }
        if (isTransferWrapperCommands(commands)) {
            return false;
        }
        // Strict placeholder check for unbound SQL/HiveSQL/DataQuality draft nodes:
        // must match exact single-file cat under scripts/ and must NOT declare any custom taskRunner (e.g. Process).
        if (commands.size() == 1 && commands.get(0).isTextual()
                && isSafePlaceholderNoDataSourceTask(task, commands.get(0).asText())) {
            return false;
        }
        return true;
    }

    private static boolean isSafePlaceholderNoDataSourceTask(JsonNode task, String command) {
        JsonNode taskRunner = task.get("taskRunner");
        if (taskRunner != null && !taskRunner.isNull()) {
            return false;
        }
        Matcher matcher = PLACEHOLDER_NO_DATASOURCE_COMMAND.matcher(command);
        if (!matcher.matches()) {
            return false;
        }
        try {
            OfflineRepoPaths.validateScriptPath(matcher.group(1));
            return true;
        } catch (ResponseStatusException ex) {
            return false;
        }
    }

    private static boolean isManagedTransferMetadataOnlyStub(JsonNode task) {
        String description = readOptionalString(task, "description");
        if (description == null) {
            return false;
        }
        OfflineTaskMetadataCodec.ParsedTaskMetadata meta = OfflineTaskMetadataCodec.parse(description);
        return "TRANSFER".equalsIgnoreCase(meta.nodeKind()) && meta.transferConfigPath() != null;
    }

    private void validateDockerShellSandbox(ValidationContext ctx, JsonNode task) {
        String containerImage = readOptionalString(task, "containerImage");
        if (containerImage == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Docker 沙箱模式下 Shell 节点必须声明 containerImage");
        }
        JsonNode taskRunner = task.get("taskRunner");
        if (taskRunner == null || !taskRunner.isObject()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Docker 沙箱模式下 Shell 节点必须配置 Docker taskRunner");
        }
        String runnerType = readOptionalString(taskRunner, "type");
        if (!DOCKER_TASK_RUNNER_TYPE.equals(runnerType)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Docker 沙箱模式下 Shell 节点禁止使用非 Docker taskRunner");
        }
        for (String forbiddenField : FORBIDDEN_SHELL_RUNNER_FIELDS) {
            JsonNode value = taskRunner.get(forbiddenField);
            if (value != null && !value.isNull() && !(value.isBoolean() && !value.asBoolean())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "Shell 节点禁止配置高危容器权限参数: " + forbiddenField);
            }
        }
        JsonNode volumes = taskRunner.get("volumes");
        if (volumes != null && !volumes.isNull() && (!volumes.isArray() || !volumes.isEmpty())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Shell 节点禁止挂载宿主机或容器卷（volumes）");
        }
        String networkMode = readOptionalString(taskRunner, "networkMode");
        if (networkMode != null) {
            String lowered = networkMode.trim().toLowerCase(Locale.ROOT);
            if ("host".equals(lowered) || lowered.startsWith("container:")) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "Shell 节点禁止使用 host 或 container 共享网络模式");
            }
            if (ctx.restrictedDockerNetwork() != null && !ctx.restrictedDockerNetwork().isBlank()
                    && lowered.equals(ctx.restrictedDockerNetwork().trim().toLowerCase(Locale.ROOT))
                    && !isParameterizedScriptRenderCommands(task.get("commands"))) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "普通 Shell 节点禁止接入平台内部容器网络: " + networkMode);
            }
        }
        JsonNode cpu = taskRunner.get("cpu");
        JsonNode cpus = cpu != null && cpu.isObject() ? cpu.get("cpus") : null;
        if (cpus == null || !cpus.isNumber() || cpus.asDouble() <= 0) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Docker 沙箱模式下 Shell 节点必须配置有效的 cpu.cpus 上限");
        }
        JsonNode memory = taskRunner.get("memory");
        String memoryLimit = memory != null && memory.isObject() ? readOptionalString(memory, "memory") : null;
        if (memoryLimit == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Docker 沙箱模式下 Shell 节点必须配置有效的 memory.memory 上限");
        }
    }

    private boolean isAllowedCompilerCommandsTask(ValidationContext ctx, JsonNode task, @Nullable String taskType) {
        if (!OfflineNodeTaskCompiler.SHELL_COMMANDS_TASK_TYPE.equals(taskType)) {
            return false;
        }
        JsonNode commands = task.get("commands");
        if (commands == null || !commands.isArray() || commands.isEmpty()) {
            return false;
        }
        boolean hasQualityCommand = false;
        for (JsonNode item : commands) {
            if (item == null || !item.isTextual()) {
                return false;
            }
            String cmd = item.asText();
            if (cmd.contains(".wb-data-quality")
                    || cmd.contains("/tmp/wb-data-quality")
                    || cmd.contains("/api/v1/internal/offline/quality/execute")) {
                hasQualityCommand = true;
                break;
            }
        }
        if (hasQualityCommand) {
            return isAllowedQualityCommandsTask(ctx, commands);
        }
        return isTransferWrapperCommands(commands) || isParameterizedScriptRenderCommands(commands);
    }

    private static boolean isTransferWrapperCommands(@Nullable JsonNode commands) {
        if (commands == null || !commands.isArray() || commands.isEmpty()) {
            return false;
        }
        boolean hasTransferSignal = false;
        for (JsonNode item : commands) {
            if (item == null || !item.isTextual()) {
                return false;
            }
            String cmd = item.asText();
            if (cmd.toLowerCase(Locale.ROOT).contains(INTERNAL_CREDENTIALS_PATH)) {
                return false;
            }
            if (TRANSFER_PRINTF_COMMAND.matcher(cmd).matches()
                    || TRANSFER_INTERNAL_CURL_COMMAND.matcher(cmd).matches()
                    || SEATUNNEL_COMMAND.matcher(cmd).matches()) {
                hasTransferSignal = true;
                continue;
            }
            if ("set -eu".equals(cmd) || "mkdir -p /tmp/wb-data-transfer".equals(cmd)) {
                continue;
            }
            return false;
        }
        return hasTransferSignal;
    }

    private static boolean isParameterizedScriptRenderCommands(@Nullable JsonNode commands) {
        if (commands == null || !commands.isArray() || commands.isEmpty()) {
            return false;
        }
        boolean hasRenderCurl = false;
        for (JsonNode item : commands) {
            if (item == null || !item.isTextual()) {
                return false;
            }
            String cmd = item.asText();
            if (cmd.toLowerCase(Locale.ROOT).contains(INTERNAL_CREDENTIALS_PATH)) {
                return false;
            }
            if (SCRIPT_INTERNAL_CURL_COMMAND.matcher(cmd).matches()) {
                hasRenderCurl = true;
                continue;
            }
            if ("set -eu".equals(cmd)
                    || "mkdir -p /tmp/wb-data-script".equals(cmd)
                    || SCRIPT_PRINTF_COMMAND.matcher(cmd).matches()
                    || UNSET_COMMAND.matcher(cmd).matches()
                    || RENDERED_BASH_COMMAND.matcher(cmd).matches()) {
                continue;
            }
            return false;
        }
        return hasRenderCurl;
    }

    private boolean isAllowedQualityCommandsTask(ValidationContext ctx, JsonNode commands) {
        boolean hasPrintf = false;
        boolean hasCurl = false;
        for (JsonNode item : commands) {
            if (item == null || !item.isTextual()) {
                return false;
            }
            String command = item.asText();
            if (command.toLowerCase(Locale.ROOT).contains(INTERNAL_CREDENTIALS_PATH)) {
                return false;
            }
            Matcher dqMatcher = QUALITY_PRINTF_COMMAND.matcher(command);
            if (dqMatcher.matches()) {
                long embeddedGroupId = Long.parseLong(dqMatcher.group(1));
                long embeddedDsId = Long.parseLong(dqMatcher.group(2));
                if (!ctx.authorizedGroupId().equals(embeddedGroupId)) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "质量校验节点引用的项目组与当前项目组不一致");
                }
                assertDataSourceOwnedByGroup(ctx, embeddedDsId);
                hasPrintf = true;
                continue;
            }
            if (QUALITY_CURL_COMMAND.matcher(command).matches()) {
                hasCurl = true;
                continue;
            }
            if ("set -eu".equals(command)
                    || "mkdir -p .wb-data-quality".equals(command)
                    || "mkdir -p /tmp/wb-data-quality".equals(command)
                    || QUALITY_CAT_COMMAND.matcher(command).matches()
                    || QUALITY_STATUS_CHECK_COMMAND.equals(command)) {
                continue;
            }
            return false;
        }
        return hasPrintf && hasCurl;
    }

    private boolean isValidEnvSecretMap(@Nullable JsonNode envValue) {
        if (envValue == null || !envValue.isObject()) {
            return false;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = envValue.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            if (!ENV_VAR_NAME_PATTERN.matcher(key).matches()) {
                return false;
            }
            JsonNode valueNode = entry.getValue();
            if (valueNode == null || !valueNode.isTextual()) {
                return false;
            }
            String value = valueNode.asText();
            if (containsSecretExpression(value) && !isSimpleSecretExpression(value)) {
                return false;
            }
        }
        return true;
    }

    private boolean isSimpleSecretExpression(String value) {
        return value.trim().matches("^\\{\\{\\s*secret\\('[A-Za-z0-9_.-]+'\\)\\s*}}$");
    }

    private void rejectInternalCredentialCalls(@Nullable JsonNode commandsValue) {
        if (commandsValue == null || commandsValue.isNull()) {
            return;
        }
        if (commandsValue.isTextual()) {
            if (commandsValue.asText().toLowerCase(Locale.ROOT).contains(INTERNAL_CREDENTIALS_PATH)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "任务不允许直接调用内部凭据接口");
            }
            return;
        }
        if (commandsValue.isArray()) {
            for (JsonNode item : commandsValue) {
                rejectInternalCredentialCalls(item);
            }
        }
    }

    private void rejectSecretsInNode(@Nullable JsonNode node) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isTextual()) {
            rejectSecretsInText(node.asText());
            return;
        }
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                rejectSecretsInText(entry.getKey());
                rejectSecretsInNode(entry.getValue());
            }
            return;
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                rejectSecretsInNode(item);
            }
        }
    }

    private void rejectSecretsInText(@Nullable String text) {
        if (text == null) {
            return;
        }
        if (containsSecretExpression(text) || text.toLowerCase(Locale.ROOT).contains(INTERNAL_CREDENTIALS_PATH)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "任务不允许自定义 secret 凭据表达式");
        }
    }

    static boolean containsSecretExpression(@Nullable String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        int len = text.length();
        for (int i = 0; i < len - 1; i++) {
            char c = text.charAt(i);
            char next = text.charAt(i + 1);
            if (c == '{' && (next == '{' || next == '%')) {
                char closeChar = next == '{' ? '}' : '%';
                int end = findPebbleBlockEnd(text, i + 2, closeChar);
                String block = text.substring(i + 2, end);
                Matcher matcher = SECRET_CALL_PATTERN.matcher(block);
                if (matcher.find()) {
                    return true;
                }
                i = end;
            }
        }
        return false;
    }

    private static int findPebbleBlockEnd(String text, int start, char closeChar) {
        int len = text.length();
        char quote = 0;
        boolean escaped = false;
        for (int i = start; i < len; i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == closeChar && i + 1 < len && text.charAt(i + 1) == '}') {
                return i;
            }
        }
        return len;
    }

    private static boolean isWbDataQueryTaskType(@Nullable String taskType) {
        return taskType != null && (taskType.startsWith(OfflineNodeTaskCompiler.WB_DATA_JDBC_TASK_PREFIX)
                || OfflineNodeTaskCompiler.HIVE_QUERY_TASK_TYPE.equals(taskType));
    }

    @Nullable
    private static String readOptionalString(JsonNode object, String key) {
        JsonNode value = object.get(key);
        if (value != null && value.isTextual()) {
            String text = value.asText();
            return text.isBlank() ? null : text;
        }
        return null;
    }

    @Nullable
    private static Long parseOptionalLong(@Nullable JsonNode raw, String errorMessage) {
        if (raw == null || raw.isNull()) {
            return null;
        }
        if (raw.isNumber()) {
            if (raw.isFloatingPointNumber() || !raw.canConvertToLong()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, errorMessage);
            }
            return raw.longValue();
        }
        if (raw.isTextual()) {
            String text = raw.asText();
            if (text.isBlank()) {
                return null;
            }
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, errorMessage);
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, errorMessage);
    }
}
