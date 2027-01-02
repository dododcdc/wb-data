package com.wbdata.offline.repo.service;

import com.wbdata.offline.config.OfflineProperties;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 只读 Git 修订与 Blob 批量读取器（无状态深模块，自身不加锁；由 {@link GitCommandService} 持读锁调用）：
 * 封装修订号校验、ls-tree/diff --raw 空字节流解析、批量 cat-file 读取与单文件查看。
 */
final class GitRevisionReader extends GitRepositoryOperations {

    private static final Pattern FLOW_ID_LINE_PATTERN =
            Pattern.compile("(?m)^id:\\s*[\"']?([^\\s\"'#]+)[\"']?\\s*$");

    GitRevisionReader(OfflineProperties offlineProperties) {
        super(offlineProperties);
    }

    void validateRevision(String revision) {
        if (revision == null || !revision.matches("[0-9a-fA-F]{40,64}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 提交 SHA 不合法");
        }
    }

    String normalizeAndValidateRepoFilePath(String path) {
        Path normalized = path == null ? Path.of("") : Path.of(path).normalize();
        if (normalized.isAbsolute() || normalized.toString().contains("..") || normalized.toString().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "仓库文件路径不合法");
        }
        return normalized.toString().replace('\\', '/');
    }

    List<String> listFlowFilesAtRevisionUnlocked(Path repoPath, String revision) {
        return runGit(repoPath, "ls-tree", "-r", "--name-only", revision, "--", ".wb-data/kestra-flows")
                .lines()
                .filter(path -> !path.isBlank())
                .toList();
    }

    GitCommandService.FlowDiffResult diffFlowFilesBetweenUnlocked(Path repoPath, String fromSha, String toSha) {
        byte[] rawDiff = runGitRawStdout(
                repoPath, "diff", "--raw", "-z", "--no-renames", fromSha, toSha, "--", ".wb-data/kestra-flows");
        List<GitBlobRef> upsertedRefs = new ArrayList<>();
        List<GitBlobRef> deletedRefs = new ArrayList<>();
        parseRawDiffNullSeparated(rawDiff, upsertedRefs, deletedRefs);

        Map<String, String> upsertedFlows = upsertedRefs.isEmpty() ? Map.of() : readBlobsBatch(repoPath, upsertedRefs);
        Map<String, String> deletedContents = deletedRefs.isEmpty() ? Map.of() : readBlobsBatch(repoPath, deletedRefs);
        Set<String> deletedIds = new LinkedHashSet<>();
        for (Map.Entry<String, String> entry : deletedContents.entrySet()) {
            String flowId = extractTopLevelFlowId(entry.getKey(), entry.getValue());
            if (flowId != null && !flowId.isBlank()) {
                deletedIds.add(flowId);
            }
        }
        return new GitCommandService.FlowDiffResult(upsertedFlows, Collections.unmodifiableSet(deletedIds));
    }

    Map<String, String> readFlowFilesAtRevisionUnlocked(Path repoPath, String revision) {
        byte[] treeOutput = runGitRawStdout(repoPath, "ls-tree", "-r", "-z", revision, "--", ".wb-data/kestra-flows");
        List<GitBlobRef> blobs = parseLsTreeNullSeparated(treeOutput);
        if (blobs.isEmpty()) {
            return Map.of();
        }
        return readBlobsBatch(repoPath, blobs);
    }

    String readFileAtRevisionUnlocked(Path repoPath, String revision, String relativePath) {
        return runGit(repoPath, "show", revision + ":" + relativePath);
    }

    static void parseRawDiffNullSeparated(byte[] output,
                                          List<GitBlobRef> upsertedRefs,
                                          List<GitBlobRef> deletedRefs) {
        List<String> tokens = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= output.length; i++) {
            if (i < output.length && output[i] != 0) {
                continue;
            }
            if (i > start) {
                tokens.add(new String(output, start, i - start, StandardCharsets.UTF_8));
            }
            start = i + 1;
        }
        for (int i = 0; i + 1 < tokens.size(); i += 2) {
            String meta = tokens.get(i);
            String path = tokens.get(i + 1);
            if (!meta.startsWith(":") || !path.startsWith(".wb-data/kestra-flows/")) {
                continue;
            }
            String[] parts = meta.substring(1).trim().split("\\s+");
            if (parts.length < 5) {
                continue;
            }
            String srcSha = parts[2];
            String dstSha = parts[3];
            String status = parts[4];
            if (!status.isEmpty() && status.charAt(0) == 'D') {
                if (!isZeroSha(srcSha)) {
                    deletedRefs.add(new GitBlobRef(path, srcSha));
                }
            } else if (!isZeroSha(dstSha)) {
                upsertedRefs.add(new GitBlobRef(path, dstSha));
            }
        }
    }

    static List<GitBlobRef> parseLsTreeNullSeparated(byte[] output) {
        List<GitBlobRef> refs = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= output.length; i++) {
            if (i < output.length && output[i] != 0) {
                continue;
            }
            if (i > start) {
                String entry = new String(output, start, i - start, StandardCharsets.UTF_8);
                int tabIndex = entry.indexOf('\t');
                if (tabIndex > 0) {
                    String meta = entry.substring(0, tabIndex);
                    String path = entry.substring(tabIndex + 1);
                    String[] parts = meta.split("\\s+");
                    if (parts.length == 3 && "blob".equals(parts[1]) && path.startsWith(".wb-data/kestra-flows/")) {
                        refs.add(new GitBlobRef(path, parts[2]));
                    }
                }
            }
            start = i + 1;
        }
        return refs;
    }

    static String extractTopLevelFlowId(String path, String source) {
        if (source != null) {
            Matcher matcher = FLOW_ID_LINE_PATTERN.matcher(source);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        String fileName = Path.of(path).getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private static boolean isZeroSha(String sha) {
        for (int i = 0; i < sha.length(); i++) {
            if (sha.charAt(i) != '0') {
                return false;
            }
        }
        return true;
    }

    private Map<String, String> readBlobsBatch(Path repoPath, List<GitBlobRef> blobs) {
        List<GitBatchBlobReader.BlobRequest> requests = blobs.stream()
                .map(blob -> new GitBatchBlobReader.BlobRequest(blob.path(), blob.sha()))
                .toList();
        List<String> loaded = GitBatchBlobReader.readBlobs(repoPath, requests, 30, true);
        Map<String, String> contents = new LinkedHashMap<>(blobs.size());
        for (int i = 0; i < blobs.size(); i++) {
            contents.put(blobs.get(i).path(), loaded.get(i));
        }
        return Collections.unmodifiableMap(contents);
    }

    private byte[] runGitRawStdout(Path repoPath, String... args) {
        try {
            GitProcessRunner.ExecutionResult result =
                    GitProcessRunner.execute(repoPath, false, null, null, false, 30L, args);
            if (result.exitCode() != 0) {
                throw new GitException(sanitizeGitOutput(new String(result.stderr(), StandardCharsets.UTF_8).trim(), Map.of()));
            }
            return result.stdout();
        } catch (GitProcessRunner.ExecutionFailureException ex) {
            throw switch (ex.kind()) {
                case TIMEOUT -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令执行超时");
                case INTERRUPTED -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令被中断", ex.getCause());
                case IO_ERROR -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令执行失败: " + ex.getCause().getMessage(), ex.getCause());
            };
        }
    }

    record GitBlobRef(String path, String sha) {
    }
}
