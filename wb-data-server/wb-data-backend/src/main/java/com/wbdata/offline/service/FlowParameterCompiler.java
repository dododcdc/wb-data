package com.wbdata.offline.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.offline.parameter.dto.FlowParameterDefinitionSnapshot;
import com.wbdata.offline.parameter.dto.FlowParameterSnapshot;
import com.wbdata.offline.parameter.service.ExecutionTimeContext;
import com.wbdata.offline.parameter.service.ScriptParameterRenderer;
import com.wbdata.offline.transfer.dto.TransferConfig;
import com.wbdata.offline.transfer.service.TransferParameters;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.server.ResponseStatusException;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

final class FlowParameterCompiler {
    static final String ENV_INPUT = "wbdata_env";

    private static final java.util.regex.Pattern QUALITY_PARAM_PATTERN =
            java.util.regex.Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");

    private final SqlNamedParameterScanner scanner = new SqlNamedParameterScanner();
    private final ObjectMapper qualityJsonMapper = new ObjectMapper();
    @Nullable
    private OfflineQualityConfigPort qualityConfigPort;

    void setQualityConfigPort(@Nullable OfflineQualityConfigPort qualityConfigPort) {
        this.qualityConfigPort = qualityConfigPort;
    }

    Compilation compile(FlowParameterSnapshot snapshot,
                        List<OfflineFlowNode> nodes,
                        Map<String, String> scriptContents,
                        Map<String, TransferConfig> transferConfigs) {
        Map<String, FlowParameterDefinitionSnapshot> definitions = indexDefinitions(snapshot);
        String runtimeTimezone = snapshot == null ? null : snapshot.runtimeTimezone();
        Map<String, String> taskExpressions = new LinkedHashMap<>();

        for (OfflineFlowNode node : nodes) {
            String nodeKind = parameterNodeKind(node.kind());
            if (nodeKind == null) {
                continue;
            }
            String label = nodeKind + " 节点“" + node.taskId() + "”";
            Set<String> referenced;
            try {
                if ("传输".equals(nodeKind)) {
                    TransferConfig config = transferConfigs.get(node.taskId());
                    referenced = config == null ? Set.of() : TransferParameters.references(config);
                } else {
                    String script = scriptContents.get(node.scriptPath());
                    if (script == null) {
                        throw badRequest(label + "缺少脚本内容");
                    }
                    referenced = switch (nodeKind) {
                        case "HiveSQL" -> ScriptParameterRenderer.hiveReferences(script, definitions.keySet());
                        case "Shell" -> ScriptParameterRenderer.shellReferences(script, definitions.keySet());
                        case "质量校验" -> extractQualityParameterReferences(script);
                        default -> scanner.scan(script).parameters();
                    };
                }
            } catch (IllegalArgumentException ex) {
                throw badRequest(label + "参数语法错误: " + ex.getMessage());
            }
            List<String> missing = referenced.stream().filter(key -> !definitions.containsKey(key)).toList();
            if (!missing.isEmpty()) {
                throw badRequest(label + "引用了未定义参数: " + String.join(", ", missing));
            }
            if (!referenced.isEmpty()) {
                taskExpressions.put(node.taskId(), buildParametersExpression(
                        definitions, referenced, runtimeTimezone));
            }
        }

        List<Map<String, Object>> inputs = snapshot == null
                ? List.of()
                : buildInputs(snapshot.definitions(), runtimeTimezone);
        return new Compilation(inputs, taskExpressions);
    }

    private String parameterNodeKind(String kind) {
        if ("TRANSFER".equalsIgnoreCase(kind)) {
            return "传输";
        }
        if (OfflineFlowNodeKinds.isJdbcSql(kind)) {
            return "SQL";
        }
        if ("HIVE_SQL".equalsIgnoreCase(kind)) {
            return "HiveSQL";
        }
        if ("SHELL".equalsIgnoreCase(kind)) {
            return "Shell";
        }
        if ("DATA_QUALITY".equalsIgnoreCase(kind)) {
            return "质量校验";
        }
        return null;
    }

    private Set<String> extractQualityParameterReferences(String scriptJson) {
        if (scriptJson == null || scriptJson.isBlank()) {
            return Set.of();
        }
        try {
            if (qualityConfigPort != null) {
                return new java.util.LinkedHashSet<>(qualityConfigPort.extractParameterKeys(scriptJson));
            }
            return new java.util.LinkedHashSet<>(extractQualityParametersFallback(qualityJsonMapper, scriptJson));
        } catch (Exception ex) {
            return Set.of();
        }
    }

    static List<String> extractQualityParametersFallback(ObjectMapper mapper, String scriptJson) {
        if (scriptJson == null || scriptJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = mapper.readTree(scriptJson);
            Set<String> keys = new java.util.LinkedHashSet<>();
            collectQualityParams(root.path("whereClause").asText(null), keys);
            JsonNode rules = root.path("rules");
            if (rules.isArray()) {
                for (JsonNode rule : rules) {
                    if (rule != null && rule.path("enabled").asBoolean(true)) {
                        collectQualityParams(rule.path("customSql").asText(null), keys);
                    }
                }
            }
            return List.copyOf(keys);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static void collectQualityParams(@Nullable String text, Set<String> keys) {
        if (text == null || text.isBlank()) {
            return;
        }
        java.util.regex.Matcher matcher = QUALITY_PARAM_PATTERN.matcher(text);
        while (matcher.find()) {
            keys.add(matcher.group(1));
        }
    }

    private Map<String, FlowParameterDefinitionSnapshot> indexDefinitions(FlowParameterSnapshot snapshot) {
        if (snapshot == null) {
            return Map.of();
        }
        Map<String, FlowParameterDefinitionSnapshot> definitions = new LinkedHashMap<>();
        for (FlowParameterDefinitionSnapshot definition : snapshot.definitions()) {
            if (definition == null || definition.key() == null || definition.key().isBlank()) {
                throw badRequest("参数快照中存在无效参数定义");
            }
            if (definitions.putIfAbsent(definition.key(), definition) != null) {
                throw badRequest("参数快照中存在重复参数: " + definition.key());
            }
        }
        return definitions;
    }

    private Map<String, Object> buildInput(FlowParameterDefinitionSnapshot definition,
                                           String runtimeTimezone) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("id", definition.key());
        input.put("type", "STRING");
        if ("CONSTANT".equals(definition.valueSource())) {
            String prodValue = parseConstant(definition);
            if (hasEnvValues(definition)) {
                input.put("required", false);
            } else {
                input.put("defaults", prodValue);
            }
        } else if ("SYSTEM_TIME".equals(definition.valueSource())) {
            validateSystemTime(definition, runtimeTimezone);
            input.put("required", false);
        } else {
            throw badRequest("参数“" + definition.key() + "”的值来源不支持: " + definition.valueSource());
        }
        return input;
    }

    private List<Map<String, Object>> buildInputs(List<FlowParameterDefinitionSnapshot> definitions,
                                                  String runtimeTimezone) {
        List<Map<String, Object>> inputs = new ArrayList<>(definitions.stream()
                .map(definition -> buildInput(definition, runtimeTimezone))
                .toList());
        boolean needsPlannedTime = definitions.stream()
                .anyMatch(definition -> "SYSTEM_TIME".equals(definition.valueSource())
                        && "PLANNED_TIME".equals(resolveTimeBasis(definition)));
        if (needsPlannedTime) {
            inputs.add(Map.of(
                    "id", ExecutionTimeContext.PLANNED_TIME_INPUT,
                    "type", "DATETIME",
                    "required", false
            ));
        }
        boolean needsEnvInput = definitions.stream()
                .anyMatch(definition -> "CONSTANT".equals(definition.valueSource()) && hasEnvValues(definition));
        if (needsEnvInput) {
            inputs.add(Map.of(
                    "id", ENV_INPUT,
                    "type", "STRING",
                    "required", false
            ));
        }
        return List.copyOf(inputs);
    }

    private String parseConstant(FlowParameterDefinitionSnapshot definition) {
        String value = definition.constantValue();
        if (value == null) {
            throw badRequest("常量参数“" + definition.key() + "”缺少值");
        }
        return value;
    }

    private boolean hasEnvValues(FlowParameterDefinitionSnapshot definition) {
        return definition.envValues() != null && !definition.envValues().isEmpty();
    }

    private void validateSystemTime(FlowParameterDefinitionSnapshot definition,
                                    String runtimeTimezone) {
        resolveTimeBasis(definition);
        if (runtimeTimezone == null || runtimeTimezone.isBlank()) {
            throw badRequest("任务运行时区不能为空");
        }
        try {
            ZoneId.of(runtimeTimezone);
        } catch (RuntimeException ex) {
            throw badRequest("任务运行时区不合法");
        }
        String format = definition.format();
        if (format == null || format.isBlank()) {
            throw badRequest("时间参数“" + definition.key() + "”缺少格式");
        }
        try {
            DateTimeFormatter.ofPattern(format, Locale.ROOT);
        } catch (IllegalArgumentException ex) {
            throw badRequest("时间参数“" + definition.key() + "”的格式不合法");
        }
    }

    private String buildParametersExpression(Map<String, FlowParameterDefinitionSnapshot> definitions,
                                             Set<String> referenced,
                                             String runtimeTimezone) {
        List<String> entries = new ArrayList<>();
        for (FlowParameterDefinitionSnapshot definition : definitions.values()) {
            if (referenced.contains(definition.key())) {
                entries.add("\"" + escapeExpressionString(definition.key()) + "\": "
                        + buildValueExpression(definition, runtimeTimezone));
            }
        }
        return "{{ {" + String.join(", ", entries) + "} | toJson }}";
    }

    private String buildValueExpression(FlowParameterDefinitionSnapshot definition,
                                        String runtimeTimezone) {
        if ("CONSTANT".equals(definition.valueSource())) {
            String prodValue = parseConstant(definition);
            if (!hasEnvValues(definition)) {
                return "inputs." + definition.key();
            }
            Map<String, String> sorted = new TreeMap<>(definition.envValues());
            List<String> mapEntries = new ArrayList<>();
            for (Map.Entry<String, String> entry : sorted.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    mapEntries.add("\"" + escapeExpressionString(entry.getKey()) + "\": \""
                            + escapeExpressionString(entry.getValue()) + "\"");
                }
            }
            if (mapEntries.isEmpty()) {
                return "inputs." + definition.key();
            }
            String envMap = "{" + String.join(", ", mapEntries) + "}";
            String envSelector = "inputs." + ENV_INPUT + " ?? kv('" + ENV_INPUT + "', errorOnMissing=false) ?? \"prod\"";
            return "(inputs." + definition.key() + " ?? (" + envMap + "[" + envSelector + "] ?? \""
                    + escapeExpressionString(prodValue) + "\"))";
        }
        validateSystemTime(definition, runtimeTimezone);
        int offset = definition.offsetDays() == null ? 0 : definition.offsetDays();
        String reference = "PLANNED_TIME".equals(resolveTimeBasis(definition))
                ? "(inputs.wbdata_planned_time ?? trigger.date)"
                : "execution.startDate";
        StringBuilder fallback = new StringBuilder("(").append(reference);
        if (offset != 0) {
            fallback.append(" | timestampMilli | dateAdd(")
                    .append(offset)
                    .append(", \"DAYS\", format=\"")
                    .append(escapeExpressionString(definition.format()))
                    .append("\", timeZone=\"")
                    .append(escapeExpressionString(runtimeTimezone))
                    .append("\")");
        } else {
            fallback.append(" | date(\"")
                    .append(escapeExpressionString(definition.format()))
                    .append("\", timeZone=\"")
                    .append(escapeExpressionString(runtimeTimezone))
                    .append("\")");
        }
        fallback.append(")");
        return "(inputs." + definition.key() + " ?? " + fallback + ")";
    }

    private String resolveTimeBasis(FlowParameterDefinitionSnapshot definition) {
        String timeBasis = definition.timeBasis() == null ? "PLANNED_TIME" : definition.timeBasis();
        if (!Set.of("PLANNED_TIME", "EXECUTION_START_TIME").contains(timeBasis)) {
            throw badRequest("时间参数“" + definition.key() + "”的时间基准不支持: " + timeBasis);
        }
        return timeBasis;
    }

    private String escapeExpressionString(String value) {
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
    }

    private ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    record Compilation(
            List<Map<String, Object>> inputs,
            Map<String, String> taskParameterExpressions
    ) {
        String parametersForTask(String taskId) {
            return taskParameterExpressions.get(taskId);
        }
    }
}
