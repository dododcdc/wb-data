package com.wbdata.git.service;

import com.wbdata.git.entity.WbGitSyncConfig;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

public final class GitSyncFlowSourceBuilder {
    static final String SYSTEM_NAMESPACE = "system";

    private static final int KESTRA_IDENTIFIER_MAX_LENGTH = 150;
    private static final String DEFAULT_INTERNAL_TOKEN_ENV = "WB_DATA_INTERNAL_TOKEN";
    private static final Pattern HASH_SUFFIX_PATTERN = Pattern.compile(".*-[a-f0-9]{8}$");
    private static final Pattern TOKEN_ENV_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_.-]*$");

    private GitSyncFlowSourceBuilder() {
    }

    /** 运行时命名空间推导：g<groupId>-<branch>，与依赖闸门 WaitUpstream 的推导保持一致。 */
    public static String buildKestraNamespace(Long groupId, String branch) {
        return boundedIdentifier("g" + groupId + "-", branch);
    }

    public static String buildSyncFlowId(Long groupId, String branch) {
        return boundedIdentifier("sync-flows-g" + groupId + "-", branch);
    }

    static String buildSyncFlowSource(WbGitSyncConfig config,
                                      String syncCron,
                                      String internalBaseUrl,
                                      String internalTokenEnv) {
        Long groupId = config.getGroupId();
        String branch = config.getBranch();
        String envCode = config.getEnvCode() != null && !config.getEnvCode().isBlank()
                ? config.getEnvCode().trim()
                : ("main".equals(branch) ? "prod" : "dev");
        String namespace = buildKestraNamespace(groupId, branch);
        String syncFlowId = buildSyncFlowId(groupId, branch);
        boolean disabled = !Boolean.TRUE.equals(config.getEnabled());
        String effectiveTokenEnv = internalTokenEnv == null || internalTokenEnv.isBlank()
                ? DEFAULT_INTERNAL_TOKEN_ENV
                : internalTokenEnv.trim();
        if (!TOKEN_ENV_PATTERN.matcher(effectiveTokenEnv).matches()) {
            throw new IllegalArgumentException("Invalid internal token env name: " + effectiveTokenEnv);
        }
        String internalBaseUrlLine = internalBaseUrl == null || internalBaseUrl.isBlank()
                ? ""
                : "    internalBaseUrl: \"" + yamlDoubleQuoted(internalBaseUrl.trim()) + "\"\n";

        return """
                id: %s
                namespace: system
                description: "Auto-sync wb-data group %s branch %s"
                concurrency:
                  limit: 1
                  behavior: QUEUE
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "%s"
                    disabled: %s
                tasks:
                  - id: resolve_git
                    type: io.wbdata.kestra.core.ResolveGitCredentials
                    groupId: %s
                %s    internalToken: "{{ secret('%s') }}"
                  - id: resolve_start
                    type: io.wbdata.kestra.core.GitRemoteRevision
                    url: "{{ outputs.resolve_git.repositoryUrl }}"
                    branch: "%s"
                    username: "{{ outputs.resolve_git.username }}"
                    password: "{{ outputs.resolve_git.token }}"
                  - id: sync_incremental
                    type: io.wbdata.kestra.core.IncrementalGitSync
                    url: "{{ outputs.resolve_git.repositoryUrl }}"
                    branch: "%s"
                    username: "{{ outputs.resolve_git.username }}"
                    password: "{{ outputs.resolve_git.token }}"
                    targetNamespace: %s
                    flowsDirectory: .wb-data/kestra-flows
                    deleteOrphans: true
                  - id: sync_env_kv
                    type: io.kestra.plugin.core.kv.Set
                    namespace: %s
                    key: wbdata_env
                    value: "%s"
                    kvType: STRING
                    overwrite: true
                  - id: resolve_end
                    type: io.wbdata.kestra.core.GitRemoteRevision
                    url: "{{ outputs.resolve_git.repositoryUrl }}"
                    branch: "%s"
                    username: "{{ outputs.resolve_git.username }}"
                    password: "{{ outputs.resolve_git.token }}"
                outputs:
                  - id: start_sha
                    type: STRING
                    value: "{{ outputs.resolve_start.sha | default('') }}"
                  - id: end_sha
                    type: STRING
                    value: "{{ outputs.resolve_end.sha | default('') }}"
                  - id: sync_mode
                    type: STRING
                    value: "{{ outputs.sync_incremental.mode | default('') }}"
                  - id: previous_sha
                    type: STRING
                    value: "{{ outputs.sync_incremental.previousSha | default('') }}"
                """.formatted(
                syncFlowId,
                groupId,
                yamlDoubleQuoted(branch),
                yamlDoubleQuoted(syncCron),
                disabled,
                groupId,
                internalBaseUrlLine,
                effectiveTokenEnv,
                yamlDoubleQuoted(branch),
                yamlDoubleQuoted(branch),
                namespace,
                namespace,
                yamlDoubleQuoted(envCode),
                yamlDoubleQuoted(branch)
        );
    }

    private static String boundedIdentifier(String prefix, String branch) {
        String rawBranch = branch == null ? "" : branch;
        String slug = slugBranch(rawBranch);
        boolean lossySlug = !slug.equals(rawBranch);
        if (!lossySlug
                && !HASH_SUFFIX_PATTERN.matcher(slug).matches()
                && (prefix + slug).length() <= KESTRA_IDENTIFIER_MAX_LENGTH) {
            return prefix + slug;
        }
        String hash = sha256Hex(rawBranch).substring(0, 8);
        int slugMaxLength = KESTRA_IDENTIFIER_MAX_LENGTH - prefix.length() - hash.length() - 1;
        if (slugMaxLength <= 0) {
            throw new IllegalStateException("Kestra 标识前缀过长");
        }
        String truncated = slug.substring(0, Math.min(slug.length(), slugMaxLength)).replaceAll("-+$", "");
        if (truncated.isBlank()) {
            truncated = "branch";
        }
        return prefix + truncated + "-" + hash;
    }

    private static String slugBranch(String branch) {
        String slug = (branch == null || branch.isBlank() ? "branch" : branch)
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("-+", "-")
                .replaceAll("^-|-$", "");
        return slug.isBlank() ? "branch" : slug;
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("计算分支哈希失败", ex);
        }
    }

    private static String yamlDoubleQuoted(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20 || c == 0x7f) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
