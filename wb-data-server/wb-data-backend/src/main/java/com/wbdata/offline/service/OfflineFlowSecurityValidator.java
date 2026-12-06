package com.wbdata.offline.service;

import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.service.DataSourceService;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.server.ResponseStatusException;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 校验原始/待执行的 Flow YAML 的项目组隔离边界：
 * <ul>
 *     <li>任务显式声明的 {@code groupId}、{@code dataSourceId} 与 {@code [wbdata-meta]} 中的 {@code dataSourceId} 必须属于当前授权项目组。</li>
 *     <li>禁止任意节点、变量、输入或脚本注入自定义 {@code {{ secret(...) }}} 凭据表达式或调用内部凭据接口。</li>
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
        Map<String, Object> root = yaml.loadRoot(yamlContent);
        for (Map.Entry<String, Object> entry : root.entrySet()) {
            String key = entry.getKey();
            if ("tasks".equals(key) || "errors".equals(key) || "finally".equals(key)) {
                continue;
            }
            rejectSecretsInValue(entry.getValue());
        }

        validateTaskList(authorizedGroupId, root.get("tasks"), dataSourceService);
        validateOptionalTaskList(authorizedGroupId, root.get("errors"), dataSourceService);
        validateOptionalTaskList(authorizedGroupId, root.get("finally"), dataSourceService);
    }

    private void validateOptionalTaskList(Long authorizedGroupId,
                                          @Nullable Object rawTasks,
                                          @Nullable DataSourceService dataSourceService) {
        if (rawTasks != null) {
            validateTaskList(authorizedGroupId, rawTasks, dataSourceService);
        }
    }

    @SuppressWarnings("unchecked")
    private void validateTaskList(Long authorizedGroupId,
                                  @Nullable Object rawTasks,
                                  @Nullable DataSourceService dataSourceService) {
        if (rawTasks == null) {
            return;
        }
        if (!(rawTasks instanceof List<?> list)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML tasks 定义不合法");
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> rawTask)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML tasks 定义不合法");
            }
            validateTask(authorizedGroupId, (Map<String, Object>) rawTask, dataSourceService);
        }
    }

    @SuppressWarnings("unchecked")
    private void validateTask(Long authorizedGroupId,
                              Map<String, Object> task,
                              @Nullable DataSourceService dataSourceService) {
        String taskType = yaml.readOptionalString(task, "type");
        validateTaskOwnership(authorizedGroupId, task, taskType, dataSourceService);
        validateTaskSecretsAndCommands(authorizedGroupId, task, taskType);

        Object childTasks = task.get("tasks");
        if (childTasks instanceof List<?> rawChildTasks) {
            if (yaml.isDagTask(task)) {
                for (Map<String, Object> wrapper : yaml.castTaskList(rawChildTasks)) {
                    Object inner = wrapper.get("task");
                    if (inner instanceof Map<?, ?> innerMap) {
                        validateTask(authorizedGroupId, (Map<String, Object>) innerMap, dataSourceService);
                    }
                }
            } else {
                validateTaskList(authorizedGroupId, rawChildTasks, dataSourceService);
            }
        }
        validateOptionalTaskList(authorizedGroupId, task.get("errors"), dataSourceService);
        validateOptionalTaskList(authorizedGroupId, task.get("finally"), dataSourceService);
    }

    private void validateTaskOwnership(Long authorizedGroupId,
                                       Map<String, Object> task,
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

        String description = yaml.readOptionalString(task, "description");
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
                                              Map<String, Object> task,
                                              @Nullable String taskType) {
        boolean queryTask = isWbDataQueryTaskType(taskType);
        boolean compilerShellCommands = isAllowedCompilerCommandsTask(task, taskType);

        for (Map.Entry<String, Object> entry : task.entrySet()) {
            String field = entry.getKey();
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
            rejectSecretsInValue(entry.getValue());
        }

        rejectInternalCredentialCalls(task.get("commands"));
    }

    private boolean isAllowedCompilerCommandsTask(Map<String, Object> task, @Nullable String taskType) {
        if (!OfflineNodeTaskCompiler.SHELL_COMMANDS_TASK_TYPE.equals(taskType)) {
            return false;
        }
        if (!(task.get("commands") instanceof List<?> rawCommands) || rawCommands.isEmpty()) {
            return false;
        }
        boolean hasRenderCurl = false;
        for (Object item : rawCommands) {
            if (!(item instanceof String command)) {
                return false;
            }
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

    private boolean isValidEnvSecretMap(@Nullable Object envValue) {
        if (!(envValue instanceof Map<?, ?> envMap)) {
            return false;
        }
        for (Map.Entry<?, ?> entry : envMap.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !ENV_VAR_NAME_PATTERN.matcher(key).matches()) {
                return false;
            }
            if (!(entry.getValue() instanceof String value)) {
                return false;
            }
            if (containsSecretExpression(value) && !isSimpleSecretExpression(value)) {
                return false;
            }
        }
        return true;
    }

    private boolean isSimpleSecretExpression(String value) {
        return value.trim().matches("^\\{\\{\\s*secret\\('[A-Za-z0-9_.-]+'\\)\\s*}}$");
    }

    private void rejectInternalCredentialCalls(@Nullable Object commandsValue) {
        if (commandsValue instanceof String text) {
            if (text.toLowerCase(Locale.ROOT).contains(INTERNAL_CREDENTIALS_PATH)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "任务不允许直接调用内部凭据接口");
            }
            return;
        }
        if (commandsValue instanceof Collection<?> collection) {
            for (Object item : collection) {
                rejectInternalCredentialCalls(item);
            }
        }
    }

    private void rejectSecretsInValue(@Nullable Object value) {
        if (value == null) {
            return;
        }
        if (value instanceof String text) {
            if (containsSecretExpression(text) || text.toLowerCase(Locale.ROOT).contains(INTERNAL_CREDENTIALS_PATH)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "任务不允许自定义 secret 凭据表达式");
            }
            return;
        }
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                rejectSecretsInValue(entry.getKey());
                rejectSecretsInValue(entry.getValue());
            }
            return;
        }
        if (value instanceof Collection<?> collection) {
            for (Object item : collection) {
                rejectSecretsInValue(item);
            }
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
    private Long parseOptionalLong(@Nullable Object raw, String errorMessage) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            if (number instanceof Double || number instanceof Float) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, errorMessage);
            }
            return number.longValue();
        }
        if (raw instanceof String text) {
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
