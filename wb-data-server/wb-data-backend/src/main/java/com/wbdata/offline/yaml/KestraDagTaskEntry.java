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
 * {@link KestraDagTask} 内部单个子节点包装项（{@code task + dependsOn}）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"task", "dependsOn"})
public final class KestraDagTaskEntry {

    private KestraTaskModel task;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> dependsOn;

    private final Map<String, Object> extraFields = new LinkedHashMap<>();

    public KestraDagTaskEntry() {
    }

    public KestraDagTaskEntry(KestraTaskModel task, List<String> dependsOn) {
        this.task = task;
        this.dependsOn = dependsOn == null || dependsOn.isEmpty() ? null : new ArrayList<>(dependsOn);
    }

    public KestraTaskModel getTask() {
        return task;
    }

    public void setTask(KestraTaskModel task) {
        this.task = task;
    }

    public List<String> getDependsOn() {
        return dependsOn;
    }

    public void setDependsOn(List<String> dependsOn) {
        this.dependsOn = dependsOn == null ? null : new ArrayList<>(dependsOn);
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
