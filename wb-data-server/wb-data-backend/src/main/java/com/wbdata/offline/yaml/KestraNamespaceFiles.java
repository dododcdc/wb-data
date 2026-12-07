package com.wbdata.offline.yaml;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Kestra 任务 {@code namespaceFiles} 配置模型。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"enabled", "include"})
public final class KestraNamespaceFiles {

    private Boolean enabled;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> include;

    private final Map<String, Object> extraFields = new LinkedHashMap<>();

    public KestraNamespaceFiles() {
    }

    public static KestraNamespaceFiles includeSingle(String path) {
        KestraNamespaceFiles files = new KestraNamespaceFiles();
        files.setEnabled(true);
        files.setInclude(List.of(path));
        return files;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public List<String> getInclude() {
        return include;
    }

    public void setInclude(List<String> include) {
        this.include = include == null ? null : new ArrayList<>(include);
    }

    @JsonAnyGetter
    public Map<String, Object> getExtraFields() {
        return extraFields;
    }

    @JsonAnySetter
    public void putExtraField(String key, Object value) {
        if (key != null) {
            extraFields.put(key, value);
        }
    }
}
