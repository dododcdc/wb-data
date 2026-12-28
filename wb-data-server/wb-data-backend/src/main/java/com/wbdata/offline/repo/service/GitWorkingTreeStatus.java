package com.wbdata.offline.repo.service;

import com.wbdata.offline.repo.dto.DirtyFlowChangeResponse;
import com.wbdata.offline.repo.dto.DirtyWorkingTreeResponse;
import com.wbdata.offline.exception.DirtyWorkingTreeException;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 脏工作树检测：把 `git status --porcelain=v2 -z` 原始输出解析成按任务 flow 归并的变更摘要，
 * 分支切换 / 合并前的清洁校验与前端提示共用同一套归并规则。
 */
class GitWorkingTreeStatus {

    void ensureClean(String nulPorcelainV2Output) {
        if (nulPorcelainV2Output == null || nulPorcelainV2Output.isEmpty()) {
            return;
        }
        List<GitPorcelainStatus.Entry> entries = GitPorcelainStatus.parse(nulPorcelainV2Output);
        boolean anyDirty = entries.stream().anyMatch(e -> e.kind() != '#');
        if (!anyDirty) {
            return;
        }
        throw new DirtyWorkingTreeException(inspect(nulPorcelainV2Output));
    }

    DirtyWorkingTreeResponse inspect(String nulPorcelainV2Output) {
        if (nulPorcelainV2Output == null || nulPorcelainV2Output.isEmpty()) {
            return new DirtyWorkingTreeResponse(List.of(), List.of(), 0, List.of());
        }
        List<GitPorcelainStatus.Entry> entries = GitPorcelainStatus.parse(nulPorcelainV2Output);
        List<GitStatusEntry> changedFiles = entries.stream()
                .filter(e -> e.kind() != '#')
                .map(e -> new GitStatusEntry(e.path(), resolveFlowStatus(e.kind() == '?' ? "??" : e.xy())))
                .filter(entry -> !entry.path().isEmpty())
                .toList();
        return summarizeDirtyWorkingTree(changedFiles);
    }

    private DirtyWorkingTreeResponse summarizeDirtyWorkingTree(List<GitStatusEntry> changedFiles) {
        Map<String, String> changedFlows = new LinkedHashMap<>();
        Set<String> rawChangedFiles = new LinkedHashSet<>();
        int otherFileCount = 0;
        for (GitStatusEntry changedFile : changedFiles) {
            rawChangedFiles.add(changedFile.path());
            String flowPath = resolveFlowPath(changedFile.path(), changedFile.flowStatus());
            if (flowPath == null) {
                otherFileCount++;
            } else {
                changedFlows.merge(flowPath, changedFile.flowStatus(), this::mergeFlowStatus);
            }
        }
        List<String> changedFlowPaths = List.copyOf(changedFlows.keySet());
        List<DirtyFlowChangeResponse> changedFlowDetails = changedFlows.entrySet().stream()
                .map(entry -> new DirtyFlowChangeResponse(entry.getKey(), entry.getValue()))
                .toList();
        return new DirtyWorkingTreeResponse(changedFlowPaths, List.copyOf(rawChangedFiles), otherFileCount, changedFlowDetails);
    }

    private String resolveFlowPath(String changedPath, String flowStatus) {
        String normalized = changedPath.replace('\\', '/');
        if ("ADDED".equals(flowStatus) && normalized.startsWith("_flows/") && normalized.endsWith("/")) {
            return normalized + "flow.yaml";
        }
        return resolveFlowPath(normalized);
    }

    /** 将 git 原始路径映射到所属任务的 flow.yaml（非 _flows/scripts 路径返回 null）。 */
    static String resolveFlowPath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return null;
        }
        String path = rawPath.replace('\\', '/');
        String[] segments = path.split("/", -1);
        if (segments.length < 2) {
            return null;
        }
        String root = segments[0];
        String fileName = segments[segments.length - 1];
        if ("_flows".equals(root)) {
            if (path.endsWith("/")) {
                return path + "flow.yaml";
            }
            if ("flow.yaml".equals(fileName)) {
                return path;
            }
            if ((".layout.json".equals(fileName)
                    || ".parameters.json".equals(fileName)
                    || ".hive-conf.json".equals(fileName))
                    && segments.length >= 3) {
                int slash = path.lastIndexOf('/');
                return path.substring(0, slash) + "/flow.yaml";
            }
            return null;
        }
        if ("scripts".equals(root) && segments.length >= 3) {
            int lastSlash = path.lastIndexOf('/');
            String scriptDir = path.substring(0, lastSlash);
            return "_flows/" + scriptDir.substring("scripts/".length()) + "/flow.yaml";
        }
        return null;
    }

    private String resolveFlowStatus(String statusCode) {
        if (statusCode.indexOf('D') >= 0) {
            return "DELETED";
        }
        if (statusCode.indexOf('A') >= 0 || statusCode.contains("?")) {
            return "ADDED";
        }
        return "MODIFIED";
    }

    private String mergeFlowStatus(String existing, String next) {
        if ("DELETED".equals(existing) || "DELETED".equals(next)) {
            return "DELETED";
        }
        if ("ADDED".equals(existing) || "ADDED".equals(next)) {
            return "ADDED";
        }
        return "MODIFIED";
    }

    private record GitStatusEntry(String path, String flowStatus) {
    }
}
