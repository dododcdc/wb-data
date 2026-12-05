package com.wbdata.offline.service;

import com.wbdata.group.dto.GroupOwnerInfo;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.offline.repo.service.RepoLockManager;

import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.entity.WbOfflineFolderIndex;
import com.wbdata.offline.repo.dto.CreateFolderRequest;
import com.wbdata.offline.repo.dto.OfflineRepoTreeChildrenResponse;
import com.wbdata.offline.repo.dto.OfflineRepoTreeNodeResponse;
import com.wbdata.offline.repo.dto.OfflineRepoTreeResponse;
import com.wbdata.offline.repo.dto.OfflineRepoTreeSearchResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class OfflineRepoTreeService {

    private static final String FLOWS_ROOT = "_flows";
    private static final int DEFAULT_SEARCH_LIMIT = 200;
    private static final int MAX_SEARCH_LIMIT = 500;

    private final OfflineProperties offlineProperties;
    private final RepoLockManager repoLockManager;
    private final OfflineKestraFlowFileService kestraFlowFileService;
    private final OfflineRecentFlowService recentFlowService;
    @Nullable
    private final OfflineFlowIndexService offlineFlowIndexService;
    @Nullable
    private GroupOwnerService groupOwnerService;
    private final OfflineFlowYamlSupport yamlSupport = new OfflineFlowYamlSupport();

    public OfflineRepoTreeService(OfflineProperties offlineProperties,
                                  RepoLockManager repoLockManager,
                                  OfflineKestraFlowFileService kestraFlowFileService) {
        this(offlineProperties, repoLockManager, kestraFlowFileService, new OfflineRecentFlowService(null), null);
    }

    public OfflineRepoTreeService(OfflineProperties offlineProperties,
                                  RepoLockManager repoLockManager,
                                  OfflineKestraFlowFileService kestraFlowFileService,
                                  OfflineRecentFlowService recentFlowService) {
        this(offlineProperties, repoLockManager, kestraFlowFileService, recentFlowService, null);
    }

    @Autowired
    public OfflineRepoTreeService(OfflineProperties offlineProperties,
                                  RepoLockManager repoLockManager,
                                  OfflineKestraFlowFileService kestraFlowFileService,
                                  OfflineRecentFlowService recentFlowService,
                                  @Nullable OfflineFlowIndexService offlineFlowIndexService) {
        this.offlineProperties = offlineProperties;
        this.repoLockManager = repoLockManager;
        this.kestraFlowFileService = kestraFlowFileService;
        this.recentFlowService = recentFlowService;
        this.offlineFlowIndexService = offlineFlowIndexService;
    }

    @Autowired(required = false)
    public void setGroupOwnerService(@Nullable GroupOwnerService groupOwnerService) {
        this.groupOwnerService = groupOwnerService;
    }

    public OfflineRepoTreeResponse getRepoTree(Long groupId, String rootName) {
        return getRepoTree(groupId, rootName, null);
    }

    public OfflineRepoTreeResponse getRepoTree(Long groupId, String rootName, Long userId) {
        if (offlineFlowIndexService != null && offlineFlowIndexService.isEnabled()) {
            offlineFlowIndexService.ensureGroupIndexed(groupId);
        }
        return repoLockManager.withBranchReadLock(groupId, () -> getRepoTreeUnlocked(groupId, rootName, userId));
    }

    public OfflineRepoTreeChildrenResponse listChildren(Long groupId,
                                                      String rootName,
                                                      @Nullable Long userId,
                                                      @Nullable String parentPath,
                                                      @Nullable String revealPath,
                                                      boolean directoriesOnly,
                                                      boolean includeRecent) {
        if (offlineFlowIndexService != null && offlineFlowIndexService.isEnabled()) {
            offlineFlowIndexService.ensureGroupIndexed(groupId);
        }
        return repoLockManager.withBranchReadLock(
                groupId,
                () -> listChildrenUnlocked(groupId, rootName, userId, parentPath, revealPath, directoriesOnly, includeRecent)
        );
    }

    public OfflineRepoTreeSearchResponse searchTree(Long groupId,
                                                  String rootName,
                                                  @Nullable Long userId,
                                                  @Nullable String keyword,
                                                  @Nullable String ownerFilter,
                                                  boolean directoriesOnly,
                                                  int limit) {
        if (offlineFlowIndexService != null && offlineFlowIndexService.isEnabled()) {
            offlineFlowIndexService.ensureGroupIndexed(groupId);
        }
        return repoLockManager.withBranchReadLock(
                groupId,
                () -> searchTreeUnlocked(groupId, rootName, keyword, ownerFilter, directoriesOnly, limit)
        );
    }

    private OfflineRepoTreeResponse getRepoTreeUnlocked(Long groupId, String rootName, Long userId) {
        if (offlineFlowIndexService != null
                && offlineFlowIndexService.isEnabled()
                && offlineFlowIndexService.isFolderIndexReady()) {
            Map<String, WbOfflineFlowIndex> indexByPath = offlineFlowIndexService.listGroupFlowMapPreIndexed(groupId);
            List<WbOfflineFolderIndex> folders = offlineFlowIndexService.listAllFoldersPreIndexed(groupId);
            Map<Long, GroupOwnerInfo> ownerMap = resolveIndexedOwners(groupId, indexByPath.values());
            OfflineRepoTreeNodeResponse root = buildTreeFromIndexedEntries(
                    groupId, rootName, folders, indexByPath.values(), ownerMap);
            List<String> recentFlowPaths = recentFlowService.listRecentFlowPaths(userId, groupId).stream()
                    .filter(path -> indexByPath.containsKey(OfflineFlowIndexService.normalizeFlowPath(path)))
                    .toList();
            return new OfflineRepoTreeResponse(groupId, root, recentFlowPaths);
        }

        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        Map<String, WbOfflineFlowIndex> indexByPath =
                (offlineFlowIndexService != null && offlineFlowIndexService.isEnabled())
                        ? offlineFlowIndexService.listGroupFlowMapPreIndexed(groupId)
                        : null;
        Map<Long, GroupOwnerInfo> ownerMap = indexByPath == null
                ? Map.of()
                : resolveIndexedOwners(groupId, indexByPath.values());
        OfflineRepoTreeNodeResponse root = OfflineRepoTreeNodeResponse.directory(
                "group-" + groupId,
                "ROOT",
                rootName,
                "",
                Files.isDirectory(repoPath) ? buildRootChildren(groupId, repoPath, indexByPath, ownerMap) : List.of()
        );
        Set<String> existingFlowPaths = new HashSet<>();
        collectFlowPaths(root, existingFlowPaths);
        List<String> recentFlowPaths = recentFlowService.listRecentFlowPaths(userId, groupId).stream()
                .filter(existingFlowPaths::contains)
                .toList();
        return new OfflineRepoTreeResponse(groupId, root, recentFlowPaths);
    }

    private OfflineRepoTreeChildrenResponse listChildrenUnlocked(Long groupId,
                                                                 String rootName,
                                                                 @Nullable Long userId,
                                                                 @Nullable String parentPath,
                                                                 @Nullable String revealPath,
                                                                 boolean directoriesOnly,
                                                                 boolean includeRecent) {
        String normalizedParent = normalizeDirectoryPath(parentPath);
        Set<String> dirsToLoad = new LinkedHashSet<>();
        dirsToLoad.add(normalizedParent);
        if (revealPath != null && !revealPath.isBlank()) {
            dirsToLoad.addAll(collectRevealAncestorDirs(revealPath));
        }

        Map<String, List<OfflineRepoTreeNodeResponse>> childrenByParent = new LinkedHashMap<>();
        List<String> recentFlowPaths = List.of();

        if (offlineFlowIndexService != null
                && offlineFlowIndexService.isEnabled()
                && offlineFlowIndexService.isFolderIndexReady()) {
            Map<String, List<WbOfflineFolderIndex>> foldersByDir = new LinkedHashMap<>();
            Map<String, List<WbOfflineFlowIndex>> flowsByDir = new LinkedHashMap<>();
            List<String> allFolderPaths = new ArrayList<>();
            List<WbOfflineFlowIndex> allFlows = new ArrayList<>();

            for (String dir : dirsToLoad) {
                List<WbOfflineFolderIndex> dirFolders = offlineFlowIndexService.listFoldersByParentDirPreIndexed(groupId, dir);
                foldersByDir.put(dir, dirFolders);
                for (WbOfflineFolderIndex folder : dirFolders) {
                    if (folder.getFolderPath() != null && !folder.getFolderPath().isBlank()) {
                        allFolderPaths.add(folder.getFolderPath());
                    }
                }
                if (!directoriesOnly) {
                    List<WbOfflineFlowIndex> dirFlows = offlineFlowIndexService.listFlowsByParentDirPreIndexed(groupId, dir);
                    flowsByDir.put(dir, dirFlows);
                    allFlows.addAll(dirFlows);
                } else {
                    flowsByDir.put(dir, List.of());
                }
            }

            Set<String> nonEmptyFolders = directoriesOnly
                    ? offlineFlowIndexService.findNonEmptySubfolderParentsPreIndexed(groupId, allFolderPaths)
                    : offlineFlowIndexService.findNonEmptyFolderParentsPreIndexed(groupId, allFolderPaths);
            Map<Long, GroupOwnerInfo> ownerMap = resolveIndexedOwners(groupId, allFlows);

            for (String dir : dirsToLoad) {
                List<OfflineRepoTreeNodeResponse> nodes = new ArrayList<>();
                for (WbOfflineFolderIndex folder : foldersByDir.getOrDefault(dir, List.of())) {
                    String folderPath = OfflineFlowIndexService.normalizeFolderPath(folder.getFolderPath());
                    String name = folder.getName() != null && !folder.getName().isBlank()
                            ? folder.getName()
                            : OfflineFlowIndexService.extractFolderName(folderPath);
                    boolean hasChildren = nonEmptyFolders.contains(folderPath);
                    nodes.add(OfflineRepoTreeNodeResponse.directory(
                            folderPath, "DIRECTORY", name, folderPath, List.of(), hasChildren));
                }
                for (WbOfflineFlowIndex flow : flowsByDir.getOrDefault(dir, List.of())) {
                    nodes.add(flowNodeFromIndex(flow, ownerMap));
                }
                childrenByParent.put(dir, sortNodes(nodes));
            }

            if (includeRecent && userId != null) {
                List<String> rawRecent = recentFlowService.listRecentFlowPaths(userId, groupId);
                if (!rawRecent.isEmpty()) {
                    Set<String> validRecent = offlineFlowIndexService.listFlowsByPathsPreIndexed(groupId, rawRecent).stream()
                            .map(WbOfflineFlowIndex::getFlowPath)
                            .collect(Collectors.toSet());
                    recentFlowPaths = rawRecent.stream()
                            .filter(path -> validRecent.contains(OfflineFlowIndexService.normalizeFlowPath(path)))
                            .toList();
                }
            }
        } else {
            Path repoPath = offlineProperties.resolveRepoPath(groupId);
            Map<String, WbOfflineFlowIndex> indexByPath =
                    (offlineFlowIndexService != null && offlineFlowIndexService.isEnabled())
                            ? offlineFlowIndexService.listGroupFlowMapPreIndexed(groupId)
                            : null;
            Map<Long, GroupOwnerInfo> ownerMap = indexByPath == null
                    ? Map.of()
                    : resolveIndexedOwners(groupId, indexByPath.values());
            for (String dir : dirsToLoad) {
                childrenByParent.put(dir, listDiskDirectChildren(groupId, repoPath, dir, directoriesOnly, indexByPath, ownerMap));
            }
            if (includeRecent && userId != null) {
                recentFlowPaths = recentFlowService.listRecentFlowPaths(userId, groupId).stream()
                        .filter(path -> path != null && Files.isRegularFile(resolveSafePath(repoPath, path)))
                        .toList();
            }
        }

        List<OfflineRepoTreeNodeResponse> directChildren = childrenByParent.getOrDefault(normalizedParent, List.of());
        return new OfflineRepoTreeChildrenResponse(
                groupId, rootName, normalizedParent, directChildren, childrenByParent, recentFlowPaths);
    }

    private OfflineRepoTreeSearchResponse searchTreeUnlocked(Long groupId,
                                                             String rootName,
                                                             @Nullable String keyword,
                                                             @Nullable String ownerFilter,
                                                             boolean directoriesOnly,
                                                             int limit) {
        int clampedLimit = limit <= 0 ? DEFAULT_SEARCH_LIMIT : Math.min(limit, MAX_SEARCH_LIMIT);
        ParsedOwnerFilter parsedOwner = ParsedOwnerFilter.parse(ownerFilter);
        boolean hasOwnerFilter = parsedOwner.unassignedOnly() || parsedOwner.ownerUserId() != null;

        if (offlineFlowIndexService != null
                && offlineFlowIndexService.isEnabled()
                && offlineFlowIndexService.isFolderIndexReady()) {
            List<WbOfflineFlowIndex> rawFlows = directoriesOnly
                    ? List.of()
                    : offlineFlowIndexService.searchFlowsForTreePreIndexed(
                            groupId, keyword, parsedOwner.ownerUserId(), parsedOwner.unassignedOnly(), clampedLimit + 1);
            List<WbOfflineFolderIndex> rawFolders = hasOwnerFilter
                    ? List.of()
                    : offlineFlowIndexService.searchFoldersForTreePreIndexed(groupId, keyword, clampedLimit + 1);

            List<WbOfflineFlowIndex> keptFlows;
            List<WbOfflineFolderIndex> keptFolders;
            boolean truncated;
            if (directoriesOnly) {
                truncated = rawFolders.size() > clampedLimit;
                keptFlows = List.of();
                keptFolders = rawFolders.size() > clampedLimit ? rawFolders.subList(0, clampedLimit) : rawFolders;
            } else {
                int totalRaw = rawFlows.size() + rawFolders.size();
                truncated = rawFlows.size() > clampedLimit || rawFolders.size() > clampedLimit || totalRaw > clampedLimit;
                if (!truncated) {
                    keptFlows = rawFlows;
                    keptFolders = rawFolders;
                } else {
                    int reservedFolderSlots = Math.min(rawFolders.size(), Math.max(20, clampedLimit / 5));
                    int maxFlows = Math.max(0, clampedLimit - reservedFolderSlots);
                    keptFlows = rawFlows.size() > maxFlows ? rawFlows.subList(0, maxFlows) : rawFlows;
                    int remaining = Math.max(0, clampedLimit - keptFlows.size());
                    keptFolders = rawFolders.size() > remaining ? rawFolders.subList(0, remaining) : rawFolders;
                }
            }

            Map<Long, GroupOwnerInfo> ownerMap = resolveIndexedOwners(groupId, keptFlows);
            OfflineRepoTreeNodeResponse root = buildTreeFromIndexedEntries(
                    groupId, rootName, keptFolders, keptFlows, ownerMap);
            int matchCount = keptFlows.size() + keptFolders.size();
            return new OfflineRepoTreeSearchResponse(groupId, root, matchCount, truncated);
        }

        // Disk fallback when folder index is not wired (e.g. legacy unit tests).
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        Map<String, WbOfflineFlowIndex> indexByPath =
                (offlineFlowIndexService != null && offlineFlowIndexService.isEnabled())
                        ? offlineFlowIndexService.listGroupFlowMapPreIndexed(groupId)
                        : null;
        Map<Long, GroupOwnerInfo> ownerMap = indexByPath == null
                ? Map.of()
                : resolveIndexedOwners(groupId, indexByPath.values());
        List<OfflineRepoTreeNodeResponse> allRootChildren = Files.isDirectory(repoPath)
                ? buildRootChildren(groupId, repoPath, indexByPath, ownerMap)
                : List.of();
        String normalizedKeyword = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        SearchCounter counter = new SearchCounter(clampedLimit);
        List<OfflineRepoTreeNodeResponse> filtered = filterDiskTreeNodes(
                allRootChildren, normalizedKeyword, parsedOwner, directoriesOnly, counter);
        OfflineRepoTreeNodeResponse root = OfflineRepoTreeNodeResponse.directory(
                "group-" + groupId, "ROOT", rootName, "", filtered, !filtered.isEmpty());
        return new OfflineRepoTreeSearchResponse(groupId, root, counter.matches, counter.truncated);
    }

    private void collectFlowPaths(OfflineRepoTreeNodeResponse node, Set<String> flowPaths) {
        if ("FLOW".equals(node.kind()) && node.path() != null) {
            flowPaths.add(node.path());
        }
        if (node.children() != null) {
            for (OfflineRepoTreeNodeResponse child : node.children()) {
                collectFlowPaths(child, flowPaths);
            }
        }
    }

    private List<OfflineRepoTreeNodeResponse> buildRootChildren(Long groupId,
                                                                Path repoPath,
                                                                @Nullable Map<String, WbOfflineFlowIndex> indexByPath,
                                                                Map<Long, GroupOwnerInfo> ownerMap) {
        Path flowsDirectory = repoPath.resolve("_flows");
        if (!Files.isDirectory(flowsDirectory)) {
            return List.of();
        }
        return buildChildren(groupId, repoPath, flowsDirectory, true, indexByPath, ownerMap);
    }

    private List<OfflineRepoTreeNodeResponse> buildChildren(Long groupId,
                                                            Path repoRoot,
                                                            Path directory,
                                                            boolean insideFlows,
                                                            @Nullable Map<String, WbOfflineFlowIndex> indexByPath,
                                                            Map<Long, GroupOwnerInfo> ownerMap) {
        try (var stream = Files.list(directory)) {
            List<OfflineRepoTreeNodeResponse> nodes = new ArrayList<>();
            for (Path child : stream.toList()) {
                OfflineRepoTreeNodeResponse node = buildNode(groupId, repoRoot, child, insideFlows, indexByPath, ownerMap);
                if (node != null) {
                    nodes.add(node);
                }
            }
            return sortNodes(nodes);
        } catch (IOException ex) {
            throw new IllegalStateException("读取离线仓库目录树失败", ex);
        }
    }

    private OfflineRepoTreeNodeResponse buildNode(Long groupId,
                                                  Path repoRoot,
                                                  Path path,
                                                  boolean insideFlows,
                                                  @Nullable Map<String, WbOfflineFlowIndex> indexByPath,
                                                  Map<Long, GroupOwnerInfo> ownerMap) {
        String fileName = path.getFileName().toString();
        if (isHidden(fileName)) {
            return null;
        }

        String relativePath = toRelativePath(repoRoot, path);
        if (Files.isDirectory(path)) {
            if (insideFlows && isLeafFlowDirectory(path)) {
                Path flowPath = path.resolve("flow.yaml");
                String flowRelativePath = toRelativePath(repoRoot, flowPath);
                return flowNode(groupId, flowRelativePath, path.getFileName().toString(), flowPath, indexByPath, ownerMap);
            }
            return OfflineRepoTreeNodeResponse.directory(
                    relativePath,
                    "DIRECTORY",
                    fileName,
                    relativePath,
                    buildChildren(groupId, repoRoot, path, insideFlows, indexByPath, ownerMap)
            );
        }
        if (insideFlows) {
            if (!"flow.yaml".equals(fileName)) {
                return null;
            }
            return flowNode(groupId, relativePath, resolveFlowDisplayName(path), path, indexByPath, ownerMap);
        }
        return null;
    }

    private OfflineRepoTreeNodeResponse flowNode(Long groupId,
                                                 String path,
                                                 String name,
                                                 Path flowFile,
                                                 @Nullable Map<String, WbOfflineFlowIndex> indexByPath,
                                                 Map<Long, GroupOwnerInfo> ownerMap) {
        if (indexByPath != null) {
            String normalizedPath = OfflineFlowIndexService.normalizeFlowPath(path);
            WbOfflineFlowIndex indexed = indexByPath.get(normalizedPath);
            if (indexed != null) {
                return toFlowTreeNode(path, name, indexed, ownerMap);
            }
        }
        try {
            String content = Files.readString(flowFile, StandardCharsets.UTF_8);
            if (indexByPath != null && offlineFlowIndexService != null) {
                offlineFlowIndexService.onFlowSaved(groupId, path, content, flowFile);
            }
            OfflineFlowYamlSupport.FlowIndexMetadata meta = yamlSupport.parseIndexMetadata(content);
            Long ownerUserId = meta.ownerUserId();
            GroupOwnerInfo ownerInfo = resolveSingleOwner(groupId, ownerUserId, ownerMap);
            var schedule = meta.schedule();
            String scheduleState = schedule == null ? "NONE" : schedule.enabled() ? "ENABLED" : "DISABLED";
            String schedulePeriod = schedule == null || schedule.period() == null ? null : schedule.period().name();
            return new OfflineRepoTreeNodeResponse(
                    path, "FLOW", name, path, List.of(),
                    scheduleState, schedulePeriod, meta.dependencies().size(),
                    ownerUserId,
                    ownerInfo != null ? ownerInfo.effectiveName() : null,
                    ownerInfo != null ? ownerInfo.username() : null,
                    ownerInfo != null ? ownerInfo.status() : null
            );
        } catch (RuntimeException | IOException ex) {
            return new OfflineRepoTreeNodeResponse(path, "FLOW", name, path, List.of(), "NONE", null, 0);
        }
    }

    private Map<Long, GroupOwnerInfo> resolveIndexedOwners(Long groupId,
                                                           @Nullable Collection<WbOfflineFlowIndex> flows) {
        if (groupOwnerService == null || flows == null || flows.isEmpty()) {
            return Map.of();
        }
        Set<Long> ownerIds = new HashSet<>();
        for (WbOfflineFlowIndex row : flows) {
            if (row != null && row.getOwnerUserId() != null) {
                ownerIds.add(row.getOwnerUserId());
            }
        }
        return ownerIds.isEmpty() ? Map.of() : groupOwnerService.resolveOwners(groupId, ownerIds);
    }

    private OfflineRepoTreeNodeResponse flowNodeFromIndex(WbOfflineFlowIndex indexed,
                                                          Map<Long, GroupOwnerInfo> ownerMap) {
        String normalizedPath = OfflineFlowIndexService.normalizeFlowPath(indexed.getFlowPath());
        String displayName = resolveFlowDisplayNameFromPath(normalizedPath);
        return toFlowTreeNode(normalizedPath, displayName, indexed, ownerMap);
    }

    private OfflineRepoTreeNodeResponse toFlowTreeNode(String path,
                                                       String name,
                                                       WbOfflineFlowIndex indexed,
                                                       Map<Long, GroupOwnerInfo> ownerMap) {
        Long ownerUserId = indexed.getOwnerUserId();
        GroupOwnerInfo ownerInfo = ownerUserId == null ? null : ownerMap.get(ownerUserId);
        if (!OfflineFlowIndexService.PARSE_STATUS_OK.equals(indexed.getParseStatus())) {
            return new OfflineRepoTreeNodeResponse(
                    path, "FLOW", name, path, List.of(), "NONE", null, 0,
                    ownerUserId,
                    ownerInfo != null ? ownerInfo.effectiveName() : null,
                    ownerInfo != null ? ownerInfo.username() : null,
                    ownerInfo != null ? ownerInfo.status() : null
            );
        }
        String scheduleState = !Boolean.TRUE.equals(indexed.getHasSchedule())
                ? "NONE"
                : Boolean.TRUE.equals(indexed.getScheduleEnabled()) ? "ENABLED" : "DISABLED";
        int dependencyCount = indexed.getDependencyCount() == null ? 0 : indexed.getDependencyCount();
        return new OfflineRepoTreeNodeResponse(
                path, "FLOW", name, path, List.of(),
                scheduleState, indexed.getSchedulePeriod(), dependencyCount,
                ownerUserId,
                ownerInfo != null ? ownerInfo.effectiveName() : null,
                ownerInfo != null ? ownerInfo.username() : null,
                ownerInfo != null ? ownerInfo.status() : null
        );
    }

    private OfflineRepoTreeNodeResponse buildTreeFromIndexedEntries(Long groupId,
                                                                    String rootName,
                                                                    Collection<WbOfflineFolderIndex> folders,
                                                                    Collection<WbOfflineFlowIndex> flows,
                                                                    Map<Long, GroupOwnerInfo> ownerMap) {
        Map<String, TreeDirBuilder> builders = new LinkedHashMap<>();
        builders.put(FLOWS_ROOT, new TreeDirBuilder(FLOWS_ROOT, rootName));

        for (WbOfflineFolderIndex folder : folders) {
            if (folder == null || folder.getFolderPath() == null) {
                continue;
            }
            ensureBuilderDir(builders, folder.getFolderPath());
        }

        for (WbOfflineFlowIndex flow : flows) {
            if (flow == null || flow.getFlowPath() == null) {
                continue;
            }
            String parentDir = flow.getParentDir() != null && !flow.getParentDir().isBlank()
                    ? OfflineFlowIndexService.normalizeFolderPath(flow.getParentDir())
                    : OfflineFlowIndexService.extractParentDir(flow.getFlowPath());
            TreeDirBuilder parent = ensureBuilderDir(builders, parentDir);
            parent.flowChildren.add(flowNodeFromIndex(flow, ownerMap));
        }

        TreeDirBuilder rootBuilder = builders.get(FLOWS_ROOT);
        List<OfflineRepoTreeNodeResponse> rootChildren = rootBuilder.buildChildren(this);
        return OfflineRepoTreeNodeResponse.directory(
                "group-" + groupId,
                "ROOT",
                rootName,
                "",
                rootChildren,
                !rootChildren.isEmpty()
        );
    }

    private TreeDirBuilder ensureBuilderDir(Map<String, TreeDirBuilder> builders, String rawDirPath) {
        String normalized = OfflineFlowIndexService.normalizeFolderPath(rawDirPath);
        if (normalized.isEmpty() || FLOWS_ROOT.equals(normalized) || !normalized.startsWith(FLOWS_ROOT + "/")) {
            return builders.get(FLOWS_ROOT);
        }
        TreeDirBuilder existing = builders.get(normalized);
        if (existing != null) {
            return existing;
        }
        String[] parts = normalized.substring((FLOWS_ROOT + "/").length()).split("/");
        TreeDirBuilder parent = builders.get(FLOWS_ROOT);
        StringBuilder currentPath = new StringBuilder(FLOWS_ROOT);
        for (String part : parts) {
            if (part.isBlank()) {
                continue;
            }
            currentPath.append('/').append(part);
            String key = currentPath.toString();
            TreeDirBuilder next = builders.get(key);
            if (next == null) {
                next = new TreeDirBuilder(key, part);
                builders.put(key, next);
                parent.subDirs.put(key, next);
            }
            parent = next;
        }
        return parent;
    }

    private String normalizeDirectoryPath(@Nullable String parentPath) {
        if (parentPath == null || parentPath.isBlank()) {
            return FLOWS_ROOT;
        }
        String normalized = OfflineFlowIndexService.normalizeFolderPath(parentPath);
        if (normalized.isEmpty()) {
            return FLOWS_ROOT;
        }
        if (normalized.contains("..") || (!FLOWS_ROOT.equals(normalized) && !normalized.startsWith(FLOWS_ROOT + "/"))) {
            throw new IllegalArgumentException("目录路径不合法: " + parentPath);
        }
        return normalized;
    }

    private List<String> collectRevealAncestorDirs(String rawRevealPath) {
        String normalized = OfflineFlowIndexService.normalizeFolderPath(rawRevealPath);
        if (normalized.isEmpty() || normalized.contains("..")
                || (!FLOWS_ROOT.equals(normalized) && !normalized.startsWith(FLOWS_ROOT + "/"))) {
            return List.of();
        }
        String targetDir;
        if (normalized.endsWith("/flow.yaml")) {
            targetDir = OfflineFlowIndexService.extractParentDir(normalized);
        } else {
            targetDir = normalized;
        }
        if (FLOWS_ROOT.equals(targetDir)) {
            return List.of(FLOWS_ROOT);
        }
        List<String> dirs = new ArrayList<>();
        dirs.add(FLOWS_ROOT);
        String[] parts = targetDir.substring((FLOWS_ROOT + "/").length()).split("/");
        StringBuilder current = new StringBuilder(FLOWS_ROOT);
        for (String part : parts) {
            if (part.isBlank()) {
                continue;
            }
            current.append('/').append(part);
            dirs.add(current.toString());
        }
        return dirs;
    }

    private List<OfflineRepoTreeNodeResponse> listDiskDirectChildren(Long groupId,
                                                                     Path repoPath,
                                                                     String dirRelativePath,
                                                                     boolean directoriesOnly,
                                                                     @Nullable Map<String, WbOfflineFlowIndex> indexByPath,
                                                                     Map<Long, GroupOwnerInfo> ownerMap) {
        Path dirPath = repoPath.resolve(dirRelativePath).normalize();
        if (!dirPath.startsWith(repoPath) || !Files.isDirectory(dirPath)) {
            return List.of();
        }
        try (var stream = Files.list(dirPath)) {
            List<OfflineRepoTreeNodeResponse> nodes = new ArrayList<>();
            for (Path child : stream.toList()) {
                String fileName = child.getFileName().toString();
                if (isHidden(fileName)) {
                    continue;
                }
                String relPath = toRelativePath(repoPath, child);
                if (Files.isDirectory(child)) {
                    if (isLeafFlowDirectory(child)) {
                        if (!directoriesOnly) {
                            Path flowPath = child.resolve("flow.yaml");
                            nodes.add(flowNode(
                                    groupId,
                                    toRelativePath(repoPath, flowPath),
                                    fileName,
                                    flowPath,
                                    indexByPath,
                                    ownerMap));
                        }
                        continue;
                    }
                    boolean hasChildren = diskDirectoryHasChildren(child, directoriesOnly);
                    nodes.add(OfflineRepoTreeNodeResponse.directory(
                            relPath, "DIRECTORY", fileName, relPath, List.of(), hasChildren));
                } else if (!directoriesOnly && "flow.yaml".equals(fileName)) {
                    nodes.add(flowNode(groupId, relPath, resolveFlowDisplayName(child), child, indexByPath, ownerMap));
                }
            }
            return sortNodes(nodes);
        } catch (IOException ex) {
            throw new IllegalStateException("读取离线仓库目录树失败", ex);
        }
    }

    private boolean diskDirectoryHasChildren(Path directory, boolean directoriesOnly) {
        try (var stream = Files.list(directory)) {
            for (Path child : stream.toList()) {
                String fileName = child.getFileName().toString();
                if (isHidden(fileName)) {
                    continue;
                }
                if (Files.isDirectory(child)) {
                    if (directoriesOnly && isLeafFlowDirectory(child)) {
                        continue;
                    }
                    return true;
                }
                if (!directoriesOnly && "flow.yaml".equals(fileName)) {
                    return true;
                }
            }
            return false;
        } catch (IOException ex) {
            return false;
        }
    }

    private List<OfflineRepoTreeNodeResponse> filterDiskTreeNodes(List<OfflineRepoTreeNodeResponse> nodes,
                                                                    String normalizedKeyword,
                                                                    ParsedOwnerFilter ownerFilter,
                                                                    boolean directoriesOnly,
                                                                    SearchCounter counter) {
        List<OfflineRepoTreeNodeResponse> matched = new ArrayList<>();
        boolean hasOwnerFilter = ownerFilter.unassignedOnly() || ownerFilter.ownerUserId() != null;
        for (OfflineRepoTreeNodeResponse node : nodes) {
            if ("DIRECTORY".equals(node.kind())) {
                List<OfflineRepoTreeNodeResponse> childMatches = filterDiskTreeNodes(
                        node.children(), normalizedKeyword, ownerFilter, directoriesOnly, counter);
                boolean selfMatched = !hasOwnerFilter && matchesKeyword(node, normalizedKeyword);
                if (selfMatched) {
                    if (!counter.tryConsume()) {
                        if (childMatches.isEmpty()) {
                            continue;
                        }
                    }
                }
                if (selfMatched || !childMatches.isEmpty()) {
                    matched.add(OfflineRepoTreeNodeResponse.directory(
                            node.id(), node.kind(), node.name(), node.path(), childMatches, !childMatches.isEmpty()));
                }
            } else if (!directoriesOnly && "FLOW".equals(node.kind())) {
                if (matchesOwner(node, ownerFilter) && matchesKeyword(node, normalizedKeyword)) {
                    if (counter.tryConsume()) {
                        matched.add(node);
                    }
                }
            }
        }
        return sortNodes(matched);
    }

    private boolean matchesKeyword(OfflineRepoTreeNodeResponse node, String normalizedKeyword) {
        if (normalizedKeyword.isEmpty()) {
            return true;
        }
        String name = node.name() == null ? "" : node.name().toLowerCase(Locale.ROOT);
        String path = node.path() == null ? "" : node.path().toLowerCase(Locale.ROOT);
        return name.contains(normalizedKeyword) || path.contains(normalizedKeyword);
    }

    private boolean matchesOwner(OfflineRepoTreeNodeResponse node, ParsedOwnerFilter ownerFilter) {
        if (ownerFilter.unassignedOnly()) {
            return node.ownerUserId() == null;
        }
        if (ownerFilter.ownerUserId() != null) {
            return ownerFilter.ownerUserId().equals(node.ownerUserId());
        }
        return true;
    }

    private String resolveFlowDisplayNameFromPath(String flowPath) {
        String normalized = OfflineFlowIndexService.normalizeFlowPath(flowPath);
        if (normalized.endsWith("/flow.yaml")) {
            normalized = normalized.substring(0, normalized.length() - "/flow.yaml".length());
        }
        int lastSlash = normalized.lastIndexOf('/');
        String candidate = lastSlash >= 0 ? normalized.substring(lastSlash + 1) : normalized;
        if (candidate.isBlank() || FLOWS_ROOT.equals(candidate)) {
            int slash = flowPath.lastIndexOf('/');
            String fileName = slash >= 0 ? flowPath.substring(slash + 1) : flowPath;
            return stripExtension(fileName);
        }
        return candidate;
    }

    private record ParsedOwnerFilter(@Nullable Long ownerUserId, boolean unassignedOnly) {
        private static ParsedOwnerFilter parse(@Nullable String raw) {
            if (raw == null || raw.isBlank() || "ALL".equalsIgnoreCase(raw.trim())) {
                return new ParsedOwnerFilter(null, false);
            }
            String trimmed = raw.trim();
            if ("UNASSIGNED".equalsIgnoreCase(trimmed)) {
                return new ParsedOwnerFilter(null, true);
            }
            try {
                return new ParsedOwnerFilter(Long.parseLong(trimmed), false);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("非法的负责人过滤条件: " + raw);
            }
        }
    }

    private static final class SearchCounter {
        private final int limit;
        private int matches = 0;
        private boolean truncated = false;

        private SearchCounter(int limit) {
            this.limit = limit;
        }

        private boolean tryConsume() {
            if (matches >= limit) {
                truncated = true;
                return false;
            }
            matches++;
            return true;
        }
    }

    private static final class TreeDirBuilder {
        private final String path;
        private final String name;
        private final Map<String, TreeDirBuilder> subDirs = new LinkedHashMap<>();
        private final List<OfflineRepoTreeNodeResponse> flowChildren = new ArrayList<>();

        private TreeDirBuilder(String path, String name) {
            this.path = path;
            this.name = name;
        }

        private List<OfflineRepoTreeNodeResponse> buildChildren(OfflineRepoTreeService service) {
            List<OfflineRepoTreeNodeResponse> children = new ArrayList<>(subDirs.size() + flowChildren.size());
            for (TreeDirBuilder subDir : subDirs.values()) {
                List<OfflineRepoTreeNodeResponse> subChildren = subDir.buildChildren(service);
                children.add(OfflineRepoTreeNodeResponse.directory(
                        subDir.path, "DIRECTORY", subDir.name, subDir.path, subChildren, !subChildren.isEmpty()));
            }
            children.addAll(flowChildren);
            return service.sortNodes(children);
        }
    }

    @Nullable
    private GroupOwnerInfo resolveSingleOwner(Long groupId,
                                              @Nullable Long ownerUserId,
                                              Map<Long, GroupOwnerInfo> ownerMap) {
        if (ownerUserId == null) {
            return null;
        }
        GroupOwnerInfo cached = ownerMap.get(ownerUserId);
        if (cached != null || groupOwnerService == null) {
            return cached;
        }
        return groupOwnerService.resolveOwners(groupId, List.of(ownerUserId)).get(ownerUserId);
    }

    private boolean isLeafFlowDirectory(Path directory) {
        Path flowPath = directory.resolve("flow.yaml");
        if (!Files.isRegularFile(flowPath)) {
            return false;
        }
        try (var stream = Files.list(directory)) {
            return stream
                    .map(path -> path.getFileName().toString())
                    .filter(name -> !isHidden(name))
                    .allMatch("flow.yaml"::equals);
        } catch (IOException ex) {
            throw new IllegalStateException("读取离线仓库目录树失败", ex);
        }
    }

    private List<OfflineRepoTreeNodeResponse> sortNodes(List<OfflineRepoTreeNodeResponse> nodes) {
        return nodes.stream()
                .sorted(Comparator
                        .comparingInt(this::kindOrder)
                        .thenComparing(OfflineRepoTreeNodeResponse::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    private int kindOrder(OfflineRepoTreeNodeResponse node) {
        return switch (node.kind()) {
            case "DIRECTORY" -> 0;
            case "FLOW" -> 1;
            default -> 2;
        };
    }

    private String toRelativePath(Path repoRoot, Path path) {
        return repoRoot.relativize(path).toString().replace('\\', '/');
    }

    private boolean isHidden(String name) {
        return name.startsWith(".");
    }

    private String resolveFlowDisplayName(Path flowFile) {
        Path parent = flowFile.getParent();
        if (parent == null || parent.getFileName() == null) {
            return stripExtension(flowFile.getFileName().toString());
        }
        String parentName = parent.getFileName().toString();
        if (parentName.isBlank() || "_flows".equals(parentName)) {
            return stripExtension(flowFile.getFileName().toString());
        }
        return parentName;
    }

    private String stripExtension(String fileName) {
        int dotIndex = fileName.lastIndexOf('.');
        return dotIndex > 0 ? fileName.substring(0, dotIndex) : fileName;
    }

    public void createFolder(CreateFolderRequest request) {
        repoLockManager.withBranchWriteLock(request.groupId(), () -> createFolderUnlocked(request));
    }

    private void createFolderUnlocked(CreateFolderRequest request) {
        Path repoPath = offlineProperties.resolveRepoPath(request.groupId());
        Path folderPath = repoPath.resolve(request.path()).normalize();
        if (!folderPath.startsWith(repoPath)) {
            throw new IllegalArgumentException("文件夹路径不合法");
        }
        OfflineRecentFlowService.assertNotReservedRootPath(repoPath, folderPath);
        try {
            Files.createDirectories(folderPath);
            // Create .gitkeep inside the new folder so Git tracks it
            Path gitkeep = folderPath.resolve(".gitkeep");
            if (!Files.exists(gitkeep)) {
                Files.writeString(gitkeep, "");
            }
        } catch (IOException ex) {
            throw new IllegalStateException("创建文件夹失败", ex);
        }
        if (offlineFlowIndexService != null) {
            offlineFlowIndexService.onFolderCreated(request.groupId(), request.path());
        }
    }

    public void deleteFolder(Long groupId, String path) {
        repoLockManager.withBranchWriteLock(groupId, () -> deleteFolderUnlocked(groupId, path));
    }

    private void deleteFolderUnlocked(Long groupId, String path) {
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        Path targetPath = resolveSafePath(repoPath, path);

        if (targetPath.equals(repoPath)) {
            throw new IllegalArgumentException("不能删除根目录");
        }

        try {
            // Delete in _flows
            if (Files.exists(targetPath)) {
                deleteDirectory(targetPath);
            }

            // Delete in scripts/
            if (path != null && path.startsWith("_flows")) {
                String relativeSubPath = path.substring("_flows".length());
                if (relativeSubPath.startsWith("/")) relativeSubPath = relativeSubPath.substring(1);

                if (!relativeSubPath.isEmpty()) {
                    Path scriptsPath = repoPath.resolve("scripts").resolve(relativeSubPath).normalize();
                    if (Files.exists(scriptsPath) && scriptsPath.startsWith(repoPath.resolve("scripts"))) {
                        deleteDirectory(scriptsPath);
                    }
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("删除文件夹失败", ex);
        }
        if (offlineFlowIndexService != null) {
            offlineFlowIndexService.onFolderDeleted(groupId, path);
        }
        recentFlowService.onFolderDeleted(groupId, path);
    }

    public void moveFolder(Long groupId, String path, String newPath) {
        repoLockManager.withBranchWriteLock(groupId, () -> moveFolderUnlocked(groupId, path, newPath));
    }

    private void moveFolderUnlocked(Long groupId, String path, String newPath) {
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        Path oldPath = OfflineRepoPaths.resolveDirectory(repoPath, path);
        Path targetPath = OfflineRepoPaths.resolveDirectory(repoPath, newPath);
        try {
            Set<Path> conflictingMirrors = (offlineFlowIndexService != null
                    && offlineFlowIndexService.isEnabled()
                    && offlineFlowIndexService.isGroupBranchIndexed(groupId))
                    ? OfflineRepoPaths.resolveIndexedConflictingMirrors(
                            repoPath,
                            oldPath,
                            targetPath,
                            kestraFlowFileService,
                            flowIds -> offlineFlowIndexService.findFlowPathsByFlowIds(groupId, flowIds))
                    : null;
            OfflineRepoPaths.moveDirectory(repoPath, oldPath, targetPath, false, kestraFlowFileService, conflictingMirrors);
        } catch (IOException ex) {
            throw new IllegalStateException("移动文件夹失败", ex);
        }
        if (offlineFlowIndexService != null) {
            offlineFlowIndexService.onFolderMoved(groupId, path, newPath, repoPath);
        }
        recentFlowService.onFolderMoved(groupId, path, newPath);
    }

    private Path resolveSafePath(Path repoPath, String path) {
        if (path == null || path.isBlank()) {
            return repoPath;
        }
        Path resolved = repoPath.resolve(path).normalize();
        if (!resolved.startsWith(repoPath)) {
            throw new IllegalArgumentException("非法路径");
        }
        return resolved;
    }

    private void deleteDirectory(Path dir) throws IOException {
        try (var stream = Files.walk(dir)) {
            var files = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path file : files) {
                Files.delete(file);
            }
        }
    }
}
