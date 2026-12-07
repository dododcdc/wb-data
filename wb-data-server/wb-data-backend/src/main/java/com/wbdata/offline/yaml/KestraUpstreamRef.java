package com.wbdata.offline.yaml;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * WaitUpstream 任务 {@code upstreams[]} 依赖引用模型。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"groupId", "flowId"})
public final class KestraUpstreamRef {

    private String groupId;
    private String flowId;

    private final Map<String, Object> extraFields = new LinkedHashMap<>();

    public KestraUpstreamRef() {
    }

    public KestraUpstreamRef(String groupId, String flowId) {
        this.groupId = groupId;
        this.flowId = flowId;
    }

    public String getGroupId() {
        return groupId;
    }

    public void setGroupId(String groupId) {
        this.groupId = groupId;
    }

    public String getFlowId() {
        return flowId;
    }

    public void setFlowId(String flowId) {
        this.flowId = flowId;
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
