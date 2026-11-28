package com.wbdata.environment.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.wbdata.environment.dto.CreateRuntimeEnvironmentRequest;
import com.wbdata.environment.dto.RuntimeEnvironmentResponse;
import com.wbdata.environment.dto.UpdateRuntimeEnvironmentRequest;
import com.wbdata.environment.entity.WbRuntimeEnvironment;
import com.wbdata.environment.mapper.WbRuntimeEnvironmentMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

@Service
public class RuntimeEnvironmentService {

    public static final String PROD_CODE = "prod";
    public static final String DEFAULT_DEV_CODE = "dev";
    private static final String ACTIVE = "ACTIVE";
    private static final String ARCHIVED = "ARCHIVED";
    private static final Pattern CODE_PATTERN = Pattern.compile("[a-z][a-z0-9_]{1,31}");

    private final WbRuntimeEnvironmentMapper environmentMapper;
    @Nullable
    private final EnvironmentUsagePort environmentUsagePort;

    @Autowired
    public RuntimeEnvironmentService(WbRuntimeEnvironmentMapper environmentMapper,
                                     @Nullable EnvironmentUsagePort environmentUsagePort) {
        this.environmentMapper = environmentMapper;
        this.environmentUsagePort = environmentUsagePort;
    }

    public RuntimeEnvironmentService(WbRuntimeEnvironmentMapper environmentMapper) {
        this(environmentMapper, null);
    }

    public List<RuntimeEnvironmentResponse> list(String status) {
        LambdaQueryWrapper<WbRuntimeEnvironment> wrapper = new LambdaQueryWrapper<WbRuntimeEnvironment>()
                .orderByAsc(WbRuntimeEnvironment::getSortOrder)
                .orderByAsc(WbRuntimeEnvironment::getId);
        if (status != null && !status.isBlank()) {
            wrapper.eq(WbRuntimeEnvironment::getStatus, parseStatus(status));
        }
        return environmentMapper.selectList(wrapper).stream()
                .map(this::toResponse)
                .toList();
    }

    public List<RuntimeEnvironmentResponse> listActive() {
        return list(ACTIVE);
    }

    public Optional<WbRuntimeEnvironment> findByCode(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(environmentMapper.selectOne(new LambdaQueryWrapper<WbRuntimeEnvironment>()
                .eq(WbRuntimeEnvironment::getCode, code.trim())));
    }

    public WbRuntimeEnvironment requireActive(String code) {
        if (code == null || code.isBlank()) {
            throw badRequest("运行环境编码不能为空");
        }
        String normalized = code.trim();
        WbRuntimeEnvironment env = environmentMapper.selectOne(new LambdaQueryWrapper<WbRuntimeEnvironment>()
                .eq(WbRuntimeEnvironment::getCode, normalized));
        if (env == null) {
            throw badRequest("运行环境不存在: " + normalized);
        }
        if (!ACTIVE.equals(env.getStatus())) {
            throw badRequest("运行环境已归档: " + normalized);
        }
        return env;
    }

    public WbRuntimeEnvironment requireActiveNonProd(String code) {
        WbRuntimeEnvironment env = requireActive(code);
        if (Boolean.TRUE.equals(env.getIsProd())) {
            throw badRequest("不能选择生产环境");
        }
        return env;
    }

    public String getDefaultDebugCode() {
        WbRuntimeEnvironment defaultDebug = environmentMapper.selectOne(new LambdaQueryWrapper<WbRuntimeEnvironment>()
                .eq(WbRuntimeEnvironment::getStatus, ACTIVE)
                .eq(WbRuntimeEnvironment::getIsDefaultDebug, true)
                .eq(WbRuntimeEnvironment::getIsProd, false)
                .last("LIMIT 1"));
        if (defaultDebug != null && defaultDebug.getCode() != null && !defaultDebug.getCode().isBlank()) {
            return defaultDebug.getCode();
        }
        return DEFAULT_DEV_CODE;
    }

    @Transactional
    public RuntimeEnvironmentResponse create(Long userId, CreateRuntimeEnvironmentRequest request) {
        String code = normalizeCode(request.code());
        if (findByCode(code).isPresent()) {
            throw conflict("运行环境编码已存在: " + code);
        }
        String name = normalizeRequired(request.name(), "环境名称不能为空");
        boolean setDefaultDebug = Boolean.TRUE.equals(request.isDefaultDebug());
        if (setDefaultDebug) {
            clearDefaultDebugFlag(null);
        }

        WbRuntimeEnvironment env = new WbRuntimeEnvironment();
        env.setCode(code);
        env.setName(name);
        env.setDescription(blankToNull(request.description()));
        env.setIsProd(false);
        env.setIsDefaultDebug(setDefaultDebug);
        env.setIsBuiltin(false);
        env.setStatus(ACTIVE);
        env.setSortOrder(request.sortOrder() != null ? request.sortOrder() : 50);
        env.setCreatedBy(userId);
        env.setUpdatedBy(userId);
        try {
            environmentMapper.insert(env);
        } catch (DuplicateKeyException ex) {
            throw conflict("运行环境编码已存在: " + code);
        }
        return toResponse(environmentMapper.selectById(env.getId()) != null
                ? environmentMapper.selectById(env.getId())
                : env);
    }

    @Transactional
    public RuntimeEnvironmentResponse update(Long id, Long userId, UpdateRuntimeEnvironmentRequest request) {
        WbRuntimeEnvironment env = requireById(id);
        String name = normalizeRequired(request.name(), "环境名称不能为空");
        Boolean requestedDefaultDebug = request.isDefaultDebug();
        if (Boolean.TRUE.equals(requestedDefaultDebug)) {
            if (Boolean.TRUE.equals(env.getIsProd())) {
                throw badRequest("生产环境不能设为默认调试环境");
            }
            if (!ACTIVE.equals(env.getStatus())) {
                throw badRequest("已归档的环境不能设为默认调试环境");
            }
            clearDefaultDebugFlag(id);
            env.setIsDefaultDebug(true);
        } else if (Boolean.FALSE.equals(requestedDefaultDebug)) {
            if (Boolean.TRUE.equals(env.getIsDefaultDebug()) && DEFAULT_DEV_CODE.equals(env.getCode())) {
                throw badRequest("请先将其他可用测试环境设为默认调试环境，再取消当前默认");
            }
            env.setIsDefaultDebug(false);
        }

        env.setName(name);
        env.setDescription(blankToNull(request.description()));
        if (request.sortOrder() != null) {
            env.setSortOrder(request.sortOrder());
        }
        env.setUpdatedBy(userId);
        environmentMapper.updateById(env);
        return toResponse(env);
    }

    @Transactional
    public RuntimeEnvironmentResponse archive(Long id, Long userId) {
        WbRuntimeEnvironment env = requireById(id);
        if (Boolean.TRUE.equals(env.getIsProd())) {
            throw badRequest("生产环境不可归档");
        }
        if (Boolean.TRUE.equals(env.getIsBuiltin())) {
            throw badRequest("内置环境不可归档");
        }
        if (ARCHIVED.equals(env.getStatus())) {
            return toResponse(env);
        }
        if (environmentUsagePort != null) {
            long activeSyncCount = environmentUsagePort.countActiveReferences(env.getCode());
            if (activeSyncCount > 0) {
                throw conflict("仍有 " + activeSyncCount + " 个启用中的分支同步绑定了该环境，请先停用或切换分支环境");
            }
        }
        if (Boolean.TRUE.equals(env.getIsDefaultDebug())) {
            env.setIsDefaultDebug(false);
            restoreDefaultDebugToBuiltin();
        }
        env.setStatus(ARCHIVED);
        env.setUpdatedBy(userId);
        environmentMapper.updateById(env);
        return toResponse(env);
    }

    @Transactional
    public RuntimeEnvironmentResponse restore(Long id, Long userId) {
        WbRuntimeEnvironment env = requireById(id);
        if (ACTIVE.equals(env.getStatus())) {
            return toResponse(env);
        }
        env.setStatus(ACTIVE);
        env.setUpdatedBy(userId);
        environmentMapper.updateById(env);
        return toResponse(env);
    }

    private void clearDefaultDebugFlag(@Nullable Long excludeId) {
        UpdateWrapper<WbRuntimeEnvironment> clear = new UpdateWrapper<WbRuntimeEnvironment>()
                .eq("is_default_debug", true)
                .set("is_default_debug", false);
        if (excludeId != null) {
            clear.ne("id", excludeId);
        }
        environmentMapper.update(null, clear);
    }

    private void restoreDefaultDebugToBuiltin() {
        UpdateWrapper<WbRuntimeEnvironment> restore = new UpdateWrapper<WbRuntimeEnvironment>()
                .eq("code", DEFAULT_DEV_CODE)
                .set("is_default_debug", true);
        environmentMapper.update(null, restore);
    }

    private WbRuntimeEnvironment requireById(Long id) {
        WbRuntimeEnvironment env = environmentMapper.selectById(id);
        if (env == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "运行环境不存在");
        }
        return env;
    }

    private RuntimeEnvironmentResponse toResponse(WbRuntimeEnvironment env) {
        return new RuntimeEnvironmentResponse(
                env.getId(),
                env.getCode(),
                env.getName(),
                env.getDescription(),
                Boolean.TRUE.equals(env.getIsProd()),
                Boolean.TRUE.equals(env.getIsDefaultDebug()),
                Boolean.TRUE.equals(env.getIsBuiltin()),
                env.getStatus(),
                env.getSortOrder() == null ? 0 : env.getSortOrder(),
                env.getCreatedAt(),
                env.getUpdatedAt()
        );
    }

    private String normalizeCode(String code) {
        String normalized = normalizeRequired(code, "环境编码不能为空");
        if (!CODE_PATTERN.matcher(normalized).matches()) {
            throw badRequest("环境编码只能以小写字母开头，包含小写字母、数字和下划线，长度 2-32");
        }
        return normalized;
    }

    private String parseStatus(String status) {
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!ACTIVE.equals(normalized) && !ARCHIVED.equals(normalized)) {
            throw badRequest("运行环境状态不支持: " + status);
        }
        return normalized;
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
}
