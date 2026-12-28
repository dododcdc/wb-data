package com.wbdata.offline.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.wbdata.offline.yaml.FlowYamlMapper;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.DumperOptions.ScalarStyle;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.emitter.Emitter;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.events.DocumentEndEvent;
import org.yaml.snakeyaml.events.DocumentStartEvent;
import org.yaml.snakeyaml.events.ImplicitTuple;
import org.yaml.snakeyaml.events.ScalarEvent;
import org.yaml.snakeyaml.events.StreamEndEvent;
import org.yaml.snakeyaml.events.StreamStartEvent;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 任务移动/重命名时的自相对路径最小替换：按 SnakeYAML 解码值识别（兼容转义引号、unicode 转义、多行命令），
 * 再按原标量样式安全编码回写原 span；块标量只替换内容行不动块头与换行；描述只改机器元数据路径键值。
 */
final class OfflineFlowSelfPathRewriter {

    private OfflineFlowSelfPathRewriter() {
    }

    static String rewrite(String yaml, Map<String, String> pathPairs) {
        List<Map.Entry<String, String>> sortedPairs = pathPairs.entrySet().stream()
                .filter(e -> e.getKey() != null && !e.getKey().isEmpty() && e.getValue() != null
                        && !e.getKey().equals(e.getValue()))
                .sorted(Map.Entry.<String, String>comparingByKey(Comparator.comparingInt(String::length)).reversed())
                .toList();
        if (sortedPairs.isEmpty()) {
            return yaml;
        }
        Map<String, String> orderedMap = new LinkedHashMap<>();
        for (var e : sortedPairs) {
            orderedMap.put(e.getKey(), e.getValue());
        }
        String alternation = orderedMap.keySet().stream()
                .map(k -> "(?:" + Pattern.quote(k) + ")")
                .collect(Collectors.joining("|"));
        Pattern tokenPattern = Pattern.compile(
                "(?<![A-Za-z0-9_.\\\\/-])(" + alternation + ")(?![A-Za-z0-9_.\\\\-])");
        Pattern metaPathPattern = Pattern.compile(
                "((?:transferConfigPath)=)" + tokenPattern.pattern());

        Node root = new Yaml().compose(new StringReader(yaml));
        if (root == null) {
            return yaml;
        }
        List<Edit> edits = new ArrayList<>();
        collectEdits(root, null, yaml, orderedMap, tokenPattern, metaPathPattern, edits);
        if (edits.isEmpty()) {
            return yaml;
        }
        edits.sort(Comparator.comparingInt(e -> e.start));
        StringBuilder out = new StringBuilder(yaml.length());
        int cursor = 0;
        for (Edit edit : edits) {
            if (edit.start < cursor) {
                continue;
            }
            out.append(yaml, cursor, edit.start).append(edit.text);
            cursor = edit.end;
        }
        out.append(yaml, cursor, yaml.length());
        return out.toString();
    }

    private record Edit(int start, int end, String text) {
    }

    private static void collectEdits(Node node, String fieldName, String yaml,
                                     Map<String, String> orderedMap,
                                     Pattern tokenPattern, Pattern metaPathPattern,
                                     List<Edit> edits) {
        if (node instanceof MappingNode mapping) {
            for (NodeTuple tuple : mapping.getValue()) {
                String childField = tuple.getKeyNode() instanceof ScalarNode kn ? kn.getValue() : null;
                collectEdits(tuple.getValueNode(), childField, yaml, orderedMap, tokenPattern, metaPathPattern, edits);
            }
            return;
        }
        if (node instanceof SequenceNode sequence) {
            for (Node child : sequence.getValue()) {
                collectEdits(child, fieldName, yaml, orderedMap, tokenPattern, metaPathPattern, edits);
            }
            return;
        }
        if (!(node instanceof ScalarNode scalar)) {
            return;
        }
        if ("id".equals(fieldName)) {
            return;
        }
        boolean isDescription = "description".equalsIgnoreCase(fieldName);
        int totalCp = yaml.codePointCount(0, yaml.length());
        int startCp = scalar.getStartMark().getIndex();
        int endCp = scalar.getEndMark().getIndex();
        if (startCp < 0 || endCp < startCp || endCp > totalCp) {
            throw new IllegalStateException("标量节点位置越界，拒绝自路径替换");
        }
        int start = yaml.offsetByCodePoints(0, startCp);
        int end = yaml.offsetByCodePoints(0, endCp);

        ScalarStyle style = scalar.getScalarStyle();
        if (style == ScalarStyle.LITERAL || style == ScalarStyle.FOLDED) {
            // 块标量只替换内容行切片：不动块头、缩进、空行与块后换行
            int headerNl = yaml.indexOf('\n', start);
            if (headerNl < 0) {
                return;
            }
            int contentStart = headerNl + 1;
            int contentEnd;
            if (end >= yaml.length()) {
                contentEnd = yaml.length();
            } else if (end > 0 && yaml.charAt(end - 1) == '\n') {
                contentEnd = end;
            } else {
                int contentNl = yaml.indexOf('\n', end);
                contentEnd = contentNl < 0 ? yaml.length() : contentNl;
            }
            if (contentStart >= contentEnd) {
                return;
            }
            String slice = yaml.substring(contentStart, contentEnd);
            String newSlice = applyReplacement(slice, isDescription, orderedMap, tokenPattern, metaPathPattern);
            if (!newSlice.equals(slice)) {
                edits.add(new Edit(contentStart, contentEnd, newSlice));
            }
            return;
        }

        String oldDecoded = scalar.getValue();
        String newDecoded = applyReplacement(oldDecoded, isDescription, orderedMap, tokenPattern, metaPathPattern);
        if (newDecoded.equals(oldDecoded)) {
            return;
        }
        String encoded = encodeScalarToken(newDecoded, style);
        JsonNode roundTrip = FlowYamlMapper.parseTree("id: " + encoded + "\n").get("id");
        if (!encoded.isEmpty() && !encoded.contains("\n") && !encoded.contains("\r")
                && roundTrip != null && roundTrip.isTextual() && roundTrip.asText().equals(newDecoded)) {
            edits.add(new Edit(start, end, encoded));
        } else {
            throw new IllegalStateException("自路径标量编码回写校验未通过，执行移动回滚");
        }
    }

    private static String applyReplacement(String text, boolean isDescription,
                                           Map<String, String> orderedMap,
                                           Pattern tokenPattern, Pattern metaPathPattern) {
        if (isDescription) {
            return metaPathPattern.matcher(text).replaceAll(mr -> Matcher.quoteReplacement(
                    mr.group(1) + orderedMap.get(mr.group(2))));
        }
        return tokenPattern.matcher(text).replaceAll(mr -> Matcher.quoteReplacement(
                orderedMap.get(mr.group(1))));
    }

    private static String encodeScalarToken(String value, ScalarStyle preferredStyle) {
        ScalarStyle style = value.contains("\n") || value.contains("\r") ? ScalarStyle.DOUBLE_QUOTED : preferredStyle;
        if (style == ScalarStyle.LITERAL || style == ScalarStyle.FOLDED) {
            style = ScalarStyle.DOUBLE_QUOTED;
        }
        DumperOptions options = new DumperOptions();
        options.setWidth(Integer.MAX_VALUE);
        options.setSplitLines(false);
        options.setLineBreak(DumperOptions.LineBreak.UNIX);
        Mark mark = new Mark("", 0, 0, 0, new char[0], 0);
        StringWriter writer = new StringWriter();
        Emitter emitter = new Emitter(writer, options);
        try {
            emitter.emit(new StreamStartEvent(mark, mark));
            emitter.emit(new DocumentStartEvent(mark, mark, false, null, null));
            emitter.emit(new ScalarEvent(null, Tag.STR.getValue(), new ImplicitTuple(true, true),
                    value, mark, mark, style));
            emitter.emit(new DocumentEndEvent(mark, mark, false));
            emitter.emit(new StreamEndEvent(mark, mark));
        } catch (IOException ex) {
            throw new IllegalStateException("自路径标量编码失败", ex);
        }
        String out = writer.toString();
        if (out.endsWith("\r\n")) {
            return out.substring(0, out.length() - 2);
        }
        if (out.endsWith("\n")) {
            return out.substring(0, out.length() - 1);
        }
        return out;
    }
}
