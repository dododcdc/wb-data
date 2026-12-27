import { useCallback, useEffect, useRef, useState } from 'react';
import {
    getOfflineRepoStatus,
    pushOfflineCurrentFlow,
    type CommitResult,
    type OfflineFlowDocument,
} from '../../../api/offline';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import { getPushErrorMessage, getSafeDisplayText, getUserFacingErrorMessage } from '../../../utils/error';
import { getActiveOfflineBranchForRequest } from '../../../utils/offlineBranchStore';
import type { CommitCurrentFlowOptions } from '../draft/useFlowEditingSession';
import type {
    CommitMode,
    FlowCommitPhase,
    FlowCommitRetryTarget,
    FlowDeletionProbeState,
} from './OfflineCommitDialogs';
import {
    buildPushWarningDetail,
    extractPendingDeletionPaths,
    formatPendingDeletionsNote,
    isPushResultSuccessful,
} from './pushFeedback';

interface CommitRepoOptions {
    saveCurrentFlowBeforeCommit?: () => Promise<boolean>;
    afterCommit?: () => Promise<void>;
}

interface UseOfflinePublishWorkflowParams {
    groupId: number | null;
    activeFlowPath: string | null;
    flowDocument: OfflineFlowDocument | null;
    branchLabel?: string;
    currentBranch?: string | null;
    isGroupAdmin: boolean;
    isDirty: boolean;
    activeRollbackIssues: Record<string, string>;
    validateDocumentForAction: () => boolean;
    flushDraftNow: () => Promise<boolean>;
    commitCurrentFlow: (message: string, mode: CommitMode, options?: CommitCurrentFlowOptions) => Promise<boolean>;
    commitRepository: (message: string, options?: CommitRepoOptions) => Promise<boolean>;
    refreshRemoteStatus: () => Promise<void>;
    refreshRepoStatus: () => Promise<void>;
    refreshFlowCommitStatus: () => Promise<void>;
    refreshDeployment: () => void;
    setRebuildDialogOpen: (open: boolean) => void;
    showFeedback: (payload: FeedbackPayload, durationMs?: number | null) => void;
    showError?: (error: unknown, title: string, fallbackDetail?: string) => void;
}

type FlowPushOutcome =
    | { kind: 'success'; branch: string; warning: string | null; syncTriggered: boolean | undefined }
    | { kind: 'remote-deleted' }
    | { kind: 'failed'; message: string };

interface FrozenContext {
    groupId: number;
    branch: string;
    flowPath: string;
}

const PUSH_FAILURE_FALLBACK = '推送失败，请稍后重试';
const COMMIT_FAILURE_FALLBACK = '提交失败，请稍后重试';
const CONTEXT_MISMATCH_RETRY_TEXT = '当前分支或任务已切换，请回到原分支和任务后重试推送';

function safeFormatError(error: unknown, fallback: string, isPush: boolean): string {
    try {
        const value = isPush
            ? getPushErrorMessage(error, fallback)
            : getUserFacingErrorMessage(error, fallback);
        return typeof value === 'string' && value.trim() ? value : fallback;
    } catch {
        return fallback;
    }
}

export function useOfflinePublishWorkflow({
    groupId,
    activeFlowPath,
    flowDocument,
    branchLabel,
    currentBranch,
    isGroupAdmin,
    isDirty,
    activeRollbackIssues,
    validateDocumentForAction,
    flushDraftNow,
    commitCurrentFlow,
    commitRepository,
    refreshRemoteStatus,
    refreshRepoStatus,
    refreshFlowCommitStatus,
    refreshDeployment,
    setRebuildDialogOpen,
    showFeedback,
}: UseOfflinePublishWorkflowParams) {
    const [flowCommitDialogOpen, setFlowCommitDialogOpenState] = useState(false);
    const [flowPushDialogOpen, setFlowPushDialogOpenState] = useState(false);
    const [flowPushDialogError, setFlowPushDialogError] = useState<string | null>(null);
    const [repoCommitDialogOpen, setRepoCommitDialogOpen] = useState(false);
    const [commitMessage, setCommitMessage] = useState('');
    const [committing, setCommitting] = useState(false);
    const [pushingFlow, setPushingFlow] = useState(false);

    const [flowCommitPhase, setFlowCommitPhase] = useState<FlowCommitPhase>('idle');
    const [flowCommitError, setFlowCommitError] = useState<string | null>(null);
    const [flowCommitPushError, setFlowCommitPushError] = useState<string | null>(null);
    const [flowCommitRetryTarget, setFlowCommitRetryTarget] = useState<FlowCommitRetryTarget>('commit-and-push');
    const [flowPendingDeletions, setFlowPendingDeletions] = useState<string[]>([]);
    const [flowIncludePendingDeletions, setFlowIncludePendingDeletionsState] = useState(true);
    const [flowDeletionProbeState, setFlowDeletionProbeState] = useState<FlowDeletionProbeState>('unknown');

    // Synchronous mirror refs (never rely on stale closure state in async paths).
    const flowCommitPhaseRef = useRef<FlowCommitPhase>('idle');
    const flowDeletionProbeStateRef = useRef<FlowDeletionProbeState>('unknown');
    const flowPendingDeletionsRef = useRef<string[]>([]);
    const flowIncludePendingDeletionsRef = useRef(true);
    const flowCommitDialogOpenRef = useRef(false);
    const flowPushDialogErrorRef = useRef<string | null>(null);

    const flowActionInFlightRef = useRef(false);
    const flowCommitBusyRef = useRef(false);
    const flowPushBusyRef = useRef(false);
    const flowPushRetryableRef = useRef(false);
    const remainingDeletionsRef = useRef<string[]>([]);
    const standalonePushInFlightRef = useRef(false);

    // Monotonic operation epoch + probe epoch + mounted flag.
    const opSeqRef = useRef(0);
    const probeSeqRef = useRef(0);
    const mountedRef = useRef(true);

    // Frozen attempt intents for commit / push retries.
    const lastCommitIntentRef = useRef<{
        mode: CommitMode;
        intent: FlowCommitRetryTarget;
        includePendingDeletions: boolean;
    } | null>(null);
    const lastPushAttemptRef = useRef<{ groupId: number; branch: string; flowPath: string } | null>(null);
    const lastStandalonePushAttemptRef = useRef<{ groupId: number; branch: string; flowPath: string } | null>(null);

    const currentBranchText = currentBranch && currentBranch !== '未初始化' ? currentBranch : undefined;
    const branchLabelText = branchLabel && branchLabel !== '未初始化' ? branchLabel : undefined;
    const effectiveBranch = groupId
        ? (currentBranchText ?? branchLabelText ?? getActiveOfflineBranchForRequest(groupId) ?? '')
        : '';
    const currentContextRef = useRef<{ groupId: number | null; branch: string; flowPath: string | null }>({
        groupId,
        branch: effectiveBranch,
        flowPath: activeFlowPath,
    });
    currentContextRef.current = { groupId, branch: effectiveBranch, flowPath: activeFlowPath };

    const contextKey = `${groupId ?? 0}::${effectiveBranch}::${activeFlowPath ?? ''}`;
    const lastContextKeyRef = useRef<string | null>(null);

    const setPhase = useCallback((phase: FlowCommitPhase) => {
        flowCommitPhaseRef.current = phase;
        setFlowCommitPhase(phase);
    }, []);

    const setProbeState = useCallback((state: FlowDeletionProbeState) => {
        flowDeletionProbeStateRef.current = state;
        setFlowDeletionProbeState(state);
    }, []);

    const setPendingList = useCallback((list: string[]) => {
        flowPendingDeletionsRef.current = list;
        setFlowPendingDeletions(list);
    }, []);

    const setCommitDialogOpenInternal = useCallback((open: boolean) => {
        flowCommitDialogOpenRef.current = open;
        setFlowCommitDialogOpenState(open);
    }, []);

    const setFlowPushDialogErrorSafe = useCallback((message: string | null) => {
        flowPushDialogErrorRef.current = message;
        setFlowPushDialogError(message);
    }, []);

    const setFlowIncludePendingDeletions = useCallback((checked: boolean) => {
        flowIncludePendingDeletionsRef.current = checked;
        setFlowIncludePendingDeletionsState(checked);
    }, []);

    const unlockAllFlowOperations = useCallback(() => {
        flowActionInFlightRef.current = false;
        flowCommitBusyRef.current = false;
        flowPushBusyRef.current = false;
        standalonePushInFlightRef.current = false;
        if (mountedRef.current) {
            setPushingFlow(false);
            setCommitting(false);
        }
    }, []);

    // Policy on group/branch/task switch: close flow dialogs and clear retry/attempt refs.
    const invalidateFlowContext = useCallback(() => {
        opSeqRef.current += 1;
        probeSeqRef.current += 1;
        flowPushRetryableRef.current = false;
        lastCommitIntentRef.current = null;
        lastPushAttemptRef.current = null;
        lastStandalonePushAttemptRef.current = null;
        remainingDeletionsRef.current = [];
        unlockAllFlowOperations();
        if (!mountedRef.current) return;
        setCommitDialogOpenInternal(false);
        setFlowPushDialogOpenState(false);
        setPhase('idle');
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        setFlowPushDialogErrorSafe(null);
        setPendingList([]);
        setProbeState('unknown');
        setFlowIncludePendingDeletions(true);
        flowPushRetryableRef.current = false;
    }, [
        setCommitDialogOpenInternal,
        setFlowPushDialogErrorSafe,
        setPendingList,
        setPhase,
        setProbeState,
        setFlowIncludePendingDeletions,
        unlockAllFlowOperations,
    ]);

    useEffect(() => {
        mountedRef.current = true;
        return () => {
            mountedRef.current = false;
            opSeqRef.current += 1;
            probeSeqRef.current += 1;
        };
    }, []);

    useEffect(() => {
        if (lastContextKeyRef.current === null) {
            lastContextKeyRef.current = contextKey;
            return;
        }
        if (lastContextKeyRef.current !== contextKey) {
            lastContextKeyRef.current = contextKey;
            invalidateFlowContext();
        }
    }, [contextKey, invalidateFlowContext]);

    useEffect(() => {
        const onBranchChanged = (event: Event) => {
            const detail = (event as CustomEvent<{ groupId?: number; branch?: string }>).detail;
            const ctx = currentContextRef.current;
            if (!groupId || !detail || detail.groupId !== groupId) return;
            const nextBranch = (typeof detail.branch === 'string' && detail.branch.trim())
                || getActiveOfflineBranchForRequest(groupId)
                || ctx.branch;
            const nextKey = `${groupId}::${nextBranch}::${ctx.flowPath ?? ''}`;
            currentContextRef.current = { groupId: ctx.groupId, branch: nextBranch, flowPath: ctx.flowPath };
            if (lastContextKeyRef.current !== nextKey) {
                lastContextKeyRef.current = nextKey;
                invalidateFlowContext();
            }
        };
        window.addEventListener('wbdata:offline-branch-changed', onBranchChanged);
        return () => window.removeEventListener('wbdata:offline-branch-changed', onBranchChanged);
    }, [groupId, invalidateFlowContext]);

    // Background best-effort status refresh: never awaited by dialog state machine,
    // never touches dialog phase/error/locks or global feedback.
    const triggerBackgroundStatusRefresh = useCallback(() => {
        try {
            const tasks: Promise<unknown>[] = [];
            try { tasks.push(Promise.resolve(refreshRemoteStatus())); } catch { /* ignore sync throw */ }
            try { tasks.push(Promise.resolve(refreshRepoStatus())); } catch { /* ignore sync throw */ }
            try { tasks.push(Promise.resolve(refreshFlowCommitStatus())); } catch { /* ignore sync throw */ }
            void Promise.allSettled(tasks).catch(() => undefined);
        } catch { /* ignore */ }
    }, [refreshFlowCommitStatus, refreshRemoteStatus, refreshRepoStatus]);

    const triggerDeploymentRefresh = useCallback(() => {
        try { refreshDeployment(); } catch { /* ignore */ }
    }, [refreshDeployment]);

    const runDeletionProbe = useCallback(async (targetGroupId: number, frozenBranch: string) => {
        const seq = ++probeSeqRef.current;
        setProbeState('loading');
        setPendingList([]);
        remainingDeletionsRef.current = [];
        setFlowIncludePendingDeletions(true);
        try {
            const status = frozenBranch
                ? await getOfflineRepoStatus(targetGroupId, { branch: frozenBranch })
                : await getOfflineRepoStatus(targetGroupId);
            if (!mountedRef.current || probeSeqRef.current !== seq) return;
            if (Array.isArray(status?.pendingDeletions)) {
                const list = extractPendingDeletionPaths(status);
                remainingDeletionsRef.current = list;
                setPendingList(list);
                setProbeState('ready');
            } else {
                // Field missing / non-array counts as unknown, never empty-ready.
                remainingDeletionsRef.current = [];
                setPendingList([]);
                setProbeState('unknown');
            }
        } catch {
            if (!mountedRef.current || probeSeqRef.current !== seq) return;
            remainingDeletionsRef.current = [];
            setPendingList([]);
            setProbeState('unknown');
        }
    }, [setFlowIncludePendingDeletions, setPendingList, setProbeState]);

    const retryFlowDeletionProbe = useCallback(() => {
        const ctx = currentContextRef.current;
        if (!ctx.groupId || !mountedRef.current) return;
        void runDeletionProbe(ctx.groupId, ctx.branch).catch(() => undefined);
    }, [runDeletionProbe]);

    const runFlowPushRequest = useCallback(async (
        targetGroupId: number,
        targetFlowPath: string,
        targetBranch: string,
    ): Promise<FlowPushOutcome> => {
        try {
            const result = await pushOfflineCurrentFlow(
                targetGroupId,
                targetFlowPath,
                targetBranch ? { branch: targetBranch } : undefined,
            );
            if (isPushResultSuccessful(result)) {
                return {
                    kind: 'success',
                    branch: typeof result.branch === 'string' ? result.branch.trim() : '',
                    warning: result.warning ?? null,
                    syncTriggered: result.syncTriggered,
                };
            }
            if (result.remoteDeleted) {
                return { kind: 'remote-deleted' };
            }
            const fallbackText = '推送未完成，远端分支可能尚未更新，请重试推送';
            let businessMessage = '';
            try {
                businessMessage = getSafeDisplayText(result.message, '');
            } catch { businessMessage = ''; }
            return {
                kind: 'failed',
                message: businessMessage
                    ? safeFormatError(new Error(businessMessage), fallbackText, false)
                    : fallbackText,
            };
        } catch (error) {
            return { kind: 'failed', message: safeFormatError(error, PUSH_FAILURE_FALLBACK, true) };
        }
    }, []);

    const emitPushSuccessFeedback = useCallback((options: {
        branch: string;
        fallbackBranch?: string;
        warning?: unknown;
        pendingDeletions?: string[];
    }) => {
        const resolvedBranch = options.branch.trim() || options.fallbackBranch?.trim() || '';
        const title = resolvedBranch ? `已推送到远端分支 ${resolvedBranch}` : '已推送到远端分支';
        let warningDetail = '';
        try {
            warningDetail = buildPushWarningDetail({
                warning: options.warning,
                pendingDeletions: options.pendingDeletions,
            });
        } catch { warningDetail = ''; }
        try {
            if (warningDetail) {
                showFeedback({
                    tone: 'warning',
                    title,
                    detail: warningDetail,
                    action: { label: '知道了', onClick: () => {} },
                }, null);
                return;
            }
            showFeedback({ tone: 'success', title, detail: '' });
        } catch { /* dialog already unlocked and closed */ }
    }, [showFeedback]);

    const executeFlowPushStage = useCallback(async (params: {
        frozen: FrozenContext;
        opSeq: number;
        fromDialog: 'flowCommit' | 'standalone';
        remainingDeletions: string[];
        fallbackBranchLabel?: string;
    }) => {
        const { frozen, opSeq, fromDialog, remainingDeletions, fallbackBranchLabel } = params;
        const isOpCurrent = () => mountedRef.current
            && opSeqRef.current === opSeq
            && currentContextRef.current.groupId === frozen.groupId
            && currentContextRef.current.flowPath === frozen.flowPath;

        if (!isOpCurrent()) return;

        flowPushRetryableRef.current = false;
        flowPushBusyRef.current = true;
        if (mountedRef.current) setPushingFlow(true);

        if (fromDialog === 'flowCommit') {
            lastPushAttemptRef.current = { ...frozen };
            setFlowCommitPushError(null);
            setPhase('pushing');
        } else {
            lastStandalonePushAttemptRef.current = { ...frozen };
            setFlowPushDialogErrorSafe(null);
        }

        try {
            const outcome = await runFlowPushRequest(frozen.groupId, frozen.flowPath, frozen.branch);
            if (!isOpCurrent()) return;

            if (outcome.kind === 'success') {
                unlockAllFlowOperations();
                flowPushRetryableRef.current = false;
                lastPushAttemptRef.current = null;
                lastStandalonePushAttemptRef.current = null;
                lastCommitIntentRef.current = null;
                if (fromDialog === 'flowCommit') {
                    setCommitDialogOpenInternal(false);
                    setCommitMessage('');
                } else {
                    setFlowPushDialogOpenState(false);
                }
                setPhase('idle');
                setFlowCommitError(null);
                setFlowCommitPushError(null);
                setFlowPushDialogErrorSafe(null);
                emitPushSuccessFeedback({
                    branch: outcome.branch,
                    fallbackBranch: fallbackBranchLabel ?? frozen.branch,
                    warning: outcome.warning,
                    pendingDeletions: remainingDeletions,
                });
                triggerBackgroundStatusRefresh();
                triggerDeploymentRefresh();
                return;
            }

            if (outcome.kind === 'remote-deleted') {
                unlockAllFlowOperations();
                flowPushRetryableRef.current = false;
                if (isGroupAdmin) {
                    if (fromDialog === 'flowCommit') {
                        setCommitDialogOpenInternal(false);
                        setCommitMessage('');
                    } else {
                        setFlowPushDialogOpenState(false);
                    }
                    setPhase('idle');
                    try { setRebuildDialogOpen(true); } catch { /* ignore */ }
                } else {
                    const msg = '远程仓库已不存在，请联系项目组管理员恢复远程仓库后再推送';
                    if (fromDialog === 'flowCommit') {
                        setFlowCommitPushError(msg);
                        setPhase('push-error');
                    } else {
                        setFlowPushDialogErrorSafe(msg);
                    }
                }
                triggerBackgroundStatusRefresh();
                return;
            }

            // Push failed: unlock and land inline error immediately; background refresh is non-blocking.
            unlockAllFlowOperations();
            if (fromDialog === 'flowCommit') {
                flowPushRetryableRef.current = true;
                setFlowCommitPushError(outcome.message || PUSH_FAILURE_FALLBACK);
                setPhase('push-error');
            } else {
                flowPushRetryableRef.current = false;
                setFlowPushDialogErrorSafe(outcome.message || PUSH_FAILURE_FALLBACK);
            }
            triggerBackgroundStatusRefresh();
        } catch (unexpected) {
            // Any unexpected exception must land in a closable error state, never leave dialog stuck.
            if (!isOpCurrent()) return;
            const msg = safeFormatError(unexpected, PUSH_FAILURE_FALLBACK, true);
            unlockAllFlowOperations();
            if (fromDialog === 'flowCommit') {
                flowPushRetryableRef.current = true;
                setFlowCommitPushError(msg);
                setPhase('push-error');
            } else {
                flowPushRetryableRef.current = false;
                setFlowPushDialogErrorSafe(msg);
            }
            triggerBackgroundStatusRefresh();
        }
    }, [
        emitPushSuccessFeedback,
        isGroupAdmin,
        runFlowPushRequest,
        setCommitDialogOpenInternal,
        setFlowPushDialogErrorSafe,
        setPhase,
        setRebuildDialogOpen,
        triggerBackgroundStatusRefresh,
        triggerDeploymentRefresh,
        unlockAllFlowOperations,
    ]);

    const startFlowCommit = useCallback(async (input: {
        isRetry: boolean;
        mode: CommitMode;
        intent: FlowCommitRetryTarget;
        message: string;
    }) => {
        if (!groupId || !activeFlowPath || flowActionInFlightRef.current) return;
        if (flowDeletionProbeStateRef.current === 'loading') return;

        const frozenIntent = input.isRetry && lastCommitIntentRef.current
            ? lastCommitIntentRef.current
            : null;
        const targetMode = frozenIntent ? frozenIntent.mode : input.mode;
        const targetIntent = frozenIntent ? frozenIntent.intent : input.intent;
        const includePendingDeletions = frozenIntent
            ? frozenIntent.includePendingDeletions
            : (flowDeletionProbeStateRef.current === 'ready' && flowPendingDeletionsRef.current.length > 0
                ? flowIncludePendingDeletionsRef.current
                : false);

        const targetGroupId = groupId;
        const targetFlowPath = activeFlowPath;
        const frozenBranch = currentContextRef.current.branch || effectiveBranch;
        const frozenMessage = input.message;
        const opSeq = ++opSeqRef.current;

        lastCommitIntentRef.current = {
            mode: targetMode,
            intent: targetIntent,
            includePendingDeletions,
        };
        flowPushRetryableRef.current = false;
        lastPushAttemptRef.current = null;
        flowActionInFlightRef.current = true;
        flowCommitBusyRef.current = true;
        // Invalidate any in-flight deletion probe so late probe response never overwrites state.
        probeSeqRef.current += 1;

        setFlowCommitRetryTarget(targetIntent);
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        setPhase('committing');
        if (mountedRef.current) setCommitting(true);

        const isOpCurrent = () => mountedRef.current
            && opSeqRef.current === opSeq
            && currentContextRef.current.groupId === targetGroupId
            && currentContextRef.current.branch === frozenBranch
            && currentContextRef.current.flowPath === targetFlowPath;

        let committed = false;
        let commitResult: CommitResult | undefined;
        let commitFailure: unknown;
        try {
            committed = await commitCurrentFlow(frozenMessage, targetMode, {
                includePendingDeletions,
                branch: frozenBranch || undefined,
                suppressFeedback: true,
                onSuccessResult: (result) => { commitResult = result; },
                onError: (error) => { commitFailure = error; },
            });
        } catch (error) {
            committed = false;
            commitFailure = error;
        }

        if (!mountedRef.current || !isOpCurrent()) return;
        if (mountedRef.current) setCommitting(false);

        try {
            if (!committed) {
                const msg = commitFailure !== undefined
                    ? safeFormatError(commitFailure, COMMIT_FAILURE_FALLBACK, false)
                    : '提交未完成，请检查节点配置或未保存改动后重试';
                unlockAllFlowOperations();
                setFlowCommitError(msg || COMMIT_FAILURE_FALLBACK);
                setPhase('commit-error');
                return;
            }

            let remaining: string[];
            if (Array.isArray(commitResult?.pendingDeletions)) {
                remaining = extractPendingDeletionPaths({ pendingDeletions: commitResult.pendingDeletions });
            } else {
                remaining = includePendingDeletions ? [] : remainingDeletionsRef.current;
            }
            remainingDeletionsRef.current = remaining;
            setPendingList(remaining);

            if (targetIntent === 'commit') {
                unlockAllFlowOperations();
                flowPushRetryableRef.current = false;
                lastCommitIntentRef.current = null;
                setCommitDialogOpenInternal(false);
                setPhase('idle');
                setCommitMessage('');
                setFlowCommitError(null);
                try {
                    const title = getSafeDisplayText(commitResult?.message, '') || '当前任务提交成功';
                    if (remaining.length > 0) {
                        showFeedback({
                            tone: 'warning',
                            title,
                            detail: `${formatPendingDeletionsNote(remaining.length)}，未提交删除仍保留在本地`,
                            action: { label: '知道了', onClick: () => {} },
                        }, null);
                    } else {
                        showFeedback({ tone: 'success', title, detail: '' });
                    }
                } catch { /* already unlocked and closed */ }
                triggerBackgroundStatusRefresh();
                return;
            }

            await executeFlowPushStage({
                frozen: { groupId: targetGroupId, branch: frozenBranch, flowPath: targetFlowPath },
                opSeq,
                fromDialog: 'flowCommit',
                remainingDeletions: remaining,
                fallbackBranchLabel: branchLabel,
            });
        } catch (unexpected) {
            if (!isOpCurrent()) return;
            unlockAllFlowOperations();
            const msg = safeFormatError(unexpected, COMMIT_FAILURE_FALLBACK, false);
            setFlowCommitError(msg || COMMIT_FAILURE_FALLBACK);
            setPhase('commit-error');
        }
    }, [
        activeFlowPath,
        branchLabel,
        commitCurrentFlow,
        effectiveBranch,
        executeFlowPushStage,
        groupId,
        setCommitDialogOpenInternal,
        setPendingList,
        setPhase,
        showFeedback,
        triggerBackgroundStatusRefresh,
        unlockAllFlowOperations,
    ]);

    const handleFlowCommit = useCallback(async (mode: CommitMode) => {
        await startFlowCommit({ isRetry: false, mode, intent: 'commit', message: commitMessage });
    }, [commitMessage, startFlowCommit]);

    const handleFlowCommitAndPush = useCallback(async (mode: CommitMode) => {
        await startFlowCommit({ isRetry: false, mode, intent: 'commit-and-push', message: commitMessage });
    }, [commitMessage, startFlowCommit]);

    const handleRetryFlowCommit = useCallback(async () => {
        if (flowCommitPhaseRef.current !== 'commit-error' || !lastCommitIntentRef.current) return;
        const frozen = lastCommitIntentRef.current;
        await startFlowCommit({
            isRetry: true,
            mode: frozen.mode,
            intent: frozen.intent,
            message: commitMessage,
        });
    }, [commitMessage, startFlowCommit]);

    const handleRetryFlowPush = useCallback(async () => {
        if (flowActionInFlightRef.current || !flowPushRetryableRef.current || !lastPushAttemptRef.current) return;
        const attempt = lastPushAttemptRef.current;
        const ctx = currentContextRef.current;
        const mismatch = ctx.groupId !== attempt.groupId
            || ctx.flowPath !== attempt.flowPath
            || (ctx.branch && attempt.branch && ctx.branch !== attempt.branch);
        if (mismatch) {
            setFlowCommitPushError(CONTEXT_MISMATCH_RETRY_TEXT);
            return;
        }

        const opSeq = ++opSeqRef.current;
        flowActionInFlightRef.current = true;
        flowCommitBusyRef.current = true;
        await executeFlowPushStage({
            frozen: { groupId: attempt.groupId, branch: attempt.branch, flowPath: attempt.flowPath },
            opSeq,
            fromDialog: 'flowCommit',
            remainingDeletions: remainingDeletionsRef.current,
            fallbackBranchLabel: branchLabel,
        });
    }, [branchLabel, executeFlowPushStage]);

    const handleConfirmPushCurrentFlow = useCallback(async () => {
        if (!groupId || !activeFlowPath || standalonePushInFlightRef.current || flowActionInFlightRef.current) return;
        let targetGroupId = groupId;
        let targetFlowPath = activeFlowPath;
        let targetBranch = effectiveBranch;

        const previous = lastStandalonePushAttemptRef.current;
        if (flowPushDialogErrorRef.current !== null && previous) {
            const ctx = currentContextRef.current;
            if (previous.groupId === ctx.groupId && previous.flowPath === ctx.flowPath && previous.branch === ctx.branch) {
                targetGroupId = previous.groupId;
                targetFlowPath = previous.flowPath;
                targetBranch = previous.branch;
            }
        }

        const opSeq = ++opSeqRef.current;
        standalonePushInFlightRef.current = true;
        flowCommitBusyRef.current = true;
        flowPushBusyRef.current = true;
        setPushingFlow(true);
        setFlowPushDialogErrorSafe(null);

        await executeFlowPushStage({
            frozen: { groupId: targetGroupId, branch: targetBranch, flowPath: targetFlowPath },
            opSeq,
            fromDialog: 'standalone',
            remainingDeletions: [],
            fallbackBranchLabel: branchLabel,
        });
    }, [activeFlowPath, branchLabel, effectiveBranch, executeFlowPushStage, groupId, setFlowPushDialogErrorSafe]);

    const handleRepoCommit = useCallback(async (mode: CommitMode) => {
        if (!groupId) return;
        setCommitting(true);
        try {
            const committed = await commitRepository(commitMessage, {
                saveCurrentFlowBeforeCommit: mode === 'save-and-commit' && activeFlowPath && isDirty
                    ? () => flushDraftNow()
                    : undefined,
                afterCommit: refreshFlowCommitStatus,
            });
            if (committed) {
                setRepoCommitDialogOpen(false);
                setCommitMessage('');
            }
        } finally {
            setCommitting(false);
        }
    }, [groupId, activeFlowPath, commitMessage, isDirty, flushDraftNow, commitRepository, refreshFlowCommitStatus]);

    const resetFlowCommitDialogState = useCallback(() => {
        probeSeqRef.current += 1;
        flowPushRetryableRef.current = false;
        lastCommitIntentRef.current = null;
        lastPushAttemptRef.current = null;
        remainingDeletionsRef.current = [];
        setPhase('idle');
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        setFlowCommitRetryTarget('commit-and-push');
        setCommitDialogOpenInternal(false);
    }, [setCommitDialogOpenInternal, setPhase]);

    const handleFlowCommitDialogOpenChange = useCallback((open: boolean) => {
        if (!open) {
            if (flowCommitBusyRef.current || flowActionInFlightRef.current
                || flowCommitPhaseRef.current === 'committing' || flowCommitPhaseRef.current === 'pushing') return;
            resetFlowCommitDialogState();
            setCommitMessage('');
            setPendingList([]);
            setProbeState('unknown');
            setFlowIncludePendingDeletions(true);
            return;
        }
        if (flowCommitDialogOpenRef.current) return;
        if (!groupId) return;
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        setCommitMessage('');
        setFlowIncludePendingDeletions(true);
        setProbeState('loading');
        setCommitDialogOpenInternal(true);
        void runDeletionProbe(groupId, effectiveBranch).catch(() => undefined);
    }, [
        effectiveBranch,
        groupId,
        resetFlowCommitDialogState,
        runDeletionProbe,
        setCommitDialogOpenInternal,
        setFlowIncludePendingDeletions,
        setPendingList,
        setProbeState,
    ]);

    const handleFlowPushDialogOpenChange = useCallback((open: boolean) => {
        if (!open && flowPushBusyRef.current) return;
        setFlowPushDialogOpenState(open);
        setFlowPushDialogErrorSafe(null);
        if (!open) lastStandalonePushAttemptRef.current = null;
    }, [setFlowPushDialogErrorSafe]);

    const handleOpenFlowCommitDialog = useCallback(() => {
        if (!groupId || !activeFlowPath || !flowDocument) return;
        const rollbackEntries = Object.entries(activeRollbackIssues);
        if (rollbackEntries.length > 0) {
            const [taskId, reason] = rollbackEntries[0];
            showFeedback({
                tone: 'error',
                title: '请先修复节点数据源配置',
                detail: `节点「${taskId}」${reason}`,
            });
            return;
        }
        if (!validateDocumentForAction()) return;
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        setCommitMessage('');
        setFlowIncludePendingDeletions(true);
        setPhase('idle');
        setCommitDialogOpenInternal(true);
        void runDeletionProbe(groupId, effectiveBranch).catch(() => undefined);
    }, [
        activeFlowPath,
        activeRollbackIssues,
        effectiveBranch,
        flowDocument,
        groupId,
        runDeletionProbe,
        setCommitDialogOpenInternal,
        setFlowIncludePendingDeletions,
        setPhase,
        showFeedback,
        validateDocumentForAction,
    ]);

    const handleOpenRepoCommitDialog = useCallback(() => {
        if (!groupId) return;
        setRepoCommitDialogOpen(true);
    }, [groupId]);

    const flowRetryBlockedReason = (() => {
        if (flowCommitPhase !== 'push-error' || !flowCommitDialogOpen) return null;
        const attempt = lastPushAttemptRef.current;
        if (!attempt) return null;
        const mismatch = attempt.groupId !== groupId
            || attempt.flowPath !== activeFlowPath
            || (effectiveBranch && attempt.branch !== effectiveBranch);
        return mismatch ? CONTEXT_MISMATCH_RETRY_TEXT : null;
    })();

    return {
        flowCommitDialogOpen,
        setFlowCommitDialogOpen: handleFlowCommitDialogOpenChange,
        flowPushDialogOpen,
        setFlowPushDialogOpen: handleFlowPushDialogOpenChange,
        repoCommitDialogOpen,
        setRepoCommitDialogOpen,
        commitMessage,
        setCommitMessage,
        committing,
        pushingFlow,
        flowCommitPhase,
        flowCommitError,
        flowCommitPushError,
        flowCommitRetryTarget,
        flowPendingDeletions,
        flowIncludePendingDeletions,
        setFlowIncludePendingDeletions,
        flowDeletionProbeState,
        retryFlowDeletionProbe,
        flowRetryBlockedReason,
        handleRetryFlowCommit,
        flowPushDialogError,
        handleConfirmPushCurrentFlow,
        handleFlowCommit,
        handleFlowCommitAndPush,
        handleRetryFlowPush,
        handleFlowCommitDialogOpenChange,
        handleFlowPushDialogOpenChange,
        handleRepoCommit,
        handleOpenFlowCommitDialog,
        handleOpenRepoCommitDialog,
    };
}
