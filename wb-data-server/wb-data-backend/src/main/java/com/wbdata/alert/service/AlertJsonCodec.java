package com.wbdata.alert.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

@Component
public class AlertJsonCodec {

    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };
    private static final TypeReference<List<Long>> LONG_LIST = new TypeReference<>() {
    };

    private final ObjectMapper objectMapper;

    public AlertJsonCodec(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public List<String> normalizeStrings(@Nullable List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> dedup = new LinkedHashSet<>();
        for (String item : values) {
            if (item != null && !item.isBlank()) {
                dedup.add(item.trim());
            }
        }
        return List.copyOf(dedup);
    }

    public List<Long> normalizePositiveLongs(@Nullable List<Long> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<Long> dedup = new LinkedHashSet<>();
        values.stream().filter(Objects::nonNull).filter(v -> v > 0).forEach(dedup::add);
        return List.copyOf(dedup);
    }

    public List<String> readStringList(@Nullable String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return normalizeStrings(objectMapper.readValue(json, STRING_LIST));
        } catch (JsonProcessingException ex) {
            return List.of();
        }
    }

    public List<Long> readLongList(@Nullable String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return normalizePositiveLongs(objectMapper.readValue(json, LONG_LIST));
        } catch (JsonProcessingException ex) {
            return List.of();
        }
    }

    public String writeStringList(@Nullable List<String> values) {
        try {
            return objectMapper.writeValueAsString(normalizeStrings(values));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化字符串列表失败", ex);
        }
    }

    public String writeLongList(@Nullable List<Long> values) {
        try {
            return objectMapper.writeValueAsString(normalizePositiveLongs(values));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化 ID 列表失败", ex);
        }
    }
}
