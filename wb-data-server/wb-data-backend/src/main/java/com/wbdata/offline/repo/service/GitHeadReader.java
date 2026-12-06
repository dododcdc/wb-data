package com.wbdata.offline.repo.service;

import org.springframework.lang.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 直接通过 NIO 读取 `.git/HEAD`、loose refs 与 `packed-refs` 解析当前分支和 HEAD 提交，
 * 避免在热路径上派生 `git` 子进程或触发全量工作区 `git status`。
 */
public final class GitHeadReader {

    private static final String REF_PREFIX = "ref:";
    private static final String REFS_HEADS_PREFIX = "refs/heads/";
    private static final String GITDIR_PREFIX = "gitdir:";
    private static final Pattern HEX_OID_PATTERN = Pattern.compile("^[0-9a-fA-F]{40,64}$");

    private GitHeadReader() {
    }

    @Nullable
    public static String readBranch(@Nullable Path repoPath) {
        Path gitDir = resolveGitDir(repoPath);
        if (gitDir == null) {
            return null;
        }
        String head = readTrimmedString(gitDir.resolve("HEAD"));
        if (head == null || !head.startsWith(REF_PREFIX)) {
            return null;
        }
        String refName = head.substring(REF_PREFIX.length()).trim();
        if (!refName.startsWith(REFS_HEADS_PREFIX)) {
            return null;
        }
        String branch = refName.substring(REFS_HEADS_PREFIX.length()).trim();
        return branch.isEmpty() ? null : branch;
    }

    @Nullable
    public static String readHeadCommit(@Nullable Path repoPath) {
        Path gitDir = resolveGitDir(repoPath);
        if (gitDir == null) {
            return null;
        }
        String head = readTrimmedString(gitDir.resolve("HEAD"));
        if (head == null) {
            return null;
        }
        if (!head.startsWith(REF_PREFIX)) {
            return isHexOid(head) ? head : null;
        }
        String refName = head.substring(REF_PREFIX.length()).trim();
        if (refName.isEmpty()) {
            return null;
        }
        Path commonGitDir = resolveCommonGitDir(gitDir);
        String loose = readTrimmedString(gitDir.resolve(refName));
        if (isHexOid(loose)) {
            return loose;
        }
        if (!commonGitDir.equals(gitDir)) {
            String sharedLoose = readTrimmedString(commonGitDir.resolve(refName));
            if (isHexOid(sharedLoose)) {
                return sharedLoose;
            }
        }
        return readPackedRef(commonGitDir.resolve("packed-refs"), refName);
    }

    @Nullable
    public static String readBranchCommit(@Nullable Path repoPath, @Nullable String branch) {
        if (branch == null || branch.isBlank()) {
            return null;
        }
        Path gitDir = resolveGitDir(repoPath);
        if (gitDir == null) {
            return null;
        }
        Path commonGitDir = resolveCommonGitDir(gitDir);
        String refName = REFS_HEADS_PREFIX + branch.trim();
        String loose = readTrimmedString(commonGitDir.resolve(refName));
        if (isHexOid(loose)) {
            return loose;
        }
        String packed = readPackedRef(commonGitDir.resolve("packed-refs"), refName);
        if (packed != null) {
            return packed;
        }
        String remoteRef = "refs/remotes/origin/" + branch.trim();
        String remoteLoose = readTrimmedString(commonGitDir.resolve(remoteRef));
        if (isHexOid(remoteLoose)) {
            return remoteLoose;
        }
        return readPackedRef(commonGitDir.resolve("packed-refs"), remoteRef);
    }

    @Nullable
    private static Path resolveGitDir(@Nullable Path repoPath) {
        if (repoPath == null) {
            return null;
        }
        Path dotGit = repoPath.resolve(".git");
        if (Files.isDirectory(dotGit)) {
            return dotGit;
        }
        if (Files.isRegularFile(dotGit)) {
            try {
                List<String> lines = Files.readAllLines(dotGit, StandardCharsets.UTF_8);
                for (String line : lines) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith(GITDIR_PREFIX)) {
                        String rawTarget = trimmed.substring(GITDIR_PREFIX.length()).trim();
                        if (rawTarget.isEmpty()) {
                            return null;
                        }
                        Path target = Path.of(rawTarget);
                        Path resolved = target.isAbsolute() ? target : repoPath.resolve(target).normalize();
                        return Files.isDirectory(resolved) ? resolved : null;
                    }
                }
            } catch (IOException ex) {
                return null;
            }
        }
        return null;
    }

    private static Path resolveCommonGitDir(Path gitDir) {
        Path commonDirFile = gitDir.resolve("commondir");
        if (!Files.isRegularFile(commonDirFile)) {
            return gitDir;
        }
        String raw = readTrimmedString(commonDirFile);
        if (raw == null || raw.isEmpty()) {
            return gitDir;
        }
        Path target = Path.of(raw);
        Path resolved = target.isAbsolute() ? target : gitDir.resolve(target).normalize();
        return Files.isDirectory(resolved) ? resolved : gitDir;
    }

    @Nullable
    private static String readPackedRef(Path packedRefsPath, String refName) {
        if (!Files.isRegularFile(packedRefsPath)) {
            return null;
        }
        try {
            List<String> lines = Files.readAllLines(packedRefsPath, StandardCharsets.UTF_8);
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("^")) {
                    continue;
                }
                int spaceIdx = trimmed.indexOf(' ');
                if (spaceIdx <= 0) {
                    continue;
                }
                String oid = trimmed.substring(0, spaceIdx).trim();
                String targetRef = trimmed.substring(spaceIdx + 1).trim();
                if (refName.equals(targetRef) && isHexOid(oid)) {
                    return oid;
                }
            }
        } catch (IOException ex) {
            return null;
        }
        return null;
    }

    @Nullable
    private static String readTrimmedString(Path path) {
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try {
            String content = Files.readString(path, StandardCharsets.UTF_8).trim();
            return content.isEmpty() ? null : content;
        } catch (IOException ex) {
            return null;
        }
    }

    private static boolean isHexOid(@Nullable String value) {
        return value != null && HEX_OID_PATTERN.matcher(value).matches();
    }
}
