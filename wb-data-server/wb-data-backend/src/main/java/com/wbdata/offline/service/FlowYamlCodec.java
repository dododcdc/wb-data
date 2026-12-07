package com.wbdata.offline.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.wbdata.offline.yaml.FlowYamlMapper;
import com.wbdata.offline.yaml.KestraFlowModel;

/**
 * Flow YAML 的门面编解码器，委托 {@link FlowYamlMapper} 执行确定性读写与全树 {@code JsonNode} 解析。
 */
final class FlowYamlCodec {

    FlowYamlCodec() {
    }

    KestraFlowModel parse(String source) {
        return FlowYamlMapper.parse(source);
    }

    String dump(KestraFlowModel model) {
        return FlowYamlMapper.dump(model);
    }

    JsonNode parseTree(String source) {
        return FlowYamlMapper.parseTree(source);
    }
}
