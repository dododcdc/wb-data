import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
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

interface RefreshStatusQueryOptions {
    branch?: string;
    expected?: { groupId: number; flowPath: string };
}

interface UseOfflinePublishWorkflowParams {
    groupId: number | null;
    activeFlowPath: string | null;
    flowDocument: OfflineFlowDocument | null;
    branchLabel?: string;
    currentBranch?: string | null;
    sessionBranch?: string;
    isGroupAdmin: boolean;
    isDirty: boolean;
    activeRollbackIssues: Record<string, string>;
    validateDocumentForAction: () => boolean;
    flushDraftNow: () => Promise<boolean>;
    commitCurrentFlow: (message: string, mode: CommitMode, options?: CommitCurrentFlowOptions) => Promise<boolean>;
    commitRepository: (message: string, options?: CommitRepoOptions) => Promise<boolean>;
    refreshRemoteStatus: () => Promise<void>;
    refreshRepoStatus: (options?: { branch?: string }) => Promise<void>;
    refreshFlowCommitStatus: (options?: RefreshStatusQueryOptions) => Promise<void>;
    refreshDeployment: () => void;
    setRebuildDialogOpen: (open: boolean) => void;
    showFeedback: (payload: FeedbackPayload, durationMs?: number | null) => void;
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
const RETRY_DRIFT_MESSAGE = '当前分支或任务已切换，请回到原分支/任务后重试，或关闭弹窗';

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

function cleanBranchLabel(value: string | null | undefined): string | undefined {
    return value && value !== '未初始化' ? value : undefined;
}

export function useOfflinePublishWorkflow({
    groupId,
    activeFlowPath,
    flowDocument,
    branchLabel,
    currentBranch,
    sessionBranch,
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
    const [flowFrozenIncludeDeletions, setFlowFrozenIncludeDeletions] = useState<boolean | null>(null);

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
    const remainingDeletionsRef = useRef<string[]>([]);
    const standalonePushInFlightRef = useRef(false);

    const opSeqRef = useRef(0);
    const probeSeqRef = useRef(0);
    const mountedRef = useRef(true);

    // Dialog-open frozen context + last attempted frozen context for retries.
    const frozenCommitContextRef = useRef<FrozenContext | null>(null);
    const frozenStandaloneContextRef = useRef<FrozenContext | null>(null);
    const lastCommitContextRef = useRef<FrozenContext | null>(null);
    const lastCommitIntentRef = useRef<{
        mode: CommitMode;
        intent: FlowCommitRetryTarget;
        includePendingDeletions: boolean;
    } | null>(null);
    const lastPushAttemptRef = useRef<FrozenContext | null>(null);
    const lastStandalonePushAttemptRef = useRef<FrozenContext | null>(null);
    const frozenPushExtrasRef = useRef<{ commitSha?: string | null; includePendingDeletions?: boolean } | null>(null);
    const activeAttemptRef = useRef<{ frozen: FrozenContext; opSeq: number } | null>(null);

    const pageBranch = cleanBranchLabel(currentBranch) ?? cleanBranchLabel(branchLabel) ?? '';
    const sessionBranchClean = sessionBranch && sessionBranch !== '未初始化' ? sessionBranch : '';
    const effectiveBranch = groupId
        ? (pageBranch || getActiveOfflineBranchForRequest(groupId) || '')
        : '';
    const currentContextRef = useRef<{ groupId: number | null; branch: string; flowPath: string | null }>({
        groupId,
        branch: effectiveBranch,
        flowPath: activeFlowPath,
    });
    currentContextRef.current = { groupId, branch: effectiveBranch, flowPath: activeFlowPath };

    const lastContextKeyRef = useRef<{ groupId: number | null; branch: string; flowPath: string | null } | null>(null);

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

    // Single attempt currency check: non-empty frozen branch matching both store branch and page context branch.
    const isAttemptCurrent = useCallback((frozen: FrozenContext, opSeq: number): boolean => {
        if (!mountedRef.current || opSeqRef.current !== opSeq) return false;
        if (!frozen.branch) return false;
        if (currentContextRef.current.groupId !== frozen.groupId || currentContextRef.current.flowPath !== frozen.flowPath) return false;
        const storeBranch = getActiveOfflineBranchForRequest(frozen.groupId);
        if (storeBranch && storeBranch !== frozen.branch) return false;
        const ctxBranch = currentContextRef.current.branch;
        if (ctxBranch && ctxBranch !== frozen.branch) return false;
        return true;
    }, []);

    const evaluateContextDrift = useCallback((frozen: FrozenContext | null) => {
        const ctx = currentContextRef.current;
        const storeBranch = ctx.groupId ? getActiveOfflineBranchForRequest(ctx.groupId) : null;
        const pageB = cleanBranchLabel(ctx.branch) || '';
        if (!frozen) {
            return {
                hasDrift: true,
                messageForConfirm: `页面显示分支为 ${pageB || '未知'}，当前分支状态已变化为 ${storeBranch || '未知'}，为避免推错分支请刷新页面或重新选择分支后再操作`,
                messageForRetry: RETRY_DRIFT_MESSAGE,
            };
        }
        const storeDrift = storeBranch !== null && storeBranch !== frozen.branch;
        const pageBranchDrift = Boolean(pageB && frozen.branch && pageB !== frozen.branch);
        const sessionBranchDrift = Boolean(sessionBranchClean && pageB && sessionBranchClean !== pageB);
        const groupOrFlowDrift = ctx.groupId !== frozen.groupId || ctx.flowPath !== frozen.flowPath;
        const hasDrift = storeDrift || pageBranchDrift || sessionBranchDrift || groupOrFlowDrift;
        const currentBranchText = storeBranch || pageB || frozen.branch || '未知';
        return {
            hasDrift,
            messageForConfirm: (storeDrift || pageBranchDrift || sessionBranchDrift)
                ? `页面显示分支为 ${frozen.branch || pageB || '未知'}，当前分支状态已变化为 ${currentBranchText}，为避免推错分支请刷新页面或重新选择分支后再操作`
                : '当前打开的任务已切换，为避免提交或推送到错误任务，请关闭弹窗后重新确认',
            messageForRetry: storeDrift || pageBranchDrift
                ? RETRY_DRIFT_MESSAGE
                : '当前分支或任务已切换，请回到原分支/任务后重试，或关闭弹窗',
        };
    }, [sessionBranchClean]);

    const unlockAllFlowOperations = useCallback(() => {
        activeAttemptRef.current = null;
        flowActionInFlightRef.current = false;
        flowCommitBusyRef.current = false;
        flowPushBusyRef.current = false;
        standalonePushInFlightRef.current = false;
        if (mountedRef.current) {
            setPushingFlow(false);
            setCommitting(false);
        }
    }, []);

    // Invalidate any stale in-flight attempt so dialog can never be locked in committing/pushing.
    const cleanupInvalidatedAttempt = useCallback(() => {
        const active = activeAttemptRef.current;
        if (!active || isAttemptCurrent(active.frozen, active.opSeq)) return;
        unlockAllFlowOperations();
        if (mountedRef.current && (flowCommitPhaseRef.current === 'committing' || flowCommitPhaseRef.current === 'pushing')) {
            setPhase('idle');
            setFlowCommitError(null);
            setFlowCommitPushError(null);
        }
    }, [isAttemptCurrent, setPhase, unlockAllFlowOperations]);

    const isFlowDialogBusyLive = useCallback((): boolean => {
        cleanupInvalidatedAttempt();
        const active = activeAttemptRef.current;
        if (!active) return false;
        return (flowCommitPhaseRef.current === 'committing' || flowCommitPhaseRef.current === 'pushing')
            && isAttemptCurrent(active.frozen, active.opSeq);
    }, [cleanupInvalidatedAttempt, isAttemptCurrent]);

    useLayoutEffect(() => {
        cleanupInvalidatedAttempt();
    });

    // Policy on page group/branch/task switch: close flow dialogs and clear retry/attempt refs.
    const invalidateFlowContext = useCallback(() => {
        opSeqRef.current += 1;
        probeSeqRef.current += 1;
        lastCommitIntentRef.current = null;
        lastCommitContextRef.current = null;
        lastPushAttemptRef.current = null;
        lastStandalonePushAttemptRef.current = null;
        frozenCommitContextRef.current = null;
        frozenStandaloneContextRef.current = null;
        frozenPushExtrasRef.current = null;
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
        setFlowFrozenIncludeDeletions(null);
    }, [
        setCommitDialogOpenInternal,
        setFlowIncludePendingDeletions,
        setFlowPushDialogErrorSafe,
        setPendingList,
        setPhase,
        setProbeState,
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
        const next = { groupId, branch: effectiveBranch, flowPath: activeFlowPath };
        const prev = lastContextKeyRef.current;
        lastContextKeyRef.current = next;
        if (!prev) return;
        const groupOrFlowChanged = prev.groupId !== next.groupId || prev.flowPath !== next.flowPath;
        // Initial empty -> loaded branch establishment is not a user branch switch.
        const realBranchSwitch = Boolean(prev.branch && next.branch && prev.branch !== next.branch);
        if (groupOrFlowChanged || realBranchSwitch) {
            invalidateFlowContext();
        }
    }, [groupId, effectiveBranch, activeFlowPath, invalidateFlowContext]);

    useEffect(() => {
        const onBranchChanged = (event: Event) => {
            const detail = (event as CustomEvent<{ groupId?: number; branch?: string }>).detail;
            const ctx = currentContextRef.current;
            if (!groupId || !detail || detail.groupId !== groupId) return;
            const nextBranch = (typeof detail.branch === 'string' && detail.branch.trim())
                || getActiveOfflineBranchForRequest(groupId)
                || ctx.branch;
            const nextKey = { groupId, branch: nextBranch, flowPath: ctx.flowPath };
            currentContextRef.current = { groupId: ctx.groupId, branch: nextBranch, flowPath: ctx.flowPath };
            const prev = lastContextKeyRef.current;
            if (!prev || prev.groupId !== nextKey.groupId || prev.branch !== nextKey.branch || prev.flowPath !== nextKey.flowPath) {
                lastContextKeyRef.current = nextKey;
                invalidateFlowContext();
            }
        };
        window.addEventListener('wbdata:offline-branch-changed', onBranchChanged);
        return () => window.removeEventListener('wbdata:offline-branch-changed', onBranchChanged);
    }, [groupId, invalidateFlowContext]);

    // Background best-effort status refresh: never awaited by dialog state machine,
    // never touches dialog phase/error/locks or global feedback. Uses frozen branch header.
    const triggerBackgroundStatusRefresh = useCallback((
        frozenBranch?: string,
        expectedFlow?: { groupId: number; flowPath: string },
    ) => {
        try {
            const tasks: Promise<unknown>[] = [];
            try { tasks.push(Promise.resolve(refreshRemoteStatus())); } catch { /* ignore sync throw */ }
            try {
                tasks.push(Promise.resolve(frozenBranch ? refreshRepoStatus({ branch: frozenBranch }) : refreshRepoStatus()));
            } catch { /* ignore sync throw */ }
            try {
                tasks.push(Promise.resolve(frozenBranch
                    ? refreshFlowCommitStatus({ branch: frozenBranch, expected: expectedFlow })
                    : refreshFlowCommitStatus()));
            } catch { /* ignore sync throw */ }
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
        // Only allow manual recheck in idle (not after a commit attempt has frozen intent).
        if (flowCommitPhaseRef.current !== 'idle') return;
        const ctx = currentContextRef.current;
        if (!ctx.groupId || !mountedRef.current) return;
        void runDeletionProbe(ctx.groupId, ctx.branch).catch(() => undefined);
    }, [runDeletionProbe]);

    const runFlowPushRequest = useCallback(async (
        targetGroupId: number,
        targetFlowPath: string,
        targetBranch: string,
        pushExtras?: { commitSha?: string | null; includePendingDeletions?: boolean } | null,
    ): Promise<FlowPushOutcome> => {
        const pushOptions: {
            branch?: string;
            commitSha?: string;
            includePendingDeletions?: boolean;
        } = {};
        if (targetBranch) pushOptions.branch = targetBranch;
        if (typeof pushExtras?.commitSha === 'string' && pushExtras.commitSha.trim()) {
            pushOptions.commitSha = pushExtras.commitSha;
        }
        if (typeof pushExtras?.includePendingDeletions === 'boolean') {
            pushOptions.includePendingDeletions = pushExtras.includePendingDeletions;
        }
        try {
            const result = await pushOfflineCurrentFlow(
                targetGroupId,
                targetFlowPath,
                Object.keys(pushOptions).length > 0 ? pushOptions : undefined,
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
            if (typeof error === 'object' && error !== null && 'response' in error) {
                const resp = error.response;
                if (typeof resp === 'object' && resp !== null && 'data' in resp) {
                    const payload: unknown = resp.data;
                    if (typeof payload === 'object' && payload !== null) {
                        const nested = 'data' in payload ? payload.data : undefined;
                        const flagged = ('remoteDeleted' in payload && payload.remoteDeleted === true)
                            || (typeof nested === 'object' && nested !== null && 'remoteDeleted' in nested && nested.remoteDeleted === true);
                        if (flagged) return { kind: 'remote-deleted' };
                    }
                }
            }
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
        pushExtras?: { commitSha?: string | null; includePendingDeletions?: boolean } | null;
    }) => {
        const { frozen, opSeq, fromDialog, remainingDeletions, fallbackBranchLabel, pushExtras } = params;
        if (!isAttemptCurrent(frozen, opSeq)) {
            if (mountedRef.current) cleanupInvalidatedAttempt();
            return;
        }
        frozenPushExtrasRef.current = pushExtras ? { ...pushExtras } : null;
        activeAttemptRef.current = { frozen: { ...frozen }, opSeq };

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
            const outcome = await runFlowPushRequest(frozen.groupId, frozen.flowPath, frozen.branch, pushExtras);
            if (!isAttemptCurrent(frozen, opSeq)) {
                if (mountedRef.current && activeAttemptRef.current?.opSeq === opSeq) cleanupInvalidatedAttempt();
                return;
            }

            if (outcome.kind === 'success') {
                unlockAllFlowOperations();
                lastPushAttemptRef.current = null;
                lastStandalonePushAttemptRef.current = null;
                lastCommitIntentRef.current = null;
                lastCommitContextRef.current = null;
                setFlowFrozenIncludeDeletions(null);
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
                triggerBackgroundStatusRefresh(frozen.branch, { groupId: frozen.groupId, flowPath: frozen.flowPath });
                triggerDeploymentRefresh();
                return;
            }

            if (outcome.kind === 'remote-deleted') {
                // remoteDeleted means the remote Git repo itself no longer exists: rebuild flow, never push-error retry loop.
                unlockAllFlowOperations();
                lastPushAttemptRef.current = null;
                lastStandalonePushAttemptRef.current = null;
                frozenPushExtrasRef.current = null;
                setFlowCommitPushError(null);
                setFlowCommitError(null);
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
                    if (fromDialog === 'flowCommit') {
                        setPhase('remote-deleted');
                    } else {
                        setFlowPushDialogOpenState(false);
                        try {
                            showFeedback({
                                tone: 'warning',
                                title: '远程仓库已不存在，请先在仓库管理中重建远程仓库',
                                detail: '',
                                action: { label: '知道了', onClick: () => {} },
                            }, null);
                        } catch { /* ignore */ }
                    }
                }
                triggerBackgroundStatusRefresh(frozen.branch, { groupId: frozen.groupId, flowPath: frozen.flowPath });
                return;
            }

            // Push failed: unlock and land inline error immediately; background refresh is non-blocking.
            unlockAllFlowOperations();
            if (fromDialog === 'flowCommit') {
                setFlowCommitPushError(outcome.message || PUSH_FAILURE_FALLBACK);
                setPhase('push-error');
            } else {
                setFlowPushDialogErrorSafe(outcome.message || PUSH_FAILURE_FALLBACK);
            }
            triggerBackgroundStatusRefresh(frozen.branch, { groupId: frozen.groupId, flowPath: frozen.flowPath });
        } catch (unexpected) {
            if (!isAttemptCurrent(frozen, opSeq)) {
                if (mountedRef.current && activeAttemptRef.current?.opSeq === opSeq) cleanupInvalidatedAttempt();
                return;
            }
            const msg = safeFormatError(unexpected, PUSH_FAILURE_FALLBACK, true);
            unlockAllFlowOperations();
            if (fromDialog === 'flowCommit') {
                setFlowCommitPushError(msg);
                setPhase('push-error');
            } else {
                setFlowPushDialogErrorSafe(msg);
            }
            triggerBackgroundStatusRefresh(frozen.branch, { groupId: frozen.groupId, flowPath: frozen.flowPath });
        }
    }, [
        cleanupInvalidatedAttempt,
        emitPushSuccessFeedback,
        isAttemptCurrent,
        isGroupAdmin,
        runFlowPushRequest,
        showFeedback,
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
        if (flowActionInFlightRef.current) return;
        if (flowDeletionProbeStateRef.current === 'loading') return;

        const frozenIntent = input.isRetry ? lastCommitIntentRef.current : null;
        if (input.isRetry) {
            // Never invent a default retry intent; only retry a recorded failed commit intent.
            if (flowCommitPhaseRef.current !== 'commit-error' || !frozenIntent || !lastCommitContextRef.current) return;
        }

        const frozenCtx: FrozenContext | null = input.isRetry
            ? lastCommitContextRef.current
            : (frozenCommitContextRef.current ?? (groupId && activeFlowPath
                ? { groupId, branch: pageBranch || effectiveBranch, flowPath: activeFlowPath }
                : null));

        if (!frozenCtx || !frozenCtx.branch || !pageBranch) {
            opSeqRef.current += 1;
            unlockAllFlowOperations();
            lastCommitIntentRef.current = null;
            lastCommitContextRef.current = null;
            frozenPushExtrasRef.current = null;
            setFlowCommitError('分支信息尚未加载完成，请稍后再试');
            setPhase('blocked');
            return;
        }

        const drift = evaluateContextDrift(frozenCtx);
        if (drift.hasDrift) {
            opSeqRef.current += 1;
            probeSeqRef.current += 1;
            unlockAllFlowOperations();
            lastCommitIntentRef.current = null;
            lastCommitContextRef.current = null;
            lastPushAttemptRef.current = null;
            frozenPushExtrasRef.current = null;
            setFlowCommitError(input.isRetry ? drift.messageForRetry : drift.messageForConfirm);
            setPhase('blocked');
            return;
        }

        const targetMode = input.isRetry && frozenIntent ? frozenIntent.mode : input.mode;
        const targetIntent = input.isRetry && frozenIntent ? frozenIntent.intent : input.intent;
        const includePendingDeletions = input.isRetry && frozenIntent
            ? frozenIntent.includePendingDeletions
            : (flowDeletionProbeStateRef.current === 'ready' && flowPendingDeletionsRef.current.length > 0
                ? flowIncludePendingDeletionsRef.current
                : false);

        const targetGroupId = frozenCtx.groupId;
        const targetFlowPath = frozenCtx.flowPath;
        const frozenBranch = frozenCtx.branch;
        const frozenMessage = input.message;
        const opSeq = ++opSeqRef.current;

        lastCommitContextRef.current = { ...frozenCtx };
        lastCommitIntentRef.current = { mode: targetMode, intent: targetIntent, includePendingDeletions };
        lastPushAttemptRef.current = null;
        activeAttemptRef.current = { frozen: { ...frozenCtx }, opSeq };
        flowActionInFlightRef.current = true;
        flowCommitBusyRef.current = true;
        probeSeqRef.current += 1;

        setFlowCommitRetryTarget(targetIntent);
        setFlowFrozenIncludeDeletions(includePendingDeletions);
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        setPhase('committing');
        if (mountedRef.current) setCommitting(true);

        let committed = false;
        let commitResult: CommitResult | undefined;
        let commitFailure: unknown;
        try {
            committed = await commitCurrentFlow(frozenMessage, targetMode, {
                includePendingDeletions,
                branch: frozenBranch,
                suppressFeedback: true,
                shouldContinue: () => isAttemptCurrent(frozenCtx, opSeq),
                onSuccessResult: (result) => { commitResult = result; },
                onError: (error) => { commitFailure = error; },
            });
        } catch (error) {
            committed = false;
            commitFailure = error;
        }

        if (!mountedRef.current) return;
        if (!isAttemptCurrent(frozenCtx, opSeq)) {
            if (activeAttemptRef.current?.opSeq === opSeq) cleanupInvalidatedAttempt();
            return;
        }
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
                lastCommitIntentRef.current = null;
                lastCommitContextRef.current = null;
                setFlowFrozenIncludeDeletions(null);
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
                triggerBackgroundStatusRefresh(frozenBranch, { groupId: targetGroupId, flowPath: targetFlowPath });
                return;
            }

            await executeFlowPushStage({
                frozen: { groupId: targetGroupId, branch: frozenBranch, flowPath: targetFlowPath },
                opSeq,
                fromDialog: 'flowCommit',
                remainingDeletions: remaining,
                fallbackBranchLabel: branchLabel,
                pushExtras: { commitSha: commitResult?.commitSha ?? null, includePendingDeletions },
            });
        } catch (unexpected) {
            if (!isAttemptCurrent(frozenCtx, opSeq)) {
                if (activeAttemptRef.current?.opSeq === opSeq) cleanupInvalidatedAttempt();
                return;
            }
            unlockAllFlowOperations();
            const msg = safeFormatError(unexpected, COMMIT_FAILURE_FALLBACK, false);
            setFlowCommitError(msg || COMMIT_FAILURE_FALLBACK);
            setPhase('commit-error');
        }
    }, [
        activeFlowPath,
        branchLabel,
        cleanupInvalidatedAttempt,
        commitCurrentFlow,
        effectiveBranch,
        evaluateContextDrift,
        executeFlowPushStage,
        groupId,
        isAttemptCurrent,
        pageBranch,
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
        if (flowCommitPhaseRef.current !== 'commit-error' || !lastCommitIntentRef.current || flowActionInFlightRef.current) return;
        const intent = lastCommitIntentRef.current;
        await startFlowCommit({
            isRetry: true,
            mode: intent.mode,
            intent: intent.intent,
            message: commitMessage,
        });
    }, [commitMessage, startFlowCommit]);

    const handleRetryFlowPush = useCallback(async () => {
        if (flowCommitPhaseRef.current !== 'push-error' || flowActionInFlightRef.current || !lastPushAttemptRef.current) return;
        const attempt = lastPushAttemptRef.current;
        const drift = evaluateContextDrift(attempt);
        if (drift.hasDrift || !attempt.branch) {
            unlockAllFlowOperations();
            setFlowCommitError(drift.hasDrift ? drift.messageForRetry : '分支信息尚未加载完成，请稍后再试');
            setPhase('blocked');
            return;
        }

        const opSeq = ++opSeqRef.current;
        const frozenExtras = frozenPushExtrasRef.current ? { ...frozenPushExtrasRef.current } : null;
        flowActionInFlightRef.current = true;
        flowCommitBusyRef.current = true;
        await executeFlowPushStage({
            frozen: { groupId: attempt.groupId, branch: attempt.branch, flowPath: attempt.flowPath },
            opSeq,
            fromDialog: 'flowCommit',
            remainingDeletions: remainingDeletionsRef.current,
            fallbackBranchLabel: branchLabel,
            pushExtras: frozenExtras,
        });
    }, [branchLabel, evaluateContextDrift, executeFlowPushStage, setPhase, unlockAllFlowOperations]);

    const handleConfirmPushCurrentFlow = useCallback(async () => {
        if (!groupId || !activeFlowPath || standalonePushInFlightRef.current || flowActionInFlightRef.current) return;
        const isRetry = flowPushDialogErrorRef.current !== null;
        const frozen: FrozenContext = frozenStandaloneContextRef.current
            ?? { groupId, branch: pageBranch || effectiveBranch, flowPath: activeFlowPath };
        if (!frozen.branch || !pageBranch) {
            setFlowPushDialogErrorSafe('分支信息尚未加载完成，请稍后再试');
            return;
        }
        const drift = evaluateContextDrift(frozen);
        if (drift.hasDrift) {
            opSeqRef.current += 1;
            unlockAllFlowOperations();
            setFlowPushDialogErrorSafe(isRetry ? drift.messageForRetry : drift.messageForConfirm);
            return;
        }

        const opSeq = ++opSeqRef.current;
        standalonePushInFlightRef.current = true;
        flowCommitBusyRef.current = true;
        flowPushBusyRef.current = true;
        setPushingFlow(true);
        setFlowPushDialogErrorSafe(null);

        await executeFlowPushStage({
            frozen: { groupId: frozen.groupId, branch: frozen.branch, flowPath: frozen.flowPath },
            opSeq,
            fromDialog: 'standalone',
            remainingDeletions: [],
            fallbackBranchLabel: branchLabel,
        });
    }, [
        activeFlowPath,
        branchLabel,
        effectiveBranch,
        evaluateContextDrift,
        executeFlowPushStage,
        groupId,
        pageBranch,
        setFlowPushDialogErrorSafe,
        unlockAllFlowOperations,
    ]);

    const handleRepoCommit = useCallback(async (mode: CommitMode) => {
        if (!groupId) return;
        setCommitting(true);
        try {
            const committed = await commitRepository(commitMessage, {
                saveCurrentFlowBeforeCommit: mode === 'save-and-commit' && activeFlowPath && isDirty
                    ? () => flushDraftNow()
                    : undefined,
                afterCommit: () => refreshFlowCommitStatus(),
            });
            if (committed) {
                setRepoCommitDialogOpen(false);
                setCommitMessage('');
            }
        } finally {
            setCommitting(false);
        }
    }, [groupId, activeFlowPath, commitMessage, isDirty, flushDraftNow, commitRepository, refreshFlowCommitStatus]);

    // Single open-commit initialization shared by all entry points.
    const openFlowCommitSession = useCallback(() => {
        if (!groupId || !activeFlowPath) return;
        const openBranch = pageBranch || effectiveBranch;
        frozenCommitContextRef.current = { groupId, branch: openBranch, flowPath: activeFlowPath };
        lastCommitIntentRef.current = null;
        lastCommitContextRef.current = null;
        lastPushAttemptRef.current = null;
        frozenPushExtrasRef.current = null;
        remainingDeletionsRef.current = [];
        flowActionInFlightRef.current = false;
        flowCommitBusyRef.current = false;
        setPhase('idle');
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        setFlowCommitRetryTarget('commit-and-push');
        setFlowFrozenIncludeDeletions(null);
        setCommitMessage('');
        setFlowIncludePendingDeletions(true);
        setPendingList([]);
        setProbeState('loading');
        setCommitDialogOpenInternal(true);
        void runDeletionProbe(groupId, openBranch).catch(() => undefined);
    }, [
        activeFlowPath,
        effectiveBranch,
        groupId,
        pageBranch,
        runDeletionProbe,
        setCommitDialogOpenInternal,
        setFlowIncludePendingDeletions,
        setPendingList,
        setPhase,
        setProbeState,
    ]);

    const resetFlowCommitDialogState = useCallback(() => {
        probeSeqRef.current += 1;
        unlockAllFlowOperations();
        lastCommitIntentRef.current = null;
        lastCommitContextRef.current = null;
        lastPushAttemptRef.current = null;
        frozenCommitContextRef.current = null;
        frozenPushExtrasRef.current = null;
        remainingDeletionsRef.current = [];
        setPhase('idle');
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        setFlowCommitRetryTarget('commit-and-push');
        setFlowFrozenIncludeDeletions(null);
        setCommitDialogOpenInternal(false);
    }, [setCommitDialogOpenInternal, setPhase, unlockAllFlowOperations]);

    const handleFlowCommitDialogOpenChange = useCallback((open: boolean) => {
        if (!open) {
            if (isFlowDialogBusyLive()) return;
            resetFlowCommitDialogState();
            setCommitMessage('');
            setPendingList([]);
            setProbeState('unknown');
            setFlowIncludePendingDeletions(true);
            return;
        }
        if (flowCommitDialogOpenRef.current) return;
        openFlowCommitSession();
    }, [
        isFlowDialogBusyLive,
        openFlowCommitSession,
        resetFlowCommitDialogState,
        setFlowIncludePendingDeletions,
        setPendingList,
        setProbeState,
    ]);

    const handleFlowPushDialogOpenChange = useCallback((open: boolean) => {
        if (!open && flowPushBusyRef.current) return;
        setFlowPushDialogOpenState(open);
        setFlowPushDialogErrorSafe(null);
        lastStandalonePushAttemptRef.current = null;
        if (!open || !groupId || !activeFlowPath) {
            frozenStandaloneContextRef.current = null;
            return;
        }
        frozenStandaloneContextRef.current = {
            groupId,
            branch: pageBranch || effectiveBranch,
            flowPath: activeFlowPath,
        };
    }, [activeFlowPath, effectiveBranch, groupId, pageBranch, setFlowPushDialogErrorSafe]);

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
        openFlowCommitSession();
    }, [
        activeFlowPath,
        activeRollbackIssues,
        flowDocument,
        groupId,
        openFlowCommitSession,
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
        return mismatch ? RETRY_DRIFT_MESSAGE : null;
    })();

    const activeAttemptNow = activeAttemptRef.current;
    const flowInFlightBusy = Boolean(
        activeAttemptNow
        && (flowCommitPhase === 'committing' || flowCommitPhase === 'pushing')
        && isAttemptCurrent(activeAttemptNow.frozen, activeAttemptNow.opSeq),
    );
    return {
        flowInFlightBusy,
        isFlowDialogBusyLive,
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
        flowFrozenIncludeDeletions,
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
