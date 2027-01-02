package com.wbdata.offline.repo.service;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GitRevisionReaderTest {

    @Test
    void parsesRawDiffAndLsTreeNullSeparatedOutputs() {
        String rawDiff = String.join("\0",
                ":100644 100644 0000000000000000000000000000000000000000 1111111111111111111111111111111111111111 A",
                ".wb-data/kestra-flows/flow_a.yaml",
                ":100644 000000 2222222222222222222222222222222222222222 0000000000000000000000000000000000000000 D",
                ".wb-data/kestra-flows/flow_b.yaml",
                ":100644 100644 3333333333333333333333333333333333333333 4444444444444444444444444444444444444444 M",
                "scripts/ignored.sql"
        ) + "\0";

        List<GitRevisionReader.GitBlobRef> upserted = new ArrayList<>();
        List<GitRevisionReader.GitBlobRef> deleted = new ArrayList<>();
        GitRevisionReader.parseRawDiffNullSeparated(rawDiff.getBytes(StandardCharsets.UTF_8), upserted, deleted);

        assertEquals(List.of(new GitRevisionReader.GitBlobRef(".wb-data/kestra-flows/flow_a.yaml",
                "1111111111111111111111111111111111111111")), upserted);
        assertEquals(List.of(new GitRevisionReader.GitBlobRef(".wb-data/kestra-flows/flow_b.yaml",
                "2222222222222222222222222222222222222222")), deleted);

        String lsTree = "100644 blob aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\t.wb-data/kestra-flows/flow_a.yaml\0"
                + "040000 tree bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\t.wb-data/kestra-flows/subdir\0";
        List<GitRevisionReader.GitBlobRef> blobs = GitRevisionReader.parseLsTreeNullSeparated(lsTree.getBytes(StandardCharsets.UTF_8));
        assertEquals(1, blobs.size());
        assertEquals(".wb-data/kestra-flows/flow_a.yaml", blobs.getFirst().path());
    }

    @Test
    void extractsTopLevelFlowIdFromYamlOrFallsBackToFileStem() {
        assertEquals("dwd_order_detail", GitRevisionReader.extractTopLevelFlowId(
                ".wb-data/kestra-flows/fallback.yaml",
                "id: \"dwd_order_detail\"\nnamespace: retail\n"
        ));
        assertEquals("fallback", GitRevisionReader.extractTopLevelFlowId(
                ".wb-data/kestra-flows/fallback.yaml",
                "namespace: retail\n"
        ));
    }
}
