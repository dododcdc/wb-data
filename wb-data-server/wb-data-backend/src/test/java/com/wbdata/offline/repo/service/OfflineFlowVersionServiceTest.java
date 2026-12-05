package com.wbdata.offline.repo.service;

import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.dto.OfflineFlowVersionHistoryResponse;
import com.wbdata.offline.dto.OfflineFlowVersionItem;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

class OfflineFlowVersionServiceTest {

    private static final String FLOW_PATH = "_flows/example/flow.yaml";

    @TempDir
    Path tempDir;

    @Test
    void mapsTenCommitsToTwoOnlineVersionsAndSkipsUnrelatedPush() throws Exception {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.toString());
        properties.setRepoDirPrefix("wb-data-");
        OfflineFlowDocumentService flowDocumentService = Mockito.mock(OfflineFlowDocumentService.class);
        when(flowDocumentService.resolveManagedFiles(4L, FLOW_PATH))
                .thenReturn(List.of(FLOW_PATH, "scripts/example/node.sql"));
        OfflinePublishHistoryPort publishHistoryPort = Mockito.mock(OfflinePublishHistoryPort.class);
        OfflineFlowVersionService service = new OfflineFlowVersionService(
                properties, flowDocumentService, publishHistoryPort, new RepoLockManager());

        Path repo = properties.resolveRepoPath(4L);
        Path remote = tempDir.resolve("remote.git");
        git(tempDir, "init", "--bare", remote.toString());
        initRepo(repo);
        git(repo, "remote", "add", "origin", remote.toUri().toString());

        List<String> shas = new ArrayList<>();
        List<OfflinePublishHistoryPort.PublishEntry> records = new ArrayList<>();
        String previousPushedSha = null;
        for (int index = 1; index <= 10; index++) {
            write(repo, FLOW_PATH, "id: example\nnamespace: pg-4\ntasks: []\n# c" + index + "\n");
            write(repo, "scripts/example/node.sql", "select " + index + ";\n");
            git(repo, "add", "-A");
            git(repo, "commit", "-m", "task c" + index);
            shas.add(git(repo, "rev-parse", "HEAD"));
            if (index == 4 || index == 9) {
                git(repo, "push", "-u", "origin", "HEAD");
                records.add(publish(records.size() + 1L, previousPushedSha, shas.getLast(), records.size() + 1));
                previousPushedSha = shas.getLast();
            }
        }
        OfflinePublishHistoryPort.SyncDeploymentState deploymentState =
                new OfflinePublishHistoryPort.SyncDeploymentState("CONFIRMED", shas.get(8));
        when(publishHistoryPort.loadBranchPublishHistory(4L, "main"))
                .thenAnswer(ignored -> new OfflinePublishHistoryPort.BranchPublishHistory(deploymentState, List.copyOf(records)));
        write(repo, FLOW_PATH, "id: example\nnamespace: pg-4\ntasks: []\n# development\n");

        OfflineFlowVersionHistoryResponse response = service.getVersions(4L, FLOW_PATH, false, 1, 50);

        assertThat(response.total()).isEqualTo(10);
        assertThat(response.items().getFirst().kind()).isEqualTo("DEVELOPMENT");
        assertThat(response.items().getFirst().dirty()).isTrue();
        assertThat(publication(response, shas.get(3)).onlineVersion()).isEqualTo(1);
        assertThat(publication(response, shas.get(8)).onlineVersion()).isEqualTo(2);
        assertThat(publication(response, shas.get(8)).currentOnline()).isTrue();
        assertThat(publication(response, shas.get(3)).currentOnline()).isFalse();
        assertThat(version(response, shas.get(9)).publications()).isEmpty();

        OfflineFlowVersionHistoryResponse onlineOnly = service.getVersions(4L, FLOW_PATH, true, 1, 50);
        assertThat(onlineOnly.total()).isEqualTo(2);
        assertThat(onlineOnly.items()).extracting(OfflineFlowVersionItem::revision)
                .containsExactly(shas.get(8), shas.get(3));

        write(repo, "unrelated.txt", "other\n");
        git(repo, "add", "--", "unrelated.txt");
        git(repo, "commit", "-m", "unrelated c11");
        git(repo, "push", "-u", "origin", "HEAD");
        records.add(publish(3L, previousPushedSha, git(repo, "rev-parse", "HEAD"), 3));
        previousPushedSha = git(repo, "rev-parse", "HEAD");
        write(repo, "unrelated.txt", "other again\n");
        git(repo, "add", "--", "unrelated.txt");
        git(repo, "commit", "-m", "unrelated c12");
        git(repo, "push", "-u", "origin", "HEAD");
        records.add(publish(4L, previousPushedSha, git(repo, "rev-parse", "HEAD"), 4));

        OfflineFlowVersionHistoryResponse afterUnrelatedPushes = service.getVersions(4L, FLOW_PATH, true, 1, 50);
        assertThat(afterUnrelatedPushes.total()).isEqualTo(3);
        assertThat(publication(afterUnrelatedPushes, shas.get(9)).onlineVersion()).isEqualTo(3);
        assertThat(afterUnrelatedPushes.items()).extracting(OfflineFlowVersionItem::revision)
                .containsExactly(shas.get(9), shas.get(8), shas.get(3));
    }

    @Test
    void usesIndexedFlowPublishHistoryAndBackfillsLegacyUnindexedRecords() throws Exception {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.toString());
        properties.setRepoDirPrefix("wb-data-");
        OfflineFlowDocumentService flowDocumentService = Mockito.mock(OfflineFlowDocumentService.class);
        when(flowDocumentService.resolveManagedFiles(4L, FLOW_PATH))
                .thenReturn(List.of(FLOW_PATH, "scripts/example/node.sql"));
        OfflinePublishHistoryPort publishHistoryPort = Mockito.mock(OfflinePublishHistoryPort.class);
        OfflineFlowVersionService service = new OfflineFlowVersionService(
                properties, flowDocumentService, publishHistoryPort, new RepoLockManager());

        Path repo = properties.resolveRepoPath(4L);
        initRepo(repo);
        write(repo, FLOW_PATH, "id: example\nnamespace: pg-4\ntasks: []\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "c1");
        String sha1 = git(repo, "rev-parse", "HEAD");
        write(repo, "scripts/example/node.sql", "select 1;\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "c2");
        String sha2 = git(repo, "rev-parse", "HEAD");

        var deploymentState = new OfflinePublishHistoryPort.SyncDeploymentState("CONFIRMED", sha2);
        var unindexed = publish(10L, null, sha1, 1);
        var indexedEntry = new OfflinePublishHistoryPort.FlowPublishEntry(
                10L, null, sha1, unindexed.pushedAt(), "SUCCESS", sha1);
        var indexedEntry2 = new OfflinePublishHistoryPort.FlowPublishEntry(
                11L, sha1, sha2, unindexed.pushedAt().plusDays(1), "SUCCESS", sha2);

        when(publishHistoryPort.loadFlowPublishHistory(4L, "main", FLOW_PATH))
                .thenReturn(new OfflinePublishHistoryPort.FlowPublishHistory(deploymentState, List.of(), List.of(unindexed)))
                .thenReturn(new OfflinePublishHistoryPort.FlowPublishHistory(deploymentState, List.of(indexedEntry, indexedEntry2), List.of()));

        OfflineFlowVersionHistoryResponse response = service.getVersions(4L, FLOW_PATH, true, 1, 50);

        Mockito.verify(publishHistoryPort).recordPublishFlows(10L, 4L, "main", Map.of(FLOW_PATH, sha1));
        Mockito.verify(publishHistoryPort, Mockito.never()).loadBranchPublishHistory(4L, "main");
        assertThat(response.total()).isEqualTo(2);
        assertThat(response.items()).extracting(OfflineFlowVersionItem::revision)
                .containsExactly(sha2, sha1);
        assertThat(publication(response, sha2).currentOnline()).isTrue();
    }

    @Test
    void paginatesSearchesCachesAndResolvesCurrentOnlineAcrossPages() throws Exception {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.toString());
        properties.setRepoDirPrefix("wb-data-");
        OfflineFlowDocumentService flowDocumentService = Mockito.mock(OfflineFlowDocumentService.class);
        when(flowDocumentService.resolveManagedFiles(4L, FLOW_PATH))
                .thenReturn(List.of(FLOW_PATH, "scripts/example/node.sql"));
        OfflinePublishHistoryPort publishHistoryPort = Mockito.mock(OfflinePublishHistoryPort.class);
        OfflineFlowVersionService service = Mockito.spy(new OfflineFlowVersionService(
                properties, flowDocumentService, publishHistoryPort, new RepoLockManager()));

        Path repo = properties.resolveRepoPath(4L);
        initRepo(repo);

        List<String> shas = new ArrayList<>();
        for (int index = 1; index <= 65; index++) {
            String author = index % 3 == 0 ? "Alice" : "Bob";
            String message = index == 10
                    ? "fix: special-marker-ten"
                    : "task commit #" + index;
            write(repo, FLOW_PATH, "id: example\nnamespace: pg-4\ntasks: []\n# c" + index + "\n");
            git(repo, "add", "-A");
            git(repo, "-c", "user.name=" + author, "-c", "user.email=" + author.toLowerCase() + "@example.com",
                    "commit", "-m", message);
            shas.add(git(repo, "rev-parse", "HEAD"));
        }
        String onlineShaOnPageTwo = shas.get(4);
        var deploymentState = new OfflinePublishHistoryPort.SyncDeploymentState("CONFIRMED", onlineShaOnPageTwo);
        var publishedEntry = new OfflinePublishHistoryPort.FlowPublishEntry(
                100L, null, onlineShaOnPageTwo, LocalDateTime.of(2026, 2, 1, 10, 0), "SUCCESS", onlineShaOnPageTwo);
        when(publishHistoryPort.loadFlowPublishHistory(4L, "main", FLOW_PATH))
                .thenAnswer(ignored -> new OfflinePublishHistoryPort.FlowPublishHistory(
                        deploymentState, List.of(publishedEntry), List.of()));

        OfflineFlowVersionHistoryResponse page1 = service.getVersions(4L, FLOW_PATH, false, 1, 50);
        assertThat(page1.total()).isEqualTo(65);
        assertThat(page1.items()).hasSize(51);
        assertThat(page1.items().getFirst().kind()).isEqualTo("DEVELOPMENT");
        assertThat(page1.currentOnline()).isNotNull();
        assertThat(page1.currentOnline().revision()).isEqualTo(onlineShaOnPageTwo);
        assertThat(page1.currentOnline().publications()).singleElement()
                .satisfies(pub -> {
                    assertThat(pub.onlineVersion()).isEqualTo(1);
                    assertThat(pub.currentOnline()).isTrue();
                });

        OfflineFlowVersionHistoryResponse page2 = service.getVersions(4L, FLOW_PATH, false, 2, 50);
        assertThat(page2.total()).isEqualTo(65);
        assertThat(page2.items()).hasSize(15);
        assertThat(page2.currentOnline()).isNotNull();
        assertThat(page2.currentOnline().revision()).isEqualTo(onlineShaOnPageTwo);

        OfflineFlowVersionHistoryResponse bySha = service.getVersions(
                4L, FLOW_PATH, false, shas.get(20).substring(0, 8), 1, 50);
        assertThat(bySha.total()).isEqualTo(1);
        assertThat(bySha.items()).extracting(OfflineFlowVersionItem::revision).containsExactly(shas.get(20));

        OfflineFlowVersionHistoryResponse byMessage = service.getVersions(4L, FLOW_PATH, false, "special-marker-ten", 1, 50);
        assertThat(byMessage.total()).isEqualTo(1);
        assertThat(byMessage.items()).extracting(OfflineFlowVersionItem::revision).containsExactly(shas.get(9));

        OfflineFlowVersionHistoryResponse byAuthor = service.getVersions(4L, FLOW_PATH, false, "alice", 1, 50);
        assertThat(byAuthor.total()).isEqualTo(21);
        assertThat(byAuthor.items()).allMatch(item -> "Alice".equals(item.authorName()));

        OfflineFlowVersionHistoryResponse byOnlineTag = service.getVersions(4L, FLOW_PATH, false, "v1", 1, 50);
        assertThat(byOnlineTag.total()).isEqualTo(1);
        assertThat(byOnlineTag.items()).extracting(OfflineFlowVersionItem::revision).containsExactly(onlineShaOnPageTwo);

        OfflineFlowVersionHistoryResponse byCurrentOnline = service.getVersions(4L, FLOW_PATH, false, "当前线上", 1, 50);
        assertThat(byCurrentOnline.total()).isEqualTo(1);
        assertThat(byCurrentOnline.items()).extracting(OfflineFlowVersionItem::revision).containsExactly(onlineShaOnPageTwo);

        Mockito.verify(service, Mockito.times(1))
                .readCommits(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.eq(false));

        write(repo, FLOW_PATH, "id: example\nnamespace: pg-4\ntasks: []\n# c66\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "task commit #66");
        String newestSha = git(repo, "rev-parse", "HEAD");

        OfflineFlowVersionHistoryResponse refreshed = service.getVersions(4L, FLOW_PATH, false, 1, 50);
        assertThat(refreshed.total()).isEqualTo(66);
        assertThat(refreshed.items().get(1).revision()).isEqualTo(newestSha);
        Mockito.verify(service, Mockito.times(2))
                .readCommits(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.eq(false));
    }

    @Test
    void returnsEmptySafelyForUnbornRepoAndOnlineOnlyWithoutPublications() throws Exception {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.toString());
        properties.setRepoDirPrefix("wb-data-");
        OfflineFlowDocumentService flowDocumentService = Mockito.mock(OfflineFlowDocumentService.class);
        when(flowDocumentService.resolveManagedFiles(4L, FLOW_PATH)).thenReturn(List.of(FLOW_PATH));
        OfflinePublishHistoryPort publishHistoryPort = Mockito.mock(OfflinePublishHistoryPort.class);
        when(publishHistoryPort.loadFlowPublishHistory(4L, "main", FLOW_PATH))
                .thenReturn(new OfflinePublishHistoryPort.FlowPublishHistory(null, List.of(), List.of()));
        OfflineFlowVersionService service = Mockito.spy(new OfflineFlowVersionService(
                properties, flowDocumentService, publishHistoryPort, new RepoLockManager()));

        Path repo = properties.resolveRepoPath(4L);
        initRepo(repo);

        OfflineFlowVersionHistoryResponse unborn = service.getVersions(4L, FLOW_PATH, false, 1, 50);
        assertThat(unborn.total()).isZero();
        assertThat(unborn.items()).extracting(OfflineFlowVersionItem::revision).containsExactly("WORKTREE");
        assertThat(unborn.currentOnline()).isNull();

        write(repo, FLOW_PATH, "id: example\nnamespace: pg-4\ntasks: []\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "c1");

        OfflineFlowVersionHistoryResponse onlineEmpty = service.getVersions(4L, FLOW_PATH, true, 1, 50);
        assertThat(onlineEmpty.total()).isZero();
        assertThat(onlineEmpty.items()).isEmpty();
        assertThat(onlineEmpty.currentOnline()).isNull();

        Mockito.verify(service, Mockito.never())
                .readCommits(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.eq(false));
    }

    private OfflinePublishHistoryPort.PublishEntry publish(Long id, String beforeSha, String afterSha, int day) {
        return new OfflinePublishHistoryPort.PublishEntry(
                id,
                beforeSha,
                afterSha,
                LocalDateTime.of(2026, 1, day, 1, 0),
                "SUCCESS"
        );
    }

    private OfflineFlowVersionItem version(OfflineFlowVersionHistoryResponse response, String sha) {
        return response.items().stream().filter(item -> item.revision().equals(sha)).findFirst().orElseThrow();
    }

    private com.wbdata.offline.dto.OfflineFlowPublicationItem publication(
            OfflineFlowVersionHistoryResponse response, String sha) {
        return version(response, sha).publications().getFirst();
    }

    private static void initRepo(Path repo) throws Exception {
        Files.createDirectories(repo);
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.name", "WB Test");
        git(repo, "config", "user.email", "wb@example.com");
    }

    private static void write(Path repo, String relative, String content) throws Exception {
        Path file = repo.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static String git(Path repo, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("-C");
        command.add(repo.toString());
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        int exitCode = process.waitFor();
        String output = new String(process.getInputStream().readAllBytes());
        if (exitCode != 0) {
            throw new IllegalStateException(output);
        }
        return output.trim();
    }
}
