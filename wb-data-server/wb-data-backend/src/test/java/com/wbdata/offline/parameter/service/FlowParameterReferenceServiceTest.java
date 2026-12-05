package com.wbdata.offline.parameter.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.repo.service.RepoLockManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

class FlowParameterReferenceServiceTest {
    @TempDir
    Path repoBaseDir;

    private FlowParameterReferenceService service;

    @BeforeEach
    void createService() {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(repoBaseDir.toString());
        service = new FlowParameterReferenceService(properties, new ObjectMapper());
    }

    @Test
    void returnsEmptyWhenRepoDoesNotExist() {
        assertThat(service.scan(1L, "crm").totalCount()).isZero();
    }

    @Test
    void countsTopLevelAndNestedBindingMatchesAndSamplesSortedFlows() throws Exception {
        Path repo = repoBaseDir.resolve("wb-data-1");
        writeSnapshot(repo, "_flows/alpha", "{\"schemaVersion\":2,\"groupCode\":\"crm\",\"groupVersion\":1}");
        writeSnapshot(repo, "_flows/beta", """
                {"schemaVersion":2,"groupCode":"other","groupVersion":2,
                 "groups":[{"groupCode":"crm","groupVersion":1},{"groupCode":"other","groupVersion":2}]}
                """);
        writeSnapshot(repo, "_flows/gamma", "{\"schemaVersion\":2,\"groupCode\":\"other\",\"groupVersion\":2}");
        writeSnapshot(repo, "_flows/broken", "not-json");

        FlowParameterReferenceService.References references = service.scan(1L, "crm");

        assertThat(references.totalCount()).isEqualTo(2);
        assertThat(references.sampleFlows()).containsExactly("_flows/alpha", "_flows/beta");
    }

    @Test
    void limitsSampleToFiveWhileKeepingTotalCount() throws Exception {
        Path repo = repoBaseDir.resolve("wb-data-1");
        for (int i = 0; i < 7; i++) {
            writeSnapshot(repo, "_flows/flow-" + (char) ('a' + i),
                    "{\"schemaVersion\":2,\"groupCode\":\"crm\",\"groupVersion\":1}");
        }

        FlowParameterReferenceService.References references = service.scan(1L, "crm");

        assertThat(references.totalCount()).isEqualTo(7);
        assertThat(references.sampleFlows()).hasSize(5);
    }

    @Test
    void scansOnlyNonHiddenSubtreesInsideFlowsDirectoryUnderGroupLock() throws Exception {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(repoBaseDir.toString());
        RepoLockManager lockManager = Mockito.spy(new RepoLockManager());
        FlowParameterReferenceService lockedService = new FlowParameterReferenceService(
                properties, new ObjectMapper(), lockManager);

        Path repo = repoBaseDir.resolve("wb-data-1");
        String matchingJson = "{\"schemaVersion\":2,\"groupCode\":\"crm\",\"groupVersion\":1}";
        writeSnapshot(repo, "_flows/valid_flow", matchingJson);
        writeSnapshot(repo, "_flows/.hidden_dir/ignored_flow", matchingJson);
        writeSnapshot(repo, ".git/objects/decoy", matchingJson);
        writeSnapshot(repo, "scripts/decoy", matchingJson);
        writeSnapshot(repo, ".wb-data/kestra-flows/decoy", matchingJson);

        FlowParameterReferenceService.References references = lockedService.scan(1L, "crm");

        assertThat(references.totalCount()).isEqualTo(1);
        assertThat(references.sampleFlows()).containsExactly("_flows/valid_flow");
        verify(lockManager).withBranchReadLock(eq(1L), Mockito.<java.util.function.Supplier<?>>any());
    }

    @Test
    void findReferencesUsesCrossGroupIndexWithGroupBreakdownWhenAvailable() {
        var refMapper = Mockito.mock(com.wbdata.offline.mapper.WbOfflineFlowParameterRefMapper.class);
        var groupMapper = Mockito.mock(com.wbdata.group.mapper.WbProjectGroupMapper.class);

        var row1 = new com.wbdata.offline.entity.WbOfflineFlowParameterRef();
        row1.setFlowGroupId(1L);
        row1.setFlowPath("_flows/a/flow.yaml");
        var row2 = new com.wbdata.offline.entity.WbOfflineFlowParameterRef();
        row2.setFlowGroupId(2L);
        row2.setFlowPath("_flows/b/flow.yaml");

        Mockito.when(refMapper.findByTarget("GROUP", 1L, "a_exports")).thenReturn(java.util.List.of(row1, row2));
        var g1 = new com.wbdata.group.entity.WbProjectGroup();
        g1.setId(1L);
        g1.setName("项目组A");
        var g2 = new com.wbdata.group.entity.WbProjectGroup();
        g2.setId(2L);
        g2.setName("项目组B");
        Mockito.when(groupMapper.selectBatchIds(Mockito.anyCollection())).thenReturn(java.util.List.of(g1, g2));

        service.setParameterRefMapper(refMapper);
        service.setProjectGroupMapper(groupMapper);

        var resp = service.findReferences("GROUP", 1L, "a_exports");
        assertThat(resp.totalCount()).isEqualTo(2);
        assertThat(resp.groupBreakdown()).hasSize(2);
        assertThat(resp.groupBreakdown().get(0).groupName()).isEqualTo("项目组A");
        assertThat(resp.groupBreakdown().get(1).groupName()).isEqualTo("项目组B");
    }

    private void writeSnapshot(Path repo, String flowDir, String content) throws Exception {
        Path dir = repo.resolve(flowDir);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(".parameters.json"), content);
    }
}
