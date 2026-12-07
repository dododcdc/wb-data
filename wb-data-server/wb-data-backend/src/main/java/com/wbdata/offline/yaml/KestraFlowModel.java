package com.wbdata.offline.yaml;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Kestra Flow YAML 强类型中间表示（IR）根节点。
 * 通过 {@code extraFields} 无损透传非平台托管的原生 Kestra 字段（如 description、variables、concurrency 等）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"id", "namespace", "labels", "inputs", "tasks", "triggers", "retry", "errors", "finally"})
public final class KestraFlowModel {

    private String id;
    private String namespace;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, Object> labels;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<KestraFlowInput> inputs;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<KestraTaskModel> tasks;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<KestraTriggerModel> triggers;

    private KestraRetryModel retry;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<KestraTaskModel> errors;

    @JsonProperty("finally")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<KestraTaskModel> finallyTasks;

    private final Map<String, Object> extraFields = new LinkedHashMap<>();

    public KestraFlowModel() {
    }

    public static KestraFlowModel empty(String flowId, String namespace) {
        KestraFlowModel model = new KestraFlowModel();
        model.setId(flowId);
        model.setNamespace(namespace);
        model.setTasks(new ArrayList<>());
        return model;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getNamespace() {
        return namespace;
    }

    public void setNamespace(String namespace) {
        this.namespace = namespace;
    }

    public Map<String, Object> getLabels() {
        return labels;
    }

    public void setLabels(Map<String, Object> labels) {
        this.labels = labels == null ? null : new LinkedHashMap<>(labels);
    }

    public List<KestraFlowInput> getInputs() {
        return inputs;
    }

    public void setInputs(List<KestraFlowInput> inputs) {
        this.inputs = inputs == null ? null : new ArrayList<>(inputs);
    }

    public List<KestraTaskModel> getTasks() {
        return tasks;
    }

    public void setTasks(List<KestraTaskModel> tasks) {
        this.tasks = tasks == null ? null : new ArrayList<>(tasks);
    }

    public List<KestraTriggerModel> getTriggers() {
        return triggers;
    }

    public void setTriggers(List<KestraTriggerModel> triggers) {
        this.triggers = triggers == null ? null : new ArrayList<>(triggers);
    }

    public KestraRetryModel getRetry() {
        return retry;
    }

    public void setRetry(KestraRetryModel retry) {
        this.retry = retry;
    }

    public List<KestraTaskModel> getErrors() {
        return errors;
    }

    public void setErrors(List<KestraTaskModel> errors) {
        this.errors = errors == null ? null : new ArrayList<>(errors);
    }

    @JsonProperty("finally")
    public List<KestraTaskModel> getFinallyTasks() {
        return finallyTasks;
    }

    @JsonProperty("finally")
    public void setFinallyTasks(List<KestraTaskModel> finallyTasks) {
        this.finallyTasks = finallyTasks == null ? null : new ArrayList<>(finallyTasks);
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

    public String requireId() {
        if (id == null || id.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML 缺少字段: id");
        }
        return id;
    }

    public String requireNamespace() {
        if (namespace == null || namespace.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML 缺少字段: namespace");
        }
        return namespace;
    }

    public List<KestraTaskModel> requireTasks() {
        if (tasks == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML tasks 定义不合法");
        }
        return tasks;
    }

    public String getLabel(String key) {
        if (labels == null || key == null) {
            return null;
        }
        Object value = labels.get(key);
        return value == null ? null : value.toString();
    }

    public void setLabel(String key, String value) {
        if (key == null) {
            return;
        }
        if (value == null || value.isBlank()) {
            if (labels != null) {
                labels.remove(key);
                if (labels.isEmpty()) {
                    labels = null;
                }
            }
            return;
        }
        if (labels == null) {
            labels = new LinkedHashMap<>();
        }
        labels.put(key, value);
    }

    public boolean declaresInput(String inputId) {
        if (inputs == null || inputId == null || inputId.isBlank()) {
            return false;
        }
        return inputs.stream().anyMatch(input -> input != null && inputId.equals(input.getId()));
    }

    public void upsertInputIfAbsent(KestraFlowInput input) {
        if (input == null || input.getId() == null) {
            return;
        }
        if (inputs == null) {
            inputs = new ArrayList<>();
        }
        if (!declaresInput(input.getId())) {
            inputs.add(input);
        }
    }

    public void removeInputById(String inputId) {
        if (inputs == null || inputId == null) {
            return;
        }
        inputs.removeIf(input -> input != null && inputId.equals(input.getId()));
        if (inputs.isEmpty()) {
            inputs = null;
        }
    }

    public KestraTriggerModel findScheduleTrigger() {
        if (triggers == null) {
            return null;
        }
        for (KestraTriggerModel trigger : triggers) {
            if (trigger != null && KestraTriggerModel.SCHEDULE_TYPE.equals(trigger.getType())) {
                return trigger;
            }
        }
        return null;
    }

    @JsonIgnore
    public KestraTriggerModel getOrCreateScheduleTrigger() {
        KestraTriggerModel existing = findScheduleTrigger();
        if (existing != null) {
            return existing;
        }
        if (triggers == null) {
            triggers = new ArrayList<>();
        }
        KestraTriggerModel created = new KestraTriggerModel();
        created.setId("schedule");
        created.setType(KestraTriggerModel.SCHEDULE_TYPE);
        triggers.add(created);
        return created;
    }

    public void stripRunIfFromAllTasks() {
        if (tasks == null) {
            return;
        }
        for (KestraTaskModel task : tasks) {
            if (task != null) {
                task.clearRunIfRecursively();
            }
        }
    }
}
