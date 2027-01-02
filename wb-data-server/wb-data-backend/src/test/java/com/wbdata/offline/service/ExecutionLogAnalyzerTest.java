package com.wbdata.offline.service;

import com.wbdata.offline.execution.dto.ExecutionLogEntry;
import com.wbdata.offline.execution.dto.ExecutionTaskRun;
import com.wbdata.offline.kestra.KestraLogEntry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExecutionLogAnalyzerTest {

    private final ExecutionLogAnalyzer analyzer = new ExecutionLogAnalyzer();

    @Test
    void ranksRootCauseOverNoiseAndRedactsSensitiveSecrets() {
        List<KestraLogEntry> logs = List.of(
                new KestraLogEntry(Instant.parse("2027-01-01T00:00:01Z"), "sql_node", "ERROR",
                        "SLF4J: Failed to load class org.slf4j.impl.StaticLoggerBinder"),
                new KestraLogEntry(Instant.parse("2027-01-01T00:00:02Z"), "sql_node", "ERROR",
                        "java.sql.SQLException: connect failed jdbc:mysql://root:s3cr3t@10.0.0.1:3306/app"),
                new KestraLogEntry(Instant.parse("2027-01-01T00:00:03Z"), "sql_node", "ERROR",
                        "Caused by: Access denied with token=tok-999 and Authorization: Bearer jwt-secret-1")
        );

        Map<String, String> messages = analyzer.extractTaskErrorMessages(logs, "tok-999");

        assertEquals(1, messages.size());
        String summary = messages.get("sql_node");
        assertTrue(summary.startsWith("Caused by:"), "expected root cause prioritized, got: " + summary);
        assertFalse(summary.contains("tok-999"));
        assertFalse(summary.contains("jwt-secret-1"));
        assertTrue(summary.contains("token=***"));
        assertTrue(summary.contains("Authorization: ***"));
    }

    @Test
    void fallsBackToOrchestrationErrorLogsWhenRequestedTaskHasNoOwnLogs() {
        List<KestraLogEntry> logs = List.of(
                new KestraLogEntry(Instant.parse("2027-01-01T00:00:01Z"), "flow_dag", "INFO", "starting dag"),
                new KestraLogEntry(Instant.parse("2027-01-01T00:00:02Z"), "flow_dag", "ERROR", "FAILED: container OOM")
        );

        List<ExecutionLogEntry> filtered = analyzer.filterTaskOrFallbackErrorLogs(logs, "missing_task");

        assertEquals(1, filtered.size());
        assertEquals("flow_dag", filtered.getFirst().taskId());
        assertEquals("FAILED: container OOM", filtered.getFirst().message());
    }

    @Test
    void resolvesExecutionErrorSummarySkippingSucceededTaskNoise() {
        List<ExecutionTaskRun> runs = List.of(
                ExecutionTaskRun.of("ok_task", "SUCCESS", null, null),
                ExecutionTaskRun.of("bad_task", "FAILED", null, null)
        );
        List<KestraLogEntry> logs = List.of(
                new KestraLogEntry(Instant.parse("2027-01-01T00:00:01Z"), "ok_task", "ERROR", "Caused by: transient retry warning"),
                new KestraLogEntry(Instant.parse("2027-01-01T00:00:02Z"), "bad_task", "ERROR", "FAILED: table missing")
        );

        String summary = analyzer.resolveExecutionErrorSummary(runs, logs, null);
        assertEquals("FAILED: table missing", summary);
    }
}
