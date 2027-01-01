package com.wbdata.git.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.wbdata.common.concurrency.DistributedLockExecutor;
import com.wbdata.git.entity.WbGitSyncConfig;
import com.wbdata.git.entity.WbOfflinePublishRecord;
import com.wbdata.git.mapper.WbGitSyncConfigMapper;
import com.wbdata.git.mapper.WbOfflinePublishRecordMapper;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.kestra.KestraLogEntry;
import com.wbdata.offline.kestra.KestraTaskRunSnapshot;
import com.wbdata.offline.repo.service.GitCommandService;
import com.wbdata.offline.service.OfflineFlowInspector;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class GitSyncExecutionReconciliationService {

    private static final Set<String> TERMINAL_STATES = Set.of("SUCCESS", "FAILED", "KILLED", "CANCELLED", "WARNING");
    private static final Set<String> FAILURE_STATES = Set.of("FAILED", "KILLED", "CANCELLED", "WARNING");
    private static final int MAX_SYNC_MESSAGE_LENGTH = 950;
    private static final String SYNC_INCREMENTAL_TASK_ID = "sync_incremental";
    static final int INCREMENTAL_VERIFY_THRESHOLD = 200;

    private final WbGitSyncConfigMapper syncConfigMapper;
    private final WbOfflinePublishRecordMapper publishRecordMapper;
    private final OfflinePublishRecordService publishRecordService;
    private final GitCommandService gitCommandService;
    private final KestraClient kestraClient;
    private final OfflineFlowInspector flowInspector = new OfflineFlowInspector();
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DistributedLockExecutor distributedLockExecutor;

    @Scheduled(initialDelayString = "PT15S", fixedDelayString = "PT30S")
    public void reconcileScheduled() {
        DistributedLockExecutor.runIfAcquiredOrDirect(
                distributedLockExecutor,
                "sched:git-sync-reconcile",
                java.time.Duration.ofMinutes(5),
                java.time.Duration.ofSeconds(10),
                this::reconcile);
    }

    public void reconcile() {
        reconcilePublishRecords();
        List<WbGitSyncConfig> configs = syncConfigMapper.selectList(new LambdaQueryWrapper<WbGitSyncConfig>());
        for (WbGitSyncConfig config : configs) {
            try {
                Map<String, String> filters = new LinkedHashMap<>();
                filters.put("filters[namespace][EQUALS]", GitSyncFlowSourceBuilder.SYSTEM_NAMESPACE);
                filters.put("filters[flowId][EQUALS]", GitSyncFlowSourceBuilder.buildSyncFlowId(
                        config.getGroupId(), config.getBranch()));
                var page = kestraClient.searchExecutionsPage(filters, 1, 1, "state.startDate:desc");
                var executions = page == null ? List.<KestraExecutionSnapshot>of() : page.results();
                if (executions.isEmpty()) {
                    reconcileMissingExecution(config);
                } else {
                    reconcileExecution(config, executions.getFirst());
                }
            } catch (RuntimeException ex) {
                log.warn("同步执行对账失败: groupId={}, branch={}, message={}",
                        config.getGroupId(), config.getBranch(), ex.getMessage());
            }
        }
    }

    private void reconcilePublishRecords() {
        List<WbOfflinePublishRecord> pending = publishRecordMapper.selectList(new LambdaQueryWrapper<WbOfflinePublishRecord>()
                .isNotNull(WbOfflinePublishRecord::getSyncExecutionId)
                .in(WbOfflinePublishRecord::getSyncStatus, "PENDING", "RUNNING"));
        for (WbOfflinePublishRecord record : pending) {
            try {
                KestraExecutionSnapshot execution = kestraClient.getExecution(record.getSyncExecutionId());
                publishRecordService.markSyncExecution(record.getId(), execution.id(), execution.status());
            } catch (RuntimeException ex) {
                log.warn("推送同步状态回填失败: publishRecordId={}, message={}", record.getId(), ex.getMessage());
            }
        }
    }

    void reconcileMissingExecution(WbGitSyncConfig config) {
        if (config.getLastSyncAt() == null || config.getLastSyncMessage() == null
                || config.getLastSyncMessage().isBlank()
                || TERMINAL_STATES.contains(config.getLastSyncStatus())
                || config.getLastSyncAt().isAfter(LocalDateTime.now().minusMinutes(2))) {
            return;
        }
        config.setLastSyncStatus("UNKNOWN");
        config.setDeploymentEvidence("UNKNOWN");
        config.setLastEvidenceAt(LocalDateTime.now());
        syncConfigMapper.updateById(config);
    }

    void reconcileExecution(WbGitSyncConfig config, KestraExecutionSnapshot execution) {
        config.setLastSyncAt(toLocalDateTime(execution.createdAt()));
        config.setLastSyncStatus(execution.status());
        config.setLastSyncMessage(buildSyncMessage(execution));
        if (!TERMINAL_STATES.contains(execution.status())) {
            syncConfigMapper.updateById(config);
            return;
        }
        if (execution.startDate() == null) {
            syncConfigMapper.updateById(config);
            return;
        }

        LocalDateTime evidenceAt = toLocalDateTime(execution.endDate());
        LocalDateTime previousEvidenceAt = config.getLastEvidenceAt();
        if (previousEvidenceAt != null && !evidenceAt.isAfter(previousEvidenceAt)) {
            return;
        }

        Map<String, String> outputs = resolveExecutionOutputs(execution);
        boolean confirmed = "SUCCESS".equals(execution.status()) && hasMatchingRevisionOutputs(outputs)
                && !hasIdentifierCollision(config)
                && verifyDeployedSources(config, outputs);
        config.setLastEvidenceAt(evidenceAt);
        if (confirmed) {
            config.setLastDeployedSha(outputs.get("end_sha"));
            config.setLastDeployedAt(evidenceAt);
            config.setDeploymentEvidence("CONFIRMED");
        } else {
            config.setDeploymentEvidence("UNKNOWN");
        }

        LambdaUpdateWrapper<WbGitSyncConfig> condition = new LambdaUpdateWrapper<WbGitSyncConfig>()
                .eq(WbGitSyncConfig::getId, config.getId());
        if (previousEvidenceAt == null) {
            condition.isNull(WbGitSyncConfig::getLastEvidenceAt);
        } else {
            condition.eq(WbGitSyncConfig::getLastEvidenceAt, previousEvidenceAt);
        }
        syncConfigMapper.update(config, condition);
    }

    private String buildSyncMessage(KestraExecutionSnapshot execution) {
        if (!FAILURE_STATES.contains(execution.status())) {
            return execution.id();
        }
        List<KestraTaskRunSnapshot> taskRuns = execution.taskRuns() == null ? List.of() : execution.taskRuns();
        boolean incrementalSucceeded = taskRuns.stream()
                .anyMatch(run -> SYNC_INCREMENTAL_TASK_ID.equals(run.taskId()) && "SUCCESS".equals(run.status()));
        KestraTaskRunSnapshot failedTask = taskRuns.stream()
                .filter(run -> run.status() != null && FAILURE_STATES.contains(run.status()))
                .findFirst()
                .orElse(null);

        String execIdSuffix = execution.id() == null || execution.id().isBlank()
                ? ""
                : "（执行 ID：" + execution.id() + "）";
        if (failedTask == null) {
            return truncateMessage("同步执行终止，状态：" + execution.status() + execIdSuffix);
        }
        String reason = extractTaskFailureReason(execution.id(), failedTask.taskId());
        String prefix = incrementalSucceeded
                ? "代码已同步到 Kestra，但后续节点 " + failedTask.taskId() + " 失败"
                : "失败节点：" + failedTask.taskId();
        String body = reason == null || reason.isBlank()
                ? prefix + "（状态：" + failedTask.status() + "）"
                : prefix + (incrementalSucceeded ? "：" : "｜") + reason;
        int maxBodyLength = Math.max(80, MAX_SYNC_MESSAGE_LENGTH - execIdSuffix.length());
        return truncateWithSuffix(body, maxBodyLength, execIdSuffix);
    }

    private String extractTaskFailureReason(String executionId, String taskId) {
        if (executionId == null || executionId.isBlank() || taskId == null || taskId.isBlank()) {
            return null;
        }
        try {
            List<KestraLogEntry> logs = kestraClient.getLogs(executionId, taskId);
            if (logs == null || logs.isEmpty()) {
                return null;
            }
            String errorLine = findLastMessageByLevel(logs, "ERROR");
            if (errorLine != null) {
                return normalizeLogMessage(errorLine);
            }
            String warnLine = findLastMessageByLevel(logs, "WARN");
            return warnLine == null ? null : normalizeLogMessage(warnLine);
        } catch (RuntimeException ex) {
            log.warn("读取同步失败节点日志失败: executionId={}, taskId={}, message={}",
                    executionId, taskId, ex.getMessage());
            return null;
        }
    }

    private String findLastMessageByLevel(List<KestraLogEntry> logs, String level) {
        for (int i = logs.size() - 1; i >= 0; i--) {
            KestraLogEntry entry = logs.get(i);
            if (entry != null && level.equalsIgnoreCase(entry.level())
                    && entry.message() != null && !entry.message().isBlank()) {
                return entry.message();
            }
        }
        return null;
    }

    private String normalizeLogMessage(String message) {
        return message.replaceAll("\\s+", " ").trim();
    }

    private String truncateMessage(String message) {
        if (message.length() <= MAX_SYNC_MESSAGE_LENGTH) {
            return message;
        }
        return message.substring(0, MAX_SYNC_MESSAGE_LENGTH - 1) + "…";
    }

    private String truncateWithSuffix(String body, int maxBodyLength, String suffix) {
        String clipped = body.length() <= maxBodyLength
                ? body
                : body.substring(0, Math.max(1, maxBodyLength - 1)) + "…";
        return clipped + suffix;
    }

    private Map<String, String> resolveExecutionOutputs(KestraExecutionSnapshot execution) {
        if (execution.outputs() != null && !execution.outputs().isEmpty()) {
            return execution.outputs();
        }
        if (!"SUCCESS".equals(execution.status()) || execution.id() == null || execution.id().isBlank()) {
            return Map.of();
        }
        try {
            Map<String, String> fetched = kestraClient.getExecutionOutputs(execution.id());
            return fetched == null ? Map.of() : fetched;
        } catch (RuntimeException ex) {
            log.warn("拉取 Kestra 同步执行输出失败: executionId={}, reason={}", execution.id(), ex.getMessage());
            return Map.of();
        }
    }

    private boolean hasMatchingRevisionOutputs(Map<String, String> outputs) {
        String startSha = outputs.get("start_sha");
        String endSha = outputs.get("end_sha");
        return startSha != null && !startSha.isBlank() && startSha.equals(endSha);
    }

    private boolean hasIdentifierCollision(WbGitSyncConfig config) {
        String namespace = GitSyncFlowSourceBuilder.buildKestraNamespace(config.getGroupId(), config.getBranch());
        String syncFlowId = GitSyncFlowSourceBuilder.buildSyncFlowId(config.getGroupId(), config.getBranch());
        return syncConfigMapper.selectList(new LambdaQueryWrapper<WbGitSyncConfig>()
                        .eq(WbGitSyncConfig::getGroupId, config.getGroupId()))
                .stream()
                .filter(other -> !other.getId().equals(config.getId()))
                .anyMatch(other -> namespace.equals(GitSyncFlowSourceBuilder.buildKestraNamespace(
                                config.getGroupId(), other.getBranch()))
                        || syncFlowId.equals(GitSyncFlowSourceBuilder.buildSyncFlowId(
                                config.getGroupId(), other.getBranch())));
    }

    private boolean verifyDeployedSources(WbGitSyncConfig config, Map<String, String> outputs) {
        String revision = outputs.get("end_sha");
        String syncMode = outputs.get("sync_mode");
        try {
            String namespace = GitSyncFlowSourceBuilder.buildKestraNamespace(config.getGroupId(), config.getBranch());
            String lastDeployedSha = config.getLastDeployedSha();
            boolean previouslyConfirmed = "CONFIRMED".equals(config.getDeploymentEvidence())
                    && lastDeployedSha != null && !lastDeployedSha.isBlank();

            if ("NOOP".equals(syncMode) && previouslyConfirmed && lastDeployedSha.equals(revision)) {
                return true;
            }

            if (previouslyConfirmed && !lastDeployedSha.equals(revision)) {
                GitCommandService.FlowDiffResult diff = gitCommandService.diffFlowFilesBetween(
                        config.getGroupId(), lastDeployedSha, revision);
                if (diff != null) {
                    int totalChanges = diff.upsertedFlows().size() + diff.deletedFlowIds().size();
                    if (totalChanges <= INCREMENTAL_VERIFY_THRESHOLD) {
                        return verifyIncrementalDiff(namespace, diff);
                    }
                }
            }

            Map<String, String> expectedByPath = gitCommandService.readFlowFilesAtRevision(config.getGroupId(), revision);
            if (expectedByPath == null || expectedByPath.isEmpty()) {
                return true;
            }
            Map<String, String> actualByFlowId = kestraClient.exportNamespaceFlowSources(namespace);
            for (String expected : expectedByPath.values()) {
                String flowId = flowInspector.parseIdentity(expected).flowId();
                String actual = actualByFlowId == null ? null : actualByFlowId.get(flowId);
                if (actual == null || !normalizeNamespace(expected, namespace).equals(normalizeNamespace(actual, namespace))) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn("部署内容校验失败: groupId={}, branch={}, revision={}, message={}",
                    config.getGroupId(), config.getBranch(), revision, ex.getMessage());
            return false;
        }
    }

    private boolean verifyIncrementalDiff(String namespace, GitCommandService.FlowDiffResult diff) {
        Set<String> upsertedIds = new HashSet<>();
        for (String expected : diff.upsertedFlows().values()) {
            String flowId = flowInspector.parseIdentity(expected).flowId();
            upsertedIds.add(flowId);
            String actual = kestraClient.getFlowSource(namespace, flowId);
            if (actual == null || !normalizeNamespace(expected, namespace).equals(normalizeNamespace(actual, namespace))) {
                return false;
            }
        }
        for (String deletedFlowId : diff.deletedFlowIds()) {
            if (upsertedIds.contains(deletedFlowId)) {
                continue;
            }
            try {
                String actual = kestraClient.getFlowSource(namespace, deletedFlowId);
                if (actual != null) {
                    return false;
                }
            } catch (org.springframework.web.server.ResponseStatusException ex) {
                if (ex.getStatusCode().value() != org.springframework.http.HttpStatus.NOT_FOUND.value()) {
                    throw ex;
                }
            }
        }
        return true;
    }

    private String normalizeNamespace(String source, String namespace) {
        return source.replaceFirst("(?m)^namespace:\\s*.*$", "namespace: " + namespace).trim();
    }

    private LocalDateTime toLocalDateTime(Instant instant) {
        return instant == null ? LocalDateTime.now() : LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
    }
}
