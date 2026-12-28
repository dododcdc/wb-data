package com.wbdata.offline.repo.service;

import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.dto.OfflineFlowPublicationItem;
import com.wbdata.offline.dto.OfflineFlowVersionHistoryResponse;
import com.wbdata.offline.dto.OfflineFlowVersionItem;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import com.wbdata.offline.service.OfflineFlowIndexService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class OfflineFlowVersionService extends GitRepositoryOperations {

    private static final int MAX_CACHE_ENTRIES = 64;
    private static final int MAX_CACHED_COMMITS = 100_000;
    private static final long CACHE_TTL_MILLIS = 300_000L;

    private final OfflineFlowDocumentService flowDocumentService;
    private final OfflinePublishHistoryPort publishHistoryPort;
    private final RepoLockManager repoLockManager;
    private final Object cacheLock = new Object();
    private final Map<CommitHistoryCacheKey, CachedCommitHistory> commitHistoryCache =
            new LinkedHashMap<>(MAX_CACHE_ENTRIES, 0.75f, true);
    private final ConcurrentHashMap<CommitHistoryCacheKey, CompletableFuture<CachedCommitHistory>> inFlightHistoryLoads =
            new ConcurrentHashMap<>();
    private int totalCachedCommits = 0;

    @Nullable
    private OfflineFlowIndexService offlineFlowIndexService;

    public OfflineFlowVersionService(OfflineProperties offlineProperties,
                                     OfflineFlowDocumentService flowDocumentService,
                                     OfflinePublishHistoryPort publishHistoryPort,
                                     RepoLockManager repoLockManager) {
        super(offlineProperties);
        this.flowDocumentService = flowDocumentService;
        this.publishHistoryPort = publishHistoryPort;
        this.repoLockManager = repoLockManager;
    }

    @Autowired(required = false)
    public void setOfflineFlowIndexService(@Nullable OfflineFlowIndexService offlineFlowIndexService) {
        this.offlineFlowIndexService = offlineFlowIndexService;
    }

    public OfflineFlowVersionHistoryResponse getVersions(Long groupId, String path, boolean onlineOnly, int page, int size) {
        return getVersions(groupId, path, onlineOnly, null, page, size);
    }

    public OfflineFlowVersionHistoryResponse getVersions(Long groupId,
                                                         String path,
                                                         boolean onlineOnly,
                                                         @Nullable String keyword,
                                                         int page,
                                                         int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分页参数不合法");
        }
        String normalizedKeyword = (keyword == null || keyword.isBlank())
                ? null
                : keyword.trim().toLowerCase(Locale.ROOT);
        BranchVersionSnapshot snapshot = repoLockManager.withBranchReadLock(
                groupId,
                () -> readBranchSnapshotLocked(groupId, path, onlineOnly, page));
        return buildVersionHistoryResponse(groupId, path, snapshot, onlineOnly, normalizedKeyword, page, size);
    }

    private BranchVersionSnapshot readBranchSnapshotLocked(Long groupId, String path, boolean onlineOnly, int page) {
        Path repoPath = repoPath(groupId);
        List<String> historyPaths = historyPaths(groupId, path, repoPath);
        String branch = getCurrentBranch(repoPath);
        String headSha = resolveHeadSha(repoPath);
        boolean dirty = false;
        if (!onlineOnly && page == 1) {
            List<String> statusArgs = new ArrayList<>(List.of("-c", "core.quotepath=false",
                    "status", "--porcelain=v2", "-z", "--"));
            statusArgs.addAll(historyPaths);
            dirty = !runGitRawUtf8(repoPath, statusArgs.toArray(String[]::new)).isEmpty();
        }
        return new BranchVersionSnapshot(repoPath, historyPaths, branch == null ? "" : branch, headSha, dirty);
    }

    private OfflineFlowVersionHistoryResponse buildVersionHistoryResponse(Long groupId,
                                                                          String path,
                                                                          BranchVersionSnapshot snapshot,
                                                                          boolean onlineOnly,
                                                                          @Nullable String normalizedKeyword,
                                                                          int page,
                                                                          int size) {
        Map<String, List<OfflineFlowPublicationItem>> publications = publications(
                groupId, path, snapshot.repoPath(), snapshot.branch(), snapshot.historyPaths());
        if (onlineOnly && publications.isEmpty()) {
            return new OfflineFlowVersionHistoryResponse(snapshot.branch(), List.of(), 0, page, size, null);
        }

        CachedCommitHistory history = loadCommitHistory(
                snapshot.repoPath(), groupId, snapshot.branch(), snapshot.headSha(), snapshot.historyPaths());
        OfflineFlowVersionItem currentOnline = resolveCurrentOnlineItem(history, publications);

        long start = (long) (page - 1) * size;
        long end = start + size;
        long totalMatched = 0;
        List<OfflineFlowVersionItem> pageCommits = new ArrayList<>(size);
        for (CommitInfo commit : history.commits()) {
            List<OfflineFlowPublicationItem> commitPubs = publications.getOrDefault(commit.sha(), List.of());
            if (onlineOnly && commitPubs.isEmpty()) {
                continue;
            }
            if (normalizedKeyword != null && !matchesCommitKeyword(commit, commitPubs, normalizedKeyword)) {
                continue;
            }
            if (totalMatched >= start && totalMatched < end) {
                pageCommits.add(toVersionItem(commit, commitPubs));
            }
            totalMatched++;
        }

        List<OfflineFlowVersionItem> items = new ArrayList<>(pageCommits.size() + 1);
        if (!onlineOnly && page == 1 && (normalizedKeyword == null || matchesWorktreeKeyword(snapshot.dirty(), normalizedKeyword))) {
            items.add(new OfflineFlowVersionItem("WORKTREE", "DEVELOPMENT", null, null, null, snapshot.dirty(), List.of()));
        }
        items.addAll(pageCommits);
        return new OfflineFlowVersionHistoryResponse(
                snapshot.branch(), List.copyOf(items), totalMatched, page, size, currentOnline);
    }

    private String resolveHeadSha(Path repoPath) {
        try {
            String output = runGit(repoPath, "rev-parse", "--verify", "-q", "HEAD");
            return output == null ? "" : output.trim();
        } catch (GitException ex) {
            return "";
        }
    }

    private CachedCommitHistory loadCommitHistory(Path repoPath,
                                                    Long groupId,
                                                    String branch,
                                                    String headSha,
                                                    List<String> historyPaths) {
        if (headSha.isEmpty()) {
            return new CachedCommitHistory(List.of(), Map.of(), System.currentTimeMillis());
        }
        CommitHistoryCacheKey cacheKey = new CommitHistoryCacheKey(groupId, branch, headSha, historyPaths);
        CachedCommitHistory cached = getValidCachedHistory(cacheKey);
        if (cached != null) {
            return cached;
        }

        CompletableFuture<CachedCommitHistory> created = new CompletableFuture<>();
        CompletableFuture<CachedCommitHistory> existing = inFlightHistoryLoads.putIfAbsent(cacheKey, created);
        if (existing != null) {
            return awaitHistoryFuture(existing);
        }

        try {
            CachedCommitHistory rechecked = getValidCachedHistory(cacheKey);
            if (rechecked != null) {
                created.complete(rechecked);
                return rechecked;
            }
            List<CommitInfo> commits = readCommits(repoPath, headSha, historyPaths, false);
            Map<String, CommitInfo> commitBySha = new LinkedHashMap<>(Math.max(16, commits.size() * 4 / 3 + 1));
            for (CommitInfo commit : commits) {
                commitBySha.putIfAbsent(commit.sha(), commit);
            }
            CachedCommitHistory loaded = new CachedCommitHistory(
                    List.copyOf(commits),
                    Collections.unmodifiableMap(commitBySha),
                    System.currentTimeMillis());
            putCachedHistory(cacheKey, loaded);
            created.complete(loaded);
            return loaded;
        } catch (Throwable ex) {
            created.completeExceptionally(ex);
            if (ex instanceof RuntimeException runtimeEx) {
                throw runtimeEx;
            }
            throw new IllegalStateException(ex);
        } finally {
            inFlightHistoryLoads.remove(cacheKey, created);
        }
    }

    private CachedCommitHistory awaitHistoryFuture(CompletableFuture<CachedCommitHistory> future) {
        try {
            return future.join();
        } catch (CompletionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtimeEx) {
                throw runtimeEx;
            }
            throw new IllegalStateException(cause != null ? cause : ex);
        }
    }

    @Nullable
    private CachedCommitHistory getValidCachedHistory(CommitHistoryCacheKey key) {
        long now = System.currentTimeMillis();
        synchronized (cacheLock) {
            CachedCommitHistory cached = commitHistoryCache.get(key);
            if (cached == null) {
                return null;
            }
            if (now - cached.loadedAtMillis() > CACHE_TTL_MILLIS) {
                commitHistoryCache.remove(key);
                totalCachedCommits = Math.max(0, totalCachedCommits - cached.commits().size());
                return null;
            }
            return cached;
        }
    }

    private void putCachedHistory(CommitHistoryCacheKey key, CachedCommitHistory loaded) {
        int commitCount = loaded.commits().size();
        if (commitCount > MAX_CACHED_COMMITS) {
            return;
        }
        synchronized (cacheLock) {
            CachedCommitHistory previous = commitHistoryCache.remove(key);
            if (previous != null) {
                totalCachedCommits = Math.max(0, totalCachedCommits - previous.commits().size());
            }
            Iterator<Map.Entry<CommitHistoryCacheKey, CachedCommitHistory>> iterator = commitHistoryCache.entrySet().iterator();
            while (iterator.hasNext()
                    && (commitHistoryCache.size() >= MAX_CACHE_ENTRIES
                    || totalCachedCommits + commitCount > MAX_CACHED_COMMITS)) {
                Map.Entry<CommitHistoryCacheKey, CachedCommitHistory> eldest = iterator.next();
                iterator.remove();
                totalCachedCommits = Math.max(0, totalCachedCommits - eldest.getValue().commits().size());
            }
            commitHistoryCache.put(key, loaded);
            totalCachedCommits += commitCount;
        }
    }

    @Nullable
    private OfflineFlowVersionItem resolveCurrentOnlineItem(CachedCommitHistory history,
                                                            Map<String, List<OfflineFlowPublicationItem>> publications) {
        if (publications.isEmpty() || history.commitBySha().isEmpty()) {
            return null;
        }
        Set<String> candidateShas = new LinkedHashSet<>();
        for (Map.Entry<String, List<OfflineFlowPublicationItem>> entry : publications.entrySet()) {
            if (entry.getValue().stream().anyMatch(OfflineFlowPublicationItem::currentOnline)) {
                candidateShas.add(entry.getKey());
            }
        }
        if (candidateShas.isEmpty()) {
            return null;
        }
        if (candidateShas.size() == 1) {
            String sha = candidateShas.iterator().next();
            CommitInfo commit = history.commitBySha().get(sha);
            return commit == null ? null : toVersionItem(commit, publications.getOrDefault(sha, List.of()));
        }
        for (CommitInfo commit : history.commits()) {
            if (candidateShas.contains(commit.sha())) {
                return toVersionItem(commit, publications.getOrDefault(commit.sha(), List.of()));
            }
        }
        return null;
    }

    private OfflineFlowVersionItem toVersionItem(CommitInfo commit, List<OfflineFlowPublicationItem> publications) {
        return new OfflineFlowVersionItem(
                commit.sha(), "COMMIT", commit.message(), commit.authorName(), commit.committedAt(),
                false, publications);
    }

    private boolean matchesCommitKeyword(CommitInfo commit,
                                         List<OfflineFlowPublicationItem> publications,
                                         String normalizedKeyword) {
        if (containsIgnoreCase(commit.sha(), normalizedKeyword)
                || containsIgnoreCase(commit.message(), normalizedKeyword)
                || containsIgnoreCase(commit.authorName(), normalizedKeyword)) {
            return true;
        }
        for (OfflineFlowPublicationItem publication : publications) {
            if (publication.onlineVersion() != null) {
                String version = "v" + publication.onlineVersion();
                if (version.contains(normalizedKeyword)
                        || ("线上 " + version).contains(normalizedKeyword)
                        || ("线上" + version).contains(normalizedKeyword)) {
                    return true;
                }
            }
            if (publication.currentOnline() && "当前线上".contains(normalizedKeyword)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesWorktreeKeyword(boolean dirty, String normalizedKeyword) {
        return "worktree".contains(normalizedKeyword)
                || "当前工作区".contains(normalizedKeyword)
                || "开发版本".contains(normalizedKeyword)
                || "工作区".contains(normalizedKeyword)
                || (dirty && "未提交修改".contains(normalizedKeyword));
    }

    private boolean containsIgnoreCase(@Nullable String value, String normalizedKeyword) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(normalizedKeyword);
    }

    private Map<String, List<OfflineFlowPublicationItem>> publications(Long groupId,
                                                                       String flowPath,
                                                                       Path repoPath,
                                                                       String branch,
                                                                       List<String> historyPaths) {
        OfflinePublishHistoryPort.FlowPublishHistory indexedHistory =
                publishHistoryPort.loadFlowPublishHistory(groupId, branch, flowPath);
        if (indexedHistory != null) {
            if (indexedHistory.unindexedRecords() != null && !indexedHistory.unindexedRecords().isEmpty()) {
                for (OfflinePublishHistoryPort.PublishEntry unindexed : indexedHistory.unindexedRecords()) {
                    Map<String, String> extracted = extractRecordAttributions(repoPath, groupId, branch, unindexed);
                    publishHistoryPort.recordPublishFlows(unindexed.id(), groupId, branch, extracted);
                }
                indexedHistory = publishHistoryPort.loadFlowPublishHistory(groupId, branch, flowPath);
            }
            if (indexedHistory != null) {
                return buildIndexedPublications(indexedHistory);
            }
        }

        OfflinePublishHistoryPort.BranchPublishHistory history =
                publishHistoryPort.loadBranchPublishHistory(groupId, branch);
        OfflinePublishHistoryPort.SyncDeploymentState syncConfig = history.deploymentState();
        Map<String, List<OfflineFlowPublicationItem>> result = new LinkedHashMap<>();
        int onlineVersion = 0;
        for (OfflinePublishHistoryPort.PublishEntry record : history.records()) {
            String revision = record.beforeSha() == null
                    ? record.afterSha()
                    : record.beforeSha() + ".." + record.afterSha();
            List<CommitInfo> related = readCommits(repoPath, revision, historyPaths, true);
            if (related.isEmpty()) {
                continue;
            }
            String attributedSha = revisionTouchesTask(repoPath, record.afterSha(), historyPaths)
                    ? record.afterSha()
                    : related.getFirst().sha();
            onlineVersion++;
            boolean currentOnline = syncConfig != null
                    && "CONFIRMED".equals(syncConfig.deploymentEvidence())
                    && record.afterSha().equals(syncConfig.lastDeployedSha());
            result.computeIfAbsent(attributedSha, ignored -> new ArrayList<>())
                    .add(new OfflineFlowPublicationItem(
                            record.id(), onlineVersion, record.afterSha(), record.pushedAt(),
                            record.syncStatus(), currentOnline));
        }
        return result;
    }

    private Map<String, List<OfflineFlowPublicationItem>> buildIndexedPublications(
            OfflinePublishHistoryPort.FlowPublishHistory history) {
        OfflinePublishHistoryPort.SyncDeploymentState syncConfig = history.deploymentState();
        Map<String, List<OfflineFlowPublicationItem>> result = new LinkedHashMap<>();
        int onlineVersion = 0;
        for (OfflinePublishHistoryPort.FlowPublishEntry record : history.records()) {
            onlineVersion++;
            boolean currentOnline = syncConfig != null
                    && "CONFIRMED".equals(syncConfig.deploymentEvidence())
                    && record.afterSha().equals(syncConfig.lastDeployedSha());
            result.computeIfAbsent(record.attributedSha(), ignored -> new ArrayList<>())
                    .add(new OfflineFlowPublicationItem(
                            record.id(), onlineVersion, record.afterSha(), record.pushedAt(),
                            record.syncStatus(), currentOnline));
        }
        return result;
    }

    private Map<String, String> extractRecordAttributions(Path repoPath,
                                                          Long groupId,
                                                          @Nullable String branch,
                                                          OfflinePublishHistoryPort.PublishEntry record) {
        if (record.afterSha() == null || record.afterSha().isBlank()) {
            return Map.of();
        }
        try {
            String revision = (record.beforeSha() == null || record.beforeSha().isBlank())
                    ? record.afterSha()
                    : record.beforeSha() + ".." + record.afterSha();
            String output = runGitLong(
                    repoPath,
                    "-c", "core.quotepath=false",
                    "log", "--full-history", "--topo-order", "-m", "--first-parent", "--name-only",
                    "--format=__COMMIT__:%H",
                    revision
            );
            return GitCommandService.mapLogOutputToFlowAttributions(
                    output, repoPath, groupId, branch, offlineFlowIndexService);
        } catch (RuntimeException ex) {
            return Map.of();
        }
    }

    private boolean revisionTouchesTask(Path repoPath, String revision, List<String> paths) {
        List<String> args = new ArrayList<>(List.of("diff-tree", "--no-commit-id", "--name-only", "-r", revision, "--"));
        args.addAll(paths);
        return !runGit(repoPath, args.toArray(String[]::new)).isBlank();
    }

    List<CommitInfo> readCommits(Path repoPath, String revision, List<String> paths, boolean firstOnly) {
        List<String> args = new ArrayList<>(List.of(
                "log", "--full-history", "--topo-order", "--format=%H%x1f%an%x1f%ct%x1f%s"));
        if (firstOnly) {
            args.add("-1");
        }
        if (revision != null) {
            args.add(revision);
        }
        args.add("--");
        args.addAll(paths);
        String output = runGit(repoPath, args.toArray(String[]::new));
        if (output.isBlank()) {
            return List.of();
        }
        return output.lines().map(line -> {
            String[] parts = line.split("\\x1f", 4);
            return new CommitInfo(parts[0], parts[1], Instant.ofEpochSecond(Long.parseLong(parts[2])), parts[3]);
        }).toList();
    }

    private List<String> historyPaths(Long groupId, String flowPath, Path repoPath) {
        Path normalized = Path.of(flowPath).normalize();
        String value = normalized.toString().replace('\\', '/');
        if (normalized.isAbsolute() || value.contains("..") || !value.startsWith("_flows/") || !value.endsWith("/flow.yaml")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务路径不合法");
        }
        Path taskDirectory = normalized.getParent();
        Set<String> paths = new LinkedHashSet<>();
        String taskDirectoryValue = taskDirectory.toString().replace('\\', '/');
        String scriptTaskDirectory = taskDirectoryValue.substring("_flows/".length());
        paths.add(value);
        paths.add(taskDirectoryValue);
        paths.add("scripts/" + scriptTaskDirectory);
        paths.add("transfers/" + taskDirectory.getFileName());
        paths.addAll(flowDocumentService.resolveManagedFiles(groupId, flowPath));
        return List.copyOf(paths);
    }

    private record BranchVersionSnapshot(
            Path repoPath,
            List<String> historyPaths,
            String branch,
            String headSha,
            boolean dirty
    ) {
    }

    private record CommitHistoryCacheKey(
            Long groupId,
            String branch,
            String headSha,
            List<String> historyPaths
    ) {
    }

    private record CachedCommitHistory(
            List<CommitInfo> commits,
            Map<String, CommitInfo> commitBySha,
            long loadedAtMillis
    ) {
    }

    record CommitInfo(String sha, String authorName, Instant committedAt, String message) {
    }
}
