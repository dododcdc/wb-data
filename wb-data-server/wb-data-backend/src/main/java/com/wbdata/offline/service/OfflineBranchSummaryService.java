package com.wbdata.offline.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.repo.service.GitHeadReader;
import com.wbdata.offline.repo.service.RepoLockManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 只读汇总任意 Git 分支快照的任务规模、调度数量及提交信息，不修改或切换本地工作区。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OfflineBranchSummaryService {

    private static final int MAX_CACHE_ENTRIES = 1024;
    private static final long GIT_TIMEOUT_SECONDS = 15L;
    private static final long BATCH_TIMEOUT_SECONDS = 30L;

    private final OfflineProperties offlineProperties;
    private final RepoLockManager repoLockManager;
    private final OfflineFlowYamlSupport yamlSupport = new OfflineFlowYamlSupport();
    private final Cache<String, CachedCommitSummary> commitCache = Caffeine.newBuilder()
            .maximumSize(MAX_CACHE_ENTRIES)
            .build();
    private final Cache<Long, Map<Long, Integer>> workingTreeRefCache = Caffeine.newBuilder()
            .maximumSize(512)
            .expireAfterWrite(30, TimeUnit.SECONDS)
            .build();

    public record BranchSnapshotSummary(
            String branch,
            boolean exists,
            String headCommitId,
            String headCommitMessage,
            Instant headCommitAt,
            boolean ahead,
            boolean hasUpstream,
            int flowCount,
            int scheduledFlowCount
    ) {
    }

    public record FlowScheduleEntry(
            boolean enabled,
            String period,
            String cron
    ) {
    }

    public record BranchAnalyticsSnapshot(
            boolean exists,
            int flowCount,
            int scheduledFlowCount,
            List<FlowScheduleEntry> schedules,
            Map<Long, Integer> dataSourceRefCounts
    ) {
    }

    private record CachedCommitSummary(
            String headCommitMessage,
            Instant headCommitAt,
            int flowCount,
            int scheduledFlowCount,
            List<FlowScheduleEntry> schedules,
            Map<Long, Integer> dataSourceRefCounts
    ) {
    }

    public List<String> listAvailableBranches(Long groupId) {
        return repoLockManager.withBranchReadLock(groupId, () -> listAvailableBranchesUnlocked(groupId));
    }

    public BranchSnapshotSummary summarizeBranch(Long groupId, String branch) {
        if (!isValidBranchName(branch)) {
            return notFound(branch);
        }
        String normalizedBranch = branch.trim();
        return repoLockManager.withBranchReadLock(groupId, normalizedBranch, () -> summarizeBranchUnlocked(groupId, normalizedBranch));
    }

    public BranchAnalyticsSnapshot summarizeBranchAnalytics(Long groupId, String branch) {
        if (!isValidBranchName(branch)) {
            return notFoundAnalytics();
        }
        String normalizedBranch = branch.trim();
        return repoLockManager.withBranchReadLock(groupId, normalizedBranch, () -> summarizeBranchAnalyticsUnlocked(groupId, normalizedBranch));
    }

    public Map<Long, Integer> summarizeWorkingTreeDataSourceRefs(Long groupId) {
        if (groupId == null) {
            return Map.of();
        }
        Map<Long, Integer> cached = workingTreeRefCache.getIfPresent(groupId);
        if (cached != null) {
            return cached;
        }
        Map<Long, Integer> computed = repoLockManager.withBranchReadLock(groupId, () -> scanWorkingTreeDataSourceRefsUnlocked(groupId));
        workingTreeRefCache.put(groupId, computed);
        return computed;
    }

    private List<String> listAvailableBranchesUnlocked(Long groupId) {
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        if (!isGitRepoInitialized(repoPath)) {
            return List.of();
        }
        Set<String> branches = new LinkedHashSet<>();

        String localOutput = tryRunGit(repoPath, "for-each-ref", "--format=%(refname:short)", "refs/heads");
        if (localOutput != null) {
            localOutput.lines()
                    .map(String::trim)
                    .filter(name -> !name.isBlank())
                    .forEach(branches::add);
        }

        String remoteOutput = tryRunGit(repoPath, "for-each-ref", "--format=%(refname:short)", "refs/remotes/origin");
        if (remoteOutput != null) {
            remoteOutput.lines()
                    .map(String::trim)
                    .filter(name -> !name.isBlank() && !"origin".equals(name) && !"origin/HEAD".equals(name))
                    .map(this::stripOriginPrefix)
                    .filter(name -> !name.isBlank())
                    .forEach(branches::add);
        }

        return List.copyOf(branches);
    }

    private BranchSnapshotSummary summarizeBranchUnlocked(Long groupId, String branch) {
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        if (!isGitRepoInitialized(repoPath)) {
            return notFound(branch);
        }

        String localSha = tryRunGit(repoPath, "rev-parse", "--verify", "--quiet", "refs/heads/" + branch);
        String headCommitId = localSha;
        if (headCommitId == null || headCommitId.isBlank()) {
            headCommitId = tryRunGit(repoPath, "rev-parse", "--verify", "--quiet", "refs/remotes/origin/" + branch);
            localSha = null;
        }
        if (headCommitId == null || headCommitId.isBlank()) {
            return notFound(branch);
        }

        boolean hasUpstream = false;
        boolean ahead = false;
        if (localSha != null) {
            String trackInfo = tryRunGit(
                    repoPath,
                    "for-each-ref",
                    "--format=%(upstream:short)|%(upstream:track)",
                    "refs/heads/" + branch
            );
            if (trackInfo != null && !trackInfo.isBlank()) {
                String[] parts = trackInfo.split("\\|", -1);
                hasUpstream = parts.length > 0 && !parts[0].isBlank();
                ahead = parts.length > 1 && parts[1].contains("[ahead ");
            }
        }

        String cacheKey = groupId + ":" + headCommitId;
        CachedCommitSummary cached = loadCachedCommitSummary(repoPath, cacheKey, headCommitId);

        return new BranchSnapshotSummary(
                branch,
                true,
                headCommitId,
                cached.headCommitMessage(),
                cached.headCommitAt(),
                ahead,
                hasUpstream,
                cached.flowCount(),
                cached.scheduledFlowCount()
        );
    }

    @Nullable
    public String resolveBranchHeadCommit(Long groupId, @Nullable String branch) {
        if (groupId == null || branch == null || branch.isBlank()) {
            return null;
        }
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        if (!isGitRepoInitialized(repoPath)) {
            return null;
        }
        String direct = GitHeadReader.readBranchCommit(repoPath, branch);
        if (direct != null) {
            return direct;
        }
        String trimmed = branch.trim();
        String headCommitId = tryRunGit(repoPath, "rev-parse", "--verify", "--quiet", "refs/heads/" + trimmed);
        if (headCommitId == null || headCommitId.isBlank()) {
            headCommitId = tryRunGit(repoPath, "rev-parse", "--verify", "--quiet", "refs/remotes/origin/" + trimmed);
        }
        return headCommitId == null || headCommitId.isBlank() ? null : headCommitId.trim();
    }

    private BranchAnalyticsSnapshot summarizeBranchAnalyticsUnlocked(Long groupId, String branch) {
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        if (!isGitRepoInitialized(repoPath)) {
            return notFoundAnalytics();
        }

        String headCommitId = GitHeadReader.readBranchCommit(repoPath, branch);
        if (headCommitId == null || headCommitId.isBlank()) {
            headCommitId = tryRunGit(repoPath, "rev-parse", "--verify", "--quiet", "refs/heads/" + branch);
        }
        if (headCommitId == null || headCommitId.isBlank()) {
            headCommitId = tryRunGit(repoPath, "rev-parse", "--verify", "--quiet", "refs/remotes/origin/" + branch);
        }
        if (headCommitId == null || headCommitId.isBlank()) {
            return notFoundAnalytics();
        }

        String cacheKey = groupId + ":" + headCommitId;
        CachedCommitSummary cached = loadCachedCommitSummary(repoPath, cacheKey, headCommitId);
        return new BranchAnalyticsSnapshot(
                true,
                cached.flowCount(),
                cached.scheduledFlowCount(),
                cached.schedules(),
                cached.dataSourceRefCounts()
        );
    }

    private CachedCommitSummary loadCachedCommitSummary(Path repoPath, String cacheKey, String headCommitId) {
        return commitCache.get(cacheKey, ignored -> inspectCommitSummary(repoPath, headCommitId));
    }

    private CachedCommitSummary inspectCommitSummary(Path repoPath, String headCommitId) {
        Instant headCommitAt = null;
        String headCommitMessage = null;
        String commitMeta = tryRunGit(repoPath, "log", "-1", "--pretty=%ct%n%s", headCommitId);
        if (commitMeta != null && !commitMeta.isBlank()) {
            String[] lines = commitMeta.split("\n", 2);
            try {
                headCommitAt = Instant.ofEpochSecond(Long.parseLong(lines[0].trim()));
            } catch (NumberFormatException ignored) {
                headCommitAt = null;
            }
            if (lines.length > 1 && !lines[1].isBlank()) {
                headCommitMessage = lines[1].trim();
            }
        }

        String treeOutput = tryRunGit(
                repoPath,
                "-c",
                "core.quotepath=false",
                "ls-tree",
                "-r",
                "--full-tree",
                headCommitId,
                "--",
                "_flows",
                "transfers"
        );
        List<TreeBlobEntry> flowBlobs = new ArrayList<>();
        List<TreeBlobEntry> transferBlobs = new ArrayList<>();
        if (treeOutput != null && !treeOutput.isBlank()) {
            for (String line : treeOutput.split("\n")) {
                if (line.isBlank()) {
                    continue;
                }
                int tabIndex = line.indexOf('\t');
                if (tabIndex <= 0) {
                    continue;
                }
                String meta = line.substring(0, tabIndex);
                String path = line.substring(tabIndex + 1).replace('\\', '/');
                String[] parts = meta.split("\\s+");
                if (parts.length < 3 || !"blob".equals(parts[1])) {
                    continue;
                }
                if (isFlowYamlPath(path)) {
                    flowBlobs.add(new TreeBlobEntry(path, parts[2]));
                } else if (isTransferJsonPath(path)) {
                    transferBlobs.add(new TreeBlobEntry(path, parts[2]));
                }
            }
        }

        int flowCount = flowBlobs.size();
        if (flowBlobs.isEmpty()) {
            return new CachedCommitSummary(headCommitMessage, headCommitAt, 0, 0, List.of(), Map.of());
        }
        CommitFlowDetails details = inspectFlowBlobsBatch(repoPath, flowBlobs, transferBlobs);
        return new CachedCommitSummary(
                headCommitMessage,
                headCommitAt,
                flowCount,
                details.scheduledFlowCount(),
                details.schedules(),
                details.dataSourceRefCounts()
        );
    }

    private record TreeBlobEntry(String path, String sha) {
    }

    private record CommitFlowDetails(
            int scheduledFlowCount,
            List<FlowScheduleEntry> schedules,
            Map<Long, Integer> dataSourceRefCounts
    ) {
    }

    private CommitFlowDetails inspectFlowBlobsBatch(Path repoPath,
                                                    List<TreeBlobEntry> flowBlobs,
                                                    List<TreeBlobEntry> transferBlobs) {
        List<TreeBlobEntry> allEntries = new ArrayList<>(flowBlobs.size() + transferBlobs.size());
        allEntries.addAll(flowBlobs);
        allEntries.addAll(transferBlobs);

        List<String> payloads = readGitBlobsBatch(repoPath, allEntries);
        Map<String, Set<Long>> transferDsIdsByPath = new LinkedHashMap<>();
        for (int i = flowBlobs.size(); i < allEntries.size() && i < payloads.size(); i++) {
            String path = allEntries.get(i).path();
            String jsonContent = payloads.get(i);
            transferDsIdsByPath.put(path, OfflineDataSourceRefParser.extractDataSourceIdsFromTransferJson(jsonContent));
        }

        int enabledCount = 0;
        List<FlowScheduleEntry> schedules = new ArrayList<>(flowBlobs.size());
        Map<Long, Integer> refCounts = new LinkedHashMap<>();
        for (int i = 0; i < flowBlobs.size() && i < payloads.size(); i++) {
            String yamlContent = payloads.get(i);
            try {
                OfflineFlowYamlSupport.ScheduleData schedule = yamlSupport.readSchedule(yamlContent);
                if (schedule != null) {
                    if (schedule.enabled()) {
                        enabledCount++;
                    }
                    String period = schedule.period() != null ? schedule.period().name() : null;
                    schedules.add(new FlowScheduleEntry(schedule.enabled(), period, schedule.cron()));
                } else {
                    schedules.add(new FlowScheduleEntry(false, null, null));
                }
            } catch (RuntimeException ignored) {
                // Malformed YAML in historical commits should not break workspace summary.
                schedules.add(new FlowScheduleEntry(false, null, null));
            }

            Set<Long> flowDsIds = new LinkedHashSet<>(OfflineDataSourceRefParser.extractDataSourceIdsFromFlowYaml(yamlContent));
            for (String transferPath : OfflineDataSourceRefParser.extractTransferConfigPathsFromFlowYaml(yamlContent)) {
                Set<Long> transferIds = transferDsIdsByPath.get(transferPath);
                if (transferIds != null) {
                    flowDsIds.addAll(transferIds);
                }
            }
            for (Long dsId : flowDsIds) {
                refCounts.merge(dsId, 1, Integer::sum);
            }
        }
        return new CommitFlowDetails(enabledCount, List.copyOf(schedules), Map.copyOf(refCounts));
    }

    private List<String> readGitBlobsBatch(Path repoPath, List<TreeBlobEntry> entries) {
        Process process;
        try {
            process = new ProcessBuilder("git", "-C", repoPath.toString(), "cat-file", "--batch")
                    .start();
        } catch (IOException ex) {
            throw new IllegalStateException("启动 git cat-file --batch 失败", ex);
        }

        CompletableFuture<Void> stdinFuture = CompletableFuture.runAsync(() -> {
            try (OutputStream out = process.getOutputStream()) {
                for (TreeBlobEntry entry : entries) {
                    out.write((entry.sha() + "\n").getBytes(StandardCharsets.UTF_8));
                }
                out.flush();
            } catch (IOException ex) {
                throw new IllegalStateException("写入 git cat-file --batch 输入失败", ex);
            }
        });

        CompletableFuture<byte[]> stderrFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return process.getErrorStream().readAllBytes();
            } catch (IOException ex) {
                return new byte[0];
            }
        });

        List<String> payloads = new ArrayList<>(entries.size());
        try (BufferedInputStream in = new BufferedInputStream(process.getInputStream())) {
            for (int i = 0; i < entries.size(); i++) {
                String header = readAsciiLine(in);
                if (header == null) {
                    break;
                }
                String[] parts = header.split(" ");
                if (parts.length == 2 && "missing".equals(parts[1])) {
                    payloads.add("");
                    continue;
                }
                if (parts.length < 3) {
                    log.warn("无法解析 git cat-file --batch 输出头: {}", header);
                    break;
                }
                int size = Integer.parseInt(parts[2]);
                byte[] payload = in.readNBytes(size);
                if (payload.length != size) {
                    log.warn("git cat-file --batch 内容长度不完整: expected={}, actual={}", size, payload.length);
                    break;
                }
                // git cat-file --batch appends a trailing LF after each object payload
                in.read();
                payloads.add(new String(payload, StandardCharsets.UTF_8));
            }

            if (!process.waitFor(BATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("执行 git cat-file --batch 超时");
            }
            stdinFuture.join();
            byte[] stderr = stderrFuture.join();
            if (process.exitValue() != 0) {
                String errMsg = new String(stderr, StandardCharsets.UTF_8).trim();
                throw new IllegalStateException("执行 git cat-file --batch 失败: " + errMsg);
            }
            return payloads;
        } catch (IOException ex) {
            process.destroyForcibly();
            throw new IllegalStateException("读取 git cat-file --batch 输出失败", ex);
        } catch (InterruptedException ex) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("执行 git cat-file --batch 被中断", ex);
        }
    }

    private Map<Long, Integer> scanWorkingTreeDataSourceRefsUnlocked(Long groupId) {
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        Path flowsDir = repoPath.resolve("_flows");
        if (!Files.isDirectory(flowsDir)) {
            return Map.of();
        }
        Map<Long, Integer> refCounts = new LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(flowsDir)) {
            List<Path> flowFiles = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> "flow.yaml".equals(p.getFileName().toString()))
                    .toList();
            for (Path flowFile : flowFiles) {
                String relativeFlow = repoPath.relativize(flowFile).toString().replace('\\', '/');
                if (!isFlowYamlPath(relativeFlow)) {
                    continue;
                }
                String yamlContent;
                try {
                    yamlContent = Files.readString(flowFile, StandardCharsets.UTF_8);
                } catch (IOException ex) {
                    continue;
                }
                Set<Long> flowDsIds = new LinkedHashSet<>(OfflineDataSourceRefParser.extractDataSourceIdsFromFlowYaml(yamlContent));
                for (String transferRel : OfflineDataSourceRefParser.extractTransferConfigPathsFromFlowYaml(yamlContent)) {
                    Path transferFile = repoPath.resolve(transferRel).normalize();
                    if (!transferFile.startsWith(repoPath) || !Files.isRegularFile(transferFile)) {
                        continue;
                    }
                    try {
                        String jsonContent = Files.readString(transferFile, StandardCharsets.UTF_8);
                        flowDsIds.addAll(OfflineDataSourceRefParser.extractDataSourceIdsFromTransferJson(jsonContent));
                    } catch (IOException ignored) {
                        // Ignore unreadable transfer file.
                    }
                }
                for (Long dsId : flowDsIds) {
                    refCounts.merge(dsId, 1, Integer::sum);
                }
            }
        } catch (IOException ex) {
            log.warn("扫描工作区数据源引用失败: groupId={}, error={}", groupId, ex.getMessage());
            return Map.of();
        }
        return Map.copyOf(refCounts);
    }

    private String readAsciiLine(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64);
        int b;
        boolean readAny = false;
        while ((b = in.read()) != -1) {
            readAny = true;
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                buffer.write(b);
            }
        }
        return readAny ? buffer.toString(StandardCharsets.US_ASCII) : null;
    }

    private boolean isFlowYamlPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }
        String normalized = rawPath.replace('\\', '/');
        if (!"_flows/flow.yaml".equals(normalized)
                && !(normalized.startsWith("_flows/") && normalized.endsWith("/flow.yaml"))) {
            return false;
        }
        for (String segment : normalized.split("/")) {
            if (segment.startsWith(".")) {
                return false;
            }
        }
        return true;
    }

    private boolean isTransferJsonPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }
        String normalized = rawPath.replace('\\', '/');
        if (!normalized.endsWith(".transfer.json")) {
            return false;
        }
        for (String segment : normalized.split("/")) {
            if (segment.startsWith(".")) {
                return false;
            }
        }
        return normalized.startsWith("transfers/") || normalized.startsWith("_flows/");
    }

    private boolean isGitRepoInitialized(Path repoPath) {
        return Files.isDirectory(repoPath) && OfflineProperties.isGitRepoInitialized(repoPath);
    }

    private boolean isValidBranchName(String branch) {
        if (branch == null || branch.isBlank()) {
            return false;
        }
        String trimmed = branch.trim();
        if (trimmed.startsWith("-") || trimmed.contains("..") || trimmed.contains("@{") || trimmed.contains("\\")) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c) || c == '\0') {
                return false;
            }
        }
        return true;
    }

    private String stripOriginPrefix(String remoteRef) {
        return remoteRef.startsWith("origin/") ? remoteRef.substring("origin/".length()) : remoteRef;
    }

    private BranchSnapshotSummary notFound(String branch) {
        return new BranchSnapshotSummary(branch, false, null, null, null, false, false, 0, 0);
    }

    private BranchAnalyticsSnapshot notFoundAnalytics() {
        return new BranchAnalyticsSnapshot(false, 0, 0, List.of(), Map.of());
    }

    private String tryRunGit(Path repoPath, String... args) {
        List<String> command = new ArrayList<>(args.length + 3);
        command.add("git");
        command.add("-C");
        command.add(repoPath.toString());
        command.addAll(List.of(args));
        try {
            Process process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .start();
            CompletableFuture<byte[]> stdoutFuture = CompletableFuture.supplyAsync(() -> {
                try (var in = process.getInputStream()) {
                    return in.readAllBytes();
                } catch (IOException ex) {
                    return new byte[0];
                }
            });
            if (!process.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("执行 git 命令超时: " + String.join(" ", command));
            }
            String output = new String(stdoutFuture.join(), StandardCharsets.UTF_8).trim();
            return process.exitValue() == 0 ? output : null;
        } catch (IOException ex) {
            throw new IllegalStateException("执行 git 命令失败", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("执行 git 命令被中断", ex);
        }
    }
}
