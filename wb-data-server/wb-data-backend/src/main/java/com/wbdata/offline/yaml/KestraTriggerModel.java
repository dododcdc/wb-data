package com.wbdata.offline.yaml;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Kestra Flow {@code triggers[]} 定义项模型。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"id", "type", "cron", "timezone", "recoverMissedSchedules", "disabled"})
public final class KestraTriggerModel {

    public static final String SCHEDULE_TYPE = "io.kestra.plugin.core.trigger.Schedule";

    private String id;
    private String type;
    private String cron;
    private String timezone;
    private String recoverMissedSchedules;
    private Boolean disabled;

    private final Map<String, Object> extraFields = new LinkedHashMap<>();

    public KestraTriggerModel() {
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

    public String getCron() {
        return cron;
    }

    public void setCron(String cron) {
        this.cron = cron;
    }

    public String getTimezone() {
        return timezone;
    }

    public void setTimezone(String timezone) {
        this.timezone = timezone;
    }

    public String getRecoverMissedSchedules() {
        return recoverMissedSchedules;
    }

    public void setRecoverMissedSchedules(String recoverMissedSchedules) {
        this.recoverMissedSchedules = recoverMissedSchedules;
    }

    public Boolean getDisabled() {
        return disabled;
    }

    public void setDisabled(Boolean disabled) {
        this.disabled = disabled;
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

    public String requireCron() {
        if (cron == null || cron.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML 缺少字段: cron");
        }
        return cron;
    }
}
