package com.wbdata.offline.repo.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.lang.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;

/**
 * 推送成功后的统一收尾协调器（纯组合深模块）：
 * 封装远程跟踪引用更新、CAS 本地分支安全快进对齐、幂等发布记录补写、
 * 有界去重事件发布与限时预算同步状态确认，确保任何非致命收尾异常绝不把已成功的 git push 改写为失败。
 */
@Slf4j
final class GitPostPushCoordinator {

    private static final int MAX_DELIVERED_EVENT_KEYS = 1024;
    private static final String CONCURRENT_HEAD_DRIFT_WARNING =
            "远端已推送成功，但本地分支 HEAD 在推送期间发生并发变化（CAS 保护未覆盖），本地分支与工作区保持原状";

    @FunctionalInterface
    interface AncestorChecker {
        boolean isAncestor(Path repoPath, String ancestor, String descendant);
    }

    private final OfflinePublishHistoryPort publishHistoryPort;
    private final Supplier<ApplicationEventPublisher> eventPublisherSupplier;
    private final Consumer<Long> reconcileIndexAction;
    private final BiConsumer<Path, String> beforeLocalBranchAlignHook;
    private final BiFunction<Path, String[], String> runGitAction;
    private final BiFunction<Path, String, String> tryRevParseAction;
    private final AncestorChecker ancestorChecker;
    private final LongUnaryOperator remainingBudgetMillisFn;
    private final Set<String> deliveredEventKeys = Collections.synchronizedSet(
            Collections.newSetFromMap(new LinkedHashMap<>(128, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_DELIVERED_EVENT_KEYS;
                }
            }));

    record PostPushOutcome(boolean syncTriggered, @Nullable String warning) {
    }

    private record EventStepResult(boolean published, boolean timedOut) {
    }

    private static final class PushStepTimeoutException extends RuntimeException {
        PushStepTimeoutException(String label) {
            super(label);
        }
    }

    GitPostPushCoordinator(OfflinePublishHistoryPort publishHistoryPort,
                           Supplier<ApplicationEventPublisher> eventPublisherSupplier,
                           Consumer<Long> reconcileIndexAction,
                           BiConsumer<Path, String> beforeLocalBranchAlignHook,
                           BiFunction<Path, String[], String> runGitAction,
                           BiFunction<Path, String, String> tryRevParseAction,
                           AncestorChecker ancestorChecker,
                           LongUnaryOperator remainingBudgetMillisFn) {
        this.publishHistoryPort = publishHistoryPort;
        this.eventPublisherSupplier = eventPublisherSupplier;
        this.reconcileIndexAction = reconcileIndexAction;
        this.beforeLocalBranchAlignHook = beforeLocalBranchAlignHook;
        this.runGitAction = runGitAction;
        this.tryRevParseAction = tryRevParseAction;
        this.ancestorChecker = ancestorChecker;
        this.remainingBudgetMillisFn = remainingBudgetMillisFn;
    }

    PostPushOutcome finalizeAfterSuccessfulPush(Path repoPath, Long groupId, Long pushedBy, String branch,
                                                @Nullable String beforeSha, String afterSha,
                                                boolean didGitPush,
                                                Map<String, String> precomputedAttributedFlows,
                                                @Nullable String localHeadShaBeforePush,
                                                long deadlineNanos) {
        List<String> warnings = new ArrayList<>();

        // 1) 更新 refs/remotes/origin/<branch> 与分支 upstream 配置（独立 try/catch）
        try {
            runGitAction.apply(repoPath, new String[]{"update-ref", "refs/remotes/origin/" + branch, afterSha});
            runGitAction.apply(repoPath, new String[]{"config", "branch.\"" + branch + "\".remote", "origin"});
            runGitAction.apply(repoPath, new String[]{"config", "branch.\"" + branch + "\".merge", "refs/heads/" + branch});
        } catch (Throwable t) {
            rethrowIfFatal(t);
            log.warn("推送成功后更新远程跟踪引用未完成: branch={}, afterSha={}", branch, afterSha, t);
            warnings.add("代码已推送成功到远端，但本地远程跟踪引用未更新成功，请稍后执行仓库同步");
        }

        // 2) 本地分支对齐（仅任务推送 didGitPush 时尝试安全非强制对齐；绝不覆盖脏工作区/索引/未跟踪/忽略文件）
        if (didGitPush && localHeadShaBeforePush != null) {
            try {
                String alignWarn = alignLocalBranchSafelyAfterPush(
                        repoPath, branch, localHeadShaBeforePush, afterSha);
                if (alignWarn != null && !alignWarn.isBlank()) {
                    warnings.add(alignWarn);
                }
            } catch (Throwable t) {
                rethrowIfFatal(t);
                log.warn("推送成功后本地分支对齐未完成: branch={}, afterSha={}", branch, afterSha, t);
                warnings.add("远端已推送成功，本地分支因工作区存在未提交或未跟踪内容未自动重写对齐，请在需要时使用仓库推送或手动同步");
            }
            reconcileIndexQuietly(groupId, warnings);
        } else {
            // 仓库推送 rebase 后工作区已由 git 自身安全更新，做索引数据库尽力同步
            reconcileIndexQuietly(groupId, warnings);
        }

        // 3) 发布记录与事件：幂等查询 (groupId, branch, afterSha)
        boolean lookupFailed = false;
        OfflinePublishHistoryPort.ExistingPublishRecord existing = null;
        try {
            existing = callWithBudget(deadlineNanos, "findPublishRecord",
                    () -> publishHistoryPort.findPublishRecord(groupId, branch, afterSha));
        } catch (Throwable t) {
            rethrowIfFatal(t);
            lookupFailed = true;
            log.warn("推送成功后查询发布记录失败: groupId={}, branch={}, afterSha={}", groupId, branch, afterSha, t);
            warnings.add("代码已推送成功到远端，但发布记录状态查询失败，为避免重复写入未重复记录，请稍后在同步设置中查看或手动触发同步");
        }

        String eventKey = deliveredEventKey(groupId, branch, afterSha);
        if (!lookupFailed && existing != null && existing.id() != null) {
            Long recordId = existing.id();
            OfflinePublishHistoryPort.PushSyncStatus earlyStatus = null;
            boolean earlyQueryFailed = false;
            try {
                earlyStatus = callWithBudget(deadlineNanos, "resolvePostPushSync(pre)",
                        () -> publishHistoryPort.resolvePostPushSync(groupId, branch, recordId, false, null));
            } catch (Throwable t) {
                rethrowIfFatal(t);
                earlyQueryFailed = true;
                log.warn("查询已有发布记录的同步状态失败: recordId={}", recordId, t);
            }

            if (earlyQueryFailed) {
                warnings.add("代码已推送成功，但自动同步触发结果未确认，请在同步设置中查看或手动触发同步");
                return new PostPushOutcome(false, mergeWarnings(warnings.toArray(String[]::new)));
            }
            boolean syncEnabled = earlyStatus != null && earlyStatus.syncEnabled();
            boolean alreadyTriggered = deliveredEventKeys.contains(eventKey)
                    || (earlyStatus != null
                    ? earlyStatus.syncTriggered() || existing.syncTriggered()
                    : existing.syncTriggered());
            if (earlyStatus != null && !syncEnabled) {
                return new PostPushOutcome(false, mergeWarnings(warnings.toArray(String[]::new)));
            }
            if (alreadyTriggered) {
                return new PostPushOutcome(true, mergeWarnings(warnings.toArray(String[]::new)));
            }
            if (!syncEnabled && earlyStatus == null) {
                return new PostPushOutcome(false, mergeWarnings(warnings.toArray(String[]::new)));
            }

            EventStepResult eventResult = publishEventBounded(groupId, branch, beforeSha, afterSha, recordId, deadlineNanos, warnings);
            if (eventResult.published()) {
                deliveredEventKeys.add(eventKey);
            }
            if (eventResult.timedOut()) {
                return new PostPushOutcome(false, mergeWarnings(warnings.toArray(String[]::new)));
            }
            OfflinePublishHistoryPort.PushSyncStatus syncStatus = resolveSyncStatusBounded(
                    groupId, branch, recordId, eventResult.published(), null, deadlineNanos, warnings);
            boolean syncTriggered = syncStatus != null && syncStatus.syncTriggered();
            appendSyncNotTriggeredWarning(syncStatus, warnings);
            return new PostPushOutcome(syncTriggered, mergeWarnings(warnings.toArray(String[]::new)));
        }

        if (lookupFailed) {
            return new PostPushOutcome(false, mergeWarnings(warnings.toArray(String[]::new)));
        }

        // 4) 无既有记录（新 SHA 或上次写记录失败）：写发布记录与发事件相互独立，互不阻塞
        Long publishRecordId = null;
        try {
            publishRecordId = callWithBudget(deadlineNanos, "recordPushWithFlows",
                    () -> publishHistoryPort.recordPushWithFlows(
                            groupId, pushedBy, branch, beforeSha, afterSha, precomputedAttributedFlows));
        } catch (Throwable t) {
            rethrowIfFatal(t);
            String detail = safeDetail(t);
            log.warn("推送已成功但写入发布记录失败: groupId={}, branch={}, afterSha={}", groupId, branch, afterSha, t);
            warnings.add("推送已成功到远端，但发布记录写入失败"
                    + (detail.isEmpty() ? "" : "（" + detail + "）")
                    + "，请稍后在同步设置中查看同步状态或手动触发同步");
        }

        if (deliveredEventKeys.contains(eventKey)) {
            OfflinePublishHistoryPort.PushSyncStatus syncStatus = resolveSyncStatusBounded(
                    groupId, branch, publishRecordId, true, null, deadlineNanos, warnings);
            boolean syncTriggered = syncStatus != null && syncStatus.syncTriggered();
            appendSyncNotTriggeredWarning(syncStatus, warnings);
            return new PostPushOutcome(syncTriggered, mergeWarnings(warnings.toArray(String[]::new)));
        }

        EventStepResult eventResult = publishEventBounded(groupId, branch, beforeSha, afterSha,
                publishRecordId, deadlineNanos, warnings);
        if (eventResult.published()) {
            deliveredEventKeys.add(eventKey);
        }
        if (!eventResult.timedOut()) {
            OfflinePublishHistoryPort.PushSyncStatus syncStatus = resolveSyncStatusBounded(
                    groupId, branch, publishRecordId, eventResult.published(), null, deadlineNanos, warnings);
            boolean syncTriggered = syncStatus != null && syncStatus.syncTriggered();
            appendSyncNotTriggeredWarning(syncStatus, warnings);
            return new PostPushOutcome(syncTriggered, mergeWarnings(warnings.toArray(String[]::new)));
        }
        return new PostPushOutcome(false, mergeWarnings(warnings.toArray(String[]::new)));
    }

    void reconcileIndexQuietly(Long groupId, @Nullable List<String> warnings) {
        try {
            reconcileIndexAction.accept(groupId);
        } catch (Throwable t) {
            rethrowIfFatal(t);
            log.warn("推送后同步任务索引数据库失败: groupId={}", groupId, t);
            if (warnings != null) {
                warnings.add("代码已推送成功到远端，但本地任务索引刷新未完成，请稍后刷新仓库状态");
            }
        }
    }

    @Nullable
    static String mergeWarnings(String... parts) {
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        if (parts != null) {
            for (String part : parts) {
                if (part != null && !part.isBlank()) {
                    merged.add(part.trim());
                }
            }
        }
        return merged.isEmpty() ? null : String.join("；", merged);
    }

    private <T> T callWithBudget(long deadlineNanos, String label, Supplier<T> action) {
        long remainingMs = deadlineNanos == Long.MAX_VALUE ? Long.MAX_VALUE : remainingBudgetMillisFn.applyAsLong(deadlineNanos);
        if (remainingMs <= 0) {
            throw new PushStepTimeoutException(label);
        }
        FutureTask<T> task = new FutureTask<>(action::get);
        Thread worker = new Thread(task, "wb-push-post-step");
        worker.setDaemon(true);
        worker.start();
        try {
            return task.get(remainingMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            task.cancel(true);
            throw new PushStepTimeoutException(label);
        } catch (InterruptedException ex) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw new RuntimeException("推送收尾步骤被中断: " + label, ex);
        } catch (CancellationException ex) {
            throw new PushStepTimeoutException(label);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(cause);
        }
    }

    private EventStepResult publishEventBounded(Long groupId, String branch, @Nullable String beforeSha, String afterSha,
                                                @Nullable Long publishRecordId, long deadlineNanos, List<String> warnings) {
        try {
            callWithBudget(deadlineNanos, "publishGitRepoPushedEvent",
                    () -> {
                        eventPublisherSupplier.get().publishEvent(
                                new GitRepoPushedEvent(publishRecordId, groupId, branch, beforeSha, afterSha));
                        return Boolean.TRUE;
                    });
            return new EventStepResult(true, false);
        } catch (PushStepTimeoutException timeout) {
            log.warn("推送已成功但事件发布未在剩余预算内完成: groupId={}, branch={}, afterSha={}", groupId, branch, afterSha);
            warnings.add("代码已推送成功到远端，但同步触发结果未在时限内确认，请到同步设置查看（也可手动触发同步）");
            return new EventStepResult(false, true);
        } catch (Throwable t) {
            rethrowIfFatal(t);
            String detail = safeDetail(t);
            log.warn("推送已成功但发布 GitRepoPushedEvent 异常: groupId={}, branch={}, afterSha={}",
                    groupId, branch, afterSha, t);
            warnings.add("推送已成功到远端，但自动同步事件处理异常"
                    + (detail.isEmpty() ? "" : "（" + detail + "）") + "，请在同步设置中查看或手动触发同步");
            return new EventStepResult(false, false);
        }
    }

    @Nullable
    private OfflinePublishHistoryPort.PushSyncStatus resolveSyncStatusBounded(
            Long groupId, String branch, @Nullable Long publishRecordId, boolean eventPublished,
            @Nullable String listenerError, long deadlineNanos, List<String> warnings) {
        try {
            return callWithBudget(deadlineNanos, "resolvePostPushSync",
                    () -> publishHistoryPort.resolvePostPushSync(
                            groupId, branch, publishRecordId, eventPublished, listenerError));
        } catch (PushStepTimeoutException timeout) {
            log.warn("查询推送后同步状态超预算未完成: groupId={}, branch={}", groupId, branch);
            warnings.add("代码已推送成功到远端，但自动同步触发结果未在时限内确认，请到同步设置查看（也可手动触发同步）");
            return null;
        } catch (Throwable t) {
            rethrowIfFatal(t);
            log.warn("查询推送后自动同步状态失败: groupId={}, branch={}", groupId, branch, t);
            warnings.add("代码已推送成功，但自动同步触发结果未确认，请在同步设置中查看或手动触发同步");
            return null;
        }
    }

    private void appendSyncNotTriggeredWarning(@Nullable OfflinePublishHistoryPort.PushSyncStatus syncStatus,
                                               List<String> warnings) {
        if (syncStatus == null) {
            return;
        }
        if (syncStatus.syncEnabled() && !syncStatus.syncTriggered()) {
            String reason = syncStatus.failureReason() == null || syncStatus.failureReason().isBlank()
                    ? "" : "：" + syncStatus.failureReason();
            warnings.add("推送已成功到远端，但自动同步未完成触发" + reason + "，可在同步设置中查看或手动触发同步");
        }
    }

    private enum HeadCheckState { UNCHANGED, ALREADY_ALIGNED, DRIFTED }

    private HeadCheckState checkLocalHeadState(Path repoPath, String localHeadSha, String pushedSha) {
        String currentHead = tryRevParseAction.apply(repoPath, "HEAD");
        if (localHeadSha.equals(currentHead)) {
            return HeadCheckState.UNCHANGED;
        }
        return pushedSha.equals(currentHead) ? HeadCheckState.ALREADY_ALIGNED : HeadCheckState.DRIFTED;
    }

    @Nullable
    String alignLocalBranchSafelyAfterPush(Path repoPath, String branch,
                                           String localHeadSha, String pushedSha) {
        try {
            HeadCheckState beforeHookState = checkLocalHeadState(repoPath, localHeadSha, pushedSha);
            if (beforeHookState == HeadCheckState.ALREADY_ALIGNED || localHeadSha.equals(pushedSha)) {
                return null;
            }
            if (beforeHookState == HeadCheckState.DRIFTED) {
                return CONCURRENT_HEAD_DRIFT_WARNING;
            }

            beforeLocalBranchAlignHook.accept(repoPath, branch);
            HeadCheckState afterHookState = checkLocalHeadState(repoPath, localHeadSha, pushedSha);
            if (afterHookState == HeadCheckState.ALREADY_ALIGNED) {
                return null;
            }
            if (afterHookState == HeadCheckState.DRIFTED) {
                return CONCURRENT_HEAD_DRIFT_WARNING;
            }

            if (!ancestorChecker.isAncestor(repoPath, localHeadSha, pushedSha)) {
                return "远端已推送成功，本地分支与远端存在分叉或包含其他未推送提交，未重写本地分支与工作区，可通过仓库推送或手动同步处理";
            }

            String localTreeSha = tryRevParseAction.apply(repoPath, localHeadSha + "^{tree}");
            String pushedTreeSha = tryRevParseAction.apply(repoPath, pushedSha + "^{tree}");
            if (localTreeSha == null || pushedTreeSha == null || !localTreeSha.equals(pushedTreeSha)) {
                return "远端已推送成功，本地分支与已推送提交的文件树不同，未改写索引或工作区，可通过仓库推送或手动同步对齐";
            }

            // 纯快进且 tree 完全一致：只做 CAS ref 更新，绝不写入 index 或 worktree，也不创建双父合并提交
            runGitAction.apply(repoPath, new String[]{"update-ref", "HEAD", pushedSha, localHeadSha});
            return null;
        } catch (Throwable t) {
            rethrowIfFatal(t);
            log.warn("推送成功后本地分支对齐异常（保持现状不强制重试）: branch={}", branch, t);
            return "远端已推送成功，本地分支因工作区存在未提交或未跟踪内容或本地写入冲突未自动重写对齐，请在需要时使用仓库推送或手动同步";
        }
    }

    private static String deliveredEventKey(Long groupId, String branch, String afterSha) {
        return groupId + "\0" + branch + "\0" + afterSha;
    }

    private static void rethrowIfFatal(Throwable t) {
        if (t instanceof Error err) {
            throw err;
        }
    }

    private static String safeDetail(Throwable ex) {
        String msg = ex.getMessage();
        return msg == null ? "" : GitRepositoryOperations.briefGitDetail(msg);
    }
}
