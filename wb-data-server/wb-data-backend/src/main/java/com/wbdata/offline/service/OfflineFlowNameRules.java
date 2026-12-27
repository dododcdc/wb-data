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
 * 正则与调度引擎一致（{@code ^[a-zA-Z0-9][a-zA-Z0-9._-]*$}），长度上限 100 字符；不 trim，直接判原始值。
 * 同时禁连续点 {@code ..}（既有版本历史/单任务推送对路径子串 {@code ..} 判非法，见 OfflineFlowVersionService / GitCommandService，
 * 在命名层拒绝可避免产出后续功能不可用的任务而不改动包 A 文件）。判定顺序：先长度、再连续点、最后字符正则。
 */
final class OfflineFlowNameRules {

    static final int MAX_TASK_NAME_LENGTH = 100;
    static final String TOO_LONG_MESSAGE = "任务名称长度不能超过 100 个字符";
    static final String CONSECUTIVE_DOTS_MESSAGE = "任务名称不能包含连续的点（..）";
    static final String NAME_RULE_MESSAGE =
            "任务名称需以字母或数字开头，仅包含字母、数字、点、下划线和短横线";
    static final String LEGACY_INVALID_ID_MESSAGE =
            "当前任务名称包含调度引擎不支持的字符，请将任务重命名为以字母或数字开头的英文标识后再执行";
    static final String ID_MISMATCH_MESSAGE = "任务标识需与任务名称一致";
    static final String DUPLICATE_TASK_MESSAGE = "同名任务已存在，请更换任务名称";

    private static final Pattern TASK_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]*$");
    private static final Pattern YAML_NON_STRING_LIKE_PATTERN = Pattern.compile(
            "(?i)([-+]?[0-9].*|true|false|yes|no|on|off|null|~)");

    private OfflineFlowNameRules() {
    }

    static boolean isValidTaskName(String name) {
        return taskNameErrorMessage(name) == null;
    }

    static String taskNameErrorMessage(String name) {
        if (name != null && name.length() > MAX_TASK_NAME_LENGTH) {
            return TOO_LONG_MESSAGE;
        }
        if (name != null && name.contains("..")) {
            return CONSECUTIVE_DOTS_MESSAGE;
        }
        if (name == null || !TASK_NAME_PATTERN.matcher(name).matches()) {
            return NAME_RULE_MESSAGE;
        }
        return null;
    }

    /**
     * 在任何 Path 规范化（折叠 //、. 段）之前拦截空/空白叶子段，避免把父目录误认成任务叶子。
     * 返回 HTTP 400（IllegalArgumentException 或 ResponseStatusException 经 GlobalExceptionHandler 均为 400），message 为字符规则中文句。
     */
    static void assertRawTaskPathLeaf(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException(NAME_RULE_MESSAGE);
        }
        String suffix = "/flow.yaml";
        if (rawPath.endsWith(suffix)) {
            String dirPart = rawPath.substring(0, rawPath.length() - suffix.length());
            String rawLeaf = dirPart.substring(dirPart.lastIndexOf('/') + 1);
            if (rawLeaf.isBlank() || (rawPath.startsWith("_flows/") && dirPart.equals("_flows"))) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, NAME_RULE_MESSAGE);
            }
        }
    }

    static String leafDirectoryName(Path flowFile) {
        Path parent = flowFile == null ? null : flowFile.getParent();
        return parent == null || parent.getFileName() == null ? null : parent.getFileName().toString();
    }

    static void assertValidNewTaskLeaf(Path flowFile) {
        assertTaskNameValid(leafDirectoryName(flowFile));
    }

    static void assertMoveNewPathLeaf(String newPath) {
        assertRawTaskPathLeaf(newPath);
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
        String flowId = readTopLevelFlowId(yamlContent);
        if (!isValidTaskName(flowId)) {
            String message = isNewFile ? taskNameErrorMessage(flowId) : LEGACY_INVALID_ID_MESSAGE;
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
        }
    }

    private static void assertTaskNameValid(String name) {
        String error = taskNameErrorMessage(name);
        if (error != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error);
        }
    }

    static String readTopLevelFlowId(String yamlContent) {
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
