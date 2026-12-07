package com.wbdata.offline.yaml;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code io.kestra.plugin.core.flow.Dag} 编排节点容器模型。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"id", "type", "description", "disabled", "runIf", "tasks", "errors", "finally"})
public final class KestraDagTask extends KestraTaskModel {

    public static final String TYPE = "io.kestra.plugin.core.flow.Dag";

    @JsonProperty("tasks")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<KestraDagTaskEntry> dagTasks;

    public KestraDagTask() {
    }

    public static KestraDagTask create(String id, List<KestraDagTaskEntry> dagTasks) {
        KestraDagTask task = new KestraDagTask();
        task.setId(id);
        task.setType(TYPE);
        task.setDagTasks(dagTasks);
        return task;
    }

    @JsonProperty("tasks")
    public List<KestraDagTaskEntry> getDagTasks() {
        return dagTasks;
    }

    @JsonProperty("tasks")
    public void setDagTasks(List<KestraDagTaskEntry> dagTasks) {
        this.dagTasks = dagTasks == null ? null : new ArrayList<>(dagTasks);
    }

    @Override
    public void clearRunIfRecursively() {
        setRunIf(null);
        if (dagTasks == null) {
            return;
        }
        for (KestraDagTaskEntry entry : dagTasks) {
            if (entry != null && entry.getTask() != null) {
                entry.getTask().clearRunIfRecursively();
            }
        }
    }
}
