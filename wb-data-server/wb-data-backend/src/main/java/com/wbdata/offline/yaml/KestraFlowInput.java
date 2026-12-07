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
 * Kestra Flow {@code inputs[]} 定义项模型。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"id", "type", "required", "defaults", "values"})
public final class KestraFlowInput {

    private String id;
    private String type;
    private Boolean required;
    private Object defaults;
    private List<String> values;

    private final Map<String, Object> extraFields = new LinkedHashMap<>();

    public KestraFlowInput() {
    }

    public static KestraFlowInput optionalString(String id) {
        KestraFlowInput input = new KestraFlowInput();
        input.setId(id);
        input.setType("STRING");
        input.setRequired(false);
        return input;
    }

    public static KestraFlowInput optionalDateTime(String id) {
        KestraFlowInput input = new KestraFlowInput();
        input.setId(id);
        input.setType("DATETIME");
        input.setRequired(false);
        return input;
    }

    public static KestraFlowInput boolWithDefault(String id, boolean defaultValue) {
        KestraFlowInput input = new KestraFlowInput();
        input.setId(id);
        input.setType("BOOL");
        input.setDefaults(defaultValue);
        return input;
    }

    public static KestraFlowInput fromMap(Map<String, Object> raw) {
        KestraFlowInput input = new KestraFlowInput();
        if (raw == null) {
            return input;
        }
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if ("id".equals(key)) {
                input.setId(value == null ? null : value.toString());
            } else if ("type".equals(key)) {
                input.setType(value == null ? null : value.toString());
            } else if ("required".equals(key) && value instanceof Boolean bool) {
                input.setRequired(bool);
            } else if ("defaults".equals(key)) {
                input.setDefaults(value);
            } else if ("values".equals(key) && value instanceof List<?> rawValues) {
                input.setValues(rawValues.stream().map(v -> v == null ? null : v.toString()).toList());
            } else if (key != null) {
                input.putExtraField(key, value);
            }
        }
        return input;
    }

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

    public Boolean getRequired() {
        return required;
    }

    public void setRequired(Boolean required) {
        this.required = required;
    }

    public Object getDefaults() {
        return defaults;
    }

    public void setDefaults(Object defaults) {
        this.defaults = defaults;
    }

    public List<String> getValues() {
        return values;
    }

    public void setValues(List<String> values) {
        this.values = values == null ? null : new ArrayList<>(values);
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
