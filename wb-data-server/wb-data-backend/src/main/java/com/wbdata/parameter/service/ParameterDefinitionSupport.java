package com.wbdata.parameter.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.environment.service.RuntimeEnvironmentService;
import com.wbdata.parameter.dto.ParameterDefinitionRequest;
import com.wbdata.parameter.dto.ParameterDefinitionResponse;
import com.wbdata.parameter.dto.ParameterPreviewRequest;
import com.wbdata.parameter.dto.ParameterPreviewResponse;
import com.wbdata.parameter.dto.ParameterPreviewValueResponse;
import com.wbdata.parameter.entity.WbParameterDefinition;
import com.wbdata.parameter.entity.WbParameterGroup;
import com.wbdata.parameter.model.ParameterTimeBasis;
import com.wbdata.parameter.model.ParameterValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 参数定义规范化、环境值 JSON 编解码与预览求值深模块：
 * 将纯定义校验、实体/DTO 映射和预览计算从 {@link ParameterGroupService} 的 CRUD/权限/共享编排中剥离。
 */
final class ParameterDefinitionSupport {

    private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");
    private static final Pattern ENV_CODE_PATTERN = Pattern.compile("[a-z][a-z0-9_]{1,31}");
    private static final TypeReference<Map<String, String>> ENV_VALUES_TYPE = new TypeReference<>() {
    };

    @Nullable
    private final RuntimeEnvironmentService environmentService;
    private final ObjectMapper objectMapper;

    ParameterDefinitionSupport(@Nullable RuntimeEnvironmentService environmentService,
                               @Nullable ObjectMapper objectMapper) {
        this.environmentService = environmentService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    List<CanonicalDefinition> normalizeDefinitions(List<ParameterDefinitionRequest> requests) {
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

    List<CanonicalDefinition> canonicalizeEntities(List<WbParameterDefinition> entities) {
        return entities.stream()
                .map(this::fromEntity)
                .sorted(canonicalOrder())
                .toList();
    }

    WbParameterDefinition toEntity(Long parameterGroupId, CanonicalDefinition definition) {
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

    ParameterDefinitionResponse toDefinitionResponse(WbParameterDefinition definition) {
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

    ParameterPreviewResponse preview(WbParameterGroup group,
                                     List<WbParameterDefinition> definitions,
                                     ParameterPreviewRequest request) {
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

    String normalizeCode(String code) {
        String normalized = normalizeRequired(code, "参数组代码不能为空");
        if (!KEY_PATTERN.matcher(normalized).matches()) {
            throw badRequest("参数组代码格式不正确");
        }
        return normalized;
    }

    String normalizeRequired(String value, String message) {
        if (value == null || value.isBlank()) {
            throw badRequest(message);
        }
        return value.trim();
    }

    @Nullable
    String blankToNull(@Nullable String value) {
        return value == null || value.isBlank() ? null : value.trim();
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

    @Nullable
    private OffsetDateTime resolvePreviewTime(@Nullable LocalDateTime value,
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

    private Comparator<CanonicalDefinition> canonicalOrder() {
        return Comparator.comparingInt(CanonicalDefinition::sortOrder).thenComparing(CanonicalDefinition::key);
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

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    record CanonicalDefinition(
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
