package com.wbdata.offline.yaml;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Kestra Flow 顶层 {@code retry} 重试配置模型。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"type", "interval", "maxAttempts", "behavior"})
public final class KestraRetryModel {

    private String type;
    private String interval;

    @JsonAlias("maxAttempt")
    private Object maxAttempts;

    private String behavior;

    private final Map<String, Object> extraFields = new LinkedHashMap<>();

    public KestraRetryModel() {
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getInterval() {
        return interval;
    }

    public void setInterval(String interval) {
        this.interval = interval;
    }

    public Object getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(Object maxAttempts) {
        this.maxAttempts = maxAttempts;
    }

    public String getBehavior() {
        return behavior;
    }

    public void setBehavior(String behavior) {
        this.behavior = behavior;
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

    public Integer readMaxAttemptsPositiveInt() {
        if (maxAttempts instanceof Number number) {
            int value = number.intValue();
            return value > 0 ? value : null;
        }
        if (maxAttempts instanceof String text && !text.isBlank()) {
            try {
                int value = Integer.parseInt(text.trim());
                return value > 0 ? value : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
