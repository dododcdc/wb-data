package com.wbdata.offline.repo.service;

import com.wbdata.offline.service.OfflineFlowIndexService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Git 变更路径 → 离线任务路径归属解析器（纯无状态深模块）：
 * 将 `_flows/**`、`scripts/**`、`transfers/**` 与 `.wb-data/kestra-flows/*.yaml` 映射回所属任务 `flow.yaml`。
 */
@Slf4j
final class GitFlowAttributionResolver {

    private GitFlowAttributionResolver() {
    }

    static Map<String, String> attributeChangedPaths(Path repoPath,
                                                     Long groupId,
                                                     @Nullable String branch,
                                                     @Nullable List<String> changedPaths,
                                                     @Nullable String pushedSha,
                                                     @Nullable OfflineFlowIndexService indexService) {
        if (changedPaths == null || changedPaths.isEmpty() || pushedSha == null) {
            return Map.of();
        }
        try {
            Map<String, String> flowToSha = new LinkedHashMap<>();
            Map<String, String> flowIdCache = new HashMap<>();
            for (String path : changedPaths) {
                String flowPath = resolveFlowPathForChangedFile(
                        path, repoPath, groupId, branch, indexService, flowIdCache);
                if (flowPath != null) {
                    flowToSha.putIfAbsent(flowPath, pushedSha);
                }
            }
            return flowToSha;
        } catch (Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            log.warn("预计算推送任务归属索引失败（不影响推送）: {}", t.getMessage());
            return Map.of();
        }
    }

    static Map<String, String> mapLogOutputToFlowAttributions(@Nullable String logOutput,
                                                              Path repoPath,
                                                              Long groupId,
                                                              @Nullable String branch,
                                                              @Nullable OfflineFlowIndexService indexService) {
        if (logOutput == null || logOutput.isBlank()) {
            return Map.of();
        }
        Map<String, String> flowToSha = new LinkedHashMap<>();
        Map<String, String> flowIdCache = new HashMap<>();
        String currentSha = null;
        for (String rawLine : logOutput.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("__COMMIT__:")) {
                currentSha = line.substring("__COMMIT__:".length()).trim();
                continue;
            }
            if (currentSha == null || currentSha.isEmpty()) {
                continue;
            }
            String flowPath = resolveFlowPathForChangedFile(line, repoPath, groupId, branch, indexService, flowIdCache);
            if (flowPath != null) {
                flowToSha.putIfAbsent(flowPath, currentSha);
            }
        }
        return flowToSha;
    }

    @Nullable
    private static String resolveFlowPathForChangedFile(String changedPath,
                                                        Path repoPath,
                                                        Long groupId,
                                                        @Nullable String branch,
                                                        @Nullable OfflineFlowIndexService indexService,
                                                        Map<String, String> flowIdCache) {
        String normalized = changedPath.replace('\\', '/');
        if (normalized.startsWith("_flows/")) {
            if (normalized.endsWith("/flow.yaml") && normalized.length() > "_flows//flow.yaml".length()) {
                return normalized;
            }
            int lastSlash = normalized.lastIndexOf('/');
            if (lastSlash > "_flows".length()) {
                String dir = normalized.substring(0, lastSlash);
                String candidate = dir + "/flow.yaml";
                if (Files.isRegularFile(repoPath.resolve(candidate))) {
                    return candidate;
                }
            }
            return null;
        }
        if (normalized.startsWith("scripts/")) {
            String rest = normalized.substring("scripts/".length());
            int end = rest.lastIndexOf('/');
            while (end > 0) {
                String sub = rest.substring(0, end);
                String candidate = "_flows/" + sub + "/flow.yaml";
                if (Files.isRegularFile(repoPath.resolve(candidate))) {
                    return candidate;
                }
                end = sub.lastIndexOf('/');
            }
            return null;
        }
        String flowId = null;
        if (normalized.startsWith("transfers/")) {
            String rest = normalized.substring("transfers/".length());
            int slash = rest.indexOf('/');
            flowId = slash > 0 ? rest.substring(0, slash) : rest;
        } else if (normalized.startsWith(".wb-data/kestra-flows/") && normalized.endsWith(".yaml")) {
            flowId = normalized.substring(".wb-data/kestra-flows/".length(), normalized.length() - ".yaml".length());
        }
        if (flowId == null || flowId.isBlank()) {
            return null;
        }
        if (flowIdCache.containsKey(flowId)) {
            return flowIdCache.get(flowId);
        }
        String resolved = null;
        if (indexService != null && indexService.isEnabled()) {
            resolved = indexService.findFlowPath(groupId, branch, flowId);
        }
        if (resolved == null) {
            Path direct = repoPath.resolve("_flows").resolve(flowId).resolve("flow.yaml");
            if (Files.isRegularFile(direct)) {
                resolved = "_flows/" + flowId + "/flow.yaml";
            }
        }
        flowIdCache.put(flowId, resolved);
        return resolved;
    }
}
