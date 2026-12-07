package com.wbdata.offline.yaml;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Kestra Task 抽象基类（按 {@code type} 多态分发到 {@link KestraDagTask} 或 {@link KestraStandardTask}）。
 */
@JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.EXISTING_PROPERTY,
        property = "type",
        visible = true,
        defaultImpl = KestraStandardTask.class
)
@JsonSubTypes({
        @JsonSubTypes.Type(value = KestraDagTask.class, name = KestraDagTask.TYPE)
})
@JsonInclude(JsonInclude.Include.NON_NULL)
public abstract class KestraTaskModel {

    public static final String GATE_TASK_ID = "wb_upstream_gate";

    private String id;
    private String type;
    private String description;
    private Boolean disabled;
    private String runIf;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<KestraTaskModel> errors;

    @JsonProperty("finally")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<KestraTaskModel> finallyTasks;

    private final Map<String, Object> extraFields = new LinkedHashMap<>();

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Boolean getDisabled() {
        return disabled;
    }

    public void setDisabled(Boolean disabled) {
        this.disabled = disabled;
    }

    public String getRunIf() {
        return runIf;
    }

    public void setRunIf(String runIf) {
        this.runIf = runIf;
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

    @JsonIgnore
    public boolean isGateTask() {
        return GATE_TASK_ID.equals(id);
    }

    public abstract void clearRunIfRecursively();

    protected void copyBaseTo(KestraTaskModel target) {
        target.setId(id);
        target.setType(type);
        target.setDescription(description);
        target.setDisabled(disabled);
        target.setRunIf(runIf);
        target.setErrors(errors);
        target.setFinallyTasks(finallyTasks);
        target.getExtraFields().putAll(extraFields);
    }
}
