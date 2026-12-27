package com.wbdata.offline.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.wbdata.offline.yaml.FlowYamlMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;

import java.io.StringReader;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * 任务名称与内部调度标识（flow id）统一命名规则（方案甲）：
 * 与调度引擎 {@code ^[a-zA-Z0-9][a-zA-Z0-9._-]*$} 一致，长度上限 100 字符；不 trim，直接判原始值。
 */
final class OfflineFlowNameRules {

    static final int MAX_TASK_NAME_LENGTH = 100;
    static final String TOO_LONG_MESSAGE = "任务名称长度不能超过 100 个字符";
    static final String CONSECUTIVE_DOTS_MESSAGE = "任务名称不能包含连续的点（..）";
    static final String NAME_RULE_MESSAGE = "任务名称需以字母或数字开头，仅包含字母、数字、点、下划线和短横线";
    static final String LEGACY_INVALID_ID_MESSAGE =
            "当前任务名称包含调度引擎不支持的字符，请将任务重命名为以字母或数字开头的英文标识后再执行";

    private static final Pattern TASK_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]*$");
    private static final Pattern YAML_NON_STRING_LIKE_PATTERN = Pattern.compile(
            "(?i)([-+]?[0-9].*|true|false|yes|no|on|off|null|~)");

    private OfflineFlowNameRules() {
    }

    static boolean isValidTaskName(String name) {
        return name != null
                && !name.isEmpty()
                && name.length() <= MAX_TASK_NAME_LENGTH
                && !name.contains("..")
                && TASK_NAME_PATTERN.matcher(name).matches();
    }

    static String taskNameErrorMessage(String name) {
        if (name != null && name.length() > MAX_TASK_NAME_LENGTH) {
            return TOO_LONG_MESSAGE;
        }
        if (name != null && name.contains("..")) {
            return CONSECUTIVE_DOTS_MESSAGE;
        }
        return isValidTaskName(name) ? null : NAME_RULE_MESSAGE;
    }

    static String leafDirectoryName(Path flowFile) {
        Path parent = flowFile == null ? null : flowFile.getParent();
        return parent == null || parent.getFileName() == null ? null : parent.getFileName().toString();
    }

    static void assertValidNewTaskLeaf(Path flowFile) {
        assertTaskNameValid(leafDirectoryName(flowFile));
    }

    static void assertMoveNewPathLeaf(String newPath) {
        if (newPath == null || newPath.isBlank()) {
            throw new IllegalArgumentException(NAME_RULE_MESSAGE);
        }
        String slashPath = newPath.replace('\\', '/');
        if (slashPath.endsWith("/flow.yaml")) {
            String dirPart = slashPath.substring(0, slashPath.length() - "/flow.yaml".length());
            String leaf = dirPart.substring(dirPart.lastIndexOf('/') + 1);
            if (leaf.isBlank()) {
                throw new IllegalArgumentException(NAME_RULE_MESSAGE);
            }
        }
    }

    static void assertValidMoveTargetLeaf(Path newFlowDir) {
        Path leaf = newFlowDir == null ? null : newFlowDir.getFileName();
        assertTaskNameValid(leaf == null ? null : leaf.toString());
    }

    static void assertValidExecutionFlowId(String flowId) {
        if (!isValidTaskName(flowId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, LEGACY_INVALID_ID_MESSAGE);
        }
    }

    static void assertSavableFlowDocument(Path flowFile, String yamlContent, boolean isNewFile) {
        assertTaskNameValid(leafDirectoryName(flowFile));
        String flowId = readTopLevelId(yamlContent);
        if (!isValidTaskName(flowId)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, isNewFile ? NAME_RULE_MESSAGE : LEGACY_INVALID_ID_MESSAGE);
        }
    }

    private static void assertTaskNameValid(String name) {
        String error = taskNameErrorMessage(name);
        if (error != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error);
        }
    }

    private static String readTopLevelId(String yamlContent) {
        JsonNode root = FlowYamlMapper.parseTree(yamlContent);
        JsonNode idNode = root.get("id");
        return idNode != null && idNode.isValueNode() && !idNode.isNull() ? idNode.asText() : null;
    }

    /**
     * 仅最小替换 YAML 顶层 {@code id} 标量值，保留注释、键顺序、引号风格与其余文本逐字不变。
     */
    static String rewriteTopLevelFlowId(String yamlContent, String newFlowId) {
        Node root = new Yaml().compose(new StringReader(yamlContent));
        if (!(root instanceof MappingNode mapping)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务文档格式不合法，无法重命名");
        }
        for (NodeTuple tuple : mapping.getValue()) {
            if (tuple.getKeyNode() instanceof ScalarNode key && "id".equals(key.getValue())) {
                Node valueNode = tuple.getValueNode();
                int startCp = valueNode.getStartMark().getIndex();
                int endCp = valueNode.getEndMark().getIndex();
                // SnakeYAML Mark.index 统计 Unicode code point 数，需换算为 Java UTF-16 下标（兼容 emoji/BMP 外字符）
                if (startCp < 0 || endCp < startCp
                        || endCp > yamlContent.codePointCount(0, yamlContent.length())) {
                    break;
                }
                int start = yamlContent.offsetByCodePoints(0, startCp);
                int end = yamlContent.offsetByCodePoints(0, endCp);
                String originalToken = yamlContent.substring(start, end);
                String rendered = formatScalar(newFlowId, originalToken);
                if (start == end) {
                    boolean needSpace = start == 0 || !Character.isWhitespace(yamlContent.charAt(start - 1));
                    return yamlContent.substring(0, start)
                            + (needSpace ? " " : "") + rendered
                            + yamlContent.substring(end);
                }
                return yamlContent.substring(0, start) + rendered + yamlContent.substring(end);
            }
        }
        String separator = yamlContent.contains("\r\n") ? "\r\n" : "\n";
        int insertAt = 0;
        if (yamlContent.startsWith("---\r\n")) {
            insertAt = 5;
        } else if (yamlContent.startsWith("---\n")) {
            insertAt = 4;
        }
        return yamlContent.substring(0, insertAt)
                + "id: " + formatScalar(newFlowId, null) + separator
                + yamlContent.substring(insertAt);
    }

    private static String formatScalar(String newFlowId, String originalToken) {
        if (originalToken != null && originalToken.startsWith("\"")) {
            return "\"" + newFlowId + "\"";
        }
        if (originalToken != null && originalToken.startsWith("'")) {
            return "'" + newFlowId + "'";
        }
        if (YAML_NON_STRING_LIKE_PATTERN.matcher(newFlowId).matches()) {
            return "'" + newFlowId + "'";
        }
        return newFlowId;
    }
}
