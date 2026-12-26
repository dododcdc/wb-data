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
 * 校验原始/待执行的 Flow YAML 的项目组隔离边界（基于 Jackson {@link JsonNode} 全树扫描，消除任何 POJO 漏扫盲区）：
 * <ul>
 *     <li>任务显式声明的 {@code groupId}、{@code dataSourceId} 与 {@code [wbdata-meta]} 中的 {@code dataSourceId} 必须属于当前授权项目组。</li>
 *     <li>禁止任意节点、变量、输入、未知扩展字段或脚本注入自定义 {@code {{ secret(...) }}} 凭据表达式或调用内部凭据接口。</li>
 * </ul>
 */
final class OfflineFlowSecurityValidator {

    private static final Pattern SECRET_CALL_PATTERN = Pattern.compile("\\bsecret\\s*\\(", Pattern.CASE_INSENSITIVE);
    private static final String INTERNAL_CREDENTIALS_PATH = "/api/v1/internal/offline/credentials";

    private static final Set<String> WB_QUERY_ALLOWED_SECRET_FIELDS = Set.of("internalToken");
    private static final Pattern ENV_VAR_NAME_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final Pattern TRANSFER_PRINTF_COMMAND = Pattern.compile(
            "^\\{ printf '%s' '\\{\"config\":'; cat '[^'\\r\\n]+'; printf '%s' ',\"parameters\":'; "
                    + "cat 'wb-data-transfer-parameters\\.json'; printf '%s' '\\}'; \\} > "
                    + "'/tmp/wb-data-transfer/[a-zA-Z0-9_]+-request\\.json'$");
    private static final Pattern SCRIPT_PRINTF_COMMAND = Pattern.compile(
            "^\\{ printf '%s' '\\{\"kind\":\"(?:SHELL|HIVE_SQL)\",\"script\":\"'; base64 -w 0 '[^'\\r\\n]+'; "
                    + "printf '%s' '\",\"parameters\":'; cat 'wb-data-script-parameters\\.json'; printf '%s' '\\}'; \\} > "
                    + "'/tmp/wb-data-script/[a-zA-Z0-9_]+-request\\.json'$");
    private static final Pattern INTERNAL_RENDER_CURL_COMMAND = Pattern.compile(
            "^curl --fail --show-error --silent -H \"X-WB-Data-Internal-Token: \\$\\{[A-Za-z_][A-Za-z0-9_]*\\}\" "
                    + "-H 'Content-Type: application/json' --data-binary @'/tmp/wb-data-(?:script|transfer)/[a-zA-Z0-9_]+-request\\.json' "
                    + "\"\\$\\{[A-Za-z_][A-Za-z0-9_]*\\}/api/v1/internal/offline/(?:script/render|transfer/(?:render|pre-sql|post-sql))\""
                    + "(?: -o '?/tmp/wb-data-(?:script|transfer)/[^'\\s;\"`$&|<>\\r\\n]+'?)?$");
    private static final Pattern UNSET_COMMAND = Pattern.compile("^unset [A-Za-z_][A-Za-z0-9_]*$");
    private static final Pattern SEATUNNEL_COMMAND = Pattern.compile(
            "^[^\\s;'\"`$&|<>\\r\\n]+/bin/seatunnel\\.sh --config /tmp/wb-data-transfer/[a-zA-Z0-9_]+\\.conf -m local$");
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

    void validateForGroup(Long authorizedGroupId,
                          String yamlContent,
                          @Nullable DataSourceService dataSourceService) {
        if (authorizedGroupId == null || authorizedGroupId <= 0) {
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

        validateTaskList(authorizedGroupId, root.get("tasks"), dataSourceService);
        validateOptionalTaskList(authorizedGroupId, root.get("errors"), dataSourceService);
        validateOptionalTaskList(authorizedGroupId, root.get("finally"), dataSourceService);
    }

    private void validateOptionalTaskList(Long authorizedGroupId,
                                          @Nullable JsonNode rawTasks,
                                          @Nullable DataSourceService dataSourceService) {
        if (rawTasks != null && !rawTasks.isNull()) {
            validateTaskList(authorizedGroupId, rawTasks, dataSourceService);
        }
    }

    private void validateTaskList(Long authorizedGroupId,
                                  @Nullable JsonNode rawTasks,
                                  @Nullable DataSourceService dataSourceService) {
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
            validateTask(authorizedGroupId, item, dataSourceService);
        }
    }

    private void validateTask(Long authorizedGroupId,
                              JsonNode task,
                              @Nullable DataSourceService dataSourceService) {
        String taskType = readOptionalString(task, "type");
        validateTaskOwnership(authorizedGroupId, task, taskType, dataSourceService);
        validateTaskSecretsAndCommands(authorizedGroupId, task, taskType, dataSourceService);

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
                        validateTask(authorizedGroupId, inner, dataSourceService);
                    }
                }
            } else {
                validateTaskList(authorizedGroupId, childTasks, dataSourceService);
            }
        }
        validateOptionalTaskList(authorizedGroupId, task.get("errors"), dataSourceService);
        validateOptionalTaskList(authorizedGroupId, task.get("finally"), dataSourceService);
    }

    private void validateTaskOwnership(Long authorizedGroupId,
                                       JsonNode task,
                                       @Nullable String taskType,
                                       @Nullable DataSourceService dataSourceService) {
        Long explicitGroupId = parseOptionalLong(task.get("groupId"), "任务 groupId 不合法");
        if (explicitGroupId != null && !authorizedGroupId.equals(explicitGroupId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "任务引用的项目组与当前项目组不一致");
        }

        Long explicitDataSourceId = parseOptionalLong(task.get("dataSourceId"), "任务 dataSourceId 不合法");
        if (explicitDataSourceId != null) {
            if (isWbDataQueryTaskType(taskType) && explicitGroupId == null) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "查询节点缺少有效的项目组归属");
            }
            assertDataSourceOwnedByGroup(authorizedGroupId, explicitDataSourceId, dataSourceService);
        }

        String description = readOptionalString(task, "description");
        if (description != null) {
            OfflineTaskMetadataCodec.ParsedTaskMetadata meta = OfflineTaskMetadataCodec.parse(description);
            if (meta.dataSourceId() != null) {
                assertDataSourceOwnedByGroup(authorizedGroupId, meta.dataSourceId(), dataSourceService);
            }
        }
    }

    private void assertDataSourceOwnedByGroup(Long authorizedGroupId,
                                              Long dataSourceId,
                                              @Nullable DataSourceService dataSourceService) {
        if (dataSourceService == null) {
            return;
        }
        DataSource dataSource = dataSourceService.getById(dataSourceId);
        if (dataSource == null || !authorizedGroupId.equals(dataSource.getGroupId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "任务引用的数据源不属于当前项目组");
        }
    }

    private void validateTaskSecretsAndCommands(Long authorizedGroupId,
                                              JsonNode task,
                                              @Nullable String taskType,
                                              @Nullable DataSourceService dataSourceService) {
        boolean queryTask = isWbDataQueryTaskType(taskType);
        boolean compilerShellCommands = isAllowedCompilerCommandsTask(authorizedGroupId, task, taskType, dataSourceService);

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
                if (!authorizedGroupId.equals(explicitGroupId)) {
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

    private boolean isAllowedCompilerCommandsTask(Long authorizedGroupId,
                                                  JsonNode task,
                                                  @Nullable String taskType,
                                                  @Nullable DataSourceService dataSourceService) {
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
            return isAllowedQualityCommandsTask(authorizedGroupId, commands, dataSourceService);
        }

        boolean hasRenderCurl = false;
        for (JsonNode item : commands) {
            String command = item.asText();
            if (command.toLowerCase(Locale.ROOT).contains(INTERNAL_CREDENTIALS_PATH)) {
                return false;
            }
            if (!isAllowedCompilerCommandLine(command)) {
                return false;
            }
            if (INTERNAL_RENDER_CURL_COMMAND.matcher(command).matches()) {
                hasRenderCurl = true;
            }
        }
        return hasRenderCurl;
    }

    private boolean isAllowedQualityCommandsTask(Long authorizedGroupId,
                                                 JsonNode commands,
                                                 @Nullable DataSourceService dataSourceService) {
        boolean hasPrintf = false;
        boolean hasCurl = false;
        for (JsonNode item : commands) {
            String command = item.asText();
            if (command.toLowerCase(Locale.ROOT).contains(INTERNAL_CREDENTIALS_PATH)) {
                return false;
            }
            Matcher dqMatcher = QUALITY_PRINTF_COMMAND.matcher(command);
            if (dqMatcher.matches()) {
                long embeddedGroupId = Long.parseLong(dqMatcher.group(1));
                long embeddedDsId = Long.parseLong(dqMatcher.group(2));
                if (!authorizedGroupId.equals(embeddedGroupId)) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "质量校验节点引用的项目组与当前项目组不一致");
                }
                assertDataSourceOwnedByGroup(authorizedGroupId, embeddedDsId, dataSourceService);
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

    private boolean isAllowedCompilerCommandLine(String command) {
        return "set -eu".equals(command)
                || "mkdir -p /tmp/wb-data-transfer".equals(command)
                || "mkdir -p /tmp/wb-data-script".equals(command)
                || TRANSFER_PRINTF_COMMAND.matcher(command).matches()
                || SCRIPT_PRINTF_COMMAND.matcher(command).matches()
                || INTERNAL_RENDER_CURL_COMMAND.matcher(command).matches()
                || UNSET_COMMAND.matcher(command).matches()
                || SEATUNNEL_COMMAND.matcher(command).matches()
                || RENDERED_BASH_COMMAND.matcher(command).matches();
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
    private String readOptionalString(JsonNode object, String key) {
        JsonNode value = object.get(key);
        if (value != null && value.isTextual()) {
            String text = value.asText();
            return text.isBlank() ? null : text;
        }
        return null;
    }

    @Nullable
    private Long parseOptionalLong(@Nullable JsonNode raw, String errorMessage) {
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
