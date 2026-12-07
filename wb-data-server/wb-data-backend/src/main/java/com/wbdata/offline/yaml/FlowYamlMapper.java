package com.wbdata.offline.yaml;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 确定性 Flow YAML 序列化与解析器（Jackson YAMLMapper 封装）：
 * <ul>
 *     <li>写侧锁死无 {@code ---} 头、块风格、最小引号、不折行、禁用锚点、统一数组缩进，保障 Git Diff 逐字节稳定；</li>
 *     <li>读侧关闭未知字段报错，未知配置无损收入各模型 {@code extraFields}；</li>
 *     <li>同时提供 {@link #parseTree(String)} 供安全校验器做全树 {@code JsonNode} 扫描，杜绝校验盲区。</li>
 * </ul>
 */
public final class FlowYamlMapper {

    private static final YAMLMapper MAPPER = buildMapper();

    private FlowYamlMapper() {
    }

    private static YAMLMapper buildMapper() {
        YAMLFactory factory = YAMLFactory.builder()
                .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
                .enable(YAMLGenerator.Feature.ALWAYS_QUOTE_NUMBERS_AS_STRINGS)
                .disable(YAMLGenerator.Feature.SPLIT_LINES)
                .disable(YAMLGenerator.Feature.USE_NATIVE_OBJECT_ID)
                .disable(YAMLGenerator.Feature.USE_NATIVE_TYPE_ID)
                .disable(YAMLGenerator.Feature.INDENT_ARRAYS)
                .disable(YAMLGenerator.Feature.INDENT_ARRAYS_WITH_INDICATOR)
                .build();
        return YAMLMapper.builder(factory)
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .build();
    }

    public static JsonNode parseTree(String source) {
        if (source == null || source.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML 格式不合法");
        }
        try {
            JsonNode root = MAPPER.readTree(source);
            if (root == null || !root.isObject()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML 格式不合法");
            }
            return root;
        } catch (JsonProcessingException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML 格式不合法", ex);
        }
    }

    public static KestraFlowModel parse(String source) {
        JsonNode root = parseTree(source);
        validateTaskListShape(root.get("tasks"));
        validateTriggerListShape(root.get("triggers"));
        try {
            KestraFlowModel model = MAPPER.treeToValue(root, KestraFlowModel.class);
            if (model == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML 格式不合法");
            }
            return model;
        } catch (JsonProcessingException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML 格式不合法", ex);
        }
    }

    /** 只读/容错解析：空字符串或非标准 YAML 返回 null，不抛异常。 */
    public static KestraFlowModel parseLenient(String source) {
        if (source == null || source.isBlank()) {
            return null;
        }
        try {
            JsonNode root = MAPPER.readTree(source);
            if (root == null || !root.isObject()) {
                return null;
            }
            return MAPPER.treeToValue(root, KestraFlowModel.class);
        } catch (JsonProcessingException ex) {
            return null;
        }
    }

    public static String dump(KestraFlowModel model) {
        if (model == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML 格式不合法");
        }
        try {
            return MAPPER.writeValueAsString(model);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化 Flow YAML 失败", ex);
        }
    }

    private static void validateTaskListShape(JsonNode tasksNode) {
        if (tasksNode == null || tasksNode.isNull()) {
            return;
        }
        if (!tasksNode.isArray()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML tasks 定义不合法");
        }
        for (JsonNode taskNode : tasksNode) {
            if (!taskNode.isObject()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML tasks 定义不合法");
            }
            JsonNode childTasks = taskNode.get("tasks");
            if (childTasks != null && !childTasks.isNull()) {
                validateTaskListShape(childTasks);
            }
        }
    }

    private static void validateTriggerListShape(JsonNode triggersNode) {
        if (triggersNode == null || triggersNode.isNull()) {
            return;
        }
        if (!triggersNode.isArray()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML triggers 定义不合法");
        }
        for (JsonNode triggerNode : triggersNode) {
            if (!triggerNode.isObject()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flow YAML triggers 定义不合法");
            }
        }
    }
}
