package com.wbdata.offline.yaml;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 验证 Flow YAML IR 护栏：
 * 1. 确定性规范输出（无 ---、无 YAML 锚点、不折行长命令、数值字符串保留引号、重复 dump 逐字节一致）；
 * 2. 扩展字段（extraFields）与 errors/finally 在解析-重序列化往返中的无损透传；
 * 3. 非法结构抛出 400 BAD_REQUEST。
 */
class FlowYamlMapperTest {

    @Test
    void dump_isDeterministicByteForByteAndPreservesQuotedNumericStrings() {
        String raw = """
                id: orders
                namespace: pg-4
                description: top-level note
                concurrency:
                  limit: 2
                labels:
                  wbdataOwnerUserId: "7"
                inputs:
                  - id: zero_padded
                    type: STRING
                    defaults: "007"
                tasks:
                  - id: wb_upstream_gate
                    type: io.wbdata.kestra.core.WaitUpstream
                    selfGroupId: "4"
                    upstreams: []
                  - id: flow_dag
                    type: io.kestra.plugin.core.flow.Dag
                    tasks:
                      - task:
                          id: long_shell
                          type: io.kestra.plugin.scripts.shell.Commands
                          timeout: PT30M
                          commands:
                            - "curl --fail --show-error --silent -H 'Content-Type: application/json' http://localhost:8080/api/v1/internal/offline/script/render --data-binary @'/tmp/wb-data-script/very-long-command-line-should-never-wrap-across-lines.json'"
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "0 2 * * *"
                    customTriggerFlag: keep-me
                errors:
                  - id: on_error
                    type: io.kestra.plugin.core.log.Log
                    message: failed
                finally:
                  - id: on_finally
                    type: io.kestra.plugin.core.log.Log
                    message: cleanup
                """;

        KestraFlowModel first = FlowYamlMapper.parse(raw);
        String dumpedOnce = FlowYamlMapper.dump(first);
        KestraFlowModel second = FlowYamlMapper.parse(dumpedOnce);
        String dumpedTwice = FlowYamlMapper.dump(second);

        assertThat(dumpedTwice).isEqualTo(dumpedOnce);
        assertThat(dumpedOnce).doesNotStartWith("---");
        assertThat(dumpedOnce).doesNotContain("&id", "*id");
        assertThat(dumpedOnce).contains("defaults: \"007\"");
        assertThat(dumpedOnce).contains("selfGroupId: \"4\"");
        assertThat(dumpedOnce).contains("upstreams: []");
        assertThat(dumpedOnce).contains("very-long-command-line-should-never-wrap-across-lines.json");

        assertThat(second.getExtraFields()).containsEntry("description", "top-level note");
        assertThat(second.getExtraFields()).containsEntry("concurrency", Map.of("limit", 2));
        assertThat(second.getTriggers().getFirst().getExtraFields()).containsEntry("customTriggerFlag", "keep-me");
        assertThat(second.getErrors()).hasSize(1);
        assertThat(second.getFinallyTasks()).hasSize(1);
        KestraDagTask dag = (KestraDagTask) second.getTasks().get(1);
        assertThat(dag.getDagTasks().getFirst().getTask().getExtraFields()).containsEntry("timeout", "PT30M");
    }

    @Test
    void parse_rejectsMalformedRootTasksAndTriggersWithBadRequest() {
        assertThatThrownBy(() -> FlowYamlMapper.parse("just a scalar"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode().value())
                .isEqualTo(400);

        assertThatThrownBy(() -> FlowYamlMapper.parse("id: x\nnamespace: pg-1\ntasks: not_a_list\n"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode().value())
                .isEqualTo(400);

        assertThatThrownBy(() -> FlowYamlMapper.parse("id: x\nnamespace: pg-1\ntasks: []\ntriggers: not_a_list\n"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode().value())
                .isEqualTo(400);

        assertThat(FlowYamlMapper.parseLenient("   ")).isNull();
        assertThat(FlowYamlMapper.parseLenient("invalid: [yaml")).isNull();
    }

    @Test
    void dagTaskEntry_preservesCustomFieldsWhenParsed() {
        String yaml = """
                id: orders
                namespace: pg-1
                tasks:
                  - id: flow_dag
                    type: io.kestra.plugin.core.flow.Dag
                    tasks:
                      - task:
                          id: t1
                          type: io.kestra.plugin.scripts.shell.Commands
                          commands:
                            - echo ok
                        description: wrapper note
                """;
        KestraFlowModel model = FlowYamlMapper.parse(yaml);
        KestraDagTask dag = (KestraDagTask) model.getTasks().getFirst();
        List<KestraDagTaskEntry> entries = dag.getDagTasks();
        assertThat(entries).hasSize(1);
        assertThat(entries.getFirst().getExtraFields()).containsEntry("description", "wrapper note");
        assertThat(FlowYamlMapper.dump(model)).contains("description: wrapper note");
    }
}
