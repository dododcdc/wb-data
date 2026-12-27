package com.wbdata.offline.service;

import com.cronutils.model.CronType;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.parser.CronParser;
import com.wbdata.auth.dto.ProjectGroupContextItem;
import com.wbdata.auth.enums.Permission;
import com.wbdata.auth.enums.SystemRole;
import com.wbdata.auth.service.PermissionService;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.dto.OfflineFlowContentResponse;
import com.wbdata.offline.dto.SaveOfflineFlowDocumentRequest;
import com.wbdata.offline.dto.SaveOfflineFlowRequest;
import com.wbdata.offline.enums.OfflineCrossGroupDependency;
import com.wbdata.offline.enums.OfflineSchedulePeriod;
import com.wbdata.offline.repo.service.RepoLockManager;
import com.wbdata.offline.schedule.dto.OfflineDependencyCandidateResponse;
import com.wbdata.offline.schedule.dto.OfflineDependencyConfigResponse;
import com.wbdata.offline.schedule.dto.OfflineDependencyItemResponse;
import com.wbdata.offline.schedule.dto.OfflineDependentItemResponse;
import com.wbdata.offline.schedule.dto.OfflineFlowDependencyRef;
import com.wbdata.offline.schedule.dto.OfflineFlowDependencySettings;
import com.wbdata.offline.schedule.dto.UpdateOfflineDependenciesRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Service
public class OfflineFlowDependencyService {

    static final int MAX_DEPENDENCIES = 20;
    private static final int MAX_CANDIDATE_LIMIT = 500;
    private static final CronParser UNIX_CRON_PARSER =
            new CronParser(CronDefinitionBuilder.instanceDefinitionFor(CronType.UNIX));

    private final OfflineProperties offlineProperties;
    private final OfflineFlowContentService offlineFlowContentService;
    private final RepoLockManager repoLockManager;
    private final PermissionService permissionService;
    private final OfflineFlowIndexService offlineFlowIndexService;
    private final OfflineFlowYamlSupport yamlSupport = new OfflineFlowYamlSupport();

    @Autowired
    public OfflineFlowDependencyService(OfflineProperties offlineProperties,
                                        OfflineFlowContentService offlineFlowContentService,
                                        RepoLockManager repoLockManager,
                                        PermissionService permissionService,
                                        OfflineFlowIndexService offlineFlowIndexService) {
        this.offlineProperties = offlineProperties;
        this.offlineFlowContentService = offlineFlowContentService;
        this.repoLockManager = repoLockManager;
        this.permissionService = permissionService;
        this.offlineFlowIndexService = Objects.requireNonNull(offlineFlowIndexService, "offlineFlowIndexService");
    }

    public OfflineDependencyConfigResponse getConfig(Long groupId, String path,
                                                     List<ProjectGroupContextItem> accessibleGroups) {
        OfflineFlowContentResponse flow = offlineFlowContentService.getFlowContent(groupId, path);
        OfflineFlowYamlSupport.FlowIndexMetadata meta = yamlSupport.parseIndexMetadata(flow.content());
        Map<Long, String> groupNames = groupNames(accessibleGroups);
        List<OfflineFlowDependencyRef> visibleRefs = meta.dependencies().stream()
                .filter(ref -> groupNames.containsKey(ref.groupId()))
                .toList();
        Map<OfflineFlowDependencyRef, FlowDependencySnapshot> snapshots = loadIndexedSnapshotsByRefs(visibleRefs);
        List<OfflineDependencyItemResponse> items = visibleRefs.stream()
                .map(ref -> {
                    FlowDependencySnapshot upstream = snapshots.get(ref);
                    return new OfflineDependencyItemResponse(ref.groupId(), groupNames.get(ref.groupId()),
                            ref.flowId(), upstream == null ? null : upstream.path(),
                            upstream == null ? null : upstream.period(),
                            upstream == null ? null : upstream.crossGroupDependency(),
                            upstream == null ? null : upstream.cron(),
                            upstream == null ? null : upstream.timezone(),
                            upstream != null && upstream.enabled());
                }).toList();
        return new OfflineDependencyConfigResponse(groupId, path, items,
                meta.failurePolicy(), meta.crossGroupDependency(),
                flow.contentHash(), flow.fileUpdatedAt());
    }

    public <T> T withDependencyGraphLock(Supplier<T> action) {
        return repoLockManager.withGraphLock(action);
    }

    /** Must be called before taking any group lock; validates rollback safety and collects soft upstream warnings. */
    public <T> T rollbackDocument(Long groupId,
                                  String path,
                                  List<ProjectGroupContextItem> accessibleGroups,
                                  Function<OfflineFlowDocumentService.DependencyRollbackValidator, T> rollbackAction) {
        return withDependencyGraphLock(() -> {
            Path repoPath = offlineProperties.resolveRepoPath(groupId);
            Path relative = validateFlowPath(path);
            Path flowFile = repoPath.resolve(relative);
            OfflineFlowDependencyRef currentSelf = Files.exists(flowFile)
                    ? new OfflineFlowDependencyRef(
                            groupId,
                            yamlSupport.parseIdentity(offlineFlowContentService.getFlowContent(groupId, path).content()).flowId())
                    : null;
            DependencyGraphView graphView = prepareMutationGraphView();
            OfflineFlowDocumentService.DependencyRollbackValidator validator = targetFlowContent ->
                    validateRollbackConfig(groupId, relative, currentSelf, targetFlowContent, accessibleGroups, graphView);
            return rollbackAction.apply(validator);
        });
    }

    /** Must be called before taking any group lock; the callback keeps validation and all writes together. */
    public <T> T saveDocument(SaveOfflineFlowDocumentRequest request,
                              List<ProjectGroupContextItem> accessibleGroups, Supplier<T> save) {
        OfflineFlowNameRules.assertRawTaskPathLeaf(request.path());
        Path precheckFlowFile = offlineProperties.resolveRepoPath(request.groupId())
                .resolve(request.path()).normalize();
        if (!Files.exists(precheckFlowFile)
                && request.documentHash() != null && !request.documentHash().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, OfflineFlowNameRules.MISSING_UPDATE_TARGET_MESSAGE);
        }
        Path relative = validateFlowPath(request.path());
        SaveFastPathOutcome<T> fastOutcome = trySaveFastPath(request, relative, save);
        if (fastOutcome.completed()) {
            return fastOutcome.result();
        }
        return withDependencyGraphLock(() -> {
            DependencyGraphView graphView = prepareMutationGraphView();
            return repoLockManager.withBranchWriteLock(request.groupId(), () -> {
                Path repoPath = offlineProperties.resolveRepoPath(request.groupId());
                Path flowFile = repoPath.resolve(relative);
                boolean existsOnDisk = Files.exists(flowFile);
                if (!existsOnDisk && request.documentHash() != null && !request.documentHash().isEmpty()) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, OfflineFlowNameRules.MISSING_UPDATE_TARGET_MESSAGE);
                }
                String source = existsOnDisk
                        ? offlineFlowContentService.getFlowContent(request.groupId(), request.path()).content()
                        : yamlSupport.buildEmptyFlowYaml(relative.getParent().getFileName().toString(), "pg-" + request.groupId());
                // Validate the requested schedule, not the old persisted frequency, without creating a stub file.
                String finalSource = yamlSupport.applySchedule(source, request.schedule());
                OfflineFlowYamlSupport.FlowIndexMetadata existingMeta = yamlSupport.parseIndexMetadata(source);
                OfflineFlowDependencySettings existingSettings = new OfflineFlowDependencySettings(
                        existingMeta.dependencies(), existingMeta.failurePolicy(), existingMeta.crossGroupDependency());
                OfflineFlowYamlSupport.ScheduleData existingSchedule = existingMeta.schedule();
                OfflineFlowDependencySettings settings = request.dependencyConfig() == null
                        ? existingSettings : request.dependencyConfig();
                OfflineFlowYamlSupport.ScheduleData targetSchedule = yamlSupport.readSchedule(finalSource);
                var self = new OfflineFlowDependencyRef(request.groupId(), existingMeta.flowId());
                FlowDependencySnapshot existing = graphView.findByGroupAndFlowId(request.groupId(), self.flowId());
                if (existing != null && !Path.of(existing.path()).normalize().equals(relative)) {
                    throw invalid("任务标识已存在，请使用其他任务名称");
                }
                boolean validateUpstreamStrictly = !existsOnDisk
                        || !Objects.equals(existingSettings.dependencies(), settings.dependencies())
                        || !Objects.equals(
                                existingSchedule == null ? null : existingSchedule.period(),
                                targetSchedule == null ? null : targetSchedule.period())
                        || !Objects.equals(
                                existingSchedule == null ? null : existingSchedule.cron(),
                                targetSchedule == null ? null : targetSchedule.cron());
                validateConfig(self, targetSchedule, settings, accessibleGroups, graphView, validateUpstreamStrictly);
                return save.get();
            });
        });
    }

    private <T> SaveFastPathOutcome<T> trySaveFastPath(SaveOfflineFlowDocumentRequest request,
                                                       Path relative,
                                                       Supplier<T> save) {
        return repoLockManager.withBranchWriteLock(request.groupId(), () -> {
            Path repoPath = offlineProperties.resolveRepoPath(request.groupId());
            Path flowFile = repoPath.resolve(relative);
            if (!Files.exists(flowFile)) {
                return SaveFastPathOutcome.fallback();
            }
            String source = offlineFlowContentService.getFlowContent(request.groupId(), request.path()).content();
            String finalSource = yamlSupport.applySchedule(source, request.schedule());
            OfflineFlowYamlSupport.FlowIndexMetadata existingMeta = yamlSupport.parseIndexMetadata(source);
            OfflineFlowDependencySettings settings = request.dependencyConfig() == null
                    ? new OfflineFlowDependencySettings(
                            existingMeta.dependencies(), existingMeta.failurePolicy(), existingMeta.crossGroupDependency())
                    : request.dependencyConfig();
            OfflineFlowYamlSupport.ScheduleData existingSchedule = existingMeta.schedule();
            OfflineFlowYamlSupport.ScheduleData targetSchedule = yamlSupport.readSchedule(finalSource);
            boolean topologyContractChanged = !Objects.equals(existingMeta.dependencies(), settings.dependencies())
                    || existingMeta.crossGroupDependency() != settings.crossGroupDependency()
                    || !Objects.equals(
                            existingSchedule == null ? null : existingSchedule.period(),
                            targetSchedule == null ? null : targetSchedule.period())
                    || !Objects.equals(
                            existingSchedule == null ? null : existingSchedule.cron(),
                            targetSchedule == null ? null : targetSchedule.cron());
            if (topologyContractChanged) {
                return SaveFastPathOutcome.fallback();
            }
            return SaveFastPathOutcome.completed(save.get());
        });
    }

    public OfflineDependencyConfigResponse updateConfig(UpdateOfflineDependenciesRequest request,
                                                        List<ProjectGroupContextItem> accessibleGroups) {
        return withDependencyGraphLock(() -> {
            DependencyGraphView graphView = prepareMutationGraphView();
            OfflineFlowContentResponse current = offlineFlowContentService.getFlowContent(request.groupId(), request.path());
            OfflineFlowYamlSupport.FlowIndexMetadata meta = yamlSupport.parseIndexMetadata(current.content());
            OfflineFlowDependencySettings settings = new OfflineFlowDependencySettings(
                    request.dependencies(), request.failurePolicy(), request.crossGroupDependency());
            validateConfig(new OfflineFlowDependencyRef(request.groupId(), meta.flowId()),
                    meta.schedule(), settings, accessibleGroups, graphView, true);
            String updated = yamlSupport.applyDependencyConfig(current.content(), settings.dependencies(),
                    settings.failurePolicy(), settings.crossGroupDependency());
            offlineFlowContentService.saveFlowContent(new SaveOfflineFlowRequest(request.groupId(), request.path(),
                    updated, request.contentHash(), request.fileUpdatedAt()));
            return getConfig(request.groupId(), request.path(), accessibleGroups);
        });
    }

    private DependencyGraphView prepareMutationGraphView() {
        offlineFlowIndexService.assertGraphHealthy();
        return indexedGraphView();
    }

    private Path validateFlowPath(String path) {
        if (path == null || path.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务路径不合法");
        }
        Path relative = Path.of(path).normalize();
        if (relative.isAbsolute() || !relative.startsWith("_flows") || relative.getNameCount() < 3
                || !"flow.yaml".equals(relative.getFileName().toString())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务路径不合法");
        }
        return relative;
    }

    private List<String> validateRollbackConfig(Long groupId,
                                                Path relative,
                                                OfflineFlowDependencyRef currentSelf,
                                                String targetFlowContent,
                                                List<ProjectGroupContextItem> accessibleGroups,
                                                DependencyGraphView graphView) {
        OfflineFlowYamlSupport.FlowIndexMetadata meta = yamlSupport.parseIndexMetadata(targetFlowContent);
        OfflineFlowDependencyRef self = new OfflineFlowDependencyRef(groupId, meta.flowId());
        FlowDependencySnapshot existing = graphView.findByGroupAndFlowId(groupId, self.flowId());
        if (existing != null && !Path.of(existing.path()).normalize().equals(relative)) {
            throw invalid("任务标识已存在，请使用其他任务名称");
        }
        if (currentSelf != null && !currentSelf.equals(self)) {
            List<FlowDependencySnapshot> dependents = graphView.findDirectDependents(currentSelf);
            if (!dependents.isEmpty()) {
                throw invalid("存在下游任务依赖，不能修改任务标识: "
                        + formatDependents(dependents, accessibleGroups) + "，请先解除依赖");
            }
        }
        OfflineFlowYamlSupport.ScheduleData schedule = meta.schedule();
        OfflineFlowDependencySettings settings = new OfflineFlowDependencySettings(
                meta.dependencies(), meta.failurePolicy(), meta.crossGroupDependency());
        validateBasicRefs(self, settings.dependencies());
        List<String> upstreamIssues = collectUpstreamIssues(
                self, schedule, settings.dependencies(), accessibleGroups, graphView);
        validateCycleAndDownstreams(self, schedule, settings, accessibleGroups, graphView);
        return upstreamIssues;
    }

    private void validateConfig(OfflineFlowDependencyRef self,
                                OfflineFlowYamlSupport.ScheduleData schedule,
                                OfflineFlowDependencySettings settings,
                                List<ProjectGroupContextItem> accessibleGroups,
                                DependencyGraphView graphView,
                                boolean validateUpstreamStrictly) {
        validateBasicRefs(self, settings.dependencies());
        if (validateUpstreamStrictly) {
            List<String> upstreamIssues = collectUpstreamIssues(
                    self, schedule, settings.dependencies(), accessibleGroups, graphView);
            if (!upstreamIssues.isEmpty()) {
                throw invalid(upstreamIssues.getFirst());
            }
        }
        validateCycleAndDownstreams(self, schedule, settings, accessibleGroups, graphView);
    }

    private void validateBasicRefs(OfflineFlowDependencyRef self, List<OfflineFlowDependencyRef> refs) {
        if (refs.size() > MAX_DEPENDENCIES) {
            throw invalid("前置任务数量超过上限 " + MAX_DEPENDENCIES);
        }
        if (refs.stream().anyMatch(ref -> ref == null || ref.groupId() == null || ref.groupId() <= 0
                || ref.flowId() == null || ref.flowId().isBlank())) {
            throw invalid("前置任务引用不合法");
        }
        if (new LinkedHashSet<>(refs).size() != refs.size()) {
            throw invalid("前置任务存在重复");
        }
        if (refs.contains(self)) {
            throw invalid("任务不能依赖自身");
        }
    }

    private void validateCycleAndDownstreams(OfflineFlowDependencyRef self,
                                             OfflineFlowYamlSupport.ScheduleData schedule,
                                             OfflineFlowDependencySettings settings,
                                             List<ProjectGroupContextItem> accessibleGroups,
                                             DependencyGraphView graphView) {
        if (graphView.createsCycle(self, settings.dependencies())) {
            throw invalid("依赖配置会形成循环，请调整前置任务");
        }
        List<FlowDependencySnapshot> dependents = graphView.findDirectDependents(self);
        if (settings.crossGroupDependency() == OfflineCrossGroupDependency.DENY
                && dependents.stream().anyMatch(item -> !item.groupId().equals(self.groupId()))) {
            throw invalid("存在跨项目组下游依赖，不能关闭跨项目组依赖开关，请先解除相关依赖");
        }
        if (!dependents.isEmpty() && (schedule == null || !standard(schedule.period()))) {
            throw invalid("存在下游任务依赖，不能修改为非标准调度频率: "
                    + formatDependents(dependents, accessibleGroups) + "，请先解除依赖");
        }
        if (!dependents.isEmpty() && !isValidUnixCron(schedule.cron())) {
            throw invalid("存在下游任务依赖，调度 Cron 不合法，无法计算依赖对齐");
        }
    }

    private List<String> collectUpstreamIssues(OfflineFlowDependencyRef self,
                                               OfflineFlowYamlSupport.ScheduleData schedule,
                                               List<OfflineFlowDependencyRef> refs,
                                               List<ProjectGroupContextItem> accessibleGroups,
                                               DependencyGraphView graphView) {
        List<String> issues = new ArrayList<>();
        boolean selfHasStandardPeriod = standard(schedule == null ? null : schedule.period());
        if (!refs.isEmpty() && !selfHasStandardPeriod) {
            issues.add("本任务需先配置标准调度频率，才能配置前置依赖");
        } else if (!refs.isEmpty() && !isValidUnixCron(schedule.cron())) {
            issues.add("本任务的调度 Cron 不合法，无法计算依赖对齐");
        }
        Set<Long> accessibleIds = groupNames(accessibleGroups).keySet();
        List<OfflineFlowDependencyRef> accessibleRefs = refs.stream()
                .filter(ref -> accessibleIds.contains(ref.groupId()))
                .toList();
        Map<OfflineFlowDependencyRef, FlowDependencySnapshot> upstreamsByRef = graphView.findFlowsByRefs(accessibleRefs);
        for (OfflineFlowDependencyRef ref : refs) {
            if (!accessibleIds.contains(ref.groupId())) {
                issues.add("无权引用前置任务，请检查项目组访问权限");
                continue;
            }
            FlowDependencySnapshot upstream = upstreamsByRef.get(ref);
            if (upstream == null) {
                issues.add("前置任务不存在: " + ref.flowId());
                continue;
            }
            if (!upstream.hasSchedule() || !standard(upstream.period())) {
                issues.add("前置任务 " + ref.flowId() + " 未配置标准调度频率，无法依赖");
                continue;
            }
            if (!isValidUnixCron(upstream.cron())) {
                issues.add("前置任务 " + ref.flowId() + " 的调度 Cron 不合法，无法依赖");
                continue;
            }
            if (!ref.groupId().equals(self.groupId())
                    && upstream.crossGroupDependency() == OfflineCrossGroupDependency.DENY) {
                issues.add("前置任务 " + ref.flowId() + " 不允许跨项目组依赖");
            }
        }
        return List.copyOf(issues);
    }

    private boolean isValidUnixCron(@Nullable String cron) {
        if (cron == null || cron.isBlank()) {
            return false;
        }
        try {
            UNIX_CRON_PARSER.parse(cron.trim());
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private boolean standard(OfflineSchedulePeriod period) {
        return period != null && period != OfflineSchedulePeriod.CUSTOM;
    }

    public List<OfflineDependencyCandidateResponse> searchCandidates(Long groupId, String path, String keyword,
                                                                     List<ProjectGroupContextItem> accessibleGroups) {
        return searchCandidates(groupId, path, keyword, null, null, accessibleGroups);
    }

    public List<OfflineDependencyCandidateResponse> searchCandidates(Long groupId,
                                                                     String path,
                                                                     String keyword,
                                                                     Integer limit,
                                                                     List<String> includeRefs,
                                                                     List<ProjectGroupContextItem> accessibleGroups) {
        String selfFlowId = resolveCandidateSelfId(groupId, path);
        Map<Long, String> groupNames = groupNames(accessibleGroups);
        Comparator<FlowDependencySnapshot> order = Comparator
                .comparing((FlowDependencySnapshot snapshot) -> groupNames.getOrDefault(snapshot.groupId(), ""),
                        String.CASE_INSENSITIVE_ORDER)
                .thenComparing(FlowDependencySnapshot::flowId, String.CASE_INSENSITIVE_ORDER);

        if (includeRefs != null && !includeRefs.isEmpty()) {
            Set<OfflineFlowDependencyRef> requestedRefs = parseIncludeRefs(includeRefs);
            if (requestedRefs.isEmpty()) {
                return List.of();
            }
            List<OfflineFlowDependencyRef> visibleRequestedRefs = requestedRefs.stream()
                    .filter(ref -> groupNames.containsKey(ref.groupId()))
                    .filter(ref -> !(ref.groupId().equals(groupId) && ref.flowId().equals(selfFlowId)))
                    .toList();
            return loadIndexedSnapshotsByRefs(visibleRequestedRefs).values().stream()
                    .filter(snapshot -> !(snapshot.groupId().equals(groupId) && snapshot.flowId().equals(selfFlowId)))
                    .filter(snapshot -> requestedRefs.contains(new OfflineFlowDependencyRef(snapshot.groupId(), snapshot.flowId())))
                    .sorted(order)
                    .map(snapshot -> toCandidateResponse(snapshot, groupNames))
                    .toList();
        }

        String normalizedKeyword = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        int sqlLimit = (limit != null && limit > 0) ? Math.min(limit, MAX_CANDIDATE_LIMIT) : MAX_CANDIDATE_LIMIT;
        return offlineFlowIndexService
                .searchDependencyCandidates(groupNames.keySet(), groupNames, normalizedKeyword, groupId, selfFlowId, sqlLimit)
                .stream()
                .map(this::toSnapshot)
                .sorted(order)
                .map(snapshot -> toCandidateResponse(snapshot, groupNames))
                .toList();
    }

    private OfflineDependencyCandidateResponse toCandidateResponse(FlowDependencySnapshot snapshot, Map<Long, String> groupNames) {
        return new OfflineDependencyCandidateResponse(snapshot.groupId(), groupNames.get(snapshot.groupId()),
                snapshot.flowId(), snapshot.path(), snapshot.hasSchedule(), snapshot.period(), snapshot.crossGroupDependency(),
                snapshot.cron(), snapshot.timezone(), snapshot.enabled());
    }

    private Set<OfflineFlowDependencyRef> parseIncludeRefs(List<String> includeRefs) {
        Set<OfflineFlowDependencyRef> refs = new LinkedHashSet<>();
        for (String raw : includeRefs) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            int colon = raw.indexOf(':');
            if (colon <= 0 || colon >= raw.length() - 1) {
                continue;
            }
            try {
                Long refGroupId = Long.parseLong(raw.substring(0, colon).trim());
                String refFlowId = raw.substring(colon + 1).trim();
                if (!refFlowId.isEmpty()) {
                    refs.add(new OfflineFlowDependencyRef(refGroupId, refFlowId));
                }
            } catch (NumberFormatException ignored) {
                // Skip malformed client ref entries without aborting lookup.
            }
        }
        return refs;
    }

    public List<OfflineDependentItemResponse> findDependents(Long groupId, String path,
                                                             List<ProjectGroupContextItem> accessibleGroups) {
        OfflineFlowDependencyRef self = resolveSelfRef(groupId, path);
        Map<Long, String> groupNames = groupNames(accessibleGroups);
        List<FlowDependencySnapshot> dependents = offlineFlowIndexService.findDirectDependents(self).stream()
                .filter(item -> groupNames.containsKey(item.groupId()))
                .map(this::toSnapshot)
                .toList();
        return dependents.stream()
                .map(item -> new OfflineDependentItemResponse(item.groupId(), groupNames.get(item.groupId()),
                        item.flowId(), item.path(), item.period(), item.cron()))
                .toList();
    }

    public void assertDeletionAllowed(Long groupId, String path, List<ProjectGroupContextItem> accessibleGroups) {
        withDependencyGraphLock(() -> {
            DependencyGraphView graphView = prepareMutationGraphView();
            List<FlowDependencySnapshot> dependents = graphView.findDirectDependents(resolveSelfRef(groupId, path));
            if (!dependents.isEmpty()) {
                throw invalid("存在下游任务依赖，无法删除: " + formatDependents(dependents, accessibleGroups) + "，请先解除依赖");
            }
            return null;
        });
    }

    public void assertFolderDeletionAllowed(Long groupId, String folderPath, List<ProjectGroupContextItem> accessibleGroups) {
        String normalizedFolder = normalizeFolderPath(folderPath);
        if (normalizedFolder == null) {
            return;
        }
        String prefix = normalizedFolder + "/";
        withDependencyGraphLock(() -> {
            offlineFlowIndexService.assertGraphHealthy();
            List<FlowDependencySnapshot> externalDependents = offlineFlowIndexService
                    .findExternalDependentsOfFolder(groupId, prefix)
                    .stream()
                    .map(this::toSnapshot)
                    .toList();
            if (!externalDependents.isEmpty()) {
                throw invalid("存在下游任务依赖，无法删除文件夹: "
                        + formatDependents(externalDependents, accessibleGroups) + "，请先解除依赖");
            }
            return null;
        });
    }

    public void assertPeriodChangeAllowed(Long groupId, String path, OfflineSchedulePeriod newPeriod,
                                          List<ProjectGroupContextItem> accessibleGroups) {
        assertScheduleChangeAllowed(groupId, path, newPeriod, null, accessibleGroups);
    }

    public void assertScheduleChangeAllowed(Long groupId, String path, OfflineSchedulePeriod newPeriod, String newCron,
                                            List<ProjectGroupContextItem> accessibleGroups) {
        withDependencyGraphLock(() -> {
            DependencyGraphView graphView = prepareMutationGraphView();
            OfflineFlowContentResponse flow = offlineFlowContentService.getFlowContent(groupId, path);
            OfflineFlowYamlSupport.FlowIndexMetadata meta = yamlSupport.parseIndexMetadata(flow.content());
            OfflineFlowYamlSupport.ScheduleData schedule = meta.schedule();
            String targetCron = newCron != null ? newCron : (schedule == null ? "" : schedule.cron());
            var proposed = new OfflineFlowYamlSupport.ScheduleData("schedule", targetCron,
                    schedule == null ? null : schedule.timezone(), schedule != null && schedule.enabled(), newPeriod);
            OfflineFlowDependencySettings settings = new OfflineFlowDependencySettings(
                    meta.dependencies(), meta.failurePolicy(), meta.crossGroupDependency());
            validateConfig(new OfflineFlowDependencyRef(groupId, meta.flowId()),
                    proposed, settings, accessibleGroups, graphView, true);
            return null;
        });
    }

    @Nullable
    private String normalizeFolderPath(@Nullable String folderPath) {
        if (folderPath == null || folderPath.isBlank()) {
            return null;
        }
        Path relative = Path.of(folderPath.trim().replace('\\', '/')).normalize();
        if (relative.isAbsolute() || !relative.startsWith("_flows") || relative.equals(Path.of("_flows"))) {
            return null;
        }
        return relative.toString().replace('\\', '/').replaceAll("/+$", "");
    }

    private String resolveCandidateSelfId(Long groupId, String path) {
        try {
            return resolveSelfRef(groupId, path).flowId();
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode() != HttpStatus.NOT_FOUND) {
                throw ex;
            }
            Path relative = Path.of(path).normalize();
            if (!relative.startsWith("_flows") || relative.getNameCount() < 3) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务路径不合法");
            }
            return relative.getParent().getFileName().toString();
        }
    }

    private OfflineFlowDependencyRef resolveSelfRef(Long groupId, String path) {
        OfflineFlowContentResponse flow = offlineFlowContentService.getFlowContent(groupId, path);
        return new OfflineFlowDependencyRef(groupId, yamlSupport.parseIdentity(flow.content()).flowId());
    }

    private Map<OfflineFlowDependencyRef, FlowDependencySnapshot> loadIndexedSnapshotsByRefs(
            Collection<OfflineFlowDependencyRef> refs) {
        Map<OfflineFlowDependencyRef, FlowDependencySnapshot> result = new LinkedHashMap<>();
        offlineFlowIndexService.findFlowsByRefs(refs)
                .forEach((ref, indexed) -> result.put(ref, toSnapshot(indexed)));
        return result;
    }

    private FlowDependencySnapshot toSnapshot(OfflineFlowIndexService.IndexedFlowSnapshot indexed) {
        return new FlowDependencySnapshot(
                indexed.groupId(),
                indexed.path(),
                indexed.flowId(),
                indexed.hasSchedule(),
                indexed.period(),
                List.of(),
                indexed.crossGroupDependency(),
                indexed.cron(),
                indexed.timezone(),
                indexed.enabled()
        );
    }

    private DependencyGraphView indexedGraphView() {
        return new DependencyGraphView() {
            @Override
            public @Nullable FlowDependencySnapshot findByGroupAndFlowId(Long groupId, String flowId) {
                OfflineFlowIndexService.IndexedFlowSnapshot found =
                        offlineFlowIndexService.findByGroupAndFlowId(groupId, flowId);
                return found == null ? null : toSnapshot(found);
            }

            @Override
            public Map<OfflineFlowDependencyRef, FlowDependencySnapshot> findFlowsByRefs(
                    Collection<OfflineFlowDependencyRef> refs) {
                return loadIndexedSnapshotsByRefs(refs);
            }

            @Override
            public List<FlowDependencySnapshot> findDirectDependents(OfflineFlowDependencyRef self) {
                return offlineFlowIndexService.findDirectDependents(self).stream()
                        .map(OfflineFlowDependencyService.this::toSnapshot)
                        .toList();
            }

            @Override
            public boolean createsCycle(OfflineFlowDependencyRef self, List<OfflineFlowDependencyRef> newDependencies) {
                return offlineFlowIndexService.createsCycle(self, newDependencies);
            }
        };
    }

    private boolean canReadOffline(ProjectGroupContextItem group) {
        return permissionService.resolveProjectPermissions(group.role(), SystemRole.SYSTEM_ADMIN.name().equals(group.role()))
                .contains(Permission.OFFLINE_READ.code());
    }

    private Map<Long, String> groupNames(List<ProjectGroupContextItem> accessibleGroups) {
        return accessibleGroups.stream().filter(this::canReadOffline)
                .collect(Collectors.toMap(ProjectGroupContextItem::id, ProjectGroupContextItem::name, (a, b) -> a));
    }

    private String formatDependents(List<FlowDependencySnapshot> dependents, List<ProjectGroupContextItem> accessibleGroups) {
        Map<Long, String> names = groupNames(accessibleGroups);
        return dependents.stream().map(item -> names.containsKey(item.groupId())
                        ? names.get(item.groupId()) + "/" + item.flowId() : "存在无权查看的下游任务")
                .distinct().collect(Collectors.joining("、"));
    }

    private ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, message);
    }

    private interface DependencyGraphView {
        @Nullable
        FlowDependencySnapshot findByGroupAndFlowId(Long groupId, String flowId);

        Map<OfflineFlowDependencyRef, FlowDependencySnapshot> findFlowsByRefs(Collection<OfflineFlowDependencyRef> refs);

        List<FlowDependencySnapshot> findDirectDependents(OfflineFlowDependencyRef self);

        boolean createsCycle(OfflineFlowDependencyRef self, List<OfflineFlowDependencyRef> newDependencies);
    }

    private record SaveFastPathOutcome<T>(boolean completed, @Nullable T result) {
        private static <T> SaveFastPathOutcome<T> fallback() {
            return new SaveFastPathOutcome<>(false, null);
        }

        private static <T> SaveFastPathOutcome<T> completed(T result) {
            return new SaveFastPathOutcome<>(true, result);
        }
    }

    record FlowDependencySnapshot(Long groupId, String path, String flowId, boolean hasSchedule,
                                  OfflineSchedulePeriod period, List<OfflineFlowDependencyRef> dependencies,
                                  OfflineCrossGroupDependency crossGroupDependency, String cron, String timezone, boolean enabled) {
    }
}
