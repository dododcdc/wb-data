package com.wbdata.offline.repo.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.service.OfflineFlowContentService;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import com.wbdata.offline.service.OfflineKestraFlowFileService;
import com.wbdata.offline.service.OfflineRecentFlowService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.wbdata.offline.repo.service.OfflineGitTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * P1-8：真实 OfflineFlowContentService.deleteFlow 删除链清理 transfers/<叶>/*.transfer.json，
 * 再经真实 commit/flow（includePendingDeletions=true）+ push/flow（带 commitSha）推到本地裸库验证。
 */
class OfflineFlowDeleteTransfersRealChainTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        OfflineBranchContext.clear();
    }

    private record Ctx(OfflineProperties properties, Path repo, Path remote, MockMvc mvc,
                       OfflineFlowContentService contentService) {}

    private Ctx init(String branch) throws Exception {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.resolve("repos").toString());
        properties.setRepoDirPrefix("wb-data-");
        Path remote = tempDir.resolve("remote.git");
        git(tempDir, "init", "--bare", "-b", "main", remote.toString());
        Path repo = properties.resolveRepoPath(1L);
        Files.createDirectories(repo);
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.name", "WB Test");
        git(repo, "config", "user.email", "wb@example.com");
        write(repo, ".kestraignore", "_flows/\nscripts/\n.wb-data/\n");
        write(repo, "_flows/.gitkeep", "");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "init");
        git(repo, "remote", "add", "origin", remote.toUri().toString());
        git(repo, "push", "-u", "origin", "main");
        git(repo, "switch", "-c", branch);

        OfflineGitRemotePort port = Mockito.mock(OfflineGitRemotePort.class);
        Mockito.when(port.repositoryExists(1L, "wb-data-1")).thenReturn(true);
        Mockito.when(port.buildDisplayUrl(1L, "wb-data-1")).thenReturn(remote.toUri().toString());
        OfflineFlowDocumentService flowDoc = Mockito.mock(OfflineFlowDocumentService.class);
        Mockito.when(flowDoc.resolveManagedFiles(eq(1L), anyString()))
                .thenAnswer(inv -> List.of(inv.getArgument(1)));
        OfflinePublishHistoryPort historyPort = Mockito.mock(OfflinePublishHistoryPort.class);
        Mockito.when(historyPort.recordPush(Mockito.anyLong(), Mockito.nullable(Long.class), anyString(),
                Mockito.nullable(String.class), anyString())).thenReturn(99L);
        Mockito.when(historyPort.recordPushWithFlows(Mockito.anyLong(), Mockito.nullable(Long.class), anyString(),
                Mockito.nullable(String.class), anyString(), anyMap())).thenCallRealMethod();

        RepoLockManager lockManager = new RepoLockManager();
        GitCommandService gitService = new GitCommandService(properties, port, flowDoc, historyPort, lockManager);
        MockMvc mvc = newMockMvc(gitService, new OfflineRepoStatusService(properties));
        OfflineFlowContentService contentService = new OfflineFlowContentService(
                properties, lockManager, new OfflineKestraFlowFileService(properties),
                new OfflineRecentFlowService(null), null);
        return new Ctx(properties, repo, remote, mvc, contentService);
    }

    @Test
    void p1_8_realDeleteFlowCleansOnlyOwnedTransferFilesThenCommitAndPushRemoveAllAssetsOnRemote() throws Exception {
        Ctx c = init("feature/del-transfers-e2e");
        String targetFlow = "_flows/team/shared/flow.yaml";
        String decoyFlow = "_flows/other-parent/shared/flow.yaml";
        String survivorFlow = "_flows/surv/flow.yaml";

        write(c.repo(), targetFlow, "id: shared\nnamespace: qa.p18\ntasks: []\n");
        write(c.repo(), "scripts/team/shared/run.sql", "select 'target';\n");
        write(c.repo(), ".wb-data/kestra-flows/shared.yaml", "id: shared\nnamespace: qa.p18\ntasks: []\n");
        write(c.repo(), "transfers/shared/a.transfer.json", "{\"flowPath\":\"" + targetFlow + "\",\"node\":\"a\"}\n");

        // 同叶子名 shared、不同父目录的干扰任务：flowPath 不同，绝不能删
        write(c.repo(), decoyFlow, "id: shared2\nnamespace: qa.p18\ntasks: []\n");
        write(c.repo(), "scripts/other-parent/shared/run.sql", "select 'decoy';\n");
        String decoyTransferContent = "{\"flowPath\":\"" + decoyFlow + "\",\"node\":\"decoy\"}\n";
        write(c.repo(), "transfers/shared/decoy.transfer.json", decoyTransferContent);

        write(c.repo(), survivorFlow, "id: surv\nnamespace: qa.p18\ntasks: []\n");
        write(c.repo(), ".wb-data/kestra-flows/surv.yaml", "id: surv\nnamespace: qa.p18\ntasks: []\n");
        git(c.repo(), "add", "-A");
        git(c.repo(), "commit", "-m", "add target decoy and survivor");
        git(c.repo(), "push", "-u", "origin", "feature/del-transfers-e2e");
        String remoteBefore = remoteBranchSha(c.remote(), "feature/del-transfers-e2e");
        assertThat(git(c.repo(), "ls-tree", "-r", "--name-only", remoteBefore))
                .contains("transfers/shared/a.transfer.json", "transfers/shared/decoy.transfer.json");

        // 真实 deleteFlow（绝不手工 Files.delete 目标文件造假）
        c.contentService().deleteFlow(1L, targetFlow);

        assertThat(Files.notExists(c.repo().resolve(targetFlow))).isTrue();
        assertThat(Files.notExists(c.repo().resolve("scripts/team/shared/run.sql"))).isTrue();
        assertThat(Files.notExists(c.repo().resolve(".wb-data/kestra-flows/shared.yaml"))).isTrue();
        assertThat(Files.notExists(c.repo().resolve("transfers/shared/a.transfer.json")))
                .as("真实 deleteFlow 必须删除 flowPath 匹配本任务的 transfers/<叶>/*.transfer.json").isTrue();
        assertThat(Files.readString(c.repo().resolve("transfers/shared/decoy.transfer.json")))
                .as("flowPath 属于另一父目录同叶子名任务的 .transfer.json 必须原样保留").isEqualTo(decoyTransferContent);

        HttpResp commit = flowCommitHttp(c.mvc(), survivorFlow, "chore: delete flow via real deleteFlow", true);
        require2xx(commit);
        JsonNode data = commit.data();
        List<String> committedFiles = new java.util.ArrayList<>();
        data.path("committedFiles").forEach(n -> committedFiles.add(n.asText()));
        assertThat(committedFiles).contains("transfers/shared/a.transfer.json", targetFlow);
        assertThat(committedFiles).doesNotContain("transfers/shared/decoy.transfer.json");
        String commitSha = data.path("commitSha").isTextual() ? data.path("commitSha").asText() : null;
        assertThat(commitSha).as("commit/flow 必须返回非空 commitSha，body=" + commit.rawBody()).isNotBlank();

        HttpResp push = flowPushHttp(c.mvc(), survivorFlow, commitSha, true);
        require2xx(push);
        assertThat(push.data().path("pushed").asBoolean()).isTrue();
        String remoteSha = remoteBranchSha(c.remote(), "feature/del-transfers-e2e");
        assertThat(remoteSha).isEqualTo(push.data().path("afterSha").asText());

        String remoteTree = git(c.repo(), "ls-tree", "-r", "--name-only", remoteSha);
        assertThat(remoteTree).doesNotContain(targetFlow, "scripts/team/shared/", ".wb-data/kestra-flows/shared.yaml")
                .doesNotContain("transfers/shared/a.transfer.json");
        assertThat(remoteTree).contains(decoyFlow, "scripts/other-parent/shared/run.sql",
                "transfers/shared/decoy.transfer.json", survivorFlow, ".wb-data/kestra-flows/surv.yaml");
    }

    @Test
    void p1_8_realDeleteFlowRemovesEmptyTransferDirButKeepsNonEmptyDir() throws Exception {
        Ctx c = init("feature/transfer-dir-emptiness");
        write(c.repo(), "_flows/onlyt/t1/flow.yaml", "id: t1\nnamespace: qa.p18\ntasks: []\n");
        write(c.repo(), "transfers/t1/only.transfer.json", "{\"flowPath\":\"_flows/onlyt/t1/flow.yaml\"}\n");
        write(c.repo(), "_flows/keepdir/k1/flow.yaml", "id: k1\nnamespace: qa.p18\ntasks: []\n");
        write(c.repo(), "transfers/k1/mine.transfer.json", "{\"flowPath\":\"_flows/keepdir/k1/flow.yaml\"}\n");
        write(c.repo(), "transfers/k1/notes.txt", "do not remove non-transfer file\n");
        git(c.repo(), "add", "-A");
        git(c.repo(), "commit", "-m", "seed transfers");

        c.contentService().deleteFlow(1L, "_flows/onlyt/t1/flow.yaml");
        assertThat(Files.notExists(c.repo().resolve("transfers/t1")))
                .as("删完匹配的 .transfer.json 后目录为空 → 空目录应一并删除").isTrue();

        c.contentService().deleteFlow(1L, "_flows/keepdir/k1/flow.yaml");
        assertThat(Files.notExists(c.repo().resolve("transfers/k1/mine.transfer.json"))).isTrue();
        assertThat(Files.isDirectory(c.repo().resolve("transfers/k1")))
                .as("transferDir 仍有其它非本任务文件 → 非空目录必须保留").isTrue();
        assertThat(Files.readString(c.repo().resolve("transfers/k1/notes.txt")))
                .isEqualTo("do not remove non-transfer file\n");
    }

    @Test
    void p1_8_malformedTransferJsonFailsWithReadableChineseDeleteErrorNotSilentSuccess() throws Exception {
        Ctx c = init("feature/transfer-malformed");
        write(c.repo(), "_flows/badt/b1/flow.yaml", "id: b1\nnamespace: qa.p18\ntasks: []\n");
        write(c.repo(), "transfers/b1/bad.transfer.json", "{not-valid-json");
        git(c.repo(), "add", "-A");
        git(c.repo(), "commit", "-m", "bad transfer json");

        assertThatThrownBy(() -> c.contentService().deleteFlow(1L, "_flows/badt/b1/flow.yaml"))
                .as("传输配置 JSON 解析失败必须抛出可读中文删除失败异常，绝不能静默吞掉假装删干净")
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("删除");
    }
}
