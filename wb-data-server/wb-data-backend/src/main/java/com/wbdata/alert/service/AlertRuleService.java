package com.wbdata.alert.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wbdata.alert.dto.AlertFlowCandidateResponse;
import com.wbdata.alert.dto.AlertRuleRequest;
import com.wbdata.alert.dto.AlertRuleResponse;
import com.wbdata.alert.entity.WbAlertChannel;
import com.wbdata.alert.entity.WbAlertRule;
import com.wbdata.alert.enums.AlertScopeType;
import com.wbdata.alert.mapper.WbAlertRuleMapper;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.group.dto.GroupOwnerInfo;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class AlertRuleService {

    private static final int MAX_TIMEOUT_MINUTES = 7 * 24 * 60;
    private static final int MAX_COOLDOWN_MINUTES = 24 * 60;

    private final WbAlertRuleMapper ruleMapper;
    private final AlertChannelService channelService;
    private final AlertJsonCodec jsonCodec;
    private final WbOfflineFlowIndexMapper flowIndexMapper;
    private final GroupOwnerService groupOwnerService;

    public List<AlertRuleResponse> listRules(Long groupId,
                                             @Nullable String keyword,
                                             @Nullable Boolean enabled) {
        LambdaQueryWrapper<WbAlertRule> query = new LambdaQueryWrapper<WbAlertRule>()
                .eq(WbAlertRule::getGroupId, groupId)
                .orderByDesc(WbAlertRule::getUpdatedAt)
                .orderByDesc(WbAlertRule::getId);
        if (enabled != null) {
            query.eq(WbAlertRule::getEnabled, enabled);
        }
        List<WbAlertRule> rules = ruleMapper.selectList(query);
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        Map<Long, WbAlertChannel> channelMap = channelService.findChannelMapByGroup(groupId);

        List<AlertRuleResponse> result = new ArrayList<>();
        for (WbAlertRule rule : rules) {
            AlertRuleResponse resp = toResponse(rule, channelMap);
            if (!kw.isEmpty() && !matchesKeyword(resp, kw)) {
                continue;
            }
            result.add(resp);
        }
        return result;
    }

    @Transactional
    public AlertRuleResponse createRule(Long groupId, Long actorUserId, AlertRuleRequest request) {
        ValidatedRule validated = validateRule(groupId, request, null);
        LocalDateTime now = LocalDateTime.now();

        WbAlertRule entity = new WbAlertRule();
        entity.setGroupId(groupId);
        applyValidated(entity, validated);
        entity.setCreatedBy(actorUserId);
        entity.setUpdatedBy(actorUserId);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        try {
            ruleMapper.insert(entity);
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "告警规则名称已存在：" + validated.name());
        }

        SecurityAuditLogger.record("alert.rule.create", actorUserId, "group:" + groupId + "/rule:" + entity.getId(),
                "SUCCESS", "name=" + validated.name() + ",scope=" + validated.scopeType().name());
        return toResponse(entity, channelService.findChannelMapByGroup(groupId));
    }

    @Transactional
    public AlertRuleResponse updateRule(Long groupId, Long actorUserId, Long ruleId, AlertRuleRequest request) {
        WbAlertRule existing = requireRule(groupId, ruleId);
        ValidatedRule validated = validateRule(groupId, request, ruleId);

        applyValidated(existing, validated);
        existing.setUpdatedBy(actorUserId);
        existing.setUpdatedAt(LocalDateTime.now());

        try {
            ruleMapper.updateById(existing);
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "告警规则名称已存在：" + validated.name());
        }

        SecurityAuditLogger.record("alert.rule.update", actorUserId, "group:" + groupId + "/rule:" + ruleId,
                "SUCCESS", "name=" + validated.name() + ",enabled=" + existing.getEnabled());
        return toResponse(existing, channelService.findChannelMapByGroup(groupId));
    }

    @Transactional
    public AlertRuleResponse toggleRuleEnabled(Long groupId, Long actorUserId, Long ruleId, boolean enabled) {
        WbAlertRule existing = requireRule(groupId, ruleId);
        existing.setEnabled(enabled);
        existing.setUpdatedBy(actorUserId);
        existing.setUpdatedAt(LocalDateTime.now());
        ruleMapper.updateById(existing);

        SecurityAuditLogger.record("alert.rule.toggle", actorUserId, "group:" + groupId + "/rule:" + ruleId,
                "SUCCESS", "name=" + existing.getName() + ",enabled=" + enabled);
        return toResponse(existing, channelService.findChannelMapByGroup(groupId));
    }

    @Transactional
    public void deleteRule(Long groupId, Long actorUserId, Long ruleId) {
        WbAlertRule existing = requireRule(groupId, ruleId);
        ruleMapper.deleteById(ruleId);
        SecurityAuditLogger.record("alert.rule.delete", actorUserId, "group:" + groupId + "/rule:" + ruleId,
                "SUCCESS", "name=" + existing.getName());
    }

    public List<AlertFlowCandidateResponse> listFlowCandidates(Long groupId,
                                                               @Nullable String branch,
                                                               @Nullable String keyword) {
        String normalizedBranch = blankToNull(branch);
        List<WbOfflineFlowIndex> indexed = normalizedBranch != null
                ? flowIndexMapper.findByGroupAndBranch(groupId, normalizedBranch)
                : flowIndexMapper.findByGroup(groupId);
        if (indexed.isEmpty()) {
            return List.of();
        }
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        Set<Long> ownerIds = indexed.stream()
                .map(WbOfflineFlowIndex::getOwnerUserId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, GroupOwnerInfo> ownerMap = ownerIds.isEmpty()
                ? Map.of()
                : groupOwnerService.resolveOwners(groupId, ownerIds);

        Map<String, WbOfflineFlowIndex> byPath = new LinkedHashMap<>();
        List<WbOfflineFlowIndex> sorted = indexed.stream()
                .filter(item -> item.getFlowPath() != null && !item.getFlowPath().isBlank())
                .sorted(Comparator
                        .comparing((WbOfflineFlowIndex item) -> "main".equals(item.getBranch()) ? 0 : 1)
                        .thenComparing(WbOfflineFlowIndex::getFlowPath, String.CASE_INSENSITIVE_ORDER))
                .toList();
        for (WbOfflineFlowIndex item : sorted) {
            String flowPath = item.getFlowPath();
            String flowId = item.getFlowId() == null ? "" : item.getFlowId();
            if (!kw.isEmpty()
                    && !flowPath.toLowerCase(Locale.ROOT).contains(kw)
                    && !flowId.toLowerCase(Locale.ROOT).contains(kw)) {
                continue;
            }
            byPath.putIfAbsent(flowPath, item);
        }

        return byPath.values().stream()
                .map(item -> {
                    GroupOwnerInfo owner = item.getOwnerUserId() == null ? null : ownerMap.get(item.getOwnerUserId());
                    String ownerName = owner == null ? null
                            : (owner.displayName() != null && !owner.displayName().isBlank() ? owner.displayName() : owner.username());
                    return new AlertFlowCandidateResponse(
                            item.getFlowPath(),
                            item.getFlowId(),
                            item.getBranch(),
                            item.getOwnerUserId(),
                            ownerName
                    );
                })
                .sorted(Comparator.comparing(AlertFlowCandidateResponse::flowPath, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    private ValidatedRule validateRule(Long groupId, AlertRuleRequest request, @Nullable Long excludeRuleId) {
        String name = request.name() == null ? "" : request.name().trim();
        if (name.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "规则名称不能为空");
        }
        ensureUniqueName(groupId, name, excludeRuleId);

        AlertScopeType scopeType = AlertScopeType.parse(request.scopeType());
        if (scopeType == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的作用范围：" + request.scopeType());
        }

        boolean hasOtherPrimaryTrigger = Boolean.TRUE.equals(request.onTimeout())
                || Boolean.TRUE.equals(request.onKilled())
                || Boolean.TRUE.equals(request.onSlaBreach())
                || Boolean.TRUE.equals(request.onGitSyncFailed());
        boolean onFailed = request.onFailed() != null ? request.onFailed() : !hasOtherPrimaryTrigger;
        boolean excludeGateFailed = onFailed && Boolean.TRUE.equals(request.excludeGateFailed());
        boolean onTimeout = Boolean.TRUE.equals(request.onTimeout());
        Integer timeoutMinutes = null;
        if (onTimeout) {
            if (request.timeoutMinutes() == null || request.timeoutMinutes() < 1 || request.timeoutMinutes() > MAX_TIMEOUT_MINUTES) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "运行超时阈值必须在 1 到 10080 分钟之间");
            }
            timeoutMinutes = request.timeoutMinutes();
        }
        boolean onKilled = Boolean.TRUE.equals(request.onKilled());
        boolean onSlaBreach = Boolean.TRUE.equals(request.onSlaBreach());
        String slaDeadlineTime = onSlaBreach
                ? AlertQuietHours.validateAndNormalizeHhMm(request.slaDeadlineTime(), "SLA 截止时间")
                : null;
        boolean onGitSyncFailed = Boolean.TRUE.equals(request.onGitSyncFailed());
        boolean onRecovery = Boolean.TRUE.equals(request.onRecovery());

        if (!onFailed && !onTimeout && !onKilled && !onSlaBreach && !onGitSyncFailed) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "请至少勾选一种触发事件（执行失败、运行超时、SLA 截止时间未完成、执行中止或 Git 同步失败）"
            );
        }
        if (onRecovery && !onFailed && !onTimeout && !onSlaBreach) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "开启恢复通知时，需同时开启执行失败、运行超时或 SLA 破线告警");
        }

        String branch = blankToNull(request.branch());
        List<String> flowPaths = jsonCodec.normalizeStrings(request.flowPaths());
        boolean hasTaskScopedTrigger = onFailed || onTimeout || onKilled || onSlaBreach;
        if (scopeType == AlertScopeType.SELECTED_FLOWS && hasTaskScopedTrigger && flowPaths.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "按指定任务告警时，请至少选择一个任务");
        }
        if (scopeType == AlertScopeType.ALL_FLOWS || !hasTaskScopedTrigger) {
            scopeType = AlertScopeType.ALL_FLOWS;
            flowPaths = List.of();
        }

        Integer cooldownMinutes = null;
        if (request.cooldownMinutes() != null) {
            if (request.cooldownMinutes() < 1 || request.cooldownMinutes() > MAX_COOLDOWN_MINUTES) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "冷却静默时间必须在 1 到 1440 分钟之间");
            }
            cooldownMinutes = request.cooldownMinutes();
        }

        String rawQuietStart = blankToNull(request.quietHoursStart());
        String rawQuietEnd = blankToNull(request.quietHoursEnd());
        String quietHoursStart = null;
        String quietHoursEnd = null;
        String quietHoursTimezone = null;
        if (rawQuietStart != null || rawQuietEnd != null) {
            if (rawQuietStart == null || rawQuietEnd == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "免打扰开始时间与结束时间需同时填写");
            }
            quietHoursStart = AlertQuietHours.validateAndNormalizeHhMm(rawQuietStart, "免打扰开始时间");
            quietHoursEnd = AlertQuietHours.validateAndNormalizeHhMm(rawQuietEnd, "免打扰结束时间");
            if (quietHoursStart.equals(quietHoursEnd)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "免打扰开始时间与结束时间不能相同");
            }
            quietHoursTimezone = AlertQuietHours.validateAndNormalizeTimezone(request.quietHoursTimezone());
        }

        List<Long> channelIds = jsonCodec.normalizePositiveLongs(request.channelIds());
        if (channelIds.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请至少绑定一个通知渠道");
        }
        Map<Long, WbAlertChannel> groupChannels = channelService.findChannelMapByGroup(groupId);
        for (Long channelId : channelIds) {
            if (!groupChannels.containsKey(channelId)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "绑定的通知渠道不存在或不属于当前项目组：" + channelId);
            }
        }

        boolean enabled = request.enabled() == null || request.enabled();
        boolean mentionOwner = request.mentionOwner() == null || request.mentionOwner();
        return new ValidatedRule(
                name,
                enabled,
                scopeType,
                branch,
                flowPaths,
                onFailed,
                excludeGateFailed,
                onTimeout,
                timeoutMinutes,
                onRecovery,
                onKilled,
                onSlaBreach,
                slaDeadlineTime,
                onGitSyncFailed,
                channelIds,
                mentionOwner,
                cooldownMinutes,
                quietHoursStart,
                quietHoursEnd,
                quietHoursTimezone
        );
    }

    private void applyValidated(WbAlertRule entity, ValidatedRule validated) {
        entity.setName(validated.name());
        entity.setEnabled(validated.enabled());
        entity.setScopeType(validated.scopeType().name());
        entity.setBranch(validated.branch());
        entity.setFlowPathsJson(jsonCodec.writeStringList(validated.flowPaths()));
        entity.setOnFailed(validated.onFailed());
        entity.setExcludeGateFailed(validated.excludeGateFailed());
        entity.setOnTimeout(validated.onTimeout());
        entity.setTimeoutMinutes(validated.timeoutMinutes());
        entity.setOnRecovery(validated.onRecovery());
        entity.setOnKilled(validated.onKilled());
        entity.setOnSlaBreach(validated.onSlaBreach());
        entity.setSlaDeadlineTime(validated.slaDeadlineTime());
        entity.setOnGitSyncFailed(validated.onGitSyncFailed());
        entity.setChannelIdsJson(jsonCodec.writeLongList(validated.channelIds()));
        entity.setMentionOwner(validated.mentionOwner());
        entity.setCooldownMinutes(validated.cooldownMinutes());
        entity.setQuietHoursStart(validated.quietHoursStart());
        entity.setQuietHoursEnd(validated.quietHoursEnd());
        entity.setQuietHoursTimezone(validated.quietHoursTimezone());
    }

    private WbAlertRule requireRule(Long groupId, Long ruleId) {
        WbAlertRule existing = ruleMapper.selectOne(new LambdaQueryWrapper<WbAlertRule>()
                .eq(WbAlertRule::getId, ruleId)
                .eq(WbAlertRule::getGroupId, groupId));
        if (existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "告警规则不存在");
        }
        return existing;
    }

    private void ensureUniqueName(Long groupId, String name, @Nullable Long excludeRuleId) {
        LambdaQueryWrapper<WbAlertRule> query = new LambdaQueryWrapper<WbAlertRule>()
                .eq(WbAlertRule::getGroupId, groupId)
                .eq(WbAlertRule::getName, name);
        if (excludeRuleId != null) {
            query.ne(WbAlertRule::getId, excludeRuleId);
        }
        if (ruleMapper.exists(query)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "告警规则名称已存在：" + name);
        }
    }

    private AlertRuleResponse toResponse(WbAlertRule entity, Map<Long, WbAlertChannel> channelMap) {
        List<String> flowPaths = jsonCodec.readStringList(entity.getFlowPathsJson());
        List<Long> channelIds = jsonCodec.readLongList(entity.getChannelIdsJson());
        List<AlertRuleResponse.ChannelSummary> channels = channelIds.stream()
                .map(channelMap::get)
                .filter(Objects::nonNull)
                .map(ch -> new AlertRuleResponse.ChannelSummary(
                        ch.getId(),
                        ch.getName(),
                        ch.getChannelType(),
                        Boolean.TRUE.equals(ch.getEnabled())
                ))
                .toList();

        return new AlertRuleResponse(
                entity.getId(),
                entity.getGroupId(),
                entity.getName(),
                Boolean.TRUE.equals(entity.getEnabled()),
                entity.getScopeType(),
                entity.getBranch(),
                flowPaths,
                Boolean.TRUE.equals(entity.getOnFailed()),
                Boolean.TRUE.equals(entity.getExcludeGateFailed()),
                Boolean.TRUE.equals(entity.getOnTimeout()),
                entity.getTimeoutMinutes(),
                Boolean.TRUE.equals(entity.getOnRecovery()),
                Boolean.TRUE.equals(entity.getOnKilled()),
                Boolean.TRUE.equals(entity.getOnSlaBreach()),
                entity.getSlaDeadlineTime(),
                Boolean.TRUE.equals(entity.getOnGitSyncFailed()),
                channelIds,
                channels,
                Boolean.TRUE.equals(entity.getMentionOwner()),
                entity.getCooldownMinutes(),
                entity.getQuietHoursStart(),
                entity.getQuietHoursEnd(),
                entity.getQuietHoursTimezone(),
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }

    private static boolean matchesKeyword(AlertRuleResponse resp, String kw) {
        if (resp.name() != null && resp.name().toLowerCase(Locale.ROOT).contains(kw)) {
            return true;
        }
        if (resp.branch() != null && resp.branch().toLowerCase(Locale.ROOT).contains(kw)) {
            return true;
        }
        for (String path : resp.flowPaths()) {
            if (path.toLowerCase(Locale.ROOT).contains(kw)) {
                return true;
            }
        }
        for (AlertRuleResponse.ChannelSummary channel : resp.channels()) {
            if (channel.name() != null && channel.name().toLowerCase(Locale.ROOT).contains(kw)) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private static String blankToNull(@Nullable String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private record ValidatedRule(
            String name,
            boolean enabled,
            AlertScopeType scopeType,
            @Nullable String branch,
            List<String> flowPaths,
            boolean onFailed,
            boolean excludeGateFailed,
            boolean onTimeout,
            @Nullable Integer timeoutMinutes,
            boolean onRecovery,
            boolean onKilled,
            boolean onSlaBreach,
            @Nullable String slaDeadlineTime,
            boolean onGitSyncFailed,
            List<Long> channelIds,
            boolean mentionOwner,
            @Nullable Integer cooldownMinutes,
            @Nullable String quietHoursStart,
            @Nullable String quietHoursEnd,
            @Nullable String quietHoursTimezone
    ) {
    }
}
