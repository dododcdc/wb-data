package io.wbdata.kestra.core;

import io.kestra.core.models.flows.FlowWithSource;
import io.kestra.core.models.property.Property;
import io.kestra.core.repositories.FlowRepositoryInterface;
import io.kestra.core.runners.DefaultRunContext;
import io.kestra.core.runners.RunContextProperty;
import io.kestra.core.services.FlowService;
import io.kestra.core.storages.Namespace;
import io.kestra.core.storages.NamespaceFile;
import io.kestra.core.storages.Storage;
import io.kestra.core.storages.kv.KVStore;
import io.kestra.core.storages.kv.KVValue;
import io.kestra.core.storages.kv.KVValueAndMetadata;
import io.micronaut.context.ApplicationContext;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IncrementalGitSyncTest {

    @TempDir
    Path tempDir;

    @Test
    void fullInitialSyncThenNoopThenIncrementalThenFallbackOnMissingSha() throws Exception {
        Path repoDir = tempDir.resolve("origin");
        Files.createDirectories(repoDir);
        try (Git git = Git.init().setDirectory(repoDir.toFile()).setInitialBranch("main").call()) {
            writeAndStage(repoDir, git, ".kestraignore", """
                    _flows/
                    .wb-data/
                    .git/
                    **/.gitkeep
                    """);
            writeAndStage(repoDir, git, "_flows/stay/flow.yaml", "id: stay\nnamespace: pg-4\ntasks: []\n");
            writeAndStage(repoDir, git, "scripts/.gitkeep", "");
            writeAndStage(repoDir, git, "scripts/stay.sh", "echo stay\n");
            writeAndStage(repoDir, git, "scripts/old.sh", "echo old\n");
            writeAndStage(repoDir, git, ".wb-data/kestra-flows/stay.yaml", "id: stay\nnamespace: pg-4\ntasks: []\n");
            writeAndStage(repoDir, git, ".wb-data/kestra-flows/upd.yaml", "id: upd\nnamespace: pg-4\ntasks: []\n");
            writeAndStage(repoDir, git, ".wb-data/kestra-flows/old.yaml", "id: old\nnamespace: pg-4\ntasks: []\n");
            String sha1 = git.commit()
                    .setAuthor("Dev", "dev@example.invalid")
                    .setCommitter("Dev", "dev@example.invalid")
                    .setMessage("commit 1")
                    .call()
                    .getName();

            Map<String, String> kvState = new ConcurrentHashMap<>();
            Map<String, String> kestraFlows = new ConcurrentHashMap<>();
            Map<String, String> kestraFiles = new ConcurrentHashMap<>();
            // Pre-existing orphan in Kestra that must be cleaned up on FULL sync
            kestraFlows.put("orphan_flow", "id: orphan_flow\nnamespace: g4-main\ntasks: []\n");
            kestraFiles.put("/scripts/orphan.sh", "orphan");

            // 1. First sync (KV empty -> FULL)
            Harness harness1 = createHarness(kvState, kestraFlows, kestraFiles);
            IncrementalGitSync task = IncrementalGitSync.builder()
                    .url(Property.ofValue(repoDir.toUri().toString()))
                    .branch(Property.ofValue("main"))
                    .targetNamespace(Property.ofValue("g4-main"))
                    .build();

            IncrementalGitSync.SyncOutput out1 = task.run(harness1.runContext);
            assertThat(out1.getMode()).isEqualTo("FULL");
            assertThat(out1.getPreviousSha()).isNull();
            assertThat(out1.getTargetSha()).isEqualTo(sha1);
            assertThat(out1.getSyncedFlows()).isEqualTo(3);
            assertThat(out1.getDeletedFlows()).isEqualTo(1);
            assertThat(out1.getSyncedFiles()).isEqualTo(2);
            assertThat(out1.getDeletedFiles()).isEqualTo(1);
            assertThat(kestraFlows.keySet()).containsExactlyInAnyOrder("stay", "upd", "old");
            assertThat(kestraFlows.get("stay")).contains("namespace: g4-main");
            assertThat(kestraFiles).containsKeys("/scripts/stay.sh", "/scripts/old.sh")
                    .doesNotContainKey("/scripts/.gitkeep")
                    .doesNotContainKey("/.kestraignore")
                    .doesNotContainKey("/_flows/stay/flow.yaml")
                    .doesNotContainKey("/scripts/orphan.sh");
            assertThat(kvState).containsEntry("wbdata_synced_sha", sha1);

            // 2. Repeat sync with same HEAD -> NOOP (zero import/delete/kv put)
            Harness harness2 = createHarness(kvState, kestraFlows, kestraFiles);
            IncrementalGitSync.SyncOutput out2 = task.run(harness2.runContext);
            assertThat(out2.getMode()).isEqualTo("NOOP");
            assertThat(out2.getTargetSha()).isEqualTo(sha1);
            assertThat(out2.getSyncedFlows()).isZero();
            verify(harness2.flowService, never()).importFlow(anyString(), anyString());
            verify(harness2.flowService, never()).delete(any());
            verify(harness2.namespaceStorage, never()).putFile(any(Path.class), any(InputStream.class), any());
            verify(harness2.kvStore, never()).put(anyString(), any(), anyBoolean());

            // 3. Second commit: modify upd, add created, delete old; modify stay.sh, delete old.sh
            writeAndStage(repoDir, git, ".wb-data/kestra-flows/upd.yaml", "id: upd\nnamespace: pg-4\ndescription: v2\ntasks: []\n");
            writeAndStage(repoDir, git, ".wb-data/kestra-flows/created.yaml", "id: created\nnamespace: pg-4\ntasks: []\n");
            git.rm().addFilepattern(".wb-data/kestra-flows/old.yaml").call();
            writeAndStage(repoDir, git, "scripts/stay.sh", "echo stay v2\n");
            git.rm().addFilepattern("scripts/old.sh").call();
            String sha2 = git.commit()
                    .setAuthor("Dev", "dev@example.invalid")
                    .setCommitter("Dev", "dev@example.invalid")
                    .setMessage("commit 2")
                    .call()
                    .getName();

            Harness harness3 = createHarness(kvState, kestraFlows, kestraFiles);
            IncrementalGitSync.SyncOutput out3 = task.run(harness3.runContext);
            assertThat(out3.getMode()).isEqualTo("INCREMENTAL");
            assertThat(out3.getPreviousSha()).isEqualTo(sha1);
            assertThat(out3.getTargetSha()).isEqualTo(sha2);
            assertThat(out3.getSyncedFlows()).isEqualTo(2);
            assertThat(out3.getDeletedFlows()).isEqualTo(1);
            assertThat(out3.getSyncedFiles()).isEqualTo(1);
            assertThat(out3.getDeletedFiles()).isEqualTo(1);
            // Notice `stay` was NOT re-imported in incremental mode!
            verify(harness3.flowService, times(2)).importFlow(eq("main"), anyString());
            assertThat(kestraFlows.keySet()).containsExactlyInAnyOrder("stay", "upd", "created");
            assertThat(kestraFlows.get("upd")).contains("description: v2").contains("namespace: g4-main");
            assertThat(kestraFiles).containsEntry("/scripts/stay.sh", "echo stay v2\n")
                    .doesNotContainKey("/scripts/old.sh");
            assertThat(kvState).containsEntry("wbdata_synced_sha", sha2);

            // 4. Unreachable SHA in KV (force-push history rewrite) falls back to FULL
            kvState.put("wbdata_synced_sha", "deadbeefdeadbeefdeadbeefdeadbeefdeadbeef");
            Harness harness4 = createHarness(kvState, kestraFlows, kestraFiles);
            IncrementalGitSync.SyncOutput out4 = task.run(harness4.runContext);
            assertThat(out4.getMode()).isEqualTo("FULL");
            assertThat(out4.getSyncedFlows()).isEqualTo(3);
            assertThat(kvState).containsEntry("wbdata_synced_sha", sha2);
        }
    }

    private void writeAndStage(Path repoDir, Git git, String relativePath, String content) throws Exception {
        Path target = repoDir.resolve(relativePath);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content, StandardCharsets.UTF_8);
        git.add().addFilepattern(relativePath).call();
    }

    @SuppressWarnings("unchecked")
    private Harness createHarness(Map<String, String> kvState,
                                  Map<String, String> kestraFlows,
                                  Map<String, String> kestraFiles) throws Exception {
        DefaultRunContext rc = mock(DefaultRunContext.class);
        ApplicationContext appCtx = mock(ApplicationContext.class);
        FlowService flowService = mock(FlowService.class);
        FlowRepositoryInterface flowRepo = mock(FlowRepositoryInterface.class);
        Storage storage = mock(Storage.class);
        Namespace namespaceStorage = mock(Namespace.class);
        KVStore kvStore = mock(KVStore.class);

        when(appCtx.getBean(FlowService.class)).thenReturn(flowService);
        when(appCtx.getBean(FlowRepositoryInterface.class)).thenReturn(flowRepo);
        when(rc.getApplicationContext()).thenReturn(appCtx);
        when(rc.tenantId()).thenReturn("main");
        when(rc.logger()).thenReturn(LoggerFactory.getLogger(IncrementalGitSyncTest.class));
        when(rc.namespaceKv("g4-main")).thenReturn(kvStore);
        when(rc.storage()).thenReturn(storage);
        when(storage.namespace("g4-main")).thenReturn(namespaceStorage);

        lenient().when(kvStore.getValue(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            String val = kvState.get(key);
            return val == null ? Optional.empty() : Optional.of(new KVValue(val));
        });
        lenient().doAnswer(inv -> {
            String key = inv.getArgument(0);
            KVValueAndMetadata payload = inv.getArgument(1);
            kvState.put(key, String.valueOf(payload.value()));
            return null;
        }).when(kvStore).put(anyString(), any(KVValueAndMetadata.class), anyBoolean());

        lenient().when(flowService.importFlow(eq("main"), anyString())).thenAnswer(inv -> {
            String source = inv.getArgument(1);
            String id = IncrementalGitSync.extractFlowId("flow.yaml", source);
            kestraFlows.put(id, source);
            FlowWithSource flow = FlowWithSource.builder()
                    .id(id)
                    .namespace("g4-main")
                    .source(source)
                    .build();
            return flow;
        });
        lenient().when(flowRepo.findByIdWithSource(eq("main"), eq("g4-main"), anyString())).thenAnswer(inv -> {
            String id = inv.getArgument(2);
            String source = kestraFlows.get(id);
            if (source == null) {
                return Optional.empty();
            }
            return Optional.of(FlowWithSource.builder()
                    .id(id)
                    .namespace("g4-main")
                    .source(source)
                    .build());
        });
        lenient().when(flowRepo.findByNamespaceWithSource("main", "g4-main")).thenAnswer(inv -> kestraFlows.entrySet().stream()
                .map(e -> (FlowWithSource) FlowWithSource.builder()
                        .id(e.getKey())
                        .namespace("g4-main")
                        .source(e.getValue())
                        .build())
                .toList());
        lenient().when(flowService.delete(any(FlowWithSource.class))).thenAnswer(inv -> {
            FlowWithSource target = inv.getArgument(0);
            kestraFlows.remove(target.getId());
            return target;
        });

        lenient().when(namespaceStorage.putFile(any(Path.class), any(InputStream.class), any())).thenAnswer(inv -> {
            Path path = inv.getArgument(0);
            InputStream stream = inv.getArgument(1);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            stream.transferTo(bos);
            String normalized = path.toString().startsWith("/") ? path.toString() : "/" + path;
            kestraFiles.put(normalized, bos.toString(StandardCharsets.UTF_8));
            return List.of(NamespaceFile.of("g4-main", path));
        });
        lenient().when(namespaceStorage.delete(any(Path.class))).thenAnswer(inv -> {
            Path path = inv.getArgument(0);
            String normalized = path.toString().startsWith("/") ? path.toString() : "/" + path;
            String removed = kestraFiles.remove(normalized);
            return removed == null ? List.of() : List.of(NamespaceFile.of("g4-main", path));
        });
        lenient().when(namespaceStorage.all()).thenAnswer(inv -> kestraFiles.keySet().stream()
                .map(p -> NamespaceFile.of("g4-main", Path.of(p)))
                .toList());

        lenient().when(rc.render(nullable(Property.class))).thenAnswer(inv -> {
            Property<Object> prop = inv.getArgument(0);
            RunContextProperty<Object> rcp = mock(RunContextProperty.class);
            lenient().when(rcp.as(any())).thenAnswer(i -> prop == null
                    ? Optional.empty()
                    : Optional.ofNullable(Property.as(prop, rc, i.getArgument(0))));
            return rcp;
        });

        return new Harness(rc, flowService, flowRepo, kvStore, namespaceStorage);
    }

    private record Harness(
            DefaultRunContext runContext,
            FlowService flowService,
            FlowRepositoryInterface flowRepo,
            KVStore kvStore,
            Namespace namespaceStorage
    ) {
    }
}
