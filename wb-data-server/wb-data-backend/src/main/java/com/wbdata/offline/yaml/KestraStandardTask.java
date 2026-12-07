package com.wbdata.offline.yaml;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 普通叶子任务与非 DAG 容器任务强类型模型（SQL / HiveSQL / Shell / Transfer / WaitUpstream）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({
        "id", "type", "description", "disabled", "runIf",
        "dataSourceId", "groupId", "internalBaseUrl", "internalToken",
        "namespaceFiles", "inputFiles", "env",
        "sql", "scriptPath", "hiveConf", "parameters",
        "containerImage", "taskRunner", "commands",
        "selfGroupId", "upstreams", "period", "cron", "timezone", "plannedTime", "failurePolicy", "bypass",
        "labels", "tasks", "errors", "finally"
})
public final class KestraStandardTask extends KestraTaskModel {

    private static final Set<String> LEGACY_JDBC_EXTRA_KEYS = Set.of(
            "url", "username", "password", "driverClassName",
            "fetch", "fetchOne", "fetchType", "fetchSize",
            "afterSQL", "timeZoneId", "store", "inputFile"
    );

    private Long dataSourceId;
    private Long groupId;
    private String internalBaseUrl;
    private String internalToken;
    private String sql;
    private String scriptPath;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> hiveConf;

    private String parameters;
    private KestraNamespaceFiles namespaceFiles;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> inputFiles;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> env;

    private String containerImage;
    private KestraTaskRunner taskRunner;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> commands;

    private String selfGroupId;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<KestraUpstreamRef> upstreams;

    private String period;
    private String cron;
    private String timezone;
    private String plannedTime;
    private String failurePolicy;
    private String bypass;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, Object> labels;

    @JsonProperty("tasks")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<KestraTaskModel> childTasks;

    public KestraStandardTask() {
    }

    public Long getDataSourceId() {
        return dataSourceId;
    }

    public void setDataSourceId(Long dataSourceId) {
        this.dataSourceId = dataSourceId;
    }

    public Long getGroupId() {
        return groupId;
    }

    public void setGroupId(Long groupId) {
        this.groupId = groupId;
    }

    public String getInternalBaseUrl() {
        return internalBaseUrl;
    }

    public void setInternalBaseUrl(String internalBaseUrl) {
        this.internalBaseUrl = internalBaseUrl;
    }

    public String getInternalToken() {
        return internalToken;
    }

    public void setInternalToken(String internalToken) {
        this.internalToken = internalToken;
    }

    public String getSql() {
        return sql;
    }

    public void setSql(String sql) {
        this.sql = sql;
    }

    public String getScriptPath() {
        return scriptPath;
    }

    public void setScriptPath(String scriptPath) {
        this.scriptPath = scriptPath;
    }

    public Map<String, String> getHiveConf() {
        return hiveConf;
    }

    public void setHiveConf(Map<String, String> hiveConf) {
        this.hiveConf = hiveConf == null ? null : new LinkedHashMap<>(hiveConf);
    }

    public String getParameters() {
        return parameters;
    }

    public void setParameters(String parameters) {
        this.parameters = parameters;
    }

    public KestraNamespaceFiles getNamespaceFiles() {
        return namespaceFiles;
    }

    public void setNamespaceFiles(KestraNamespaceFiles namespaceFiles) {
        this.namespaceFiles = namespaceFiles;
    }

    public Map<String, String> getInputFiles() {
        return inputFiles;
    }

    public void setInputFiles(Map<String, String> inputFiles) {
        this.inputFiles = inputFiles == null ? null : new LinkedHashMap<>(inputFiles);
    }

    public Map<String, String> getEnv() {
        return env;
    }

    public void setEnv(Map<String, String> env) {
        this.env = env == null ? null : new LinkedHashMap<>(env);
    }

    public String getContainerImage() {
        return containerImage;
    }

    public void setContainerImage(String containerImage) {
        this.containerImage = containerImage;
    }

    public KestraTaskRunner getTaskRunner() {
        return taskRunner;
    }

    public void setTaskRunner(KestraTaskRunner taskRunner) {
        this.taskRunner = taskRunner;
    }

    public List<String> getCommands() {
        return commands;
    }

    public void setCommands(List<String> commands) {
        this.commands = commands == null ? null : new ArrayList<>(commands);
    }

    public String getSelfGroupId() {
        return selfGroupId;
    }

    public void setSelfGroupId(String selfGroupId) {
        this.selfGroupId = selfGroupId;
    }

    public List<KestraUpstreamRef> getUpstreams() {
        return upstreams;
    }

    public void setUpstreams(List<KestraUpstreamRef> upstreams) {
        this.upstreams = upstreams == null ? null : new ArrayList<>(upstreams);
    }

    public String getPeriod() {
        return period;
    }

    public void setPeriod(String period) {
        this.period = period;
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

    public String getPlannedTime() {
        return plannedTime;
    }

    public void setPlannedTime(String plannedTime) {
        this.plannedTime = plannedTime;
    }

    public String getFailurePolicy() {
        return failurePolicy;
    }

    public void setFailurePolicy(String failurePolicy) {
        this.failurePolicy = failurePolicy;
    }

    public String getBypass() {
        return bypass;
    }

    public void setBypass(String bypass) {
        this.bypass = bypass;
    }

    public Map<String, Object> getLabels() {
        return labels;
    }

    public void setLabels(Map<String, Object> labels) {
        this.labels = labels == null ? null : new LinkedHashMap<>(labels);
    }

    @JsonProperty("tasks")
    public List<KestraTaskModel> getChildTasks() {
        return childTasks;
    }

    @JsonProperty("tasks")
    public void setChildTasks(List<KestraTaskModel> childTasks) {
        this.childTasks = childTasks == null ? null : new ArrayList<>(childTasks);
    }

    public KestraStandardTask copyPreservingExtra() {
        KestraStandardTask copy = new KestraStandardTask();
        copyBaseTo(copy);
        copy.setDataSourceId(dataSourceId);
        copy.setGroupId(groupId);
        copy.setInternalBaseUrl(internalBaseUrl);
        copy.setInternalToken(internalToken);
        copy.setSql(sql);
        copy.setScriptPath(scriptPath);
        copy.setHiveConf(hiveConf);
        copy.setParameters(parameters);
        copy.setNamespaceFiles(namespaceFiles);
        copy.setInputFiles(inputFiles);
        copy.setEnv(env);
        copy.setContainerImage(containerImage);
        copy.setTaskRunner(taskRunner);
        copy.setCommands(commands);
        copy.setSelfGroupId(selfGroupId);
        copy.setUpstreams(upstreams);
        copy.setPeriod(period);
        copy.setCron(cron);
        copy.setTimezone(timezone);
        copy.setPlannedTime(plannedTime);
        copy.setFailurePolicy(failurePolicy);
        copy.setBypass(bypass);
        copy.setLabels(labels);
        copy.setChildTasks(childTasks);
        return copy;
    }

    public void clearJdbcFields() {
        dataSourceId = null;
        groupId = null;
        internalBaseUrl = null;
        internalToken = null;
        sql = null;
        parameters = null;
        scriptPath = null;
        hiveConf = null;
        labels = null;
        LEGACY_JDBC_EXTRA_KEYS.forEach(getExtraFields()::remove);
    }

    public void clearShellFields() {
        namespaceFiles = null;
        inputFiles = null;
        env = null;
        commands = null;
        containerImage = null;
        taskRunner = null;
        scriptPath = null;
        hiveConf = null;
        labels = null;
    }

    @Override
    public void clearRunIfRecursively() {
        setRunIf(null);
        if (childTasks == null) {
            return;
        }
        for (KestraTaskModel child : childTasks) {
            if (child != null) {
                child.clearRunIfRecursively();
            }
        }
    }
}
