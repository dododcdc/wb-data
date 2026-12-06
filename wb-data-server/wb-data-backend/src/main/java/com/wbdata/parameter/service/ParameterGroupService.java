package com.wbdata.parameter.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.auth.enums.SystemRole;
import com.wbdata.common.dto.PageQuery;
import com.wbdata.common.dto.PageResult;
import com.wbdata.environment.service.RuntimeEnvironmentService;
import com.wbdata.group.dto.AssetOwnerSummaryResponse;
import com.wbdata.group.dto.GroupOwnerInfo;
import com.wbdata.group.dto.TransferOwnerRequest;
import com.wbdata.group.dto.TransferOwnerResponse;
import com.wbdata.group.entity.WbProjectGroup;
import com.wbdata.group.mapper.WbProjectGroupMapper;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.parameter.dto.CreateParameterGroupRequest;
import com.wbdata.parameter.dto.ParameterDefinitionRequest;
import com.wbdata.parameter.dto.ParameterDefinitionResponse;
import com.wbdata.parameter.dto.ParameterGroupResponse;
import com.wbdata.parameter.dto.ParameterGroupSharingResponse;
import com.wbdata.parameter.dto.ParameterGroupSummaryResponse;
import com.wbdata.parameter.dto.ParameterPreviewRequest;
import com.wbdata.parameter.dto.ParameterPreviewResponse;
import com.wbdata.parameter.dto.ParameterPreviewValueResponse;
import com.wbdata.parameter.dto.ShareTargetGroupResponse;
import com.wbdata.parameter.dto.UpdateParameterGroupRequest;
import com.wbdata.parameter.dto.UpdateParameterGroupSharingRequest;
import com.wbdata.parameter.entity.WbParameterDefinition;
import com.wbdata.parameter.entity.WbParameterGroup;
import com.wbdata.parameter.entity.WbParameterGroupShare;
import com.wbdata.parameter.mapper.WbParameterDefinitionMapper;
import com.wbdata.parameter.mapper.WbParameterGroupMapper;
import com.wbdata.parameter.mapper.WbParameterGroupShareMapper;
import com.wbdata.parameter.model.ParameterTimeBasis;
import com.wbdata.parameter.model.ParameterValueSource;
import com.wbdata.user.entity.WbUser;
import com.wbdata.user.mapper.WbUserMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class ParameterGroupService {
    public static final String SCOPE_GLOBAL = "GLOBAL";
    public static final String SCOPE_GROUP = "GROUP";
    public static final String VISIBILITY_PRIVATE = "PRIVATE";
    public static final String VISIBILITY_SHARED_GROUPS = "SHARED_GROUPS";
    public static final String VISIBILITY_ALL_GROUPS = "ALL_GROUPS";

    private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");
    private static final Pattern ENV_CODE_PATTERN = Pattern.compile("[a-z][a-z0-9_]{1,31}");
    private static final String ACTIVE = "ACTIVE";
    private static final String ARCHIVED = "ARCHIVED";
    private static final TypeReference<Map<String, String>> ENV_VALUES_TYPE = new TypeReference<>() {
    };

    private final WbParameterGroupMapper groupMapper;
    private final WbParameterDefinitionMapper definitionMapper;
    private final GroupOwnerService groupOwnerService;
    @Nullable
    private final WbParameterGroupShareMapper shareMapper;
    @Nullable
    private final RuntimeEnvironmentService environmentService;
    @Nullable
    private final WbProjectGroupMapper projectGroupMapper;
    @Nullable
    private final WbUserMapper userMapper;
    private final ObjectMapper objectMapper;

    public ParameterGroupService(WbParameterGroupMapper groupMapper,
                                 WbParameterDefinitionMapper definitionMapper,
                                 GroupOwnerService groupOwnerService) {
        this(groupMapper, definitionMapper, groupOwnerService, null, null, null, null, new ObjectMapper());
    }

    @Autowired
    public ParameterGroupService(WbParameterGroupMapper groupMapper,
                                 WbParameterDefinitionMapper definitionMapper,
                                 GroupOwnerService groupOwnerService,
                                 @Nullable WbParameterGroupShareMapper shareMapper,
                                 @Nullable RuntimeEnvironmentService environmentService,
                                 @Nullable WbProjectGroupMapper projectGroupMapper,
                                 @Nullable WbUserMapper userMapper,
                                 @Nullable ObjectMapper objectMapper) {
        this.groupMapper = groupMapper;
        this.definitionMapper = definitionMapper;
        this.groupOwnerService = groupOwnerService;
        this.shareMapper = shareMapper;
        this.environmentService = environmentService;
        this.projectGroupMapper = projectGroupMapper;
        this.userMapper = userMapper;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public PageResult<ParameterGroupSummaryResponse> list(Long groupId, PageQuery query, String status) {
        return list(groupId, query, status, null);
    }

    public PageResult<ParameterGroupSummaryResponse> list(Long groupId, PageQuery query, String status, Long ownerUserId) {
        LambdaQueryWrapper<WbParameterGroup> wrapper = new LambdaQueryWrapper<WbParameterGroup>()
                .eq(WbParameterGroup::getGroupId, groupId)
                .orderByDesc(WbParameterGroup::getUpdatedAt)
                .orderByDesc(WbParameterGroup::getId);
        applyStatusAndKeyword(wrapper, status, query.getKeyword());
        if (ownerUserId != null) {
            wrapper.eq(WbParameterGroup::getOwnerUserId, ownerUserId);
        }

        IPage<WbParameterGroup> page = groupMapper.selectPage(query.toMyBatisPage(), wrapper);
        return buildSummaryPage(groupId, page);
    }

    public PageResult<ParameterGroupSummaryResponse> listGlobal(PageQuery query, String status) {
        LambdaQueryWrapper<WbParameterGroup> wrapper = new LambdaQueryWrapper<WbParameterGroup>()
                .eq(WbParameterGroup::getScope, SCOPE_GLOBAL)
                .orderByDesc(WbParameterGroup::getUpdatedAt)
                .orderByDesc(WbParameterGroup::getId);
        applyStatusAndKeyword(wrapper, status, query.getKeyword());
        IPage<WbParameterGroup> page = groupMapper.selectPage(query.toMyBatisPage(), wrapper);
        return buildSummaryPage(null, page);
    }

    public PageResult<ParameterGroupSummaryResponse> listSharedWithGroup(Long viewerGroupId,
                                                                         PageQuery query,
                                                                         String status) {
        Set<Long> directSharedIds = findDirectSharedParameterGroupIds(viewerGroupId);
        LambdaQueryWrapper<WbParameterGroup> wrapper = new LambdaQueryWrapper<WbParameterGroup>()
                .eq(WbParameterGroup::getScope, SCOPE_GROUP)
                .ne(WbParameterGroup::getGroupId, viewerGroupId)
                .and(it -> {
                    it.eq(WbParameterGroup::getVisibility, VISIBILITY_ALL_GROUPS);
                    if (!directSharedIds.isEmpty()) {
                        it.or().in(WbParameterGroup::getId, directSharedIds);
                    }
                })
                .orderByDesc(WbParameterGroup::getUpdatedAt)
                .orderByDesc(WbParameterGroup::getId);
        applyStatusAndKeyword(wrapper, status, query.getKeyword());
        IPage<WbParameterGroup> page = groupMapper.selectPage(query.toMyBatisPage(), wrapper);
        return buildSummaryPage(viewerGroupId, page);
    }

    public PageResult<ParameterGroupSummaryResponse> listAvailableForBinding(Long viewerGroupId,
                                                                             PageQuery query,
                                                                             String scopeFilter) {
        String normalizedScope = scopeFilter == null || scopeFilter.isBlank()
                ? "ALL"
                : scopeFilter.trim().toUpperCase(Locale.ROOT);
        Set<Long> directSharedIds = findDirectSharedParameterGroupIds(viewerGroupId);

        LambdaQueryWrapper<WbParameterGroup> wrapper = new LambdaQueryWrapper<WbParameterGroup>()
                .eq(WbParameterGroup::getStatus, ACTIVE)
                .orderByAsc(WbParameterGroup::getScope)
                .orderByDesc(WbParameterGroup::getUpdatedAt)
                .orderByDesc(WbParameterGroup::getId);

        switch (normalizedScope) {
            case "GROUP" -> wrapper.eq(WbParameterGroup::getScope, SCOPE_GROUP)
                    .eq(WbParameterGroup::getGroupId, viewerGroupId);
            case "GLOBAL" -> wrapper.eq(WbParameterGroup::getScope, SCOPE_GLOBAL);
            case "SHARED" -> wrapper.eq(WbParameterGroup::getScope, SCOPE_GROUP)
                    .ne(WbParameterGroup::getGroupId, viewerGroupId)
                    .and(it -> {
                        it.eq(WbParameterGroup::getVisibility, VISIBILITY_ALL_GROUPS);
                        if (!directSharedIds.isEmpty()) {
                            it.or().in(WbParameterGroup::getId, directSharedIds);
                        }
                    });
            case "ALL" -> wrapper.and(root -> root
                    .eq(WbParameterGroup::getScope, SCOPE_GLOBAL)
                    .or(groupCond -> groupCond.eq(WbParameterGroup::getScope, SCOPE_GROUP)
                            .and(vis -> {
                                vis.eq(WbParameterGroup::getGroupId, viewerGroupId)
                                        .or()
                                        .eq(WbParameterGroup::getVisibility, VISIBILITY_ALL_GROUPS);
                                if (!directSharedIds.isEmpty()) {
                                    vis.or().in(WbParameterGroup::getId, directSharedIds);
                                }
                            })));
            default -> throw badRequest("参数组范围筛选不支持: " + scopeFilter);
        }

        if (query.getKeyword() != null && !query.getKeyword().isBlank()) {
            String keyword = query.getKeyword().trim();
            wrapper.and(it -> it.like(WbParameterGroup::getName, keyword)
                    .or()
                    .like(WbParameterGroup::getCode, keyword));
        }

        IPage<WbParameterGroup> page = groupMapper.selectPage(query.toMyBatisPage(), wrapper);
        return buildSummaryPage(viewerGroupId, page);
    }

    public List<AssetOwnerSummaryResponse> listOwners(Long groupId) {
        List<WbParameterGroup> groups = groupMapper.selectList(new LambdaQueryWrapper<WbParameterGroup>()
                .select(WbParameterGroup::getOwnerUserId)
                .eq(WbParameterGroup::getGroupId, groupId));
        Map<Long, Long> counts = groups.stream()
                .map(WbParameterGroup::getOwnerUserId)
                .filter(Objects::nonNull)
                .collect(Collectors.groupingBy(id -> id, Collectors.counting()));
        return groupOwnerService.summarizeOwners(groupId, counts);
    }

    public long countByGroupAndOwner(Long groupId, Long ownerUserId) {
        if (groupId == null || ownerUserId == null) {
            return 0L;
        }
        return groupMapper.countByGroupAndOwnerUserId(groupId, ownerUserId);
    }

    public Map<Long, Long> countByOwnerAcrossGroups(Long ownerUserId) {
        if (ownerUserId == null) {
            return Map.of();
        }
        List<WbParameterGroupMapper.GroupCountRow> rows = groupMapper.countByOwnerAcrossGroups(ownerUserId);
        Map<Long, Long> counts = new LinkedHashMap<>();
        if (rows != null) {
            for (WbParameterGroupMapper.GroupCountRow row : rows) {
                if (row.groupId() != null && row.cnt() != null && row.cnt() > 0) {
                    counts.put(row.groupId(), row.cnt());
                }
            }
        }
        return counts;
    }

    @Transactional
    public TransferOwnerResponse transferAllFromOwnerInternal(Long groupId,
                                                              Long operatorUserId,
                                                              Long fromOwnerUserId,
                                                              Long targetOwnerUserId) {
        if (fromOwnerUserId == null) {
            throw badRequest("原负责人不能为空");
        }
        if (Objects.equals(fromOwnerUserId, targetOwnerUserId)) {
            throw badRequest("目标负责人不能与原负责人相同");
        }
        GroupOwnerInfo targetOwner = groupOwnerService.requireAssignableOwner(groupId, targetOwnerUserId);
        UpdateWrapper<WbParameterGroup> update = new UpdateWrapper<WbParameterGroup>()
                .eq("group_id", groupId)
                .eq("owner_user_id", fromOwnerUserId)
                .set("owner_user_id", targetOwner.userId())
                .set("updated_by", operatorUserId)
                .setSql("revision = revision + 1");
        int updated = groupMapper.update(null, update);
        return new TransferOwnerResponse(updated, targetOwner.userId(), targetOwner.effectiveName());
    }

    @Transactional
    public TransferOwnerResponse transferOwner(Long groupId, Long operatorUserId, TransferOwnerRequest request) {
        List<Long> distinctIds = request.ids() == null
                ? List.of()
                : request.ids().stream().filter(Objects::nonNull).distinct().toList();
        if (distinctIds.isEmpty() && request.fromOwnerUserId() == null) {
            throw badRequest("请选择要转移的参数组或指定原负责人");
        }

        GroupOwnerInfo targetOwner = groupOwnerService.requireAssignableOwner(groupId, request.targetOwnerUserId());
        boolean canManageOthers = groupOwnerService.canManageOthersOwnership(groupId, operatorUserId);

        int updated;
        if (!distinctIds.isEmpty()) {
            List<WbParameterGroup> matched = groupMapper.selectList(new LambdaQueryWrapper<WbParameterGroup>()
                    .eq(WbParameterGroup::getGroupId, groupId)
                    .in(WbParameterGroup::getId, distinctIds));
            if (matched.size() != distinctIds.size()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "包含不存在或不属于当前项目组的参数组");
            }
            if (!canManageOthers && matched.stream().anyMatch(item -> !Objects.equals(item.getOwnerUserId(), operatorUserId))) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅项目组管理员或当前负责人可转移参数组");
            }
            UpdateWrapper<WbParameterGroup> update = new UpdateWrapper<WbParameterGroup>()
                    .eq("group_id", groupId)
                    .in("id", distinctIds)
                    .and(w -> w.isNull("owner_user_id").or().ne("owner_user_id", targetOwner.userId()))
                    .set("owner_user_id", targetOwner.userId())
                    .set("updated_by", operatorUserId)
                    .setSql("revision = revision + 1");
            updated = groupMapper.update(null, update);
        } else {
            Long fromOwnerUserId = request.fromOwnerUserId();
            if (!canManageOthers && !Objects.equals(fromOwnerUserId, operatorUserId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅项目组管理员可批量转移其他负责人的参数组");
            }
            if (Objects.equals(fromOwnerUserId, targetOwner.userId())) {
                updated = 0;
            } else {
                UpdateWrapper<WbParameterGroup> update = new UpdateWrapper<WbParameterGroup>()
                        .eq("group_id", groupId)
                        .eq("owner_user_id", fromOwnerUserId)
                        .ne("owner_user_id", targetOwner.userId())
                        .set("owner_user_id", targetOwner.userId())
                        .set("updated_by", operatorUserId)
                        .setSql("revision = revision + 1");
                updated = groupMapper.update(null, update);
            }
        }

        return new TransferOwnerResponse(updated, targetOwner.userId(), targetOwner.effectiveName());
    }

    @Transactional
    public ParameterGroupResponse create(Long groupId, Long userId, CreateParameterGroupRequest request) {
        String code = normalizeCode(request.code());
        ensureCodeAvailable(SCOPE_GROUP, groupId, code);
        List<CanonicalDefinition> definitions = normalizeDefinitions(request.definitions());
        Long targetOwnerId = request.ownerUserId() != null ? request.ownerUserId() : userId;
        GroupOwnerInfo ownerInfo = groupOwnerService.requireAssignableOwner(groupId, targetOwnerId);

        WbParameterGroup group = new WbParameterGroup();
        group.setScope(SCOPE_GROUP);
        group.setGroupId(groupId);
        group.setScopeGroupId(groupId);
        group.setCode(code);
        group.setName(normalizeRequired(request.name(), "参数组名称不能为空"));
        group.setDescription(blankToNull(request.description()));
        group.setVersion(1);
        group.setRevision(1);
        group.setStatus(ACTIVE);
        group.setVisibility(VISIBILITY_PRIVATE);
        group.setOwnerUserId(ownerInfo.userId());
        group.setCreatedBy(userId);
        group.setUpdatedBy(userId);
        try {
            groupMapper.insert(group);
        } catch (DuplicateKeyException ex) {
            throw conflict("参数组代码已存在: " + code);
        }

        List<WbParameterDefinition> saved = insertDefinitions(group.getId(), definitions);
        return buildResponse(group, saved, ownerInfo);
    }

    @Transactional
    public ParameterGroupResponse createGlobal(Long userId, CreateParameterGroupRequest request) {
        String code = normalizeCode(request.code());
        ensureCodeAvailable(SCOPE_GLOBAL, null, code);
        List<CanonicalDefinition> definitions = normalizeDefinitions(request.definitions());
        Long targetOwnerId = request.ownerUserId() != null ? request.ownerUserId() : userId;
        GroupOwnerInfo ownerInfo = requireGlobalAdminOwner(targetOwnerId);

        WbParameterGroup group = new WbParameterGroup();
        group.setScope(SCOPE_GLOBAL);
        group.setGroupId(null);
        group.setScopeGroupId(0L);
        group.setCode(code);
        group.setName(normalizeRequired(request.name(), "参数组名称不能为空"));
        group.setDescription(blankToNull(request.description()));
        group.setVersion(1);
        group.setRevision(1);
        group.setStatus(ACTIVE);
        group.setVisibility(VISIBILITY_ALL_GROUPS);
        group.setOwnerUserId(ownerInfo.userId());
        group.setCreatedBy(userId);
        group.setUpdatedBy(userId);
        try {
            groupMapper.insert(group);
        } catch (DuplicateKeyException ex) {
            throw conflict("公共参数组代码已存在: " + code);
        }

        List<WbParameterDefinition> saved = insertDefinitions(group.getId(), definitions);
        return buildResponse(group, saved, ownerInfo);
    }

    public ParameterGroupResponse get(Long groupId, Long id) {
        WbParameterGroup group = requireGroup(groupId, id);
        return buildResponse(group, selectDefinitions(id), resolveSingleOwner(groupId, group.getOwnerUserId()));
    }

    public ParameterGroupResponse getGlobal(Long id) {
        WbParameterGroup group = requireGlobalGroup(id);
        return buildResponse(group, selectDefinitions(id), resolveSingleOwner(null, group.getOwnerUserId()));
    }

    public ParameterGroupResponse getAccessible(Long viewerGroupId, Long id) {
        WbParameterGroup group = requireAccessibleGroup(viewerGroupId, id);
        Long ownerScopeGroupId = isGlobal(group) ? null : group.getGroupId();
        return buildResponse(group, selectDefinitions(id), resolveSingleOwner(ownerScopeGroupId, group.getOwnerUserId()));
    }

    public Optional<ParameterGroupResponse> findByCode(Long groupId, String code) {
        WbParameterGroup group = groupMapper.selectOne(new LambdaQueryWrapper<WbParameterGroup>()
                .eq(WbParameterGroup::getScope, SCOPE_GROUP)
                .eq(WbParameterGroup::getGroupId, groupId)
                .eq(WbParameterGroup::getCode, code));
        if (group == null) {
            return Optional.empty();
        }
        return Optional.of(buildResponse(group, selectDefinitions(group.getId()),
                resolveSingleOwner(groupId, group.getOwnerUserId())));
    }

    public Optional<ParameterGroupResponse> findGlobalByCode(String code) {
        WbParameterGroup group = groupMapper.selectOne(new LambdaQueryWrapper<WbParameterGroup>()
                .eq(WbParameterGroup::getScope, SCOPE_GLOBAL)
                .eq(WbParameterGroup::getCode, code));
        if (group == null) {
            return Optional.empty();
        }
        return Optional.of(buildResponse(group, selectDefinitions(group.getId()),
                resolveSingleOwner(null, group.getOwnerUserId())));
    }

    public Optional<WbParameterGroup> findEntityByScopeAndCode(String scope, @Nullable Long groupId, String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        LambdaQueryWrapper<WbParameterGroup> wrapper = new LambdaQueryWrapper<WbParameterGroup>()
                .eq(WbParameterGroup::getCode, code);
        if (SCOPE_GLOBAL.equals(scope)) {
            wrapper.eq(WbParameterGroup::getScope, SCOPE_GLOBAL);
        } else {
            wrapper.eq(WbParameterGroup::getScope, SCOPE_GROUP)
                    .eq(WbParameterGroup::getGroupId, groupId);
        }
        return Optional.ofNullable(groupMapper.selectOne(wrapper));
    }

    public boolean isAccessibleByGroup(Long viewerGroupId, WbParameterGroup group) {
        if (group == null) {
            return false;
        }
        if (isGlobal(group)) {
            return true;
        }
        if (Objects.equals(viewerGroupId, group.getGroupId())) {
            return true;
        }
        if (VISIBILITY_ALL_GROUPS.equals(group.getVisibility())) {
            return true;
        }
        if (VISIBILITY_SHARED_GROUPS.equals(group.getVisibility()) && shareMapper != null) {
            return shareMapper.exists(new LambdaQueryWrapper<WbParameterGroupShare>()
                    .eq(WbParameterGroupShare::getParameterGroupId, group.getId())
                    .eq(WbParameterGroupShare::getTargetGroupId, viewerGroupId));
        }
        return false;
    }

    @Transactional
    public ParameterGroupResponse update(Long groupId, Long id, Long userId, UpdateParameterGroupRequest request) {
        WbParameterGroup group = requireGroup(groupId, id);
        assertCanMutateGroupParameter(groupId, group, userId);
        if (ARCHIVED.equalsIgnoreCase(group.getStatus())) {
            throw badRequest("已归档的参数组不可编辑，请先恢复");
        }
        if (!group.getRevision().equals(request.expectedRevision())) {
            throw concurrentModification();
        }

        List<WbParameterDefinition> existing = selectDefinitions(id);
        List<CanonicalDefinition> currentDefinitions = existing.stream()
                .map(this::fromEntity)
                .sorted(canonicalOrder())
                .toList();
        List<CanonicalDefinition> requestedDefinitions = normalizeDefinitions(request.definitions());
        boolean definitionsChanged = !currentDefinitions.equals(requestedDefinitions);
        String name = normalizeRequired(request.name(), "参数组名称不能为空");
        String description = blankToNull(request.description());

        boolean ownerChanged = request.ownerUserId() != null
                && !Objects.equals(group.getOwnerUserId(), request.ownerUserId());
        GroupOwnerInfo nextOwnerInfo = null;
        if (ownerChanged) {
            if (!Objects.equals(group.getOwnerUserId(), userId)
                    && !groupOwnerService.canManageOthersOwnership(groupId, userId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅项目组管理员或当前负责人可变更参数组负责人");
            }
            nextOwnerInfo = groupOwnerService.requireAssignableOwner(groupId, request.ownerUserId());
        }

        boolean metadataChanged = !Objects.equals(group.getName(), name)
                || !Objects.equals(group.getDescription(), description)
                || ownerChanged;
        if (!definitionsChanged && !metadataChanged) {
            return buildResponse(group, existing, resolveSingleOwner(groupId, group.getOwnerUserId()));
        }
        int nextVersion = definitionsChanged ? group.getVersion() + 1 : group.getVersion();
        int nextRevision = group.getRevision() + 1;

        UpdateWrapper<WbParameterGroup> update = new UpdateWrapper<WbParameterGroup>()
                .eq("id", id)
                .eq("group_id", groupId)
                .eq("revision", request.expectedRevision())
                .set("name", name)
                .set("description", description)
                .set("updated_by", userId)
                .set("version", nextVersion)
                .set("revision", nextRevision);
        if (ownerChanged) {
            update.set("owner_user_id", nextOwnerInfo.userId());
        }
        if (groupMapper.update(null, update) != 1) {
            throw concurrentModification();
        }

        List<WbParameterDefinition> saved = existing;
        if (definitionsChanged) {
            saved = replaceDefinitions(id, requestedDefinitions);
        }
        group.setName(name);
        group.setDescription(description);
        if (ownerChanged) {
            group.setOwnerUserId(nextOwnerInfo.userId());
        }
        group.setUpdatedBy(userId);
        group.setVersion(nextVersion);
        group.setRevision(nextRevision);
        GroupOwnerInfo responseOwner = ownerChanged
                ? nextOwnerInfo
                : resolveSingleOwner(groupId, group.getOwnerUserId());
        return buildResponse(group, saved, responseOwner);
    }

    @Transactional
    public ParameterGroupResponse updateGlobal(Long id, Long userId, UpdateParameterGroupRequest request) {
        WbParameterGroup group = requireGlobalGroup(id);
        if (ARCHIVED.equalsIgnoreCase(group.getStatus())) {
            throw badRequest("已归档的参数组不可编辑，请先恢复");
        }
        if (!group.getRevision().equals(request.expectedRevision())) {
            throw concurrentModification();
        }

        List<WbParameterDefinition> existing = selectDefinitions(id);
        List<CanonicalDefinition> currentDefinitions = existing.stream()
                .map(this::fromEntity)
                .sorted(canonicalOrder())
                .toList();
        List<CanonicalDefinition> requestedDefinitions = normalizeDefinitions(request.definitions());
        boolean definitionsChanged = !currentDefinitions.equals(requestedDefinitions);
        String name = normalizeRequired(request.name(), "参数组名称不能为空");
        String description = blankToNull(request.description());

        boolean ownerChanged = request.ownerUserId() != null
                && !Objects.equals(group.getOwnerUserId(), request.ownerUserId());
        GroupOwnerInfo nextOwnerInfo = null;
        if (ownerChanged) {
            nextOwnerInfo = requireGlobalAdminOwner(request.ownerUserId());
        }

        boolean metadataChanged = !Objects.equals(group.getName(), name)
                || !Objects.equals(group.getDescription(), description)
                || ownerChanged;
        if (!definitionsChanged && !metadataChanged) {
            return buildResponse(group, existing, resolveSingleOwner(null, group.getOwnerUserId()));
        }
        int nextVersion = definitionsChanged ? group.getVersion() + 1 : group.getVersion();
        int nextRevision = group.getRevision() + 1;

        UpdateWrapper<WbParameterGroup> update = new UpdateWrapper<WbParameterGroup>()
                .eq("id", id)
                .eq("scope", SCOPE_GLOBAL)
                .eq("revision", request.expectedRevision())
                .set("name", name)
                .set("description", description)
                .set("updated_by", userId)
                .set("version", nextVersion)
                .set("revision", nextRevision);
        if (ownerChanged) {
            update.set("owner_user_id", nextOwnerInfo.userId());
        }
        if (groupMapper.update(null, update) != 1) {
            throw concurrentModification();
        }

        List<WbParameterDefinition> saved = existing;
        if (definitionsChanged) {
            saved = replaceDefinitions(id, requestedDefinitions);
        }
        group.setName(name);
        group.setDescription(description);
        if (ownerChanged) {
            group.setOwnerUserId(nextOwnerInfo.userId());
        }
        group.setUpdatedBy(userId);
        group.setVersion(nextVersion);
        group.setRevision(nextRevision);
        GroupOwnerInfo responseOwner = ownerChanged
                ? nextOwnerInfo
                : resolveSingleOwner(null, group.getOwnerUserId());
        return buildResponse(group, saved, responseOwner);
    }

    @Transactional
    public ParameterGroupResponse archive(Long groupId, Long id, Long userId) {
        return changeStatus(groupId, id, userId, ARCHIVED);
    }

    @Transactional
    public ParameterGroupResponse restore(Long groupId, Long id, Long userId) {
        return changeStatus(groupId, id, userId, ACTIVE);
    }

    @Transactional
    public ParameterGroupResponse archiveGlobal(Long id, Long userId) {
        return changeGlobalStatus(id, userId, ARCHIVED);
    }

    @Transactional
    public ParameterGroupResponse restoreGlobal(Long id, Long userId) {
        return changeGlobalStatus(id, userId, ACTIVE);
    }

    public ParameterGroupSharingResponse getSharing(Long groupId, Long id) {
        WbParameterGroup group = requireGroup(groupId, id);
        String visibility = normalizeVisibilityOrDefault(group.getVisibility());
        List<Long> targetGroupIds = findShareTargetIds(id);
        List<ShareTargetGroupResponse> targets = resolveShareTargets(targetGroupIds);
        return new ParameterGroupSharingResponse(id, visibility, targetGroupIds, targets);
    }

    @Transactional
    public ParameterGroupSharingResponse updateSharing(Long groupId,
                                                       Long id,
                                                       Long operatorUserId,
                                                       UpdateParameterGroupSharingRequest request) {
        WbParameterGroup group = requireGroup(groupId, id);
        if (ARCHIVED.equalsIgnoreCase(group.getStatus())) {
            throw badRequest("已归档的参数组不可修改共享配置，请先恢复");
        }
        String visibility = parseVisibility(request.visibility());

        List<Long> targetIds = request.sharedGroupIds() == null
                ? List.of()
                : request.sharedGroupIds().stream().filter(Objects::nonNull).distinct().toList();

        if (VISIBILITY_SHARED_GROUPS.equals(visibility)) {
            if (targetIds.isEmpty()) {
                throw badRequest("指定项目组共享时至少选择一个目标项目组");
            }
            if (targetIds.contains(groupId)) {
                throw badRequest("不能将参数组共享给自身所属项目组");
            }
            validateTargetGroupsExist(targetIds);
        } else {
            targetIds = List.of();
        }

        String currentVisibility = group.getVisibility() == null ? VISIBILITY_PRIVATE : group.getVisibility();
        Set<Long> currentTargetIds = new LinkedHashSet<>(findShareTargetIds(id));
        if (Objects.equals(currentVisibility, visibility)
                && currentTargetIds.equals(new LinkedHashSet<>(targetIds))) {
            return new ParameterGroupSharingResponse(id, visibility, targetIds, resolveShareTargets(targetIds));
        }

        if (shareMapper != null) {
            shareMapper.delete(new LambdaQueryWrapper<WbParameterGroupShare>()
                    .eq(WbParameterGroupShare::getParameterGroupId, id));
            for (Long targetGroupId : targetIds) {
                WbParameterGroupShare share = new WbParameterGroupShare();
                share.setParameterGroupId(id);
                share.setTargetGroupId(targetGroupId);
                share.setCreatedBy(operatorUserId);
                shareMapper.insert(share);
            }
        }

        int nextRevision = group.getRevision() + 1;
        UpdateWrapper<WbParameterGroup> update = new UpdateWrapper<WbParameterGroup>()
                .eq("id", id)
                .eq("group_id", groupId)
                .eq("revision", group.getRevision())
                .set("visibility", visibility)
                .set("updated_by", operatorUserId)
                .set("revision", nextRevision);
        if (groupMapper.update(null, update) != 1) {
            throw concurrentModification();
        }

        return new ParameterGroupSharingResponse(id, visibility, targetIds, resolveShareTargets(targetIds));
    }

    public List<ShareTargetGroupResponse> listShareTargetGroups(Long currentGroupId) {
        if (projectGroupMapper == null) {
            return List.of();
        }
        return projectGroupMapper.selectList(new LambdaQueryWrapper<WbProjectGroup>()
                        .ne(WbProjectGroup::getId, currentGroupId)
                        .orderByAsc(WbProjectGroup::getName))
                .stream()
                .filter(g -> g.getStatus() == null || "active".equalsIgnoreCase(g.getStatus()))
                .map(g -> new ShareTargetGroupResponse(g.getId(), g.getName(), g.getDescription(), g.getStatus()))
                .toList();
    }

    public ParameterPreviewResponse preview(Long groupId, Long id, ParameterPreviewRequest request) {
        WbParameterGroup group = requireAccessibleGroup(groupId, id);
        return previewEntity(group, request);
    }

    public ParameterPreviewResponse previewGlobal(Long id, ParameterPreviewRequest request) {
        WbParameterGroup group = requireGlobalGroup(id);
        return previewEntity(group, request);
    }

    private ParameterPreviewResponse previewEntity(WbParameterGroup group, ParameterPreviewRequest request) {
        List<WbParameterDefinition> definitions = selectDefinitions(group.getId());
        boolean requiresPlannedTime = definitions.stream().anyMatch(definition ->
                ParameterValueSource.SYSTEM_TIME.name().equals(definition.getValueSource())
                        && ParameterTimeBasis.PLANNED_TIME.name().equals(definition.getTimeBasis()));
        boolean requiresExecutionStartTime = definitions.stream().anyMatch(definition ->
                ParameterValueSource.SYSTEM_TIME.name().equals(definition.getValueSource())
                        && ParameterTimeBasis.EXECUTION_START_TIME.name().equals(definition.getTimeBasis()));
        if (requiresPlannedTime && request.plannedTime() == null) {
            throw badRequest("计划时间不能为空");
        }
        if (requiresExecutionStartTime && request.executionStartTime() == null) {
            throw badRequest("执行开始时间不能为空");
        }
        String envCode = resolvePreviewEnvCode(request.envCode());
        ZoneId runtimeTimezone = parseTimezone(request.runtimeTimezone());
        OffsetDateTime plannedTime = resolvePreviewTime(
                request.plannedTime(), runtimeTimezone, "计划时间");
        OffsetDateTime executionStartTime = resolvePreviewTime(
                request.executionStartTime(), runtimeTimezone, "执行开始时间");
        Map<String, String> overrides = request.overrides() == null ? Map.of() : request.overrides();

        Set<String> knownKeys = definitions.stream()
                .map(WbParameterDefinition::getParameterKey)
                .collect(Collectors.toSet());
        List<String> unknownKeys = overrides.keySet().stream().filter(key -> !knownKeys.contains(key)).toList();
        if (!unknownKeys.isEmpty()) {
            throw badRequest("覆盖参数不存在: " + String.join(", ", unknownKeys));
        }

        List<ParameterPreviewValueResponse> values = definitions.stream().map(definition -> {
            CanonicalDefinition canonical = fromEntity(definition);
            boolean overridden = overrides.containsKey(canonical.key());
            if (overridden) {
                return new ParameterPreviewValueResponse(
                        canonical.key(),
                        canonical.valueSource().name(),
                        canonical.timeBasis() == null ? null : canonical.timeBasis().name(),
                        parseOverride(canonical, overrides.get(canonical.key())),
                        true,
                        envCode,
                        false
                );
            }
            if (canonical.valueSource() == ParameterValueSource.CONSTANT) {
                Map<String, String> envValues = canonical.envValues();
                if (!RuntimeEnvironmentService.PROD_CODE.equals(envCode) && envValues.containsKey(envCode)) {
                    return new ParameterPreviewValueResponse(
                            canonical.key(),
                            canonical.valueSource().name(),
                            null,
                            envValues.get(envCode),
                            false,
                            envCode,
                            false
                    );
                }
                boolean fallbackToProd = !RuntimeEnvironmentService.PROD_CODE.equals(envCode) && !envValues.isEmpty();
                return new ParameterPreviewValueResponse(
                        canonical.key(),
                        canonical.valueSource().name(),
                        null,
                        canonical.constantValue(),
                        false,
                        RuntimeEnvironmentService.PROD_CODE,
                        fallbackToProd
                );
            }
            String value = resolveSystemTimeValue(canonical, request, runtimeTimezone);
            return new ParameterPreviewValueResponse(
                    canonical.key(),
                    canonical.valueSource().name(),
                    canonical.timeBasis() == null ? null : canonical.timeBasis().name(),
                    value,
                    false,
                    envCode,
                    false
            );
        }).toList();

        return new ParameterPreviewResponse(
                group.getId(),
                group.getVersion(),
                envCode,
                runtimeTimezone.getId(),
                plannedTime,
                executionStartTime,
                values
        );
    }

    private String resolvePreviewEnvCode(@Nullable String requestedEnvCode) {
        if (requestedEnvCode == null || requestedEnvCode.isBlank()) {
            return RuntimeEnvironmentService.PROD_CODE;
        }
        String trimmed = requestedEnvCode.trim();
        if (environmentService != null) {
            return environmentService.requireActive(trimmed).getCode();
        }
        if (!ENV_CODE_PATTERN.matcher(trimmed).matches()) {
            throw badRequest("运行环境编码不合法: " + trimmed);
        }
        return trimmed;
    }

    private OffsetDateTime resolvePreviewTime(LocalDateTime value,
                                              ZoneId runtimeTimezone,
                                              String fieldName) {
        if (value == null) {
            return null;
        }
        List<ZoneOffset> validOffsets = runtimeTimezone.getRules().getValidOffsets(value);
        if (validOffsets.isEmpty()) {
            throw badRequest(fieldName + "在任务运行时区中不存在，请换一个时间");
        }
        if (validOffsets.size() > 1) {
            throw badRequest(fieldName + "在任务运行时区中不唯一，请换一个时间");
        }
        return value.atOffset(validOffsets.getFirst());
    }

    private ParameterGroupResponse changeStatus(Long groupId, Long id, Long userId, String status) {
        WbParameterGroup group = requireGroup(groupId, id);
        assertCanMutateGroupParameter(groupId, group, userId);
        if (!status.equals(group.getStatus())) {
            int nextRevision = group.getRevision() + 1;
            UpdateWrapper<WbParameterGroup> update = new UpdateWrapper<WbParameterGroup>()
                    .eq("id", id)
                    .eq("group_id", groupId)
                    .eq("revision", group.getRevision())
                    .set("status", status)
                    .set("updated_by", userId)
                    .set("revision", nextRevision);
            if (groupMapper.update(null, update) != 1) {
                throw concurrentModification();
            }
            group.setStatus(status);
            group.setUpdatedBy(userId);
            group.setRevision(nextRevision);
        }
        return buildResponse(group, selectDefinitions(id), resolveSingleOwner(groupId, group.getOwnerUserId()));
    }

    private ParameterGroupResponse changeGlobalStatus(Long id, Long userId, String status) {
        WbParameterGroup group = requireGlobalGroup(id);
        if (!status.equals(group.getStatus())) {
            int nextRevision = group.getRevision() + 1;
            UpdateWrapper<WbParameterGroup> update = new UpdateWrapper<WbParameterGroup>()
                    .eq("id", id)
                    .eq("scope", SCOPE_GLOBAL)
                    .eq("revision", group.getRevision())
                    .set("status", status)
                    .set("updated_by", userId)
                    .set("revision", nextRevision);
            if (groupMapper.update(null, update) != 1) {
                throw concurrentModification();
            }
            group.setStatus(status);
            group.setUpdatedBy(userId);
            group.setRevision(nextRevision);
        }
        return buildResponse(group, selectDefinitions(id), resolveSingleOwner(null, group.getOwnerUserId()));
    }

    private void assertCanMutateGroupParameter(Long groupId, WbParameterGroup group, Long userId) {
        if (Objects.equals(group.getOwnerUserId(), userId)) {
            return;
        }
        if (groupOwnerService.canManageOthersOwnership(groupId, userId)) {
            return;
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅项目组管理员或当前负责人可修改或归档参数组");
    }

    private WbParameterGroup requireGroup(Long groupId, Long id) {
        WbParameterGroup group = groupMapper.selectById(id);
        if (group == null || isGlobal(group) || !groupId.equals(group.getGroupId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "参数组不存在");
        }
        return group;
    }

    private WbParameterGroup requireGlobalGroup(Long id) {
        WbParameterGroup group = groupMapper.selectById(id);
        if (group == null || !isGlobal(group)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "公共参数组不存在");
        }
        return group;
    }

    private WbParameterGroup requireAccessibleGroup(Long viewerGroupId, Long id) {
        WbParameterGroup group = groupMapper.selectById(id);
        if (!isAccessibleByGroup(viewerGroupId, group)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "参数组不存在");
        }
        return group;
    }

    private void ensureCodeAvailable(String scope, @Nullable Long groupId, String code) {
        LambdaQueryWrapper<WbParameterGroup> wrapper = new LambdaQueryWrapper<WbParameterGroup>()
                .eq(WbParameterGroup::getScope, scope)
                .eq(WbParameterGroup::getCode, code);
        if (SCOPE_GROUP.equals(scope)) {
            wrapper.eq(WbParameterGroup::getGroupId, groupId);
        }
        Long count = groupMapper.selectCount(wrapper);
        if (count != null && count > 0) {
            throw conflict("参数组代码已存在: " + code);
        }
    }

    private List<WbParameterDefinition> selectDefinitions(Long parameterGroupId) {
        return definitionMapper.selectList(new LambdaQueryWrapper<WbParameterDefinition>()
                .eq(WbParameterDefinition::getParameterGroupId, parameterGroupId)
                .orderByAsc(WbParameterDefinition::getSortOrder)
                .orderByAsc(WbParameterDefinition::getId));
    }

    private List<WbParameterDefinition> replaceDefinitions(Long parameterGroupId,
                                                            List<CanonicalDefinition> definitions) {
        definitionMapper.delete(new LambdaQueryWrapper<WbParameterDefinition>()
                .eq(WbParameterDefinition::getParameterGroupId, parameterGroupId));
        return insertDefinitions(parameterGroupId, definitions);
    }

    private List<WbParameterDefinition> insertDefinitions(Long parameterGroupId,
                                                           List<CanonicalDefinition> definitions) {
        List<WbParameterDefinition> saved = new ArrayList<>();
        for (CanonicalDefinition definition : definitions) {
            WbParameterDefinition entity = toEntity(parameterGroupId, definition);
            definitionMapper.insert(entity);
            saved.add(entity);
        }
        return saved;
    }

    private List<CanonicalDefinition> normalizeDefinitions(List<ParameterDefinitionRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            throw badRequest("参数组至少需要一个参数");
        }
        if (requests.size() > 200) {
            throw badRequest("单个参数组最多包含 200 个参数");
        }
        Set<String> keys = new HashSet<>();
        List<CanonicalDefinition> normalized = new ArrayList<>();
        for (int index = 0; index < requests.size(); index++) {
            ParameterDefinitionRequest request = requests.get(index);
            String key = normalizeKey(request.key());
            if (!keys.add(key)) {
                throw badRequest("参数键重复: " + key);
            }
            ParameterValueSource valueSource = parseEnum(ParameterValueSource.class, request.valueSource(), "参数来源不支持: " + key);
            int sortOrder = request.sortOrder() == null ? index : request.sortOrder();
            if (sortOrder < 0) {
                throw badRequest("参数排序值不能小于 0: " + key);
            }
            normalized.add(normalizeDefinition(request, key, valueSource, sortOrder));
        }
        return normalized.stream().sorted(canonicalOrder()).toList();
    }

    private CanonicalDefinition normalizeDefinition(ParameterDefinitionRequest request,
                                                    String key,
                                                    ParameterValueSource valueSource,
                                                    int sortOrder) {
        String description = blankToNull(request.description());
        if (valueSource == ParameterValueSource.CONSTANT) {
            String constant = normalizeConstant(request.constantValue(), key);
            Map<String, String> envValues = normalizeEnvValues(request.envValues(), key);
            return new CanonicalDefinition(key, valueSource, constant, envValues, null, null, 0,
                    description, sortOrder);
        }

        ParameterTimeBasis timeBasis = parseEnum(
                ParameterTimeBasis.class, request.timeBasis(), "时间基准不支持: " + key);
        int offsetDays = request.offsetDays() == null ? 0 : request.offsetDays();
        String format = normalizeRequired(request.format(), "时间参数必须配置格式: " + key);
        try {
            DateTimeFormatter.ofPattern(format, Locale.ROOT);
        } catch (IllegalArgumentException ex) {
            throw badRequest("时间格式不合法: " + key);
        }
        return new CanonicalDefinition(key, valueSource, null, Map.of(), timeBasis, format,
                offsetDays, description, sortOrder);
    }

    private Map<String, String> normalizeEnvValues(@Nullable Map<String, String> rawEnvValues, String key) {
        if (rawEnvValues == null || rawEnvValues.isEmpty()) {
            return Map.of();
        }
        Map<String, String> sorted = new TreeMap<>();
        for (Map.Entry<String, String> entry : rawEnvValues.entrySet()) {
            String envCode = entry.getKey() == null ? "" : entry.getKey().trim();
            if (envCode.isEmpty()) {
                throw badRequest("环境编码不能为空: " + key);
            }
            if (RuntimeEnvironmentService.PROD_CODE.equals(envCode)) {
                throw badRequest("生产环境请直接填写主参数值: " + key);
            }
            if (environmentService != null) {
                environmentService.requireActiveNonProd(envCode);
            } else if (!ENV_CODE_PATTERN.matcher(envCode).matches()) {
                throw badRequest("运行环境编码不合法: " + envCode);
            }
            String value = entry.getValue();
            if (value == null) {
                continue;
            }
            sorted.put(envCode, value);
        }
        return sorted.isEmpty() ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(sorted));
    }

    private String normalizeConstant(String value, String key) {
        if (value == null) {
            throw badRequest("常量参数不能为空: " + key);
        }
        return value;
    }

    private String resolveSystemTimeValue(CanonicalDefinition definition,
                                          ParameterPreviewRequest request,
                                          ZoneId runtimeTimezone) {
        LocalDateTime referenceTime = definition.timeBasis() == ParameterTimeBasis.PLANNED_TIME
                ? request.plannedTime()
                : request.executionStartTime();
        if (referenceTime == null) {
            throw badRequest("计划时间不能为空: " + definition.key());
        }
        return referenceTime.atZone(runtimeTimezone)
                .plusDays(definition.offsetDays())
                .format(DateTimeFormatter.ofPattern(definition.format(), Locale.ROOT));
    }

    private String parseOverride(CanonicalDefinition definition, String value) {
        if (value == null) {
            throw badRequest("V1 不支持 null 参数: " + definition.key());
        }
        return value;
    }

    private CanonicalDefinition fromEntity(WbParameterDefinition entity) {
        return new CanonicalDefinition(
                entity.getParameterKey(),
                ParameterValueSource.valueOf(entity.getValueSource()),
                entity.getConstantValue(),
                readEnvValuesJson(entity.getEnvValues()),
                entity.getTimeBasis() == null ? null : ParameterTimeBasis.valueOf(entity.getTimeBasis()),
                entity.getValueFormat(),
                entity.getOffsetDays() == null ? 0 : entity.getOffsetDays(),
                entity.getDescription(),
                entity.getSortOrder()
        );
    }

    private WbParameterDefinition toEntity(Long parameterGroupId, CanonicalDefinition definition) {
        WbParameterDefinition entity = new WbParameterDefinition();
        entity.setParameterGroupId(parameterGroupId);
        entity.setParameterKey(definition.key());
        entity.setValueSource(definition.valueSource().name());
        entity.setConstantValue(definition.constantValue());
        entity.setEnvValues(writeEnvValuesJson(definition.envValues()));
        entity.setTimeBasis(definition.timeBasis() == null ? null : definition.timeBasis().name());
        entity.setValueFormat(definition.format());
        entity.setOffsetDays(definition.offsetDays());
        entity.setDescription(definition.description());
        entity.setSortOrder(definition.sortOrder());
        return entity;
    }

    private Map<String, String> readEnvValuesJson(@Nullable String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, String> parsed = objectMapper.readValue(json, ENV_VALUES_TYPE);
            if (parsed == null || parsed.isEmpty()) {
                return Map.of();
            }
            Map<String, String> sorted = new TreeMap<>();
            parsed.forEach((k, v) -> {
                if (k != null && !k.isBlank() && v != null) {
                    sorted.put(k, v);
                }
            });
            return sorted.isEmpty() ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(sorted));
        } catch (JsonProcessingException ex) {
            return Map.of();
        }
    }

    @Nullable
    private String writeEnvValuesJson(@Nullable Map<String, String> envValues) {
        if (envValues == null || envValues.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(envValues);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化参数环境值失败", ex);
        }
    }

    private PageResult<ParameterGroupSummaryResponse> buildSummaryPage(@Nullable Long contextGroupId,
                                                                       IPage<WbParameterGroup> page) {
        List<WbParameterGroup> records = page.getRecords();
        List<Long> ids = records.stream().map(WbParameterGroup::getId).toList();
        Map<Long, Long> counts = ids.isEmpty()
                ? Map.of()
                : definitionMapper.selectList(new LambdaQueryWrapper<WbParameterDefinition>()
                        .in(WbParameterDefinition::getParameterGroupId, ids)).stream()
                .collect(Collectors.groupingBy(WbParameterDefinition::getParameterGroupId, Collectors.counting()));

        Map<Long, Integer> shareCounts = countSharesByParameterGroupIds(ids);
        Map<Long, String> groupNames = resolveGroupNames(records.stream()
                .map(WbParameterGroup::getGroupId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet()));

        Map<Long, GroupOwnerInfo> ownerMap = resolveOwnersForMixedScope(contextGroupId, records);

        PageResult<WbParameterGroup> raw = PageResult.of(page);
        return raw.convert(group -> {
            String scope = effectiveScope(group);
            String sourceGroupName = SCOPE_GLOBAL.equals(scope)
                    ? "系统公共"
                    : groupNames.get(group.getGroupId());
            return toSummary(
                    group,
                    scope,
                    sourceGroupName,
                    shareCounts.getOrDefault(group.getId(), 0),
                    counts.getOrDefault(group.getId(), 0L),
                    ownerMap.get(group.getOwnerUserId())
            );
        });
    }

    private Map<Long, GroupOwnerInfo> resolveOwnersForMixedScope(@Nullable Long contextGroupId,
                                                                   List<WbParameterGroup> records) {
        if (records.isEmpty()) {
            return Map.of();
        }
        Map<Long, GroupOwnerInfo> merged = new HashMap<>();
        Map<Long, List<Long>> ownerIdsByGroup = new LinkedHashMap<>();
        List<Long> globalOwnerIds = new ArrayList<>();
        for (WbParameterGroup record : records) {
            if (record.getOwnerUserId() == null) {
                continue;
            }
            if (isGlobal(record)) {
                globalOwnerIds.add(record.getOwnerUserId());
            } else {
                Long ownerGroupId = record.getGroupId() != null ? record.getGroupId() : contextGroupId;
                ownerIdsByGroup.computeIfAbsent(ownerGroupId, ignored -> new ArrayList<>())
                        .add(record.getOwnerUserId());
            }
        }
        if (!globalOwnerIds.isEmpty()) {
            merged.putAll(groupOwnerService.resolveOwners(0L, globalOwnerIds));
        }
        for (Map.Entry<Long, List<Long>> entry : ownerIdsByGroup.entrySet()) {
            merged.putAll(groupOwnerService.resolveOwners(entry.getKey(), entry.getValue()));
        }
        return merged;
    }

    private GroupOwnerInfo resolveSingleOwner(@Nullable Long groupId, @Nullable Long ownerUserId) {
        if (ownerUserId == null) {
            return null;
        }
        Long resolveGroupId = groupId == null ? 0L : groupId;
        return groupOwnerService.resolveOwners(resolveGroupId, List.of(ownerUserId)).get(ownerUserId);
    }

    private GroupOwnerInfo requireGlobalAdminOwner(Long ownerUserId) {
        if (ownerUserId == null) {
            throw badRequest("负责人不能为空");
        }
        if (userMapper != null) {
            WbUser user = userMapper.selectById(ownerUserId);
            if (user == null || !"ACTIVE".equals(user.getStatus())) {
                throw badRequest("指定的负责人不存在或已停用");
            }
            if (!SystemRole.SYSTEM_ADMIN.name().equals(user.getSystemRole())) {
                throw badRequest("公共参数组负责人必须是系统管理员");
            }
            return new GroupOwnerInfo(user.getId(), user.getUsername(), user.getDisplayName(), "ACTIVE");
        }
        return groupOwnerService.requireAssignableOwner(0L, ownerUserId);
    }

    private ParameterGroupResponse buildResponse(
            WbParameterGroup group,
            List<WbParameterDefinition> definitions,
            @Nullable GroupOwnerInfo ownerInfo) {
        String scope = effectiveScope(group);
        String visibility = normalizeVisibilityOrDefault(group.getVisibility());
        String sourceGroupName = SCOPE_GLOBAL.equals(scope)
                ? "系统公共"
                : resolveGroupName(group.getGroupId());
        List<Long> sharedGroupIds = SCOPE_GROUP.equals(scope) && VISIBILITY_SHARED_GROUPS.equals(visibility)
                ? findShareTargetIds(group.getId())
                : List.of();
        return new ParameterGroupResponse(
                group.getId(),
                scope,
                group.getGroupId(),
                sourceGroupName,
                group.getCode(),
                group.getName(),
                group.getDescription(),
                group.getVersion(),
                group.getRevision(),
                group.getStatus(),
                visibility,
                sharedGroupIds.size(),
                sharedGroupIds,
                group.getOwnerUserId(),
                ownerInfo != null ? ownerInfo.effectiveName() : null,
                ownerInfo != null ? ownerInfo.username() : null,
                ownerInfo != null ? ownerInfo.status() : (group.getOwnerUserId() != null ? "UNKNOWN" : null),
                group.getCreatedBy(),
                group.getUpdatedBy(),
                group.getCreatedAt(),
                group.getUpdatedAt(),
                definitions.stream().map(this::toDefinitionResponse).toList()
        );
    }

    private ParameterDefinitionResponse toDefinitionResponse(WbParameterDefinition definition) {
        return new ParameterDefinitionResponse(
                definition.getId(),
                definition.getParameterKey(),
                definition.getValueSource(),
                definition.getConstantValue(),
                readEnvValuesJson(definition.getEnvValues()),
                definition.getTimeBasis(),
                definition.getValueFormat(),
                definition.getOffsetDays(),
                definition.getDescription(),
                definition.getSortOrder()
        );
    }

    private ParameterGroupSummaryResponse toSummary(
            WbParameterGroup group,
            String scope,
            @Nullable String sourceGroupName,
            int sharedGroupCount,
            long parameterCount,
            @Nullable GroupOwnerInfo ownerInfo) {
        return new ParameterGroupSummaryResponse(
                group.getId(),
                scope,
                group.getGroupId(),
                sourceGroupName,
                group.getCode(),
                group.getName(),
                group.getDescription(),
                group.getVersion(),
                group.getRevision(),
                group.getStatus(),
                normalizeVisibilityOrDefault(group.getVisibility()),
                sharedGroupCount,
                parameterCount,
                group.getOwnerUserId(),
                ownerInfo != null ? ownerInfo.effectiveName() : null,
                ownerInfo != null ? ownerInfo.username() : null,
                ownerInfo != null ? ownerInfo.status() : (group.getOwnerUserId() != null ? "UNKNOWN" : null),
                group.getCreatedBy(),
                group.getUpdatedBy(),
                group.getCreatedAt(),
                group.getUpdatedAt()
        );
    }

    private Set<Long> findDirectSharedParameterGroupIds(Long viewerGroupId) {
        if (shareMapper == null || viewerGroupId == null) {
            return Set.of();
        }
        return shareMapper.selectList(new LambdaQueryWrapper<WbParameterGroupShare>()
                        .eq(WbParameterGroupShare::getTargetGroupId, viewerGroupId))
                .stream()
                .map(WbParameterGroupShare::getParameterGroupId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }

    private List<Long> findShareTargetIds(Long parameterGroupId) {
        if (shareMapper == null || parameterGroupId == null) {
            return List.of();
        }
        return shareMapper.selectList(new LambdaQueryWrapper<WbParameterGroupShare>()
                        .eq(WbParameterGroupShare::getParameterGroupId, parameterGroupId)
                        .orderByAsc(WbParameterGroupShare::getId))
                .stream()
                .map(WbParameterGroupShare::getTargetGroupId)
                .filter(Objects::nonNull)
                .toList();
    }

    private Map<Long, Integer> countSharesByParameterGroupIds(List<Long> ids) {
        if (shareMapper == null || ids.isEmpty()) {
            return Map.of();
        }
        return shareMapper.selectList(new LambdaQueryWrapper<WbParameterGroupShare>()
                        .in(WbParameterGroupShare::getParameterGroupId, ids))
                .stream()
                .collect(Collectors.groupingBy(
                        WbParameterGroupShare::getParameterGroupId,
                        Collectors.collectingAndThen(Collectors.counting(), Long::intValue)
                ));
    }

    private List<ShareTargetGroupResponse> resolveShareTargets(List<Long> groupIds) {
        if (projectGroupMapper == null || groupIds.isEmpty()) {
            return List.of();
        }
        Map<Long, WbProjectGroup> groupsById = projectGroupMapper.selectBatchIds(groupIds).stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(WbProjectGroup::getId, Function.identity()));
        List<ShareTargetGroupResponse> result = new ArrayList<>();
        for (Long id : groupIds) {
            WbProjectGroup group = groupsById.get(id);
            if (group != null) {
                result.add(new ShareTargetGroupResponse(
                        group.getId(), group.getName(), group.getDescription(), group.getStatus()));
            }
        }
        return result;
    }

    private void validateTargetGroupsExist(List<Long> targetIds) {
        if (projectGroupMapper == null) {
            return;
        }
        List<WbProjectGroup> groups = projectGroupMapper.selectBatchIds(targetIds);
        if (groups.size() != targetIds.size()) {
            throw badRequest("包含不存在的目标项目组");
        }
        boolean anyDisabled = groups.stream()
                .anyMatch(g -> g.getStatus() != null && !"active".equalsIgnoreCase(g.getStatus()));
        if (anyDisabled) {
            throw badRequest("不能共享给已停用的项目组");
        }
    }

    @Nullable
    private String resolveGroupName(@Nullable Long groupId) {
        if (projectGroupMapper == null || groupId == null) {
            return null;
        }
        WbProjectGroup group = projectGroupMapper.selectById(groupId);
        return group != null ? group.getName() : null;
    }

    private Map<Long, String> resolveGroupNames(Collection<Long> groupIds) {
        if (projectGroupMapper == null || groupIds == null || groupIds.isEmpty()) {
            return Map.of();
        }
        return projectGroupMapper.selectBatchIds(groupIds).stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(WbProjectGroup::getId, WbProjectGroup::getName));
    }

    private void applyStatusAndKeyword(LambdaQueryWrapper<WbParameterGroup> wrapper,
                                       @Nullable String status,
                                       @Nullable String keyword) {
        if (status != null && !status.isBlank()) {
            wrapper.eq(WbParameterGroup::getStatus, parseStatus(status));
        }
        if (keyword != null && !keyword.isBlank()) {
            String trimmed = keyword.trim();
            wrapper.and(it -> it.like(WbParameterGroup::getName, trimmed)
                    .or()
                    .like(WbParameterGroup::getCode, trimmed));
        }
    }

    private boolean isGlobal(WbParameterGroup group) {
        return SCOPE_GLOBAL.equals(effectiveScope(group));
    }

    private String effectiveScope(WbParameterGroup group) {
        if (group.getScope() != null && !group.getScope().isBlank()) {
            return group.getScope();
        }
        return group.getGroupId() == null ? SCOPE_GLOBAL : SCOPE_GROUP;
    }

    private String normalizeVisibilityOrDefault(@Nullable String visibility) {
        if (visibility == null || visibility.isBlank()) {
            return VISIBILITY_PRIVATE;
        }
        return visibility;
    }

    private String parseVisibility(String visibility) {
        String normalized = normalizeRequired(visibility, "可见范围不能为空").toUpperCase(Locale.ROOT);
        if (!VISIBILITY_PRIVATE.equals(normalized)
                && !VISIBILITY_SHARED_GROUPS.equals(normalized)
                && !VISIBILITY_ALL_GROUPS.equals(normalized)) {
            throw badRequest("不支持的共享范围: " + visibility);
        }
        return normalized;
    }

    private Comparator<CanonicalDefinition> canonicalOrder() {
        return Comparator.comparingInt(CanonicalDefinition::sortOrder).thenComparing(CanonicalDefinition::key);
    }

    private String normalizeCode(String code) {
        String normalized = normalizeRequired(code, "参数组代码不能为空");
        if (!KEY_PATTERN.matcher(normalized).matches()) {
            throw badRequest("参数组代码格式不正确");
        }
        return normalized;
    }

    private String normalizeKey(String key) {
        String normalized = normalizeRequired(key, "参数键不能为空");
        if (!KEY_PATTERN.matcher(normalized).matches()) {
            throw badRequest("参数键格式不正确: " + normalized);
        }
        if (normalized.toLowerCase(Locale.ROOT).startsWith("wbdata_")) {
            throw badRequest("wbdata_ 前缀保留给系统使用: " + normalized);
        }
        return normalized;
    }

    private String parseStatus(String status) {
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!ACTIVE.equals(normalized) && !ARCHIVED.equals(normalized)) {
            throw badRequest("参数组状态不支持: " + status);
        }
        return normalized;
    }

    private <T extends Enum<T>> T parseEnum(Class<T> enumType, String value, String message) {
        if (value == null || value.isBlank()) {
            throw badRequest(message);
        }
        try {
            return Enum.valueOf(enumType, value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw badRequest(message);
        }
    }

    private ZoneId parseTimezone(String timezone) {
        String normalized = normalizeRequired(timezone, "任务运行时区不能为空");
        try {
            return ZoneId.of(normalized);
        } catch (RuntimeException ex) {
            throw badRequest("任务运行时区不合法");
        }
    }

    private String normalizeRequired(String value, String message) {
        if (value == null || value.isBlank()) {
            throw badRequest(message);
        }
        return value.trim();
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private ResponseStatusException concurrentModification() {
        return conflict("参数组已被其他操作修改，请刷新后重试");
    }

    private record CanonicalDefinition(
            String key,
            ParameterValueSource valueSource,
            String constantValue,
            Map<String, String> envValues,
            ParameterTimeBasis timeBasis,
            String format,
            int offsetDays,
            String description,
            int sortOrder
    ) {
    }
}
