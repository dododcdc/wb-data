package com.wbdata.offline.kestra;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Kestra API JSON payload 的解析：执行快照、校验违规、日志、插件任务类型清单。
 * 只读 JSON，不发起网络请求。
 */
final class KestraPayloadParser {

    static final String DOCKER_TASK_RUNNER_TYPE = "io.kestra.plugin.scripts.runner.docker.Docker";

    private final ObjectMapper objectMapper;

    KestraPayloadParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    JsonNode readTree(byte[] payload) throws IOException {
        return objectMapper.readTree(payload);
    }

    KestraExecutionSnapshot readExecution(byte[] payload) {
        try {
            return readExecution(objectMapper.readTree(payload));
        } catch (IOException ex) {
            throw new IllegalStateException("解析 Kestra 执行详情失败", ex);
        }
    }

    KestraExecutionSnapshot readExecution(JsonNode root) {
        JsonNode state = root.path("state");
        List<KestraTaskRunSnapshot> taskRuns = new ArrayList<>();
        JsonNode taskRunList = root.path("taskRunList");
        if (taskRunList.isArray()) {
            for (JsonNode taskRun : taskRunList) {
                JsonNode taskState = taskRun.path("state");
                taskRuns.add(new KestraTaskRunSnapshot(
                        readText(taskRun.path("taskId")),
                        readText(taskState.path("current")),
                        readInstant(taskState.path("startDate"), taskRun.path("startDate")),
                        readInstant(taskState.path("endDate"), taskRun.path("endDate")),
                        readInteger(taskRun.path("outputs").path("exitCode"))
                ));
            }
        }

        return new KestraExecutionSnapshot(
                readText(root.path("id")),
                readText(root.path("namespace")),
                readText(root.path("flowId")),
                readText(state.path("current")),
                readInstant(root.path("trigger").path("variables").path("date")),
                readInstant(state.path("startDate"), firstHistoryDate(state), root.path("createdAt"), root.path("createdDate")),
                readInstant(state.path("startDate"), root.path("startDate")),
                readInstant(state.path("endDate"), root.path("endDate")),
                taskRuns,
                readStringMap(root.path("inputs")),
                readLabels(root.path("labels")),
                readStringMap(root.path("outputs")),
                readText(root.path("originalId")),
                readInteger(root.path("metadata").path("attemptNumber")),
                readInteger(root.path("flowRevision"))
        );
    }

    List<String> readViolations(byte[] payload) {
        try {
            JsonNode root = objectMapper.readTree(payload);
            List<String> violations = new ArrayList<>();
            if (root.isArray()) {
                for (JsonNode item : root) {
                    String constraints = readText(item.path("constraints"));
                    if (constraints != null && !constraints.isBlank()) {
                        violations.add(constraints);
                    }
                }
            }
            return violations;
        } catch (IOException ex) {
            throw new IllegalStateException("解析 Kestra 校验结果失败", ex);
        }
    }

    List<KestraLogEntry> readLogs(byte[] payload, String taskId) {
        if (payload == null || payload.length == 0) {
            return List.of();
        }
        try (JsonParser parser = objectMapper.getFactory().createParser(payload)) {
            JsonToken first = parser.nextToken();
            if (first != JsonToken.START_ARRAY) {
                return List.of();
            }
            List<KestraLogEntry> entries = new ArrayList<>();
            while (parser.nextToken() == JsonToken.START_OBJECT) {
                String timestamp = null;
                String date = null;
                String entryTaskId = null;
                String level = null;
                String message = null;
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    String fieldName = parser.currentName();
                    JsonToken valueToken = parser.nextToken();
                    if (valueToken == null) {
                        break;
                    }
                    if (valueToken.isStructStart()) {
                        parser.skipChildren();
                        continue;
                    }
                    String text = valueToken == JsonToken.VALUE_NULL ? null : parser.getValueAsString();
                    if ("timestamp".equals(fieldName)) {
                        timestamp = text;
                    } else if ("date".equals(fieldName)) {
                        date = text;
                    } else if ("taskId".equals(fieldName)) {
                        entryTaskId = text;
                    } else if ("level".equals(fieldName)) {
                        level = text;
                    } else if ("message".equals(fieldName)) {
                        message = text;
                    }
                }
                if (taskId == null || taskId.equals(entryTaskId)) {
                    entries.add(new KestraLogEntry(
                            parseInstant(timestamp, date),
                            entryTaskId,
                            level,
                            message
                    ));
                }
            }
            return entries;
        } catch (IOException ex) {
            throw new IllegalStateException("解析 Kestra 日志失败", ex);
        }
    }

    private Instant parseInstant(String... candidates) {
        for (String value : candidates) {
            if (value != null && !value.isBlank()) {
                return Instant.parse(value);
            }
        }
        return null;
    }

    FlowIdSearchPage readFlowIdSearchPage(byte[] payload) {
        try {
            JsonNode root = objectMapper.readTree(payload);
            List<String> ids = new ArrayList<>();
            JsonNode results = root.path("results");
            if (results.isArray()) {
                for (JsonNode item : results) {
                    String id = readText(item.path("id"));
                    if (id != null && !id.isBlank()) {
                        ids.add(id);
                    }
                }
            }
            long total = root.path("total").asLong(ids.size());
            return new FlowIdSearchPage(ids, total);
        } catch (IOException ex) {
            throw new IllegalStateException("解析 Kestra Flow 列表失败", ex);
        }
    }

    record FlowIdSearchPage(List<String> ids, long total) {
    }

    String readFlowSource(byte[] payload) {
        try {
            return readText(objectMapper.readTree(payload).path("source"));
        } catch (IOException ex) {
            throw new IllegalStateException("解析 Kestra Flow 源码失败", ex);
        }
    }

    Map<String, String> readExecutionOutputs(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return Map.of();
        }
        try {
            return readStringMap(objectMapper.readTree(payload));
        } catch (IOException ex) {
            throw new IllegalStateException("解析 Kestra 执行输出失败", ex);
        }
    }

    record PluginTaskTypesPage(Set<String> taskTypes, int pluginCount, long total, boolean paginated) {
    }

    Set<String> readTaskTypes(byte[] payload) {
        return readTaskTypesPage(payload).taskTypes();
    }

    PluginTaskTypesPage readTaskTypesPage(byte[] payload) {
        try {
            JsonNode root = objectMapper.readTree(payload);
            boolean paginated = !root.isArray() && root.path("results").isArray();
            JsonNode plugins = root.isArray() ? root : root.path("results");
            Set<String> taskTypes = new LinkedHashSet<>();
            int pluginCount = 0;
            if (plugins.isArray()) {
                pluginCount = plugins.size();
                for (JsonNode plugin : plugins) {
                    JsonNode tasks = plugin.path("tasks");
                    if (tasks.isArray()) {
                        for (JsonNode task : tasks) {
                            String cls = readText(task.path("cls"));
                            if (cls != null && !cls.isBlank()) {
                                taskTypes.add(cls);
                            }
                        }
                    }
                    JsonNode aliases = plugin.path("aliases");
                    if (aliases.isArray()) {
                        for (JsonNode alias : aliases) {
                            String value = readText(alias);
                            if (value != null && !value.isBlank()) {
                                taskTypes.add(value);
                            }
                        }
                    }
                    JsonNode taskRunners = plugin.path("taskRunners");
                    if (taskRunners.isArray()) {
                        for (JsonNode taskRunner : taskRunners) {
                            String cls = readText(taskRunner.path("cls"));
                            if (cls != null && !cls.isBlank()) {
                                taskTypes.add(cls);
                            }
                        }
                    }
                    if (isDockerPlugin(plugin)) {
                        taskTypes.add(DOCKER_TASK_RUNNER_TYPE);
                    }
                }
            }
            long total = paginated ? root.path("total").asLong(pluginCount) : pluginCount;
            return new PluginTaskTypesPage(Set.copyOf(taskTypes), pluginCount, total, paginated);
        } catch (IOException ex) {
            throw new IllegalStateException("解析 Kestra 插件列表失败", ex);
        }
    }

    private boolean isDockerPlugin(JsonNode plugin) {
        return "plugin-docker".equals(readText(plugin.path("name")))
                || "io.kestra.plugin.docker".equals(readText(plugin.path("group")))
                || "io.kestra.plugin.docker".equals(readText(plugin.path("manifest").path("X-Kestra-Group")));
    }

    private JsonNode firstHistoryDate(JsonNode state) {
        JsonNode histories = state.path("histories");
        if (histories.isArray() && !histories.isEmpty()) {
            return histories.get(0).path("date");
        }
        return objectMapper.nullNode();
    }

    private String readText(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() ? null : node.asText();
    }

    private Integer readInteger(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isIntegralNumber() && node.canConvertToInt()) {
            return node.intValue();
        }
        if (node.isTextual()) {
            String text = node.asText();
            if (text != null && !text.isBlank()) {
                try {
                    return Integer.parseInt(text.trim());
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private Map<String, String> readStringMap(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return Map.of();
        }
        Map<String, String> values = new LinkedHashMap<>();
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> {
                JsonNode value = entry.getValue();
                values.put(entry.getKey(), value.isValueNode() ? readText(value) : value.toString());
            });
        }
        return values;
    }

    private Map<String, String> readLabels(JsonNode labelsNode) {
        if (labelsNode == null) {
            return Map.of();
        }
        Map<String, String> labels = new LinkedHashMap<>();
        if (labelsNode.isArray()) {
            for (JsonNode element : labelsNode) {
                if (element.has("key") && element.has("value")) {
                    labels.put(element.get("key").asText(), readText(element.get("value")));
                }
            }
        } else if (labelsNode.isObject()) {
            labelsNode.fields().forEachRemaining(entry -> labels.put(entry.getKey(), readText(entry.getValue())));
        }
        return labels;
    }

    private Instant readInstant(JsonNode... candidates) {
        for (JsonNode candidate : candidates) {
            String value = readText(candidate);
            if (value != null && !value.isBlank()) {
                return Instant.parse(value);
            }
        }
        return null;
    }
}
