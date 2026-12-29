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
 * Kestra 任务 Docker {@code taskRunner} 配置模型。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"type", "networkMode", "pullPolicy", "cpu", "memory", "volumes"})
public final class KestraTaskRunner {

    private String type;
    private String networkMode;
    private String pullPolicy;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, Object> cpu;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> memory;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> volumes;

    private final Map<String, Object> extraFields = new LinkedHashMap<>();

    public KestraTaskRunner() {
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getNetworkMode() {
        return networkMode;
    }

    public void setNetworkMode(String networkMode) {
        this.networkMode = networkMode;
    }

    public String getPullPolicy() {
        return pullPolicy;
    }

    public void setPullPolicy(String pullPolicy) {
        this.pullPolicy = pullPolicy;
    }

    public Map<String, Object> getCpu() {
        return cpu;
    }

    public void setCpu(Map<String, Object> cpu) {
        this.cpu = cpu == null ? null : new LinkedHashMap<>(cpu);
    }

    public Map<String, String> getMemory() {
        return memory;
    }

    public void setMemory(Map<String, String> memory) {
        this.memory = memory == null ? null : new LinkedHashMap<>(memory);
    }

    public List<String> getVolumes() {
        return volumes;
    }

    public void setVolumes(List<String> volumes) {
        this.volumes = volumes == null ? null : new ArrayList<>(volumes);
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
