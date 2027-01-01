package com.wbdata.operations.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.kestra.KestraExecutionPage;
import com.wbdata.offline.kestra.KestraExecutionSnapshot;
import com.wbdata.offline.service.OfflineFlowInspector;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OperationsNodeSnapshotServiceTest {

    private static final String OLDER_SHA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String NEWER_SHA = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    @Test
    void resolveExecutionCommitSha_fetchesKestra2xOutputsWhenInlineEmptyAndSkipsFailingRecord() {
        KestraClient kestraClient = mock(KestraClient.class);
        OperationsNodeSnapshotService service = new OperationsNodeSnapshotService(
                kestraClient,
                new OfflineFlowInspector(),
                null,
                null,
                new ObjectMapper()
        );

        Instant execTime = Instant.parse("2027-01-01T10:00:00Z");
        KestraExecutionSnapshot targetExec = execution("exec-target", "g4-main", "daily", execTime, execTime, Map.of());
        KestraExecutionSnapshot newerBrokenSync = execution("sync-new", "system", "sync-flows-g4-main",
                Instant.parse("2027-01-01T09:50:00Z"), Instant.parse("2027-01-01T09:51:00Z"), Map.of());
        KestraExecutionSnapshot olderGoodSync = execution("sync-old", "system", "sync-flows-g4-main",
                Instant.parse("2027-01-01T09:00:00Z"), Instant.parse("2027-01-01T09:01:00Z"), Map.of());

        when(kestraClient.searchExecutionsPage(anyMap(), anyInt(), anyInt(), anyString()))
                .thenReturn(new KestraExecutionPage(List.of(newerBrokenSync, olderGoodSync), 2));
        when(kestraClient.getExecutionOutputs("sync-new")).thenThrow(new RuntimeException("transient 502"));
        when(kestraClient.getExecutionOutputs("sync-old")).thenReturn(Map.of("end_sha", OLDER_SHA));

        String resolved = service.resolveExecutionCommitSha(4L, targetExec, "main");
        assertThat(resolved).isEqualTo(OLDER_SHA);

        // Also verifies direct Kestra 2.x outputs resolution on first record when healthy
        doReturn(Map.of("end_sha", NEWER_SHA)).when(kestraClient).getExecutionOutputs("sync-new");
        assertThat(service.resolveExecutionCommitSha(4L, targetExec, "main")).isEqualTo(NEWER_SHA);
    }

    private KestraExecutionSnapshot execution(String id,
                                              String namespace,
                                              String flowId,
                                              Instant startDate,
                                              Instant endDate,
                                              Map<String, String> outputs) {
        return new KestraExecutionSnapshot(
                id, namespace, flowId, "SUCCESS", null,
                startDate, startDate, endDate,
                List.of(), Map.of(), Map.of(), outputs,
                null, null, null
        );
    }
}
