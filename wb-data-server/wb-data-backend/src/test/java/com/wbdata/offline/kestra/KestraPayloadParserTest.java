package com.wbdata.offline.kestra;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KestraPayloadParserTest {

    private final KestraPayloadParser parser = new KestraPayloadParser(new ObjectMapper());

    @Test
    void readLogsStreamsAndFiltersByTaskIdSkippingNestedUnknownFields() {
        String json = """
                [
                  {
                    "timestamp": "2026-12-06T10:00:00Z",
                    "taskId": "extract",
                    "level": "INFO",
                    "message": "extracted 100 rows",
                    "extra": {"nested": [1, 2, {"deep": "ignored"}]}
                  },
                  {
                    "timestamp": null,
                    "date": "2026-12-06T10:00:05Z",
                    "taskId": "transform",
                    "level": "WARN",
                    "message": "done",
                    "tags": ["a", "b"]
                  },
                  {
                    "timestamp": "2026-12-06T10:00:10Z",
                    "taskId": "load",
                    "level": "ERROR",
                    "message": null
                  }
                ]
                """;
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);

        List<KestraLogEntry> all = parser.readLogs(payload, null);
        assertThat(all).hasSize(3);
        assertThat(all.get(1).timestamp()).isEqualTo(Instant.parse("2026-12-06T10:00:05Z"));
        assertThat(all.get(2).message()).isNull();

        List<KestraLogEntry> filtered = parser.readLogs(payload, "transform");
        assertThat(filtered).containsExactly(new KestraLogEntry(
                Instant.parse("2026-12-06T10:00:05Z"),
                "transform",
                "WARN",
                "done"
        ));
    }

    @Test
    void readLogsThrowsIllegalStateExceptionOnMalformedJson() {
        byte[] bad = "[{\"taskId\":\"a\"".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> parser.readLogs(bad, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("解析 Kestra 日志失败");
    }

    @Test
    void readExecutionParsesTaskRunExitCodeSafely() {
        String json = """
                {
                  "id": "exec-1",
                  "namespace": "wb-debug-g1-bmain-0d6e4079-u7",
                  "flowId": "example",
                  "state": {"current": "FAILED"},
                  "taskRunList": [
                    {
                      "taskId": "ok_int",
                      "state": {"current": "SUCCESS"},
                      "outputs": {"exitCode": 0}
                    },
                    {
                      "taskId": "fail_int",
                      "state": {"current": "FAILED"},
                      "outputs": {"exitCode": 2}
                    },
                    {
                      "taskId": "fail_str_int",
                      "state": {"current": "FAILED"},
                      "outputs": {"exitCode": "127"}
                    },
                    {
                      "taskId": "missing_outputs",
                      "state": {"current": "FAILED"}
                    },
                    {
                      "taskId": "null_outputs",
                      "state": {"current": "FAILED"},
                      "outputs": null
                    },
                    {
                      "taskId": "null_exit",
                      "state": {"current": "FAILED"},
                      "outputs": {"exitCode": null}
                    },
                    {
                      "taskId": "float_exit",
                      "state": {"current": "FAILED"},
                      "outputs": {"exitCode": 2.5}
                    },
                    {
                      "taskId": "overflow_exit",
                      "state": {"current": "FAILED"},
                      "outputs": {"exitCode": 9999999999999}
                    },
                    {
                      "taskId": "non_int_str",
                      "state": {"current": "FAILED"},
                      "outputs": {"exitCode": "not-int"}
                    },
                    {
                      "taskId": "bool_exit",
                      "state": {"current": "FAILED"},
                      "outputs": {"exitCode": true}
                    },
                    {
                      "taskId": "obj_exit",
                      "state": {"current": "FAILED"},
                      "outputs": {"exitCode": {"code": 2}}
                    }
                  ]
                }
                """;

        KestraExecutionSnapshot snapshot = parser.readExecution(json.getBytes(StandardCharsets.UTF_8));

        assertThat(snapshot.taskRuns())
                .extracting(KestraTaskRunSnapshot::taskId, KestraTaskRunSnapshot::exitCode)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("ok_int", 0),
                        org.assertj.core.groups.Tuple.tuple("fail_int", 2),
                        org.assertj.core.groups.Tuple.tuple("fail_str_int", 127),
                        org.assertj.core.groups.Tuple.tuple("missing_outputs", null),
                        org.assertj.core.groups.Tuple.tuple("null_outputs", null),
                        org.assertj.core.groups.Tuple.tuple("null_exit", null),
                        org.assertj.core.groups.Tuple.tuple("float_exit", null),
                        org.assertj.core.groups.Tuple.tuple("overflow_exit", null),
                        org.assertj.core.groups.Tuple.tuple("non_int_str", null),
                        org.assertj.core.groups.Tuple.tuple("bool_exit", null),
                        org.assertj.core.groups.Tuple.tuple("obj_exit", null)
                );
    }
}
