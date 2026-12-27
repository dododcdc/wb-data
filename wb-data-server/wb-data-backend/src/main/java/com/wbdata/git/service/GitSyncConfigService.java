package com.wbdata.git.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wbdata.environment.entity.WbRuntimeEnvironment;
import com.wbdata.environment.service.RuntimeEnvironmentService;
import com.wbdata.git.dto.AddAllGitSyncConfigsResponse;
import com.wbdata.git.dto.GitSyncConfigListResponse;
import com.wbdata.git.dto.GitSyncConfigResponse;
import com.wbdata.git.dto.TriggerGitSyncResponse;
import com.wbdata.git.entity.WbGitConfig;
import com.wbdata.git.entity.WbGitSyncConfig;
import com.wbdata.git.mapper.WbGitSyncConfigMapper;
import com.wbdata.offline.config.OfflineKestraProperties;
import com.wbdata.offline.config.OfflineTransferProperties;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.repo.service.GitCommandService;
import com.wbdata.offline.repo.service.GitRepoPushedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class GitSyncConfigService {
    private static final String SYSTEM_NAMESPACE = GitSyncFlowSourceBuilder.SYSTEM_NAMESPACE;
    private static final String MAIN_BRANCH = "main";
    private static final String KV_ENV_KEY = "wbdata_env";

    private final WbGitSyncConfigMapper syncConfigMapper;
    private final OfflinePublishRecordService publishRecordService;
    private final GitConfigService gitConfigService;
    private final GitCommandService gitCommandService;
    private final KestraClient kestraClient;
    private final OfflineKestraProperties kestraProperties;
    private final GitSyncProperties syncProperties;
    private final OfflineTransferProperties transferProperties;
    @Nullable
    private RuntimeEnvironmentService runtimeEnvironmentService;

    @Autowired(required = false)
    public void setRuntimeEnvironmentService(@Nullable RuntimeEnvironmentService runtimeEnvironmentService) {
        this.runtimeEnvironmentService = runtimeEnvironmentService;
    }

    public List<GitSyncConfigResponse> listConfigs(Long groupId) {
        List<WbGitSyncConfig> configs = syncConfigMapper.selectList(groupQuery(groupId));
        Map<String, String> envNames = resolveEnvNames();
        return configs.stream().map(cfg -> toResponse(cfg, envNames)).toList();
    }

    public GitSyncConfigListResponse list(Long groupId) {
        return list(groupId, true);
    }

    public GitSyncConfigListResponse list(Long groupId, boolean includeBranches) {
        List<GitSyncConfigResponse> configs = listConfigs(groupId);
        List<String> availableBranches = includeBranches
                ? knownBranches(groupId).stream().toList()
                : List.of();
        return new GitSyncConfigListResponse(
                configs,
                availableBranches,
                syncProperties.getSyncCron()
        );
    }

    public List<GitSyncConfigResponse> listEnabledSyncConfigs(Long groupId) {
        Map<String, String> envNames = resolveEnvNames();
        return syncConfigMapper.selectList(new LambdaQueryWrapper<WbGitSyncConfig>()
                        .eq(WbGitSyncConfig::getGroupId, groupId)
                        .eq(WbGitSyncConfig::getEnabled, true)
                        .orderByAsc(WbGitSyncConfig::getBranch))
                .stream()
                .map(cfg -> toResponse(cfg, envNames))
                .toList();
    }

    public GitSyncConfigResponse create(Long groupId, String branch) {
        return create(groupId, branch, null, false);
    }

    @Transactional
    public GitSyncConfigResponse create(Long groupId, String branch, @Nullable String requestedEnvCode, boolean replaceExisting) {
        WbGitConfig gitConfig = gitConfigService.requireDecryptedConfig(groupId);
        String normalizedBranch = normalizeBranch(branch);
        ensureKnownBranch(groupId, normalizedBranch);
        String resolvedEnvCode = resolveBranchEnvCode(normalizedBranch, requestedEnvCode);

        WbGitSyncConfig existing = syncConfigMapper.selectOne(groupBranchQuery(groupId, normalizedBranch));
        if (existing != null) {
            List<WbGitSyncConfig> conflicts = findEnvConflictsToReplace(groupId, existing.getId(), resolvedEnvCode, replaceExisting);
            SyncFlowSnapshot before = snapshotConfig(existing);
            List<SyncFlowSnapshot> touchedConflicts = new ArrayList<>();
            executeWithCompensation(() -> {
                existing.setGitConfigId(gitConfig.getId());
                existing.setEnvCode(resolvedEnvCode);
                upsertSyncFlow(existing);
                if (Boolean.TRUE.equals(existing.getEnabled())) {
                    syncNamespaceEnvKv(groupId, normalizedBranch, resolvedEnvCode);
                }
                syncConfigMapper.updateById(existing);
                applyEnvExclusivity(groupId, conflicts, touchedConflicts);
            }, () -> {
                compensateExistingFlowSafely(before);
                touchedConflicts.forEach(this::compensateConflictSafely);
            });
            return toResponse(existing);
        }

        ensureNoIdentifierCollision(groupId, normalizedBranch, syncConfigMapper.selectList(groupQuery(groupId)));
        List<WbGitSyncConfig> conflicts = findEnvConflictsToReplace(groupId, null, resolvedEnvCode, replaceExisting);
        WbGitSyncConfig config = new WbGitSyncConfig();
        config.setGroupId(groupId);
        config.setGitConfigId(gitConfig.getId());
        config.setBranch(normalizedBranch);
        config.setEnvCode(resolvedEnvCode);
        config.setEnabled(true);
        SyncFlowSnapshot targetSnapshot = snapshotConfig(config);
        List<SyncFlowSnapshot> touchedConflicts = new ArrayList<>();
        executeWithCompensation(() -> {
            upsertSyncFlow(config);
            syncNamespaceEnvKv(groupId, normalizedBranch, resolvedEnvCode);
            syncConfigMapper.insert(config);
            applyEnvExclusivity(groupId, conflicts, touchedConflicts);
        }, () -> {
            compensateNewFlowSafely(targetSnapshot);
            touchedConflicts.forEach(this::compensateConflictSafely);
        });
        return toResponse(config);
    }

    public AddAllGitSyncConfigsResponse createAllKnownBranches(Long groupId) {
        WbGitConfig gitConfig = gitConfigService.requireDecryptedConfig(groupId);
        Set<String> branches = knownBranches(groupId);
        List<WbGitSyncConfig> currentConfigs = syncConfigMapper.selectList(groupQuery(groupId));
        Map<String, WbGitSyncConfig> existingByBranch = currentConfigs.stream()
                .collect(Collectors.toMap(
                        WbGitSyncConfig::getBranch,
                        Function.identity(),
                        (left, right) -> left,
                        LinkedHashMap::new
                ));

        String defaultDebugEnv = defaultDebugEnvCode();
        boolean hasActiveDefaultDebug = currentConfigs.stream()
                .anyMatch(cfg -> Boolean.TRUE.equals(cfg.getEnabled())
                        && defaultDebugEnv.equals(effectiveEnvCode(cfg)));

        int created = 0;
        int existing = 0;
        List<WbGitSyncConfig> accumulatedConfigs = new ArrayList<>(currentConfigs);
        for (String branch : branches) {
            WbGitSyncConfig config = existingByBranch.get(branch);
            if (config != null) {
                existing++;
                SyncFlowSnapshot before = snapshotConfig(config);
                executeWithCompensation(() -> {
                    config.setGitConfigId(gitConfig.getId());
                    if (config.getEnvCode() == null || config.getEnvCode().isBlank()) {
                        config.setEnvCode(MAIN_BRANCH.equals(branch) ? RuntimeEnvironmentService.PROD_CODE : defaultDebugEnv);
                    }
                    upsertSyncFlow(config);
                    if (Boolean.TRUE.equals(config.getEnabled())) {
                        syncNamespaceEnvKv(groupId, branch, effectiveEnvCode(config));
                    }
                    syncConfigMapper.updateById(config);
                }, () -> compensateExistingFlowSafely(before));
                continue;
            }
            ensureNoIdentifierCollision(groupId, branch, accumulatedConfigs);
            boolean shouldEnable;
            String envCode;
            if (MAIN_BRANCH.equals(branch)) {
                envCode = RuntimeEnvironmentService.PROD_CODE;
                shouldEnable = true;
            } else {
                envCode = defaultDebugEnv;
                shouldEnable = RuntimeEnvironmentService.DEFAULT_DEV_CODE.equals(branch) && !hasActiveDefaultDebug;
                if (shouldEnable) {
                    hasActiveDefaultDebug = true;
                }
            }
            WbGitSyncConfig newConfig = new WbGitSyncConfig();
            newConfig.setGroupId(groupId);
            newConfig.setGitConfigId(gitConfig.getId());
            newConfig.setBranch(branch);
            newConfig.setEnvCode(envCode);
            newConfig.setEnabled(shouldEnable);
            SyncFlowSnapshot targetSnapshot = snapshotConfig(newConfig);
            executeWithCompensation(() -> {
                upsertSyncFlow(newConfig);
                if (shouldEnable) {
                    syncNamespaceEnvKv(groupId, branch, envCode);
                }
                syncConfigMapper.insert(newConfig);
            }, () -> compensateNewFlowSafely(targetSnapshot));
            accumulatedConfigs.add(newConfig);
            created++;
        }

        List<WbGitSyncConfig> configs = syncConfigMapper.selectList(groupQuery(groupId));
        Map<String, String> envNames = resolveEnvNames();
        return new AddAllGitSyncConfigsResponse(
                created,
                existing,
                configs.stream().map(cfg -> toResponse(cfg, envNames)).toList()
        );
    }

    public GitSyncConfigResponse setEnabled(Long groupId, Long id, boolean enabled) {
        return setEnabled(groupId, id, enabled, false);
    }

    @Transactional
    public GitSyncConfigResponse setEnabled(Long groupId, Long id, boolean enabled, boolean replaceExisting) {
        WbGitSyncConfig config = requireConfig(groupId, id);
        gitConfigService.requireDecryptedConfig(groupId);
        String envCode = effectiveEnvCode(config);
        List<WbGitSyncConfig> conflicts = enabled
                ? findEnvConflictsToReplace(groupId, id, envCode, replaceExisting)
                : List.of();
        SyncFlowSnapshot before = snapshotConfig(config);
        List<SyncFlowSnapshot> touchedConflicts = new ArrayList<>();
        executeWithCompensation(() -> {
            config.setEnabled(enabled);
            config.setEnvCode(envCode);
            upsertSyncFlow(config);
            if (enabled) {
                syncNamespaceEnvKv(groupId, config.getBranch(), envCode);
            } else {
                cleanupNamespaceFlows(groupId, config.getBranch());
            }
            syncConfigMapper.updateById(config);
            applyEnvExclusivity(groupId, conflicts, touchedConflicts);
        }, () -> {
            compensateExistingFlowSafely(before);
            touchedConflicts.forEach(this::compensateConflictSafely);
        });
        return toResponse(config);
    }

    @Transactional
    public GitSyncConfigResponse updateEnv(Long groupId, Long id, String requestedEnvCode, boolean replaceExisting) {
        WbGitSyncConfig config = requireConfig(groupId, id);
        gitConfigService.requireDecryptedConfig(groupId);
        String nextEnvCode = resolveBranchEnvCode(config.getBranch(), requestedEnvCode);
        List<WbGitSyncConfig> conflicts = Boolean.TRUE.equals(config.getEnabled())
                ? findEnvConflictsToReplace(groupId, id, nextEnvCode, replaceExisting)
                : List.of();
        SyncFlowSnapshot before = snapshotConfig(config);
        List<SyncFlowSnapshot> touchedConflicts = new ArrayList<>();
        executeWithCompensation(() -> {
            config.setEnvCode(nextEnvCode);
            upsertSyncFlow(config);
            if (Boolean.TRUE.equals(config.getEnabled())) {
                syncNamespaceEnvKv(groupId, config.getBranch(), nextEnvCode);
            }
            syncConfigMapper.updateById(config);
            applyEnvExclusivity(groupId, conflicts, touchedConflicts);
        }, () -> {
            compensateExistingFlowSafely(before);
            touchedConflicts.forEach(this::compensateConflictSafely);
        });
        return toResponse(config);
    }

    public void delete(Long groupId, Long id) {
        WbGitSyncConfig config = requireConfig(groupId, id);
        kestraClient.deleteFlow(SYSTEM_NAMESPACE, GitSyncFlowSourceBuilder.buildSyncFlowId(groupId, config.getBranch()));
        cleanupNamespaceFlows(groupId, config.getBranch());
        syncConfigMapper.deleteById(id);
    }

    public TriggerGitSyncResponse trigger(Long groupId, Long id) {
        return triggerInternal(groupId, id, null);
    }

    private TriggerGitSyncResponse triggerInternal(Long groupId, Long id, Long publishRecordId) {
        WbGitSyncConfig config = requireConfig(groupId, id);
        if (!Boolean.TRUE.equals(config.getEnabled())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "同步配置已停用");
        }
        String syncFlowId = GitSyncFlowSourceBuilder.buildSyncFlowId(groupId, config.getBranch());
        KestraExecutionSnapshot execution;
        try {
            execution = kestraClient.createExecution(SYSTEM_NAMESPACE, syncFlowId);
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode().value() != HttpStatus.NOT_FOUND.value()) {
                throw ex;
            }
            log.warn("Kestra 同步流不存在，自动重建后重试触发: groupId={}, branch={}, syncFlowId={}",
                    groupId, config.getBranch(), syncFlowId);
            WbGitConfig gitConfig = gitConfigService.requireDecryptedConfig(groupId);
            config.setGitConfigId(gitConfig.getId());
            upsertSyncFlow(config);
            execution = kestraClient.createExecution(SYSTEM_NAMESPACE, syncFlowId);
        }
        LocalDateTime now = LocalDateTime.now();
        config.setLastSyncAt(now);
        config.setLastSyncStatus(execution.status());
        config.setLastSyncMessage(execution.id());
        syncConfigMapper.updateById(config);
        publishRecordService.markSyncExecution(publishRecordId, execution.id(), execution.status());
        return new TriggerGitSyncResponse(config.getId(), execution.id(), execution.status(), now);
    }

    public void triggerBranchAfterPush(Long publishRecordId, Long groupId, String branch) {
        WbGitSyncConfig config = syncConfigMapper.selectOne(groupBranchQuery(groupId, normalizeBranch(branch)));
        if (config == null || !Boolean.TRUE.equals(config.getEnabled())) {
            return;
        }
        try {
            triggerInternal(groupId, config.getId(), publishRecordId);
        } catch (RuntimeException ex) {
            config.setLastSyncAt(LocalDateTime.now());
            config.setLastSyncStatus("FAILED_TO_TRIGGER");
            config.setLastSyncMessage(ex.getMessage());
            syncConfigMapper.updateById(config);
            publishRecordService.markSyncTriggerFailed(publishRecordId, ex.getMessage());
        }
    }

    @EventListener
    public void handleRepoPushed(GitRepoPushedEvent event) {
        triggerBranchAfterPush(event.publishRecordId(), event.groupId(), event.branch());
    }

    private String resolveBranchEnvCode(String branch, @Nullable String requestedEnvCode) {
        if (MAIN_BRANCH.equals(branch)) {
            if (requestedEnvCode != null && !requestedEnvCode.isBlank()
                    && !RuntimeEnvironmentService.PROD_CODE.equals(requestedEnvCode.trim())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "main 分支必须绑定生产环境 (prod)");
            }
            return RuntimeEnvironmentService.PROD_CODE;
        }
        String candidate = requestedEnvCode == null || requestedEnvCode.isBlank()
                ? defaultDebugEnvCode()
                : requestedEnvCode.trim();
        if (runtimeEnvironmentService != null) {
            WbRuntimeEnvironment env = runtimeEnvironmentService.requireActive(candidate);
            if (Boolean.TRUE.equals(env.getIsProd())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅 main 分支可绑定生产环境");
            }
            return env.getCode();
        }
        if (RuntimeEnvironmentService.PROD_CODE.equals(candidate)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅 main 分支可绑定生产环境");
        }
        return candidate;
    }

    private List<WbGitSyncConfig> findEnvConflictsToReplace(Long groupId, @Nullable Long selfId, String envCode, boolean replaceExisting) {
        List<WbGitSyncConfig> activeOnEnv = syncConfigMapper.selectList(new LambdaQueryWrapper<WbGitSyncConfig>()
                .eq(WbGitSyncConfig::getGroupId, groupId)
                .eq(WbGitSyncConfig::getEnvCode, envCode)
                .eq(WbGitSyncConfig::getEnabled, true));
        if (activeOnEnv == null || activeOnEnv.isEmpty()) {
            return List.of();
        }
        List<WbGitSyncConfig> conflicts = activeOnEnv.stream()
                .filter(item -> selfId == null || !selfId.equals(item.getId()))
                .toList();
        if (conflicts.isEmpty()) {
            return List.of();
        }
        if (!replaceExisting) {
            String conflictBranches = conflicts.stream().map(WbGitSyncConfig::getBranch).collect(Collectors.joining("、"));
            String envLabel = resolveEnvName(envCode);
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "环境「" + envLabel + "」当前已有启用中的同步分支：" + conflictBranches + "。请先停用原分支或确认切换"
            );
        }
        return conflicts;
    }

    private void applyEnvExclusivity(Long groupId, List<WbGitSyncConfig> conflicts, List<SyncFlowSnapshot> touchedConflicts) {
        for (WbGitSyncConfig conflict : conflicts) {
            touchedConflicts.add(snapshotConfig(conflict));
            conflict.setEnabled(false);
            upsertSyncFlow(conflict);
            cleanupNamespaceFlows(groupId, conflict.getBranch());
            syncConfigMapper.updateById(conflict);
        }
    }

    private void syncNamespaceEnvKv(Long groupId, String branch, String envCode) {
        String namespace = GitSyncFlowSourceBuilder.buildKestraNamespace(groupId, branch);
        kestraClient.putNamespaceKv(namespace, KV_ENV_KEY, envCode);
    }

    private void cleanupNamespaceFlows(Long groupId, String branch) {
        String namespace = GitSyncFlowSourceBuilder.buildKestraNamespace(groupId, branch);
        try {
            List<String> flowIds = kestraClient.listNamespaceFlowIds(namespace);
            if (flowIds == null) {
                Map<String, String> flows = kestraClient.exportNamespaceFlowSources(namespace);
                flowIds = (flows == null || flows.isEmpty()) ? List.of() : List.copyOf(flows.keySet());
            }
            if (!flowIds.isEmpty()) {
                kestraClient.deleteFlowsBatch(namespace, flowIds);
            }
            kestraClient.deleteNamespaceKv(namespace, "wbdata_synced_sha");
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode().value() != HttpStatus.NOT_FOUND.value()) {
                log.warn("清理已停用同步分支的 Kestra Flow 失败: groupId={}, branch={}, namespace={}, reason={}",
                        groupId, branch, namespace, ex.getMessage());
            }
        } catch (RuntimeException ex) {
            log.warn("清理已停用同步分支的 Kestra Flow 失败: groupId={}, branch={}, namespace={}, reason={}",
                    groupId, branch, namespace, ex.getMessage());
        }
    }

    private SyncFlowSnapshot snapshotConfig(WbGitSyncConfig config) {
        WbGitSyncConfig copy = new WbGitSyncConfig();
        copy.setId(config.getId());
        copy.setGroupId(config.getGroupId());
        copy.setGitConfigId(config.getGitConfigId());
        copy.setBranch(config.getBranch());
        copy.setEnvCode(config.getEnvCode());
        copy.setEnabled(config.getEnabled());
        String namespace = GitSyncFlowSourceBuilder.buildKestraNamespace(config.getGroupId(), config.getBranch());
        String envKv = kestraClient.getNamespaceKv(namespace, KV_ENV_KEY);
        return new SyncFlowSnapshot(copy, envKv);
    }

    private void executeWithCompensation(Runnable action, Runnable compensation) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            try {
                compensation.run();
            } catch (RuntimeException compensationError) {
                log.warn("同步配置失败后的补偿逻辑异常: reason={}", compensationError.getMessage());
            }
            throw ex;
        }
    }

    private void compensateNewFlowSafely(SyncFlowSnapshot snapshot) {
        String syncFlowId = GitSyncFlowSourceBuilder.buildSyncFlowId(
                snapshot.config().getGroupId(), snapshot.config().getBranch());
        try {
            kestraClient.deleteFlow(SYSTEM_NAMESPACE, syncFlowId);
        } catch (RuntimeException cleanupError) {
            log.warn("同步配置失败且补偿删除 Kestra 同步流失败: syncFlowId={}, reason={}",
                    syncFlowId, cleanupError.getMessage());
        }
        restoreEnvKvSafely(snapshot);
    }

    private void compensateExistingFlowSafely(SyncFlowSnapshot snapshot) {
        WbGitSyncConfig before = snapshot.config();
        String syncFlowId = GitSyncFlowSourceBuilder.buildSyncFlowId(before.getGroupId(), before.getBranch());
        boolean flowRestored = true;
        try {
            upsertSyncFlow(before);
        } catch (RuntimeException restoreError) {
            flowRestored = false;
            log.warn("同步配置失败后恢复 Kestra 同步流失败，降级删除同步流以保证宁停勿跑: syncFlowId={}, reason={}",
                    syncFlowId, restoreError.getMessage());
        }
        restoreEnvKvSafely(snapshot);
        if (!flowRestored) {
            try {
                kestraClient.deleteFlow(SYSTEM_NAMESPACE, syncFlowId);
            } catch (RuntimeException deleteError) {
                log.warn("降级删除 Kestra 同步流仍失败: syncFlowId={}, reason={}",
                        syncFlowId, deleteError.getMessage());
            }
        }
    }

    private void compensateConflictSafely(SyncFlowSnapshot snapshot) {
        compensateExistingFlowSafely(snapshot);
        String syncFlowId = GitSyncFlowSourceBuilder.buildSyncFlowId(
                snapshot.config().getGroupId(), snapshot.config().getBranch());
        try {
            kestraClient.createExecution(SYSTEM_NAMESPACE, syncFlowId);
        } catch (RuntimeException triggerError) {
            log.warn("恢复冲突同步分支后触发重新同步失败，将由原定时调度补偿: syncFlowId={}, reason={}",
                    syncFlowId, triggerError.getMessage());
        }
    }

    private void restoreEnvKvSafely(SyncFlowSnapshot snapshot) {
        WbGitSyncConfig config = snapshot.config();
        String namespace = GitSyncFlowSourceBuilder.buildKestraNamespace(config.getGroupId(), config.getBranch());
        try {
            if (snapshot.envKv() != null) {
                kestraClient.putNamespaceKv(namespace, KV_ENV_KEY, snapshot.envKv());
            } else {
                kestraClient.deleteNamespaceKv(namespace, KV_ENV_KEY);
            }
        } catch (RuntimeException kvError) {
            log.warn("同步配置失败后恢复命名空间环境变量 KV 失败: namespace={}, reason={}", namespace, kvError.getMessage());
        }
    }

    private record SyncFlowSnapshot(WbGitSyncConfig config, @Nullable String envKv) {
    }

    private void upsertSyncFlow(WbGitSyncConfig config) {
        kestraClient.upsertFlow(GitSyncFlowSourceBuilder.buildSyncFlowSource(
                config,
                syncProperties.getSyncCron(),
                transferProperties.getInternalBaseUrl(),
                transferProperties.getInternalTokenEnv()
        ));
    }

    private WbGitSyncConfig requireConfig(Long groupId, Long id) {
        WbGitSyncConfig config = syncConfigMapper.selectById(id);
        if (config == null || !groupId.equals(config.getGroupId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "同步配置不存在");
        }
        return config;
    }

    private Set<String> knownBranches(Long groupId) {
        return gitCommandService.listRemoteBranchNames(groupId).stream()
                .filter(name -> name != null && !name.isBlank())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private void ensureKnownBranch(Long groupId, String branch) {
        if (!knownBranches(groupId).contains(branch)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分支不存在: " + branch);
        }
    }

    private void ensureNoIdentifierCollision(Long groupId, String branch, List<WbGitSyncConfig> existingConfigs) {
        if (existingConfigs == null || existingConfigs.isEmpty()) {
            return;
        }
        String targetNamespace = GitSyncFlowSourceBuilder.buildKestraNamespace(groupId, branch);
        String targetSyncFlowId = GitSyncFlowSourceBuilder.buildSyncFlowId(groupId, branch);
        for (WbGitSyncConfig other : existingConfigs) {
            if (branch.equals(other.getBranch())) {
                continue;
            }
            String otherNamespace = GitSyncFlowSourceBuilder.buildKestraNamespace(groupId, other.getBranch());
            String otherSyncFlowId = GitSyncFlowSourceBuilder.buildSyncFlowId(groupId, other.getBranch());
            if (targetNamespace.equals(otherNamespace) || targetSyncFlowId.equals(otherSyncFlowId)) {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT,
                        "分支 " + branch + " 与已有同步分支 " + other.getBranch() + " 映射到相同的 Kestra 命名空间或同步任务 ID"
                );
            }
        }
    }

    private GitSyncConfigResponse toResponse(WbGitSyncConfig config) {
        return toResponse(config, resolveEnvNames());
    }

    private GitSyncConfigResponse toResponse(WbGitSyncConfig config, Map<String, String> envNames) {
        String envCode = effectiveEnvCode(config);
        String envName = envNames.getOrDefault(envCode,
                RuntimeEnvironmentService.PROD_CODE.equals(envCode) ? "生产环境" : envCode);
        return new GitSyncConfigResponse(
                config.getId(),
                config.getGroupId(),
                config.getBranch(),
                envCode,
                envName,
                GitSyncFlowSourceBuilder.buildKestraNamespace(config.getGroupId(), config.getBranch()),
                GitSyncFlowSourceBuilder.buildSyncFlowId(config.getGroupId(), config.getBranch()),
                Boolean.TRUE.equals(config.getEnabled()),
                config.getLastSyncAt(),
                config.getLastSyncStatus(),
                config.getLastSyncMessage(),
                config.getLastDeployedSha(),
                config.getLastDeployedAt(),
                config.getDeploymentEvidence()
        );
    }

    private String effectiveEnvCode(WbGitSyncConfig config) {
        if (config.getEnvCode() != null && !config.getEnvCode().isBlank()) {
            return config.getEnvCode().trim();
        }
        return MAIN_BRANCH.equals(config.getBranch())
                ? RuntimeEnvironmentService.PROD_CODE
                : RuntimeEnvironmentService.DEFAULT_DEV_CODE;
    }

    private String defaultDebugEnvCode() {
        if (runtimeEnvironmentService != null) {
            return runtimeEnvironmentService.getDefaultDebugCode();
        }
        return RuntimeEnvironmentService.DEFAULT_DEV_CODE;
    }

    private Map<String, String> resolveEnvNames() {
        if (runtimeEnvironmentService == null) {
            return Map.of("prod", "生产环境", "dev", "测试环境");
        }
        return runtimeEnvironmentService.list(null).stream()
                .collect(Collectors.toMap(
                        env -> env.code(),
                        env -> env.name(),
                        (left, right) -> left,
                        LinkedHashMap::new
                ));
    }

    private String resolveEnvName(String envCode) {
        return resolveEnvNames().getOrDefault(envCode, envCode);
    }

    private LambdaQueryWrapper<WbGitSyncConfig> groupQuery(Long groupId) {
        return new LambdaQueryWrapper<WbGitSyncConfig>()
                .eq(WbGitSyncConfig::getGroupId, groupId)
                .orderByAsc(WbGitSyncConfig::getBranch);
    }

    private LambdaQueryWrapper<WbGitSyncConfig> groupBranchQuery(Long groupId, String branch) {
        return new LambdaQueryWrapper<WbGitSyncConfig>()
                .eq(WbGitSyncConfig::getGroupId, groupId)
                .eq(WbGitSyncConfig::getBranch, branch);
    }

    private String normalizeBranch(String branch) {
        if (branch == null || branch.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分支不能为空");
        }
        return branch.trim();
    }
}
