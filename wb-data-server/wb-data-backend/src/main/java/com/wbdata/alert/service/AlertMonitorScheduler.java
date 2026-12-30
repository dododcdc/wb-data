package com.wbdata.alert.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wbdata.alert.config.AlertProperties;
import com.wbdata.alert.entity.WbAlertChannel;
import com.wbdata.alert.entity.WbAlertRule;
import com.wbdata.alert.mapper.WbAlertRuleMapper;
import com.wbdata.common.concurrency.DistributedLockExecutor;
import com.wbdata.git.dto.GitSyncConfigResponse;
import com.wbdata.git.service.GitSyncConfigService;
import com.wbdata.group.dto.GroupOwnerInfo;
import com.wbdata.group.entity.WbProjectGroup;
import com.wbdata.group.mapper.WbProjectGroupMapper;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionPage;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * 运维告警定时巡检器：
 * - 仅扫描存在启用告警规则的项目组及其已启用的 Kestra 同步命名空间（未配置规则的项目组零 Kestra 查询开销）；
 * - 持续追踪各命名空间的活跃执行集合（ACTIVE），一旦长耗时任务离开活跃态即通过 getExecution 精确补抓其终态；
 * - 支持 SLA 截止时间破线检查（仅在存在到期定时任务时按需查当日 SUCCESS）与 Git 同步失败检查。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AlertMonitorScheduler {

    private static final String ACTIVE_STATES = "CREATED,QUEUED,RUNNING,PAUSED,RETRYING";
    private static final String SORT_START_DATE_DESC = "state.startDate:desc";
    private static final int PAGE_SIZE = 200;
    private static final int MAX_SCAN_PAGES = 5;
    private static final int SLA_FLOW_ID_CHUNK_SIZE = 50;
    private static final Duration OVERLAP_WINDOW = Duration.ofSeconds(60);
    private static final Duration ACTIVE_LOOKBACK = Duration.ofDays(7);
    private static final Duration STARTUP_TERMINAL_START_LOOKBACK = Duration.ofHours(24);
    private static final Duration SLA_SUCCESS_LOOKBACK = Duration.ofHours(36);

    private final AlertProperties alertProperties;
    private final WbAlertRuleMapper ruleMapper;
    private final AlertChannelService channelService;
    private final GitSyncConfigService gitSyncConfigService;
    private final KestraClient kestraClient;
    private final WbProjectGroupMapper projectGroupMapper;
    private final WbOfflineFlowIndexMapper flowIndexMapper;
    private final GroupOwnerService groupOwnerService;
    private final AlertEvaluationService evaluationService;

    private final ConcurrentHashMap<String, Instant> namespaceWatermarks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<String>> trackedActiveByNamespace = new ConcurrentHashMap<>();
    private final AtomicBoolean scanning = new AtomicBoolean(false);
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DistributedLockExecutor distributedLockExecutor;

    @Scheduled(
            initialDelayString = "${wbdata.alert.scan-initial-delay-ms:15000}",
            fixedDelayString = "${wbdata.alert.scan-fixed-delay-ms:30000}"
    )
    public void scanScheduled() {
        if (!alertProperties.isEnabled()) {
            return;
        }
        if (distributedLockExecutor != null) {
            distributedLockExecutor.runIfAcquired(
                    "sched:alert-monitor",
                    Duration.ofMinutes(5),
                    Duration.ofSeconds(10),
                    () -> scanOnce(Instant.now()));
            return;
        }
        scanOnce(Instant.now());
    }

    public void scanOnce(Instant now) {
        if (!scanning.compareAndSet(false, true)) {
            return;
        }
        try {
            List<WbAlertRule> enabledRules = ruleMapper.selectList(new LambdaQueryWrapper<WbAlertRule>()
                    .eq(WbAlertRule::getEnabled, true));
            if (enabledRules.isEmpty()) {
                return;
            }

            Map<Long, List<WbAlertRule>> rulesByGroup = enabledRules.stream()
                    .collect(Collectors.groupingBy(WbAlertRule::getGroupId, LinkedHashMap::new, Collectors.toList()));

            for (Map.Entry<Long, List<WbAlertRule>> entry : rulesByGroup.entrySet()) {
                scanGroup(entry.getKey(), entry.getValue(), now);
            }
        } catch (RuntimeException ex) {
            log.warn("告警巡检本轮执行异常: {}", ex.getMessage());
        } finally {
            scanning.set(false);
        }
    }

    private void scanGroup(Long groupId, List<WbAlertRule> groupRules, Instant now) {
        List<GitSyncConfigResponse> syncConfigs;
        try {
            syncConfigs = gitSyncConfigService.listEnabledSyncConfigs(groupId);
        } catch (RuntimeException ex) {
            log.warn("读取项目组同步配置失败 groupId={}: {}", groupId, ex.getMessage());
            return;
        }
        if (syncConfigs.isEmpty()) {
            return;
        }

        Map<Long, WbAlertChannel> channelMap = channelService.findChannelMapByGroup(groupId);
        if (channelMap.isEmpty()) {
            return;
        }
        WbProjectGroup group = projectGroupMapper.selectById(groupId);
        String groupName = group == null ? ("项目组 #" + groupId) : group.getName();

        boolean hasGitSyncRules = groupRules.stream().anyMatch(r -> Boolean.TRUE.equals(r.getOnGitSyncFailed()));
        if (hasGitSyncRules) {
            try {
                evaluationService.evaluateGitSyncFailures(groupId, groupName, groupRules, channelMap, syncConfigs, now);
            } catch (RuntimeException ex) {
                log.warn("评估 Git 同步失败告警异常 groupId={}: {}", groupId, ex.getMessage());
            }
        }

        for (GitSyncConfigResponse syncConfig : syncConfigs) {
            String branch = syncConfig.branch();
            String namespace = syncConfig.namespace();
            if (namespace == null || namespace.isBlank() || evaluationService.isNonOperationsNamespace(namespace)) {
                continue;
            }

            List<WbAlertRule> branchRules = groupRules.stream()
                    .filter(rule -> rule.getBranch() == null || rule.getBranch().isBlank() || rule.getBranch().trim().equals(branch))
                    .filter(AlertMonitorScheduler::hasExecutionOrSlaTrigger)
                    .toList();
            if (branchRules.isEmpty()) {
                continue;
            }

            try {
                scanNamespace(groupId, groupName, branch, namespace, branchRules, channelMap, now);
            } catch (RuntimeException ex) {
                log.warn("扫描命名空间告警失败 groupId={}, namespace={}: {}", groupId, namespace, ex.getMessage());
            }
        }
    }

    private void scanNamespace(Long groupId,
                               String groupName,
                               String branch,
                               String namespace,
                               List<WbAlertRule> branchRules,
                               Map<Long, WbAlertChannel> channelMap,
                               Instant now) {
        boolean needTimeout = branchRules.stream().anyMatch(r -> Boolean.TRUE.equals(r.getOnTimeout()));
        boolean needSla = branchRules.stream().anyMatch(r -> Boolean.TRUE.equals(r.getOnSlaBreach()));
        Set<String> terminalStates = collectNeededTerminalStates(branchRules);
        boolean needExecutionScan = needTimeout || !terminalStates.isEmpty();

        List<KestraExecutionSnapshot> terminalExecutions = List.of();
        List<KestraExecutionSnapshot> timeoutCandidates = List.of();

        if (needExecutionScan) {
            List<KestraExecutionSnapshot> activeExecutions = fetchExecutionsPaginated(
                    namespace, ACTIVE_STATES, now.minus(ACTIVE_LOOKBACK), now);
            Set<String> currentActiveIds = activeExecutions.stream()
                    .map(KestraExecutionSnapshot::id)
                    .filter(id -> id != null && !id.isBlank())
                    .collect(Collectors.toCollection(LinkedHashSet::new));

            Set<String> previousActiveIds = trackedActiveByNamespace.getOrDefault(namespace, Set.of());
            Instant previousWatermark = namespaceWatermarks.get(namespace);
            int lookbackMinutes = Math.max(1, alertProperties.getStartupLookbackMinutes());

            Map<String, KestraExecutionSnapshot> terminalById = new LinkedHashMap<>();
            if (!terminalStates.isEmpty()) {
                Instant queryStart;
                Instant endCutoff = null;
                if (previousWatermark == null) {
                    queryStart = now.minus(STARTUP_TERMINAL_START_LOOKBACK);
                    endCutoff = now.minus(Duration.ofMinutes(lookbackMinutes));
                } else {
                    queryStart = previousWatermark.minus(OVERLAP_WINDOW);
                }

                List<KestraExecutionSnapshot> recentTerminal = fetchExecutionsPaginated(
                        namespace, String.join(",", terminalStates), queryStart, now);
                for (KestraExecutionSnapshot exec : recentTerminal) {
                    if (exec == null || exec.id() == null) {
                        continue;
                    }
                    if (endCutoff != null) {
                        Instant eventInstant = AlertEvaluationService.resolveEventInstant(exec, now);
                        if (eventInstant.isBefore(endCutoff)) {
                            continue;
                        }
                    }
                    terminalById.put(exec.id(), exec);
                }

                for (String prevId : previousActiveIds) {
                    if (currentActiveIds.contains(prevId) || terminalById.containsKey(prevId)) {
                        continue;
                    }
                    try {
                        KestraExecutionSnapshot finished = kestraClient.getExecution(prevId);
                        if (finished != null && finished.id() != null && finished.status() != null
                                && terminalStates.contains(finished.status().trim().toUpperCase())) {
                            terminalById.put(finished.id(), finished);
                        }
                    } catch (RuntimeException ex) {
                        log.warn("补抓已结束执行终态失败 namespace={}, executionId={}: {}", namespace, prevId, ex.getMessage());
                    }
                }
            }

            trackedActiveByNamespace.put(namespace, currentActiveIds);
            namespaceWatermarks.put(namespace, now);

            terminalExecutions = new ArrayList<>(terminalById.values());
            timeoutCandidates = needTimeout ? activeExecutions : List.of();
        }

        if (terminalExecutions.isEmpty() && timeoutCandidates.isEmpty() && !needSla) {
            return;
        }

        List<WbOfflineFlowIndex> indexed = flowIndexMapper.findByGroupAndBranch(groupId, branch);
        Map<String, WbOfflineFlowIndex> flowByFlowId = new HashMap<>();
        Set<Long> ownerIds = new LinkedHashSet<>();
        for (WbOfflineFlowIndex item : indexed) {
            if (item.getFlowId() != null && !item.getFlowId().isBlank()) {
                flowByFlowId.putIfAbsent(item.getFlowId(), item);
            }
            if (item.getOwnerUserId() != null) {
                ownerIds.add(item.getOwnerUserId());
            }
        }
        Map<Long, String> ownerNameByUserId = resolveOwnerNames(groupId, ownerIds);

        AlertEvaluationService.NamespaceEvalContext evalCtx = new AlertEvaluationService.NamespaceEvalContext(
                groupId,
                groupName,
                branch,
                namespace,
                branchRules,
                channelMap,
                flowByFlowId,
                ownerNameByUserId,
                now
        );

        if (!terminalExecutions.isEmpty() || !timeoutCandidates.isEmpty()) {
            evaluationService.evaluateNamespace(evalCtx, terminalExecutions, timeoutCandidates);
        }

        if (needSla) {
            Set<String> dueSlaFlowIds = evaluationService.collectDueSlaFlowIds(branchRules, branch, flowByFlowId, now);
            if (!dueSlaFlowIds.isEmpty()) {
                List<KestraExecutionSnapshot> recentSuccesses = fetchSuccessExecutionsForFlows(
                        namespace, dueSlaFlowIds, now.minus(SLA_SUCCESS_LOOKBACK), now);
                Map<String, List<KestraExecutionSnapshot>> successByFlowId = recentSuccesses.stream()
                        .filter(exec -> exec != null && exec.flowId() != null && !exec.flowId().isBlank())
                        .collect(Collectors.groupingBy(KestraExecutionSnapshot::flowId));
                evaluationService.evaluateSlaBreaches(evalCtx, successByFlowId);
            }
        }
    }

    private List<KestraExecutionSnapshot> fetchSuccessExecutionsForFlows(String namespace,
                                                                         Set<String> flowIds,
                                                                         Instant from,
                                                                         Instant to) {
        List<String> idList = new ArrayList<>(flowIds);
        List<KestraExecutionSnapshot> collected = new ArrayList<>();
        for (int start = 0; start < idList.size(); start += SLA_FLOW_ID_CHUNK_SIZE) {
            List<String> chunk = idList.subList(start, Math.min(start + SLA_FLOW_ID_CHUNK_SIZE, idList.size()));
            Map<String, String> filters = new LinkedHashMap<>();
            filters.put("filters[namespace][EQUALS]", namespace);
            filters.put("filters[state][EQUALS]", "SUCCESS");
            if (chunk.size() == 1) {
                filters.put("filters[flowId][EQUALS]", chunk.getFirst());
            } else {
                filters.put("filters[flowId][IN]", String.join(",", chunk));
            }
            filters.put("startDate", DateTimeFormatter.ISO_INSTANT.format(from.truncatedTo(ChronoUnit.SECONDS)));
            filters.put("endDate", DateTimeFormatter.ISO_INSTANT.format(to.truncatedTo(ChronoUnit.SECONDS)));
            collected.addAll(fetchPages(filters));
        }
        return collected;
    }

    private static boolean hasExecutionOrSlaTrigger(WbAlertRule rule) {
        return Boolean.TRUE.equals(rule.getOnFailed())
                || Boolean.TRUE.equals(rule.getOnTimeout())
                || Boolean.TRUE.equals(rule.getOnKilled())
                || Boolean.TRUE.equals(rule.getOnSlaBreach());
    }

    private List<KestraExecutionSnapshot> fetchExecutionsPaginated(String namespace,
                                                                   String statesCsv,
                                                                   Instant from,
                                                                   Instant to) {
        Map<String, String> filters = new LinkedHashMap<>();
        filters.put("filters[namespace][EQUALS]", namespace);
        filters.put("filters[state][IN]", statesCsv);
        filters.put("startDate", DateTimeFormatter.ISO_INSTANT.format(from.truncatedTo(ChronoUnit.SECONDS)));
        filters.put("endDate", DateTimeFormatter.ISO_INSTANT.format(to.truncatedTo(ChronoUnit.SECONDS)));
        return fetchPages(filters);
    }

    private List<KestraExecutionSnapshot> fetchPages(Map<String, String> filters) {
        List<KestraExecutionSnapshot> collected = new ArrayList<>();
        for (int pageNum = 1; pageNum <= MAX_SCAN_PAGES; pageNum++) {
            KestraExecutionPage page = kestraClient.searchExecutionsPage(filters, pageNum, PAGE_SIZE, SORT_START_DATE_DESC);
            if (page == null || page.results() == null || page.results().isEmpty()) {
                break;
            }
            collected.addAll(page.results());
            if (collected.size() >= page.total() || page.results().size() < PAGE_SIZE) {
                break;
            }
        }
        return collected;
    }

    private Set<String> collectNeededTerminalStates(List<WbAlertRule> rules) {
        Set<String> states = new LinkedHashSet<>();
        for (WbAlertRule rule : rules) {
            if (Boolean.TRUE.equals(rule.getOnFailed())) {
                states.add("FAILED");
            }
            if (Boolean.TRUE.equals(rule.getOnKilled())) {
                states.add("KILLED");
                states.add("CANCELLED");
            }
            if (Boolean.TRUE.equals(rule.getOnRecovery())) {
                states.add("SUCCESS");
            }
        }
        return states;
    }

    private Map<Long, String> resolveOwnerNames(Long groupId, Set<Long> ownerIds) {
        if (ownerIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, GroupOwnerInfo> resolved = groupOwnerService.resolveOwners(groupId, ownerIds);
        Map<Long, String> names = new HashMap<>();
        resolved.forEach((userId, info) -> {
            if (info != null) {
                String name = info.displayName() != null && !info.displayName().isBlank()
                        ? info.displayName()
                        : info.username();
                if (name != null && !name.isBlank()) {
                    names.put(userId, name);
                }
            }
        });
        return names;
    }
}
