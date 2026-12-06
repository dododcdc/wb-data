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
}
