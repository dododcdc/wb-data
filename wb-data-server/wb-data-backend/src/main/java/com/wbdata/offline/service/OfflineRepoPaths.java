package com.wbdata.offline.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wbdata.offline.yaml.FlowYamlMapper;
import com.wbdata.offline.yaml.KestraFlowModel;

import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.server.ResponseStatusException;
import org.yaml.snakeyaml.DumperOptions.ScalarStyle;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class OfflineRepoPaths {

    private static final ObjectMapper TRANSFER_JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String TARGET_CONFLICT_MESSAGE = "目标位置已存在同名任务或目录，请更换名称";
    private static final String MIRROR_CONFLICT_MESSAGE = "目标任务标识与其他任务冲突，请更换任务名称";
    private static final Set<String> SELF_PATH_REFERENCE_FIELDS =
            Set.of("include", "scriptPath", "script", "transferConfigPath", "commands");

    private OfflineRepoPaths() {
    }

    static void validateScriptPath(String scriptPath) {
        if (scriptPath == null || scriptPath.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "脚本文件路径不能为空");
        }
        if (containsUnsafePathChars(scriptPath)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "脚本文件路径包含非法字符");
        }
        Path relativePath = Path.of(scriptPath);
        if (relativePath.isAbsolute()
                || relativePath.getNameCount() < 2
                || !"scripts".equals(relativePath.getName(0).toString())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "脚本文件路径必须位于 scripts/ 目录下");
        }
        try {
            assertValidSegments(relativePath);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "脚本文件路径不合法", ex);
        }
    }

    static Path resolveScriptFile(Path repoPath, String scriptPath) {
        validateScriptPath(scriptPath);
        Path scriptsRoot = repoPath.resolve("scripts").normalize();
        Path resolved = repoPath.resolve(Path.of(scriptPath)).normalize();
        if (!resolved.startsWith(scriptsRoot) || resolved.equals(scriptsRoot)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "脚本文件路径不合法");
        }
        try {
            assertNoSymlinks(repoPath, resolved);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
        return resolved;
    }

    static void validateNamespaceFilePath(String filePath) {
        if (filePath == null || filePath.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "脚本文件路径不能为空");
        }
        if (containsUnsafePathChars(filePath)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "脚本文件路径包含非法字符");
        }
        Path relativePath = Path.of(filePath);
        if (relativePath.isAbsolute() || relativePath.getNameCount() < 2) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "脚本文件路径不合法");
        }
        String rootDir = relativePath.getName(0).toString();
        if (!"scripts".equals(rootDir) && !"transfers".equals(rootDir)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "脚本文件路径必须位于 scripts/ 或 transfers/ 目录下");
        }
        try {
            assertValidSegments(relativePath);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "脚本文件路径不合法", ex);
        }
    }

    static Path resolveNamespaceFile(Path repoPath, String filePath) {
        validateNamespaceFilePath(filePath);
        Path resolved = repoPath.resolve(Path.of(filePath)).normalize();
        if (!resolved.startsWith(repoPath)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "脚本文件路径不合法");
        }
        try {
            assertNoSymlinks(repoPath, resolved);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
        return resolved;
    }

    private static boolean containsUnsafePathChars(String path) {
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '\\' || c == '\0' || c == '\r' || c == '\n'
                    || c == '\'' || c == '"' || c == '{' || c == '}') {
                return true;
            }
        }
        return false;
    }

    static void assertValidSegments(Path relativePath) {
        for (Path segment : relativePath) {
            String name = segment.toString();
            if (name.isBlank() || ".".equals(name) || "..".equals(name)
                    || name.contains("/") || name.contains("\\")) {
                throw new IllegalArgumentException("路径包含非法目录名: " + name);
            }
        }
    }

    static Path resolveFlowDirectory(Path repoPath, String path) {
        Path flowFile = resolveRelativePath(repoPath, path);
        if (!"flow.yaml".equals(flowFile.getFileName().toString())) {
            throw new IllegalArgumentException("任务路径不合法");
        }
        return resolveDirectory(repoPath, relative(repoPath, flowFile.getParent()));
    }

    static Path resolveDirectory(Path repoPath, String path) {
        Path directory = resolveRelativePath(repoPath, path);
        Path flowsRoot = repoPath.resolve("_flows");
        if (directory.equals(flowsRoot) || !directory.startsWith(flowsRoot)) {
            throw new IllegalArgumentException("只能移动 _flows 目录下的任务或文件夹");
        }
        OfflineRecentFlowService.assertNotReservedRootPath(repoPath, directory);
        return directory;
    }

    private static Path resolveRelativePath(Path repoPath, String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("路径不能为空");
        }
        Path relativePath = Path.of(path);
        // Validate before normalization so an embedded '..' cannot disappear.
        if (relativePath.isAbsolute()) {
            throw new IllegalArgumentException("路径不能为绝对路径");
        }
        assertValidSegments(relativePath);
        Path resolved = repoPath.resolve(relativePath).normalize();
        assertNoSymlinks(repoPath, resolved);
        return resolved;
    }

    static void assertNoSymlinks(Path repoPath, Path path) {
        if (!path.startsWith(repoPath)) {
            throw new IllegalArgumentException("非法路径");
        }
        Path current = repoPath;
        assertPathComponent(current, current.equals(path));
        for (Path segment : repoPath.relativize(path)) {
            current = current.resolve(segment);
            assertPathComponent(current, current.equals(path));
        }
    }

    private static void assertPathComponent(Path path, boolean leaf) {
        if (Files.isSymbolicLink(path)) {
            throw new IllegalArgumentException("路径不能包含符号链接: " + path);
        }
        if (!leaf && Files.exists(path, NOFOLLOW_LINKS) && !Files.isDirectory(path, NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("父路径不是目录: " + path);
        }
    }

    private static List<Path> inspectTree(Path root) throws IOException {
        try (var stream = Files.walk(root)) {
            List<Path> paths = stream.sorted().toList();
            for (Path path : paths) {
                if (Files.isSymbolicLink(path)) {
                    throw new IllegalArgumentException("目录不能包含符号链接: " + path);
                }
            }
            return paths;
        }
    }

    private static void assertNoFlowParent(Path flowsRoot, Path directory) {
        for (Path parent = directory.getParent(); parent.startsWith(flowsRoot); parent = parent.getParent()) {
            if (Files.exists(parent.resolve("flow.yaml"), NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("父目录不能是任务目录");
            }
        }
    }

    static void moveDirectory(Path repoPath, Path source, Path target, boolean flow,
                              OfflineKestraFlowFileService mirrors) throws IOException {
        moveDirectory(repoPath, source, target, flow, mirrors, null);
    }

    static void moveDirectory(Path repoPath, Path source, Path target, boolean flow,
                              OfflineKestraFlowFileService mirrors,
                              @Nullable Set<Path> conflictingMirrors) throws IOException {
        if (!Files.isDirectory(source, NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("源目录不存在或不是目录");
        }
        if (flow ? !Files.isRegularFile(source.resolve("flow.yaml"), NOFOLLOW_LINKS)
                : Files.exists(source.resolve("flow.yaml"), NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(flow ? "源任务文件不存在或类型不合法" : "文件夹接口不能移动任务");
        }
        Path flowsRoot = repoPath.resolve("_flows");
        assertNoFlowParent(flowsRoot, source);
        assertNoFlowParent(flowsRoot, target);
        List<Path> sourceFiles = inspectTree(source);
        String oldSubPath = relative(flowsRoot, source);
        String newSubPath = relative(flowsRoot, target);
        Path oldScripts = repoPath.resolve("scripts").resolve(oldSubPath);
        Path newScripts = repoPath.resolve("scripts").resolve(newSubPath);
        assertNoSymlinks(repoPath, oldScripts);
        assertNoSymlinks(repoPath, newScripts);
        boolean hasScripts = Files.exists(oldScripts, NOFOLLOW_LINKS);
        if (hasScripts) {
            if (!Files.isDirectory(oldScripts, NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("源 scripts 路径不是目录");
            }
            inspectTree(oldScripts);
        }
        if (source.equals(target)) {
            return;
        }
        if (target.startsWith(source)) {
            throw new IllegalArgumentException("不能移动到自身子目录");
        }
        if (Files.exists(target, NOFOLLOW_LINKS) || Files.exists(newScripts, NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(TARGET_CONFLICT_MESSAGE);
        }

        Map<Path, FileSnapshot> contents = new LinkedHashMap<>();
        Map<Path, FileSnapshot> mirrorContents = new LinkedHashMap<>();
        Map<Path, TransferMove> transferMoves = new LinkedHashMap<>();
        Map<Path, Set<Path>> mirrorOwners = conflictingMirrors == null
                ? collectMirrorOwners(repoPath, flowsRoot, mirrors)
                : Map.of();
        // Snapshot every file before the first mutation, including mirrors that sync may overwrite.
        for (Path file : sourceFiles) {
            if (!"flow.yaml".equals(file.getFileName().toString())) {
                continue;
            }
            Path movedFile = target.resolve(source.relativize(file));
            Path oldMirror = mirrors.resolveFlowFile(repoPath, relative(repoPath, file));
            Path newMirror = mirrors.resolveFlowFile(repoPath, relative(repoPath, movedFile));
            assertNoSymlinks(repoPath, oldMirror);
            assertNoSymlinks(repoPath, newMirror);
            if (conflictingMirrors != null) {
                if (conflictingMirrors.contains(oldMirror) || conflictingMirrors.contains(newMirror)) {
                    throw new IllegalArgumentException(MIRROR_CONFLICT_MESSAGE);
                }
            } else {
                if (hasForeignMirrorOwner(mirrorOwners, oldMirror, file)
                        || hasForeignMirrorOwner(mirrorOwners, newMirror, file)) {
                    throw new IllegalArgumentException(MIRROR_CONFLICT_MESSAGE);
                }
            }
            if (!oldMirror.equals(newMirror) && Files.exists(newMirror, NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException(TARGET_CONFLICT_MESSAGE);
            }
            contents.put(file, FileSnapshot.read(file));
            mirrorContents.put(oldMirror, FileSnapshot.read(oldMirror));
            mirrorContents.put(newMirror, FileSnapshot.read(newMirror));
            transferMoves.put(file, prepareTransferMove(repoPath, file, movedFile));
        }

        Map<String, String> selfPathPairs = new LinkedHashMap<>();
        selfPathPairs.put("scripts/" + oldSubPath, "scripts/" + newSubPath);
        selfPathPairs.put("_flows/" + oldSubPath, "_flows/" + newSubPath);
        selfPathPairs.put("transfers/" + oldSubPath, "transfers/" + newSubPath);
        selfPathPairs.put(relative(repoPath, transferSourceDir(repoPath, source)), relative(repoPath, transferTargetDir(repoPath, target)));

        Map<Path, JsonNode> originalTrees = new LinkedHashMap<>();
        List<Undo> undo = new ArrayList<>();
        try {
            for (var entry : contents.entrySet()) {
                originalTrees.put(entry.getKey(), FlowYamlMapper.parseTree(
                        new String(entry.getValue().bytes(), StandardCharsets.UTF_8)));
            }
            createDirectories(target.getParent(), undo);
            Files.move(source, target);
            undo.add(() -> Files.move(target, source));
            if (hasScripts) {
                createDirectories(newScripts.getParent(), undo);
                Files.move(oldScripts, newScripts);
                undo.add(() -> Files.move(newScripts, oldScripts));
            }
            for (var entry : contents.entrySet()) {
                Path file = entry.getKey();
                Path movedFile = target.resolve(source.relativize(file));
                TransferMove transfer = transferMoves.get(file);
                if (transfer.exists() && !transfer.source().equals(transfer.target())) {
                    Files.move(transfer.source(), transfer.target());
                    undo.add(() -> Files.move(transfer.target(), transfer.source()));
                }
                for (TransferUpdate update : transfer.updates()) {
                    Path movedConfig = transfer.target().resolve(update.relativePath());
                    undo.add(() -> update.original().restore(movedConfig));
                    Files.write(movedConfig, update.bytes());
                }
                FileSnapshot original = entry.getValue();
                String content = new String(original.bytes(), StandardCharsets.UTF_8);
                String updated = rewriteSelfPathReferences(content, selfPathPairs);
                if (flow) {
                    updated = OfflineFlowNameRules.rewriteTopLevelFlowId(
                            updated, movedFile.getParent().getFileName().toString());
                }
                if (!content.equals(updated)) {
                    undo.add(() -> original.restore(movedFile));
                    Files.writeString(movedFile, updated, StandardCharsets.UTF_8);
                }
                Path oldMirror = mirrors.resolveFlowFile(repoPath, relative(repoPath, file));
                Path newMirror = mirrors.resolveFlowFile(repoPath, relative(repoPath, movedFile));
                createDirectories(newMirror.getParent(), undo);
                undo.add(() -> mirrorContents.get(newMirror).restore(newMirror));
                mirrors.syncFlowFile(repoPath, relative(repoPath, movedFile));
                if (!oldMirror.equals(newMirror)) {
                    undo.add(() -> mirrorContents.get(oldMirror).restore(oldMirror));
                    Files.deleteIfExists(oldMirror);
                }
            }
            for (var entry : originalTrees.entrySet()) {
                Path movedFile = target.resolve(source.relativize(entry.getKey()));
                Path newMirror = mirrors.resolveFlowFile(repoPath, relative(repoPath, movedFile));
                String expectedLeafId = flow ? movedFile.getParent().getFileName().toString() : null;
                verifyMovedYaml(movedFile, entry.getValue(), expectedLeafId);
                verifyMovedYaml(newMirror, entry.getValue(), expectedLeafId);
            }
        } catch (IOException | RuntimeException ex) {
            // Best-effort rollback: keep trying subsequent undo steps even if one fails.
            for (int i = undo.size() - 1; i >= 0; i--) {
                try {
                    undo.get(i).run();
                } catch (IOException | RuntimeException rollbackFailure) {
                    ex.addSuppressed(rollbackFailure);
                }
            }
            throw ex;
        }
    }

    private static Path transferSourceDir(Path repoPath, Path taskDir) {
        return repoPath.resolve("transfers").resolve(taskDir.getFileName().toString());
    }

    private static Path transferTargetDir(Path repoPath, Path taskDir) {
        return repoPath.resolve("transfers").resolve(taskDir.getFileName().toString());
    }

    private static void verifyMovedYaml(Path file, JsonNode originalTree, @Nullable String expectedLeafId)
            throws IOException {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            throw new IllegalStateException("移动后任务 YAML 文件不存在，执行回滚");
        }
        String yamlText = Files.readString(file, StandardCharsets.UTF_8);
        KestraFlowModel model;
        try {
            model = FlowYamlMapper.parse(yamlText);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("移动后任务 YAML 解析失败，执行回滚", ex);
        }
        JsonNode tree = FlowYamlMapper.parseTree(yamlText);
        JsonNode idNode = tree.get("id");
        if (expectedLeafId == null) {
            if (!Objects.equals(tree.get("id"), originalTree.get("id"))) {
                throw new IllegalStateException("移动文件夹后任务 id 发生变化，执行回滚");
            }
        } else if (idNode == null || !idNode.isTextual() || idNode.asText().isEmpty()) {
            throw new IllegalStateException("移动后任务顶层 id 不是非空字符串，执行回滚");
        }
        if (expectedLeafId != null
                && (!expectedLeafId.equals(idNode.asText()) || !expectedLeafId.equals(model.getId()))) {
            throw new IllegalStateException("移动后任务顶层 id 与新名称不一致，执行回滚");
        }
        if (!Objects.equals(tree.get("namespace"), originalTree.get("namespace"))) {
            throw new IllegalStateException("移动后任务 namespace 与原文件不一致，执行回滚");
        }
        var fieldNames = originalTree.fieldNames();
        while (fieldNames.hasNext()) {
            String key = fieldNames.next();
            if (!tree.has(key)) {
                throw new IllegalStateException("移动后任务缺少原顶层字段，执行回滚");
            }
        }
    }

    /**
     * 仅对 YAML AST 标量值节点内部（跳过 id、description 与全部注释）做带严格左右段边界的相对自路径替换：
     * 绝不改动注释、描述文本或 /opt/...、/home/... 等外部绝对路径。
     */
    private static String rewriteSelfPathReferences(String yaml, Map<String, String> pathPairs) {
        List<Map.Entry<Pattern, String>> rules = new ArrayList<>();
        for (var entry : pathPairs.entrySet()) {
            if (entry.getKey().equals(entry.getValue())) {
                continue;
            }
            Pattern pattern = Pattern.compile(
                    "(?<![A-Za-z0-9_.\\\\/-])" + Pattern.quote(entry.getKey()) + "(?![A-Za-z0-9_.\\\\-])");
            rules.add(Map.entry(pattern, java.util.regex.Matcher.quoteReplacement(entry.getValue())));
        }
        if (rules.isEmpty()) {
            return yaml;
        }
        Node root = new Yaml().compose(new StringReader(yaml));
        if (root == null) {
            return yaml;
        }
        List<int[]> spans = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        collectScalarPathEdits(root, null, yaml, rules, spans, texts);
        if (spans.isEmpty()) {
            return yaml;
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < spans.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.comparingInt(i -> spans.get(i)[0]));

        StringBuilder out = new StringBuilder(yaml.length());
        int cursor = 0;
        for (int idx : order) {
            int start = spans.get(idx)[0];
            int end = spans.get(idx)[1];
            if (start < cursor) {
                continue;
            }
            out.append(yaml, cursor, start).append(texts.get(idx));
            cursor = end;
        }
        out.append(yaml, cursor, yaml.length());
        return out.toString();
    }

    private static void collectScalarPathEdits(Node node, @Nullable String fieldName, String yaml,
                                               List<Map.Entry<Pattern, String>> rules,
                                               List<int[]> spans, List<String> texts) {
        if (node instanceof MappingNode mapping) {
            for (NodeTuple tuple : mapping.getValue()) {
                String childKey = tuple.getKeyNode() instanceof ScalarNode keyNode ? keyNode.getValue() : null;
                collectScalarPathEdits(tuple.getValueNode(), childKey, yaml, rules, spans, texts);
            }
            return;
        }
        if (node instanceof SequenceNode sequence) {
            for (Node child : sequence.getValue()) {
                collectScalarPathEdits(child, fieldName, yaml, rules, spans, texts);
            }
            return;
        }
        if (!(node instanceof ScalarNode scalar)) {
            return;
        }
        boolean isMetaDescription = "description".equalsIgnoreCase(fieldName)
                && scalar.getValue().startsWith("[wbdata-meta]");
        if (!isMetaDescription && (fieldName == null || !SELF_PATH_REFERENCE_FIELDS.contains(fieldName))) {
            return;
        }
        int totalCp = yaml.codePointCount(0, yaml.length());
        int startCp = scalar.getStartMark().getIndex();
        int endCp = scalar.getEndMark().getIndex();
        if (startCp < 0 || endCp <= startCp || endCp > totalCp) {
            return;
        }
        int start = yaml.offsetByCodePoints(0, startCp);
        int end = yaml.offsetByCodePoints(0, endCp);
        int innerStart = start;
        int innerEnd = end;
        ScalarStyle style = scalar.getScalarStyle();
        if (style == ScalarStyle.SINGLE_QUOTED || style == ScalarStyle.DOUBLE_QUOTED) {
            innerStart = start + 1;
            innerEnd = end - 1;
        }
        if (innerStart >= innerEnd) {
            return;
        }
        String rawInner = yaml.substring(innerStart, innerEnd);
        // 多行折叠或含转义导致原始片段与解析值不一致时跳过，保证不改坏引号/转义
        if (!rawInner.equals(scalar.getValue())) {
            return;
        }
        String replaced = rawInner;
        for (var rule : rules) {
            replaced = rule.getKey().matcher(replaced).replaceAll(rule.getValue());
        }
        if (!replaced.equals(rawInner)) {
            spans.add(new int[]{innerStart, innerEnd});
            texts.add(replaced);
        }
    }

    private static Map<Path, Set<Path>> collectMirrorOwners(Path repoPath,
                                                            Path flowsRoot,
                                                            OfflineKestraFlowFileService mirrors) throws IOException {
        Map<Path, Set<Path>> owners = new HashMap<>();
        try (var paths = Files.walk(flowsRoot)) {
            for (Path candidate : paths.filter(p -> "flow.yaml".equals(p.getFileName().toString()))
                    .filter(p -> Files.isRegularFile(p, NOFOLLOW_LINKS)).toList()) {
                Path mirror = mirrors.resolveFlowFile(repoPath, relative(repoPath, candidate));
                owners.computeIfAbsent(mirror, ignored -> new HashSet<>(2)).add(candidate);
            }
        }
        return owners;
    }

    private static boolean hasForeignMirrorOwner(Map<Path, Set<Path>> mirrorOwners, Path mirror, Path selfFlow) {
        Set<Path> owners = mirrorOwners.get(mirror);
        if (owners == null || owners.isEmpty()) {
            return false;
        }
        return owners.size() > 1 || !owners.contains(selfFlow);
    }

    static Set<Path> resolveIndexedConflictingMirrors(Path repoPath,
                                                      Path source,
                                                      Path target,
                                                      OfflineKestraFlowFileService mirrors,
                                                      Function<List<String>, List<String>> findPathsByFlowIds) throws IOException {
        List<Path> sourceFiles = inspectTree(source);
        Set<String> movingRelativePaths = new HashSet<>();
        List<String> candidateFlowIds = new ArrayList<>();
        for (Path file : sourceFiles) {
            if (!"flow.yaml".equals(file.getFileName().toString())) {
                continue;
            }
            Path movedFile = target.resolve(source.relativize(file));
            movingRelativePaths.add(relative(repoPath, file));
            Path oldParent = file.getParent();
            if (oldParent != null && oldParent.getFileName() != null) {
                candidateFlowIds.add(oldParent.getFileName().toString());
            }
            Path newParent = movedFile.getParent();
            if (newParent != null && newParent.getFileName() != null) {
                candidateFlowIds.add(newParent.getFileName().toString());
            }
        }
        if (candidateFlowIds.isEmpty()) {
            return Set.of();
        }
        List<String> dbPaths = findPathsByFlowIds.apply(candidateFlowIds);
        if (dbPaths == null || dbPaths.isEmpty()) {
            return Set.of();
        }
        Set<Path> conflicts = new HashSet<>();
        for (String dbPath : dbPaths) {
            if (dbPath == null || dbPath.isBlank()) {
                continue;
            }
            String normalizedDbPath = dbPath.trim().replace('\\', '/').replaceAll("^/+", "");
            if (!movingRelativePaths.contains(normalizedDbPath)) {
                conflicts.add(mirrors.resolveFlowFile(repoPath, normalizedDbPath));
            }
        }
        return conflicts;
    }

    private static TransferMove prepareTransferMove(Path repoPath, Path flowFile, Path movedFlowFile) throws IOException {
        Path source = repoPath.resolve("transfers").resolve(flowFile.getParent().getFileName());
        Path target = repoPath.resolve("transfers").resolve(movedFlowFile.getParent().getFileName());
        List<Path> files = inspectTransferDirectory(repoPath, source);
        if (!source.equals(target)) {
            inspectTransferDirectory(repoPath, target);
            // A stale target must not be reused, even when this flow has no transfer directory yet.
            if (Files.exists(target, NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException(TARGET_CONFLICT_MESSAGE);
            }
        }
        List<TransferUpdate> updates = new ArrayList<>();
        for (Path file : files) {
            if (file.equals(source) || !file.getFileName().toString().endsWith(".transfer.json")) {
                continue;
            }
            FileSnapshot original = FileSnapshot.read(file);
            JsonNode root = TRANSFER_JSON.readTree(original.bytes());
            if (!(root instanceof ObjectNode object) || !object.path("flowPath").isTextual()
                    || !relative(repoPath, flowFile).equals(object.path("flowPath").textValue())) {
                throw new IllegalArgumentException("传输配置类型或 flowPath 归属不合法: " + file);
            }
            object.put("flowPath", relative(repoPath, movedFlowFile));
            updates.add(new TransferUpdate(source.relativize(file), original,
                    TRANSFER_JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(object)));
        }
        return new TransferMove(source, target, Files.exists(source, NOFOLLOW_LINKS), updates);
    }

    private static List<Path> inspectTransferDirectory(Path repoPath, Path directory) throws IOException {
        assertNoSymlinks(repoPath, directory);
        if (!Files.exists(directory, NOFOLLOW_LINKS)) {
            return List.of();
        }
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("transfers 路径不是目录: " + directory);
        }
        return inspectTree(directory);
    }

    private record TransferMove(Path source, Path target, boolean exists, List<TransferUpdate> updates) {
    }

    private record TransferUpdate(Path relativePath, FileSnapshot original, byte[] bytes) {
    }

    private static void createDirectories(Path directory, List<Undo> undo) throws IOException {
        if (!Files.exists(directory, NOFOLLOW_LINKS)) {
            createDirectories(directory.getParent(), undo);
            Files.createDirectory(directory);
            undo.add(() -> Files.delete(directory));
        }
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    @FunctionalInterface
    private interface Undo {
        void run() throws IOException;
    }

    private record FileSnapshot(byte[] bytes, FileTime modifiedAt) {
        static FileSnapshot read(Path path) throws IOException {
            if (!Files.exists(path, NOFOLLOW_LINKS)) {
                return new FileSnapshot(null, null);
            }
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("路径不是普通文件: " + path);
            }
            return new FileSnapshot(Files.readAllBytes(path), Files.getLastModifiedTime(path));
        }

        void restore(Path path) throws IOException {
            if (bytes == null) {
                Files.deleteIfExists(path);
            } else {
                Files.write(path, bytes);
                Files.setLastModifiedTime(path, modifiedAt);
            }
        }
    }
}
