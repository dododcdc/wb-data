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
    static final String PATH_SHAPE_MESSAGE = "任务路径不合法";
    static final String ID_IMMUTABLE_MESSAGE = "已有任务不支持直接修改内部标识，请使用任务重命名功能";
    static final String MISSING_UPDATE_TARGET_MESSAGE = "目标任务文件不存在或已被移动，请刷新任务列表后重试";

    private static final String FLOW_YAML_SUFFIX = "/flow.yaml";
    private static final Pattern TASK_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]*$");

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
     * 新建/目标/内容保存任务的原始 path 预检：绝不使用 Path 规范化，直接 substring 取紧贴 flow.yaml 的原始目录段。
     * 先对 rawLeaf 执行三句分判（长度 100 → 连续点 → 字符正则，101 个空格也走长度句），再校验父段与路径形态。
     */
    static void assertRawTaskPathLeaf(String rawPath) {
        RawTaskPathParts parts = parseRawParts(rawPath, NAME_RULE_MESSAGE);
        assertTaskNameValid(parts.rawLeaf());
        assertRawParentSegmentsValid(parts);
    }

    /**
     * move 源路径安全段预检：允许历史中文叶子目录改名自救，但拒绝空/`.`/`..`/反斜杠/NUL 与路径穿越段。
     */
    static void assertMoveSourcePathRaw(String rawPath) {
        RawTaskPathParts parts = parseRawParts(rawPath, PATH_SHAPE_MESSAGE);
        String rawLeaf = parts.rawLeaf();
        // 源路径仅拒绝整段不安全段（空段、.、..）；含 a..b 子串的历史目录允许改名自救
        if (rawLeaf.isEmpty() || ".".equals(rawLeaf) || "..".equals(rawLeaf)) {
            throw new IllegalArgumentException(PATH_SHAPE_MESSAGE);
        }
        assertRawParentSegmentsValid(parts);
    }

    private record RawTaskPathParts(String dirPart, String parentPart, String rawLeaf) {
    }

    private static RawTaskPathParts parseRawParts(String rawPath, String blankMessage) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException(blankMessage);
        }
        if (rawPath.indexOf('\\') >= 0 || rawPath.indexOf('\0') >= 0
                || rawPath.indexOf('\r') >= 0 || rawPath.indexOf('\n') >= 0
                || !rawPath.endsWith(FLOW_YAML_SUFFIX)) {
            throw new IllegalArgumentException(PATH_SHAPE_MESSAGE);
        }
        String dirPart = rawPath.substring(0, rawPath.length() - FLOW_YAML_SUFFIX.length());
        int slashIdx = dirPart.lastIndexOf('/');
        String rawLeaf = slashIdx >= 0 ? dirPart.substring(slashIdx + 1) : dirPart;
        String parentPart = slashIdx >= 0 ? dirPart.substring(0, slashIdx) : "";
        return new RawTaskPathParts(dirPart, parentPart, rawLeaf);
    }

    private static void assertRawParentSegmentsValid(RawTaskPathParts parts) {
        String parentPart = parts.parentPart();
        if (parentPart.isEmpty()
                || !(parentPart.equals("_flows") || parentPart.startsWith("_flows/"))) {
            throw new IllegalArgumentException(PATH_SHAPE_MESSAGE);
        }
        for (String segment : parentPart.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException(PATH_SHAPE_MESSAGE);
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
     * 提取键行未加引号行内注释及其前导空格/制表符间隔（如 {@code "  # note"}），无注释时返回空串。
     */
    private static String extractInlineCommentWithGap(String line) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        inSingle = false;
                    }
                }
                continue;
            }
            if (inDouble) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
            } else if (c == '"') {
                inDouble = true;
            } else if (c == '#' && (i == 0 || line.charAt(i - 1) == ' ' || line.charAt(i - 1) == '\t')) {
                int gapStart = i;
                while (gapStart > 0 && (line.charAt(gapStart - 1) == ' ' || line.charAt(gapStart - 1) == '\t')) {
                    gapStart--;
                }
                return line.substring(gapStart);
            }
        }
        return "";
    }

    static String rewriteTopLevelFlowId(String yamlContent, String newFlowId) {
        Node root = new Yaml().compose(new StringReader(yamlContent));
        if (!(root instanceof MappingNode mapping)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务文档格式不合法，无法重命名");
        }
        for (NodeTuple tuple : mapping.getValue()) {
            if (tuple.getKeyNode() instanceof ScalarNode key && "id".equals(key.getValue())) {
                int totalCp = yamlContent.codePointCount(0, yamlContent.length());
                int keyCp = tuple.getKeyNode().getStartMark().getIndex();
                int endCp = tuple.getValueNode().getEndMark().getIndex();
                if (keyCp < 0 || keyCp > totalCp || endCp < keyCp || endCp > totalCp) {
                    throw new IllegalStateException("无法定位顶层 id 节点位置，拒绝重命名");
                }
                int keyStartChar = yamlContent.offsetByCodePoints(0, keyCp);
                int endChar = yamlContent.offsetByCodePoints(0, endCp);
                int lineStart = keyStartChar <= 0 ? 0 : yamlContent.lastIndexOf('\n', keyStartChar - 1) + 1;
                int firstNl = yamlContent.indexOf('\n', lineStart);
                String lineSep = firstNl > 0 && yamlContent.charAt(firstNl - 1) == '\r' ? "\r\n" : "\n";
                int headerLineEnd = firstNl < 0 ? yamlContent.length()
                        : (firstNl > lineStart && yamlContent.charAt(firstNl - 1) == '\r' ? firstNl - 1 : firstNl);
                String suffixComment = extractInlineCommentWithGap(yamlContent.substring(lineStart, headerLineEnd));

                int regionEnd;
                if (endChar <= lineStart || endChar > yamlContent.length()) {
                    int nl = yamlContent.indexOf('\n', lineStart);
                    regionEnd = nl < 0 ? yamlContent.length() : nl + 1;
                } else if (yamlContent.charAt(endChar - 1) == '\n') {
                    // 块标量 endMark 已停在下一行行首：前一行的换行即块与下一行的分隔，完整保留
                    regionEnd = endChar;
                } else {
                    int nl = yamlContent.indexOf('\n', endChar);
                    regionEnd = nl < 0 ? yamlContent.length() : nl + 1;
                }
                return yamlContent.substring(0, lineStart)
                        + "id: '" + newFlowId + "'" + suffixComment + lineSep
                        + yamlContent.substring(regionEnd);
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
                + "id: '" + newFlowId + "'" + separator
                + yamlContent.substring(insertAt);
    }
}
