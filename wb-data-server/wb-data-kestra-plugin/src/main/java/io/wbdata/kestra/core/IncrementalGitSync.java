package io.wbdata.kestra.core;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.flows.FlowWithSource;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Output;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.repositories.FlowRepositoryInterface;
import io.kestra.core.runners.DefaultRunContext;
import io.kestra.core.runners.RunContext;
import io.kestra.core.services.FlowService;
import io.kestra.core.storages.Namespace;
import io.kestra.core.storages.NamespaceFile;
import io.kestra.core.storages.kv.KVMetadata;
import io.kestra.core.storages.kv.KVStore;
import io.kestra.core.storages.kv.KVValue;
import io.kestra.core.storages.kv.KVValueAndMetadata;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.eclipse.jgit.api.CloneCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.util.io.DisabledOutputStream;
import org.slf4j.Logger;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 基于 Git SHA 与 JGit 树差异的增量同步任务：
 * <ul>
 *   <li>NOOP：远端目标分支 HEAD 与 KV 记录的 {@code wbdata_synced_sha} 一致时直接跳过克隆与同步。</li>
 *   <li>INCREMENTAL：基于上次已同步 SHA 做增量 diff，仅导入/删除发生变更的 Flow 与 Namespace File。</li>
 *   <li>FULL：首次同步、强制全量或历史提交不可达（如 force push）时全量对齐并清理孤儿资源。</li>
 * </ul>
 */
@SuperBuilder
@ToString
@EqualsAndHashCode(callSuper = true)
@Getter
@NoArgsConstructor
@Schema(title = "基于 Git SHA 增量同步 Kestra Flow 与 Namespace Files")
@Plugin
public class IncrementalGitSync extends Task implements RunnableTask<IncrementalGitSync.SyncOutput> {

    public static final String DEFAULT_FLOWS_DIRECTORY = ".wb-data/kestra-flows";
    public static final String DEFAULT_KV_KEY = "wbdata_synced_sha";

    private static final Pattern TOP_LEVEL_ID_PATTERN = Pattern.compile("(?m)^id:\\s*[\"']?([^\\s\"'#]+)[\"']?\\s*$");
    private static final Pattern TOP_LEVEL_NAMESPACE_PATTERN = Pattern.compile("(?m)^namespace:\\s*.*$");
    private static final List<String> BUILTIN_IGNORE_PATTERNS = List.of(
            "_flows/",
            ".wb-data/",
            ".git/",
            ".kestraignore",
            "**/.gitkeep"
    );

    @NotNull
    @Schema(title = "Git 仓库地址")
    private Property<String> url;

    @NotNull
    @Schema(title = "分支名称")
    private Property<String> branch;

    @Schema(title = "可选用户名")
    private Property<String> username;

    @Schema(title = "可选密码或访问令牌")
    private Property<String> password;

    @NotNull
    @Schema(title = "目标 Kestra 命名空间")
    private Property<String> targetNamespace;

    @Schema(title = "Git 仓库中 Kestra Flow 定义目录，默认 .wb-data/kestra-flows")
    private Property<String> flowsDirectory;

    @Schema(title = "记录上次成功同步 SHA 的命名空间 KV 键名，默认 wbdata_synced_sha")
    private Property<String> kvKey;

    @Schema(title = "是否强制执行全量同步")
    private Property<Boolean> forceFullSync;

    @Schema(title = "是否清理远端已删除但 Kestra 仍存在的孤儿 Flow/文件，默认 true")
    private Property<Boolean> deleteOrphans;

    @Override
    public SyncOutput run(RunContext runContext) throws Exception {
        Logger logger = runContext.logger();
        String renderedUrl = renderRequired(runContext, url, "url");
        String renderedBranch = renderRequired(runContext, branch, "branch");
        String renderedNamespace = renderRequired(runContext, targetNamespace, "targetNamespace");
        String renderedUsername = renderOptionalString(runContext, username, null);
        String renderedPassword = renderOptionalString(runContext, password, null);
        String renderedFlowsDir = normalizeDirPrefix(renderOptionalString(runContext, flowsDirectory, DEFAULT_FLOWS_DIRECTORY));
        String renderedKvKey = renderOptionalString(runContext, kvKey, DEFAULT_KV_KEY);
        boolean renderedForceFull = renderOptionalBoolean(runContext, forceFullSync, false);
        boolean renderedDeleteOrphans = renderOptionalBoolean(runContext, deleteOrphans, true);

        KVStore kvStore = runContext.namespaceKv(renderedNamespace);
        String previousSha = readPreviousSha(kvStore, renderedKvKey);

        if (!renderedForceFull && previousSha != null && !previousSha.isBlank()) {
            String remoteSha = GitRemoteRevision.resolveBranchSha(
                    renderedUrl, renderedBranch, renderedUsername, renderedPassword);
            if (previousSha.equals(remoteSha)) {
                if (logger != null) {
                    logger.info("IncrementalGitSync NOOP namespace={} branch={} sha={}",
                            renderedNamespace, renderedBranch, remoteSha);
                }
                return SyncOutput.builder()
                        .mode("NOOP")
                        .previousSha(previousSha)
                        .targetSha(remoteSha)
                        .syncedFlows(0)
                        .deletedFlows(0)
                        .syncedFiles(0)
                        .deletedFiles(0)
                        .build();
            }
        }

        Path cloneDir = Files.createTempDirectory("wbdata-git-sync-");
        try {
            CloneCommand clone = Git.cloneRepository()
                    .setURI(renderedUrl)
                    .setDirectory(cloneDir.toFile())
                    .setBranch("refs/heads/" + renderedBranch)
                    .setBranchesToClone(List.of("refs/heads/" + renderedBranch));
            if (renderedUsername != null && !renderedUsername.isBlank()) {
                clone.setCredentialsProvider(new UsernamePasswordCredentialsProvider(
                        renderedUsername, renderedPassword == null ? "" : renderedPassword));
            }
            try (Git git = clone.call()) {
                Repository repo = git.getRepository();
                ObjectId headId = repo.resolve(Constants.HEAD);
                if (headId == null) {
                    return SyncOutput.builder()
                            .mode("NOOP")
                            .previousSha(previousSha)
                            .targetSha(null)
                            .syncedFlows(0)
                            .deletedFlows(0)
                            .syncedFiles(0)
                            .deletedFiles(0)
                            .build();
                }

                String tenantId = runContext.tenantId();
                FlowService flowService = flowService(runContext);
                FlowRepositoryInterface flowRepository = flowRepository(runContext);
                Namespace namespaceStorage = runContext.storage().namespace(renderedNamespace);

                try (RevWalk revWalk = new RevWalk(repo)) {
                    RevCommit headCommit = revWalk.parseCommit(headId);
                    String targetSha = headCommit.getName();

                    if (!renderedForceFull && previousSha != null && !previousSha.isBlank() && targetSha.equals(previousSha)) {
                        return SyncOutput.builder()
                                .mode("NOOP")
                                .previousSha(previousSha)
                                .targetSha(targetSha)
                                .syncedFlows(0)
                                .deletedFlows(0)
                                .syncedFiles(0)
                                .deletedFiles(0)
                                .build();
                    }

                    RevCommit prevCommit = null;
                    if (!renderedForceFull && previousSha != null && !previousSha.isBlank()) {
                        try {
                            ObjectId prevId = repo.resolve(previousSha);
                            if (prevId != null) {
                                prevCommit = revWalk.parseCommit(prevId);
                            }
                        } catch (MissingObjectException ex) {
                            if (logger != null) {
                                logger.warn("IncrementalGitSync fallback to FULL: previousSha={} missing in repo", previousSha);
                            }
                            prevCommit = null;
                        }
                    }

                    IgnoreMatcher ignoreMatcher = loadIgnoreMatcher(repo, headCommit);
                    SyncCounters counters = new SyncCounters();
                    String mode;
                    if (prevCommit != null) {
                        mode = "INCREMENTAL";
                        applyIncrementalSync(
                                repo, prevCommit, headCommit, renderedFlowsDir, ignoreMatcher,
                                tenantId, renderedNamespace, renderedDeleteOrphans,
                                flowService, flowRepository, namespaceStorage, counters);
                    } else {
                        mode = "FULL";
                        applyFullSync(
                                repo, headCommit, renderedFlowsDir, ignoreMatcher,
                                tenantId, renderedNamespace, renderedDeleteOrphans,
                                flowService, flowRepository, namespaceStorage, counters);
                    }

                    kvStore.put(
                            renderedKvKey,
                            new KVValueAndMetadata(new KVMetadata("wb-data last synced git sha", (Instant) null), targetSha),
                            true);

                    if (logger != null) {
                        logger.info("IncrementalGitSync {} namespace={} branch={} {}->{} flows(+{}/-{}) files(+{}/-{})",
                                mode, renderedNamespace, renderedBranch, previousSha, targetSha,
                                counters.syncedFlows, counters.deletedFlows,
                                counters.syncedFiles, counters.deletedFiles);
                    }

                    return SyncOutput.builder()
                            .mode(mode)
                            .previousSha(previousSha)
                            .targetSha(targetSha)
                            .syncedFlows(counters.syncedFlows)
                            .deletedFlows(counters.deletedFlows)
                            .syncedFiles(counters.syncedFiles)
                            .deletedFiles(counters.deletedFiles)
                            .build();
                }
            }
        } finally {
            deleteRecursively(cloneDir);
        }
    }

    protected FlowService flowService(RunContext runContext) {
        return ((DefaultRunContext) runContext).getApplicationContext().getBean(FlowService.class);
    }

    protected FlowRepositoryInterface flowRepository(RunContext runContext) {
        return ((DefaultRunContext) runContext).getApplicationContext().getBean(FlowRepositoryInterface.class);
    }

    private void applyIncrementalSync(Repository repo,
                                      RevCommit prevCommit,
                                      RevCommit headCommit,
                                      String flowsDirPrefix,
                                      IgnoreMatcher ignoreMatcher,
                                      String tenantId,
                                      String targetNamespace,
                                      boolean deleteOrphans,
                                      FlowService flowService,
                                      FlowRepositoryInterface flowRepository,
                                      Namespace namespaceStorage,
                                      SyncCounters counters) throws Exception {
        List<DiffEntry> entries;
        try (DiffFormatter formatter = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            formatter.setRepository(repo);
            formatter.setDetectRenames(true);
            entries = formatter.scan(prevCommit.getTree(), headCommit.getTree());
        }

        Map<String, String> upsertedFlowsById = new LinkedHashMap<>();
        Set<String> deleteFlowIdsCandidate = new HashSet<>();
        Map<String, byte[]> upsertedFiles = new LinkedHashMap<>();
        Set<String> deleteFilePathsCandidate = new HashSet<>();

        for (DiffEntry entry : entries) {
            DiffEntry.ChangeType changeType = entry.getChangeType();
            if (changeType == DiffEntry.ChangeType.DELETE || changeType == DiffEntry.ChangeType.RENAME) {
                String oldPath = normalizeRepoPath(entry.getOldPath());
                if (isFlowYamlPath(oldPath, flowsDirPrefix)) {
                    byte[] oldBytes = readBlobBytes(repo, entry.getOldId().toObjectId());
                    String oldSource = new String(oldBytes, StandardCharsets.UTF_8);
                    deleteFlowIdsCandidate.add(extractFlowId(oldPath, oldSource));
                } else if (!oldPath.isBlank() && !ignoreMatcher.isIgnored(oldPath)) {
                    deleteFilePathsCandidate.add(oldPath);
                }
            }

            if (changeType == DiffEntry.ChangeType.ADD
                    || changeType == DiffEntry.ChangeType.MODIFY
                    || changeType == DiffEntry.ChangeType.COPY
                    || changeType == DiffEntry.ChangeType.RENAME) {
                String newPath = normalizeRepoPath(entry.getNewPath());
                if (isFlowYamlPath(newPath, flowsDirPrefix)) {
                    byte[] newBytes = readBlobBytes(repo, entry.getNewId().toObjectId());
                    String rawSource = new String(newBytes, StandardCharsets.UTF_8);
                    String flowId = extractFlowId(newPath, rawSource);
                    upsertedFlowsById.put(flowId, rewriteNamespace(rawSource, targetNamespace));
                } else if (!newPath.isBlank() && !ignoreMatcher.isIgnored(newPath)) {
                    upsertedFiles.put(newPath, readBlobBytes(repo, entry.getNewId().toObjectId()));
                }
            }
        }

        for (String flowSource : upsertedFlowsById.values()) {
            flowService.importFlow(tenantId, flowSource);
            counters.syncedFlows++;
        }

        if (deleteOrphans) {
            for (String candidateFlowId : deleteFlowIdsCandidate) {
                if (upsertedFlowsById.containsKey(candidateFlowId)) {
                    continue;
                }
                Optional<FlowWithSource> existing = flowRepository.findByIdWithSource(
                        tenantId, targetNamespace, candidateFlowId);
                if (existing.isPresent()) {
                    flowService.delete(existing.get());
                    counters.deletedFlows++;
                }
            }
        }

        for (Map.Entry<String, byte[]> entry : upsertedFiles.entrySet()) {
            namespaceStorage.putFile(
                    Path.of("/" + entry.getKey()),
                    new ByteArrayInputStream(entry.getValue()),
                    Namespace.Conflicts.OVERWRITE);
            counters.syncedFiles++;
        }

        if (deleteOrphans) {
            for (String candidateFilePath : deleteFilePathsCandidate) {
                if (upsertedFiles.containsKey(candidateFilePath)) {
                    continue;
                }
                if (deleteNamespaceFileQuietly(namespaceStorage, candidateFilePath)) {
                    counters.deletedFiles++;
                }
            }
        }
    }

    private void applyFullSync(Repository repo,
                               RevCommit headCommit,
                               String flowsDirPrefix,
                               IgnoreMatcher ignoreMatcher,
                               String tenantId,
                               String targetNamespace,
                               boolean deleteOrphans,
                               FlowService flowService,
                               FlowRepositoryInterface flowRepository,
                               Namespace namespaceStorage,
                               SyncCounters counters) throws Exception {
        Set<String> validFlowIds = new HashSet<>();
        Set<String> validFilePaths = new HashSet<>();

        try (TreeWalk treeWalk = new TreeWalk(repo)) {
            treeWalk.addTree(headCommit.getTree());
            treeWalk.setRecursive(true);
            while (treeWalk.next()) {
                String path = normalizeRepoPath(treeWalk.getPathString());
                if (isFlowYamlPath(path, flowsDirPrefix)) {
                    byte[] bytes = readBlobBytes(repo, treeWalk.getObjectId(0));
                    String rawSource = new String(bytes, StandardCharsets.UTF_8);
                    String flowId = extractFlowId(path, rawSource);
                    validFlowIds.add(flowId);
                    flowService.importFlow(tenantId, rewriteNamespace(rawSource, targetNamespace));
                    counters.syncedFlows++;
                } else if (!path.isBlank() && !ignoreMatcher.isIgnored(path)) {
                    byte[] bytes = readBlobBytes(repo, treeWalk.getObjectId(0));
                    validFilePaths.add(path);
                    namespaceStorage.putFile(
                            Path.of("/" + path),
                            new ByteArrayInputStream(bytes),
                            Namespace.Conflicts.OVERWRITE);
                    counters.syncedFiles++;
                }
            }
        }

        if (deleteOrphans) {
            if (!"system".equals(targetNamespace)) {
                List<FlowWithSource> existingFlows = flowRepository.findByNamespaceWithSource(tenantId, targetNamespace);
                if (existingFlows != null) {
                    for (FlowWithSource existing : existingFlows) {
                        if (existing != null && existing.getId() != null && !validFlowIds.contains(existing.getId())) {
                            flowService.delete(existing);
                            counters.deletedFlows++;
                        }
                    }
                }
            }
            List<NamespaceFile> existingFiles = namespaceStorage.all();
            if (existingFiles != null) {
                for (NamespaceFile existingFile : existingFiles) {
                    if (existingFile == null || existingFile.isDirectory() || existingFile.path() == null) {
                        continue;
                    }
                    String rel = normalizeRepoPath(existingFile.path());
                    if (!rel.isEmpty() && !validFilePaths.contains(rel)) {
                        if (deleteNamespaceFileQuietly(namespaceStorage, rel)) {
                            counters.deletedFiles++;
                        }
                    }
                }
            }
        }
    }

    private boolean deleteNamespaceFileQuietly(Namespace namespaceStorage, String relativePath) throws IOException {
        try {
            List<NamespaceFile> deleted = namespaceStorage.delete(Path.of("/" + relativePath));
            return deleted == null || !deleted.isEmpty();
        } catch (FileNotFoundException | NoSuchFileException ex) {
            return false;
        }
    }

    private byte[] readBlobBytes(Repository repo, ObjectId objectId) throws IOException {
        ObjectLoader loader = repo.open(objectId);
        return loader.getBytes();
    }

    private IgnoreMatcher loadIgnoreMatcher(Repository repo, RevCommit commit) throws IOException {
        List<String> patterns = new ArrayList<>(BUILTIN_IGNORE_PATTERNS);
        try (TreeWalk treeWalk = TreeWalk.forPath(repo, ".kestraignore", commit.getTree())) {
            if (treeWalk != null) {
                String content = new String(readBlobBytes(repo, treeWalk.getObjectId(0)), StandardCharsets.UTF_8);
                for (String rawLine : content.split("\\R")) {
                    String line = rawLine.trim();
                    if (!line.isEmpty() && !line.startsWith("#")) {
                        patterns.add(line);
                    }
                }
            }
        }
        return new IgnoreMatcher(patterns);
    }

    @SuppressWarnings("unchecked")
    private String readPreviousSha(KVStore kvStore, String key) {
        try {
            Optional<KVValue> value = kvStore.getValue(key);
            if (value == null || value.isEmpty() || value.get().value() == null) {
                return null;
            }
            return String.valueOf(value.get().value()).trim();
        } catch (Exception ex) {
            return null;
        }
    }

    private String renderRequired(RunContext runContext, Property<String> property, String name)
            throws IllegalVariableEvaluationException {
        if (property == null) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        return runContext.render(property).as(String.class)
                .filter(value -> !value.isBlank())
                .orElseThrow(() -> new IllegalArgumentException(name + " 不能为空"));
    }

    private String renderOptionalString(RunContext runContext, Property<String> property, String fallback)
            throws IllegalVariableEvaluationException {
        if (property == null) {
            return fallback;
        }
        return runContext.render(property).as(String.class)
                .filter(value -> !value.isBlank())
                .orElse(fallback);
    }

    private boolean renderOptionalBoolean(RunContext runContext, Property<Boolean> property, boolean fallback)
            throws IllegalVariableEvaluationException {
        if (property == null) {
            return fallback;
        }
        return runContext.render(property).as(Boolean.class).orElse(fallback);
    }

    static String extractFlowId(String path, String source) {
        if (source != null) {
            Matcher matcher = TOP_LEVEL_ID_PATTERN.matcher(source);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        String fileName = Path.of(path).getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    static String rewriteNamespace(String source, String targetNamespace) {
        if (source == null) {
            return "namespace: " + targetNamespace + "\n";
        }
        Matcher matcher = TOP_LEVEL_NAMESPACE_PATTERN.matcher(source);
        if (matcher.find()) {
            return matcher.replaceFirst("namespace: " + Matcher.quoteReplacement(targetNamespace));
        }
        return "namespace: " + targetNamespace + "\n" + source;
    }

    private static String normalizeDirPrefix(String dir) {
        String clean = normalizeRepoPath(dir).replaceAll("/+$", "");
        return clean.isEmpty() ? "" : clean + "/";
    }

    private static String normalizeRepoPath(String rawPath) {
        if (rawPath == null) {
            return "";
        }
        String normalized = rawPath.trim().replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }

    private static boolean isFlowYamlPath(String path, String flowsDirPrefix) {
        return path.startsWith(flowsDirPrefix) && (path.endsWith(".yaml") || path.endsWith(".yml"));
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static final class SyncCounters {
        int syncedFlows;
        int deletedFlows;
        int syncedFiles;
        int deletedFiles;
    }

    static final class IgnoreMatcher {
        private final List<Pattern> patterns;

        IgnoreMatcher(List<String> rawPatterns) {
            this.patterns = new ArrayList<>(rawPatterns.size());
            for (String raw : rawPatterns) {
                String clean = normalizeRepoPath(raw);
                if (!clean.isEmpty()) {
                    patterns.add(compilePattern(clean));
                }
            }
        }

        boolean isIgnored(String relativePath) {
            String path = normalizeRepoPath(relativePath);
            for (Pattern pattern : patterns) {
                if (pattern.matcher(path).matches()) {
                    return true;
                }
            }
            return false;
        }

        private static Pattern compilePattern(String glob) {
            boolean dirPrefix = glob.endsWith("/");
            String body = dirPrefix ? glob.substring(0, glob.length() - 1) : glob;
            StringBuilder regex = new StringBuilder("^");
            for (int i = 0; i < body.length(); i++) {
                char ch = body.charAt(i);
                if (ch == '*') {
                    if (i + 1 < body.length() && body.charAt(i + 1) == '*') {
                        if (i + 2 < body.length() && body.charAt(i + 2) == '/') {
                            regex.append("(?:.+/)?");
                            i += 2;
                        } else {
                            regex.append(".*");
                            i++;
                        }
                    } else {
                        regex.append("[^/]*");
                    }
                } else if (ch == '?') {
                    regex.append("[^/]");
                } else if ("\\.^$|()[]{}+".indexOf(ch) >= 0) {
                    regex.append('\\').append(ch);
                } else {
                    regex.append(ch);
                }
            }
            if (dirPrefix) {
                regex.append("(?:/.*)?");
            } else {
                regex.append("(?:/.*)?");
            }
            regex.append('$');
            return Pattern.compile(regex.toString());
        }
    }

    @Builder
    @Getter
    public static class SyncOutput implements Output {
        @Schema(title = "本次同步模式：NOOP | INCREMENTAL | FULL")
        private final String mode;

        @Schema(title = "同步前 KV 记录的提交 SHA")
        private final String previousSha;

        @Schema(title = "本次同步到的目标提交 SHA")
        private final String targetSha;

        @Schema(title = "本次导入或更新的 Flow 数量")
        private final int syncedFlows;

        @Schema(title = "本次删除的孤儿 Flow 数量")
        private final int deletedFlows;

        @Schema(title = "本次同步的 Namespace File 数量")
        private final int syncedFiles;

        @Schema(title = "本次删除的孤儿 Namespace File 数量")
        private final int deletedFiles;
    }
}
