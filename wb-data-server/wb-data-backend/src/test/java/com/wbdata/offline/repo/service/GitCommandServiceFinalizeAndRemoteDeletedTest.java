package com.wbdata.offline.repo.service;

import com.wbdata.offline.config.OfflineBranchContext;
import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.service.OfflineFlowDocumentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.wbdata.offline.repo.service.OfflineGitTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * 包 A 第 1 轮返工：P1-6 收尾可靠性与幂等自愈、P1-10 remoteDeleted HTTP 200 契约、P2 仓库推送/重建共用收尾。
 * 全部通过真实 GitCommandService + 本地裸库 + MockMvc 执行；historyPort 故障与状态用 Answer 按方法名注入，
 * 兼容在 b91c51a 原接口上编译并跑出红灯。
 */
class GitCommandServiceFinalizeAndRemoteDeletedTest {

    private static final String X_FLOW = "_flows/alpha/flow.yaml";

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        OfflineBranchContext.clear();
    }

    private record Env(OfflineProperties properties, OfflineGitRemotePort remotePort,
                       OfflineFlowDocumentService flowDoc, OfflinePublishHistoryPort historyPort,
                       GitCommandService service, MockMvc mvc, Path repo, Path remote,
                       List<Object> events, AtomicBoolean afterPush,
                       AtomicInteger insertAttempts, AtomicInteger eventAttempts, AtomicInteger eventDeliveries,
                       AtomicInteger insertSuccessCount, Set<String> triggeredSyncKeys) {}

    private Env newEnv(String branch, String answerMode) throws Exception {
        OfflineProperties properties = new OfflineProperties();
        properties.setRepoBaseDir(tempDir.resolve("repos-" + branch.replace('/', '_') + "-" + answerMode).toString());
        properties.setRepoDirPrefix("wb-data-");
        Path remote = tempDir.resolve("remote-" + branch.replace('/', '_') + "-" + answerMode + ".git");
        git(tempDir, "init", "--bare", "-b", "main", remote.toString());
        Path repo = properties.resolveRepoPath(1L);
        Files.createDirectories(repo);
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.name", "WB Test");
        git(repo, "config", "user.email", "wb@example.com");
        write(repo, ".kestraignore", "_flows/\nscripts/\n");
        write(repo, X_FLOW, "id: alpha\nnamespace: pg-1\ntasks: []\n");
        write(repo, ".wb-data/kestra-flows/alpha.yaml", "id: alpha\nnamespace: pg-1\ntasks: []\n");
        write(repo, "scripts/alpha/n1.sql", "select 1;\n");
        write(repo, "_flows/other/flow.yaml", "id: other\nnamespace: pg-1\ntasks: []\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-m", "init");
        git(repo, "remote", "add", "origin", remote.toUri().toString());
        git(repo, "push", "-u", "origin", "main");
        if (branch != null) {
            git(repo, "switch", "-c", branch);
            git(repo, "push", "-u", "origin", branch);
        }

        OfflineGitRemotePort remotePort = Mockito.mock(OfflineGitRemotePort.class);
        Mockito.when(remotePort.repositoryExists(1L, "wb-data-1")).thenReturn(true);
        Mockito.when(remotePort.buildDisplayUrl(1L, "wb-data-1")).thenReturn(remote.toUri().toString());
        Mockito.doAnswer(inv -> null).when(remotePort).createRepository(Mockito.anyLong(), anyString(), Mockito.anyBoolean());
        OfflineFlowDocumentService flowDoc = Mockito.mock(OfflineFlowDocumentService.class);
        Mockito.when(flowDoc.resolveManagedFiles(eq(1L), anyString()))
                .thenAnswer(inv -> List.of(inv.getArgument(1)));

        boolean insertOnlyFailOnceMode = "insertOnlyFailOnce".equals(answerMode);
        boolean dualFailOnceMode = "dualFailOnce".equals(answerMode);
        boolean syncCapableMode = insertOnlyFailOnceMode || dualFailOnceMode || "syncEnabled".equals(answerMode)
                || "failFirstInsert".equals(answerMode);
        AtomicBoolean failFirstInsert = new AtomicBoolean(
                insertOnlyFailOnceMode || dualFailOnceMode || "failFirstInsert".equals(answerMode));
        AtomicBoolean failFirstEvent = new AtomicBoolean(dualFailOnceMode);
        AtomicBoolean afterPush = new AtomicBoolean(false);
        AtomicInteger insertAttempts = new AtomicInteger();
        AtomicInteger insertSuccessCount = new AtomicInteger();
        AtomicInteger eventAttempts = new AtomicInteger();
        AtomicInteger eventDeliveries = new AtomicInteger();
        Set<String> triggeredSyncKeys = ConcurrentHashMap.newKeySet();
        Map<String, String> deliveredKeyByBranch = new ConcurrentHashMap<>();
        Map<String, Map<String, Object>> rows = new ConcurrentHashMap<>();

        OfflinePublishHistoryPort historyPort = Mockito.mock(OfflinePublishHistoryPort.class, invocation -> {
            String name = invocation.getMethod().getName();
            switch (name) {
                case "findPublishRecord": {
                    String key = invocation.getArgument(0) + "|" + invocation.getArgument(1) + "|" + invocation.getArgument(2);
                    Map<String, Object> row = rows.get(key);
                    if (row == null) {
                        return null;
                    }
                    boolean syncTriggered = triggeredSyncKeys.contains(key) || Boolean.TRUE.equals(row.get("syncTriggered"));
                    return newExistingPublishRecordInstance(((Number) row.get("id")).longValue(), syncTriggered);
                }
                case "recordPushWithFlows", "recordPush": {
                    Long groupId = invocation.getArgument(0);
                    String br = invocation.getArgument(2);
                    String afterSha = invocation.getArgument(4);
                    String key = groupId + "|" + br + "|" + afterSha;
                    insertAttempts.incrementAndGet();
                    if (failFirstInsert.getAndSet(false)
                            && (insertOnlyFailOnceMode || dualFailOnceMode || "failFirstInsert".equals(answerMode))) {
                        throw new IllegalStateException("fault-injected publish record insert failure");
                    }
                    if ("alwaysFailInsert".equals(answerMode)) {
                        throw new IllegalStateException("fault-injected persistent insert failure");
                    }
                    Map<String, Object> existing = rows.get(key);
                    long newId = rows.size() + 100L;
                    Map<String, Object> row = new ConcurrentHashMap<>();
                    row.put("id", existing != null ? existing.get("id") : newId);
                    row.put("syncTriggered", triggeredSyncKeys.contains(key));
                    row.put("syncEnabled", syncCapableMode);
                    row.put("key", key);
                    insertCallKeys.computeIfAbsent(key, k -> Collections.synchronizedList(new ArrayList<>()))
                            .add(((Number) row.get("id")).longValue());
                    insertSuccessCount.incrementAndGet();
                    rows.putIfAbsent(key, row);
                    return ((Number) row.get("id")).longValue();
                }
                case "resolvePostPushSync": {
                    if ("syncQueryThrows".equals(answerMode)) {
                        throw new IllegalStateException("fault-injected resolvePostPushSync failure");
                    }
                    String br = invocation.getArgument(1);
                    Object pidObj = invocation.getArgument(2);
                    Long pid = pidObj instanceof Number n ? n.longValue() : null;
                    boolean enabled = syncCapableMode;
                    boolean triggered = false;
                    for (Map<String, Object> row : rows.values()) {
                        if (pid != null && row.get("id").equals(pid)) {
                            triggered = triggered || triggeredSyncKeys.contains(row.get("key"))
                                    || Boolean.TRUE.equals(row.get("syncTriggered"));
                        }
                    }
                    String deliveredKey = deliveredKeyByBranch.get(br);
                    if (pid == null && deliveredKey != null && triggeredSyncKeys.contains(deliveredKey)) {
                        triggered = true;
                    }
                    String failureReason = (!triggered && enabled && deliveredKey == null && answerMode.equals("syncQueryThrows"))
                            ? "注入失败" : null;
                    return new OfflinePublishHistoryPort.PushSyncStatus(enabled, triggered, failureReason);
                }
                default:
                    return Mockito.RETURNS_DEFAULTS.answer(invocation);
            }
        });

        GitCommandService service = new GitCommandService(properties, remotePort, flowDoc, historyPort, new RepoLockManager()) {
            @Override
            protected String runRemoteGit(Path repoPath, OfflineGitRemotePort rp, Long groupId, String... args) {
                String result = super.runRemoteGit(repoPath, rp, groupId, args);
                if (args.length > 0 && "push".equals(args[0])) {
                    afterPush.set(true);
                }
                return result;
            }

            @Override
            protected String runGit(Path repoPath, String... args) {
                if (afterPush.get() && "postPushGitThrows".equals(answerMode)) {
                    throw new IllegalStateException("fault-injected post-push local git failure");
                }
                return super.runGit(repoPath, args);
            }

            @Override
            protected String runGitWithEnvAndInput(Path repoPath, Map<String, String> env, String stdinInput,
                                                   long timeoutSeconds, String... args) {
                if (afterPush.get() && "postPushGitThrows".equals(answerMode)) {
                    throw new IllegalStateException("fault-injected post-push local git failure");
                }
                return super.runGitWithEnvAndInput(repoPath, env, stdinInput, timeoutSeconds, args);
            }
        };
        List<Object> events = new CopyOnWriteArrayList<>();
        service.setApplicationEventPublisher(event -> {
            eventAttempts.incrementAndGet();
            if (event instanceof GitRepoPushedEvent pushed) {
                String key = pushed.groupId() + "|" + pushed.branch() + "|" + pushed.afterSha();
                if (failFirstEvent.getAndSet(false)) {
                    // 事件投递失败（监听器入口即抛异常，未完成投递、未触发同步）
                    throw new IllegalStateException("fault-injected event delivery failure");
                }
                events.add(event);
                eventDeliveries.incrementAndGet();
                if (syncCapableMode) {
                    triggeredSyncKeys.add(key);
                }
                deliveredKeyByBranch.put(pushed.branch(), key);
                if (pushed.publishRecordId() != null) {
                    for (Map<String, Object> row : rows.values()) {
                        if (row.get("id").equals(pushed.publishRecordId())) {
                            row.put("syncTriggered", Boolean.TRUE);
                        }
                    }
                }
            } else {
                events.add(event);
            }
        });
        MockMvc mvc = newMockMvc(service, new OfflineRepoStatusService(properties));
        Env env = new Env(properties, remotePort, flowDoc, historyPort, service, mvc, repo, remote, events, afterPush,
                insertAttempts, eventAttempts, eventDeliveries, insertSuccessCount, triggeredSyncKeys);
        return env;
    }

    private final Map<String, List<Long>> insertCallKeys = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    private static Object newExistingPublishRecordInstance(long id, boolean syncTriggered) throws Exception {
        Class<?> cls = Class.forName("com.wbdata.offline.repo.service.OfflinePublishHistoryPort$ExistingPublishRecord");
        for (var ctor : cls.getConstructors()) {
            if (ctor.getParameterCount() == 2) {
                return ctor.newInstance(id, syncTriggered);
            }
        }
        throw new IllegalStateException("ExistingPublishRecord 构造器未找到");
    }

    private int totalInsertCalls() {
        return insertCallKeys.values().stream().mapToInt(List::size).sum();
    }

    private void commitAlphaChange(Path repo, String tag) throws Exception {
        write(repo, "scripts/alpha/n1.sql", "select '" + tag + "';\n");
        git(repo, "add", "scripts/alpha/n1.sql");
        git(repo, "commit", "-m", "alpha " + tag);
    }

    @Test
    void p1_6_postPushLocalDiffOrPendingDeletionQueryFailureStillReturns200PushedTrue() throws Exception {
        Env e = newEnv("feature/post-diff-fail", "postPushGitThrows");
        commitAlphaChange(e.repo(), "v2");

        HttpResp resp = flowPushHttp(e.mvc(), X_FLOW, null, false);

        require2xx(resp);
        assertThat(resp.data().path("pushed").asBoolean()).isTrue();
        assertThat(resp.data().path("afterSha").asText()).hasSize(40);
        assertThat(resp.data().path("warning").isTextual() && !resp.data().path("warning").asText().isBlank())
                .as("push 后非关键步骤异常必须转成中文 warning: %s", resp.rawBody()).isTrue();
        assertThat(remoteBranchSha(e.remote(), "feature/post-diff-fail")).isEqualTo(resp.data().path("afterSha").asText());
    }

    @Test
    void p1_6_dualInsertAndEventDeliveryFailureStillAttemptsEventReturns200AndSelfHealsOnRetryWithoutDuplicate() throws Exception {
        Env e = newEnv("feature/retry-heal", "dualFailOnce");
        commitAlphaChange(e.repo(), "heal-v1");
        String headBefore = git(e.repo(), "rev-parse", "HEAD");
        String commitCountBefore = git(e.repo(), "rev-list", "--count", "HEAD");

        // 同时注入 insert 失败 + 事件投递失败：insert 失败后仍须独立尝试发事件（尝试=1、实际送达=0）
        HttpResp first = flowPushHttp(e.mvc(), X_FLOW, null, false);
        require2xx(first);
        assertThat(first.data().path("pushed").asBoolean()).isTrue();
        assertThat(first.data().path("warning").asText("")).contains("发布记录");
        assertThat(first.data().path("warning").asText("")).contains("同步");
        assertThat(e.eventAttempts().get()).as("insert 失败不能跳过事件发布尝试，必须独立尝试发布").isEqualTo(1);
        assertThat(e.eventDeliveries().get()).as("事件投递也失败时实际送达为 0（区分尝试与实际送达）").isZero();
        assertThat(totalInsertCalls()).isZero();
        assertThat(remoteBranchSha(e.remote(), "feature/retry-heal")).isEqualTo(first.data().path("afterSha").asText());

        // 第二次只调 push/flow（远端已是最新），应补写记录并补发事件
        HttpResp second = flowPushHttp(e.mvc(), X_FLOW, null, false);
        require2xx(second);
        assertThat(second.data().path("pushed").asBoolean()).isTrue();
        assertThat(second.data().path("afterSha").asText()).isEqualTo(first.data().path("afterSha").asText());
        assertThat(totalInsertCalls()).as("第二次只调 push/flow 应补写恰好 1 条发布记录").isEqualTo(1);
        assertThat(e.eventAttempts().get()).as("第二次应补发事件（累计尝试 2 次）").isEqualTo(2);
        assertThat(e.eventDeliveries().get()).as("第二次补发事件应送达（累计送达 1 次）").isEqualTo(1);
        assertThat(second.data().path("syncTriggered").asBoolean()).isTrue();
        assertThat(git(e.repo(), "rev-parse", "HEAD")).isEqualTo(headBefore);
        assertThat(git(e.repo(), "rev-list", "--count", "HEAD")).isEqualTo(commitCountBefore);

        // 第三次仍只调 push/flow：记录已存在且已触发同步 → 不重复 insert、不重复发事件/触发同步
        HttpResp third = flowPushHttp(e.mvc(), X_FLOW, null, false);
        require2xx(third);
        assertThat(third.data().path("pushed").asBoolean()).isTrue();
        assertThat(totalInsertCalls()).as("已有记录时绝不重复 insert").isEqualTo(1);
        assertThat(e.eventAttempts().get()).as("第三次不得重复发事件").isEqualTo(2);
        assertThat(e.eventDeliveries().get()).isEqualTo(1);
        assertThat(git(e.repo(), "rev-parse", "HEAD")).isEqualTo(headBefore);
    }

    @Test
    void p1_6_insertFailureOnlyStillPublishesEventAndRetryBackfillsRecordWithoutSecondSyncTrigger() throws Exception {
        Env e = newEnv("feature/insert-only-heal", "insertOnlyFailOnce");
        commitAlphaChange(e.repo(), "insert-only-v1");
        String headBefore = git(e.repo(), "rev-parse", "HEAD");

        // 仅 insert 失败：事件仍必须被尝试且本次可成功送达，warning 说明发布记录写入失败
        HttpResp first = flowPushHttp(e.mvc(), X_FLOW, null, false);
        require2xx(first);
        assertThat(first.data().path("pushed").asBoolean()).isTrue();
        assertThat(first.data().path("warning").asText("")).contains("发布记录");
        assertThat(e.eventAttempts().get()).as("仅 insert 失败时事件仍须被尝试发布").isEqualTo(1);
        assertThat(e.eventDeliveries().get()).as("事件发布成功时实际送达为 1").isEqualTo(1);

        // 第二次只调 push/flow：补写记录，但因上次事件已投递并触发同步，不得二次发布事件重复触发同一同步
        HttpResp second = flowPushHttp(e.mvc(), X_FLOW, null, false);
        require2xx(second);
        assertThat(second.data().path("pushed").asBoolean()).isTrue();
        assertThat(second.data().path("afterSha").asText()).isEqualTo(first.data().path("afterSha").asText());
        assertThat(totalInsertCalls()).as("第二次补写恰好 1 条发布记录").isEqualTo(1);
        assertThat(e.eventAttempts().get()).as("上次事件已投递并触发同步时重试不得二次发事件触发相同同步").isEqualTo(1);
        assertThat(e.eventDeliveries().get()).isEqualTo(1);
        assertThat(git(e.repo(), "rev-parse", "HEAD")).isEqualTo(headBefore);

        // 第三次：已有记录/已同步 → 不重复 insert、不重复发事件
        HttpResp third = flowPushHttp(e.mvc(), X_FLOW, null, false);
        require2xx(third);
        assertThat(third.data().path("pushed").asBoolean()).isTrue();
        assertThat(totalInsertCalls()).isEqualTo(1);
        assertThat(e.eventAttempts().get()).isEqualTo(1);
        assertThat(e.eventDeliveries().get()).isEqualTo(1);
    }

    @Test
    void p1_6_repoPushCommitThenPushAndRebuildPushCoverInsertFailureEventAttemptAndRetryDedup() throws Exception {
        // 三种仓库级入口：普通 push、commit/Repo 后 push、push/rebuild 后 push
        String[] endpoints = {"/repo/push", "/repo/commit-push", "/repo/push/rebuild"};
        for (String mode : endpoints) {
            for (String fault : new String[]{"insertOnlyFailOnce", "dualFailOnce"}) {
                String tag = mode.replace('/', '_') + "_" + fault;
                Env e = newEnv("feature/" + tag.replace('_', '-'), fault);
                commitAlphaChange(e.repo(), "v-" + tag);
                if (mode.equals("/repo/commit-push")) {
                    write(e.repo(), "docs/uncommitted.txt", "commit via repo commit endpoint\n");
                    HttpResp c = postJson(e.mvc(), "/api/v1/groups/1/offline/repo/commit",
                            Map.of("message", "chore: repo commit before push"));
                    require2xx(c);
                }
                String url = mode.equals("/repo/commit-push") ? "/api/v1/groups/1/offline/repo/push"
                        : "/api/v1/groups/1/offline" + mode;

                HttpResp first = postJson(e.mvc(), url, Map.of("groupId", 1));
                require2xx(first);
                assertThat(first.data().path("pushed").asBoolean()).as(tag).isTrue();
                assertThat(first.data().path("warning").asText("")).as(tag).contains("发布记录");
                assertThat(e.eventAttempts().get()).as(tag + " insert 失败仍须尝试发事件").isEqualTo(1);
                assertThat(e.eventDeliveries().get()).as(tag + " 区分尝试与送达").isEqualTo("dualFailOnce".equals(fault) ? 0 : 1);
                assertThat(e.insertSuccessCount().get()).isZero();

                HttpResp second = postJson(e.mvc(), url, Map.of("groupId", 1));
                require2xx(second);
                assertThat(second.data().path("pushed").asBoolean()).as(tag).isTrue();
                assertThat(second.data().path("afterSha").asText()).as(tag).isEqualTo(first.data().path("afterSha").asText());
                assertThat(e.insertSuccessCount().get()).as(tag + " 第二次补写恰好 1 条记录").isEqualTo(1);
                int expectedAttemptsAfterSecond = "dualFailOnce".equals(fault) ? 2 : 1;
                assertThat(e.eventAttempts().get()).as(tag + " 第二次按是否已送达决定补发或不重复触发").isEqualTo(expectedAttemptsAfterSecond);
                assertThat(e.eventDeliveries().get()).isEqualTo(1);

                HttpResp third = postJson(e.mvc(), url, Map.of("groupId", 1));
                require2xx(third);
                assertThat(e.insertSuccessCount().get()).as(tag + " 第三次不重复 insert").isEqualTo(1);
                assertThat(e.eventAttempts().get()).as(tag + " 第三次不重复发事件").isEqualTo(expectedAttemptsAfterSecond);
                assertThat(e.eventDeliveries().get()).isEqualTo(1);
            }
        }
    }

    @Test
    void p1_6_eventListenerFailureStillReturns200PushedTrueWithChineseWarning() throws Exception {
        Env e = newEnv("feature/listener-fail", "ok");
        commitAlphaChange(e.repo(), "listener-v1");
        e.service().setApplicationEventPublisher(event -> {
            throw new IllegalStateException("fault-injected listener failure");
        });

        HttpResp resp = flowPushHttp(e.mvc(), X_FLOW, null, false);

        require2xx(resp);
        assertThat(resp.data().path("pushed").asBoolean()).isTrue();
        assertThat(resp.data().path("warning").asText("")).contains("推送").contains("同步");
    }

    @Test
    void p1_6_syncStatusQueryFailureOrUnconfirmedAlwaysHasChineseWarning() throws Exception {
        Env e1 = newEnv("feature/sync-q-fail", "syncQueryThrows");
        commitAlphaChange(e1.repo(), "sync-q1");
        HttpResp r1 = flowPushHttp(e1.mvc(), X_FLOW, null, false);
        require2xx(r1);
        assertThat(r1.data().path("pushed").asBoolean()).isTrue();
        assertThat(r1.data().path("syncTriggered").asBoolean()).isFalse();
        assertThat(r1.data().path("warning").isTextual() && !r1.data().path("warning").asText().isBlank())
                .as("同步状态查询异常时 warning 必须非空，否则前端只凭 warning 非空弹警告卡的逻辑会漏报: %s", r1.rawBody()).isTrue();

        // 同步开启但未确认触发成功 → syncTriggered=false 且 warning 非空；同步未开启且正常 → warning=null
        Env e2 = newEnv("feature/sync-enabled-ok", "syncEnabled");
        commitAlphaChange(e2.repo(), "sync-enabled");
        HttpResp r2 = flowPushHttp(e2.mvc(), X_FLOW, null, false);
        require2xx(r2);
        assertThat(r2.data().path("syncTriggered").asBoolean()).isTrue();
        assertThat(r2.data().path("warning").isNull() || r2.data().path("warning").asText().isBlank()).isTrue();
    }

    @Test
    void p2_repoPushRebuildAndRepoCommitPushShareWarningSafeAndIdempotentFinalization() throws Exception {
        // 1) 仓库推送两次无变化：第二次已存在 (groupId, branch, afterSha) 记录 → 不重复 insert
        Env e = newEnv("feature/repo-idem", "ok");
        commitAlphaChange(e.repo(), "repo-v1");
        HttpResp p1 = postJson(e.mvc(), "/api/v1/groups/1/offline/repo/push", Map.of("groupId", 1));
        require2xx(p1);
        int afterFirst = totalInsertCalls();
        assertThat(afterFirst).isEqualTo(1);
        HttpResp p2 = postJson(e.mvc(), "/api/v1/groups/1/offline/repo/push", Map.of("groupId", 1));
        require2xx(p2);
        assertThat(p2.data().path("pushed").asBoolean()).isTrue();
        assertThat(p2.data().path("afterSha").asText()).isEqualTo(p1.data().path("afterSha").asText());
        assertThat(totalInsertCalls()).as("仓库重复推送同一 SHA 不得重复 insert 发布记录").isEqualTo(afterFirst);

        // 2) 仓库普通提交推送遇记录写入失败 + listener 异常 → 仍 HTTP 200 pushed=true + 中文 warning
        Env e2 = newEnv("feature/repo-record-fail", "alwaysFailInsert");
        commitAlphaChange(e2.repo(), "repo-v2");
        HttpResp pf = postJson(e2.mvc(), "/api/v1/groups/1/offline/repo/push", Map.of("groupId", 1));
        require2xx(pf);
        assertThat(pf.data().path("pushed").asBoolean()).isTrue();
        assertThat(pf.data().path("warning").asText("")).contains("发布记录");

        // 3) 重建远程仓库后首次推送：同一 afterSha 已有发布记录时不重复 insert；记录写失败也返回 pushed=true + warning
        Env e3 = newEnv("feature/rebuild-first", "ok");
        commitAlphaChange(e3.repo(), "rebuild-v1");
        HttpResp rb1 = postJson(e3.mvc(), "/api/v1/groups/1/offline/repo/push/rebuild", Map.of("groupId", 1));
        require2xx(rb1);
        assertThat(rb1.data().path("pushed").asBoolean()).isTrue();
        assertThat(rb1.data().path("remoteDeleted").asBoolean()).isFalse();
        int rebuildFirstInserts = totalInsertCalls();
        // 同 SHA 再调 push/flow（已是最新）：共享幂等判断不重复 insert
        HttpResp flowSame = flowPushHttp(e3.mvc(), X_FLOW, null, false);
        require2xx(flowSame);
        assertThat(totalInsertCalls()).isEqualTo(rebuildFirstInserts);
    }

    @Test
    void p1_10_remoteDeletedReturnsHttp200ForRepoAndFlowPushAndNewBranchFirstPushStillWorks() throws Exception {
        Env e = newEnv("feature/remote-gone", "ok");
        Mockito.when(e.remotePort().repositoryExists(1L, "wb-data-1")).thenReturn(false);
        String remoteMainBefore = remoteBranchSha(e.remote(), "main");

        HttpResp repoResp = postJson(e.mvc(), "/api/v1/groups/1/offline/repo/push", Map.of("groupId", 1));

        require2xx(repoResp);
        assertThat(repoResp.data().path("pushed").asBoolean()).isFalse();
        assertThat(repoResp.data().path("success").asBoolean()).isFalse();
        assertThat(repoResp.data().path("remoteDeleted").asBoolean()).isTrue();
        assertThat(repoResp.data().path("message").asText()).isEqualTo("远程仓库已不存在");
        assertThat(repoResp.data().path("warning").isNull()).isTrue();
        assertThat(e.events()).isEmpty();
        Mockito.verify(e.historyPort(), Mockito.never()).recordPush(Mockito.anyLong(),
                Mockito.nullable(Long.class), anyString(), Mockito.nullable(String.class), anyString());
        Mockito.verify(e.historyPort(), Mockito.never()).recordPushWithFlows(Mockito.anyLong(),
                Mockito.nullable(Long.class), anyString(), Mockito.nullable(String.class), anyString(), anyMap());

        HttpResp flowResp = flowPushHttp(e.mvc(), X_FLOW, null, false);
        require2xx(flowResp);
        assertThat(flowResp.data().path("pushed").asBoolean()).isFalse();
        assertThat(flowResp.data().path("success").asBoolean()).isFalse();
        assertThat(flowResp.data().path("remoteDeleted").asBoolean()).isTrue();
        assertThat(flowResp.data().path("message").asText()).isEqualTo("远程仓库已不存在");
        assertThat(flowResp.data().path("warning").isNull()).isTrue();
        assertThat(e.events()).isEmpty();
        assertThat(remoteBranchSha(e.remote(), "main")).isEqualTo(remoteMainBefore);

        // 远端仓库存在、只是新分支首推：正常 pushed=true、remoteDeleted=false
        Mockito.when(e.remotePort().repositoryExists(1L, "wb-data-1")).thenReturn(true);
        git(e.repo(), "switch", "-c", "feature/first-branch-on-existing-remote");
        commitAlphaChange(e.repo(), "first-new-branch");
        HttpResp firstBranch = flowPushHttp(e.mvc(), X_FLOW, null, false);
        require2xx(firstBranch);
        assertThat(firstBranch.data().path("pushed").asBoolean()).isTrue();
        assertThat(firstBranch.data().path("remoteDeleted").asBoolean()).isFalse();
        assertThat(remoteBranchSha(e.remote(), "feature/first-branch-on-existing-remote"))
                .isEqualTo(firstBranch.data().path("afterSha").asText());
    }
}
