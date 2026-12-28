import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import {
    getOfflineRepoStatus,
    pushOfflineCurrentFlow,
    type CommitResult,
    type OfflineFlowDocument,
} from '../../../api/offline';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import { getPushErrorMessage, getSafeDisplayText, getUserFacingErrorMessage } from '../../../utils/error';
import { captureOfflineBranchGuard, getActiveOfflineBranchForRequest } from '../../../utils/offlineBranchStore';
import type { CommitRepoOptions } from './useOfflineRepositoryWorkflow';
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

interface FlowAttempt extends FrozenContext {
    actionKind: FlowCommitRetryTarget | 'push' | 'standalone';
    includePendingDeletions?: boolean;
    commitSha?: string | null;
    isSameBranch: () => boolean;
    isSameSession?: () => boolean;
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
    flushDraftForCommit?: (branch?: string) => Promise<boolean>;
    flushDraftNow?: (branch?: string) => Promise<boolean>;
    captureSessionGuard?: () => () => boolean;
    commitCurrentFlow: (message: string, mode: CommitMode, options?: CommitCurrentFlowOptions) => Promise<boolean>;
    commitRepository: (message: string, options?: CommitRepoOptions) => Promise<boolean>;
    refreshRemoteStatus: (options?: { branch?: string }) => Promise<void>;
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
    flushDraftForCommit,
    flushDraftNow,
    captureSessionGuard,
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
    const [repoCommitDialogOpen, setRepoCommitDialogOpenState] = useState(false);
    const repoDialogRef = useRef<{ groupId: number; branch: string } | null>(null);
    const repoAttemptRef = useRef<{ groupId: number; branch: string } | null>(null);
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

    const remainingDeletionsRef = useRef<string[]>([]);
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
    // Push-only retry owns its SHA and deletion choice. No separate mutable extras cache.
    const lastPushAttemptRef = useRef<FlowAttempt | null>(null);
    const activeAttemptRef = useRef<FlowAttempt | null>(null);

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

    const isAttemptCurrent = useCallback((attempt: FlowAttempt) => (
        mountedRef.current && activeAttemptRef.current === attempt
    ), []);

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

    const releaseAttempt = useCallback((attempt: FlowAttempt) => {
        if (activeAttemptRef.current !== attempt) return;
        activeAttemptRef.current = null;
        if (mountedRef.current) {
            setPushingFlow(false);
            setCommitting(false);
        }
    }, []);

    const cancelAttempt = useCallback(() => {
        const attempt = activeAttemptRef.current;
        if (attempt) releaseAttempt(attempt);
        lastPushAttemptRef.current = null;
        if (mountedRef.current && (flowCommitPhaseRef.current === 'committing' || flowCommitPhaseRef.current === 'pushing')) {
            setPhase('idle');
            setFlowFrozenIncludeDeletions(null);
            setFlowCommitError(null);
            setFlowCommitPushError(null);
        }
    }, [releaseAttempt, setPhase]);

    // Drift can revoke an identity, but matching mutable values can never restore one.
    const canContinue = useCallback((attempt: FlowAttempt) => {
        if (!isAttemptCurrent(attempt)) return false;
        if (attempt.isSameBranch() && attempt.isSameSession?.() !== false && !evaluateContextDrift(attempt).hasDrift) return true;
        cancelAttempt();
        return false;
    }, [cancelAttempt, evaluateContextDrift, isAttemptCurrent]);

    const isFlowDialogBusyLive = useCallback(() => {
        const active = activeAttemptRef.current;
        return !!active && active.actionKind !== 'standalone' && canContinue(active);
    }, [canContinue]);

    const isPushBusyLive = useCallback(() => {
        const active = activeAttemptRef.current;
        return active?.actionKind === 'standalone' && canContinue(active);
    }, [canContinue]);

    useLayoutEffect(() => {
        const active = activeAttemptRef.current;
        if (active) canContinue(active);
    });

    // Policy on page group/branch/task switch: close flow dialogs and clear retry/attempt refs.
    const invalidateFlowContext = useCallback(() => {
        repoDialogRef.current = null;
        repoAttemptRef.current = null;
        probeSeqRef.current += 1;
        lastCommitIntentRef.current = null;
        lastCommitContextRef.current = null;
        frozenCommitContextRef.current = null;
        frozenStandaloneContextRef.current = null;
        remainingDeletionsRef.current = [];
        cancelAttempt();
        if (!mountedRef.current) return;
        setCommitting(false);
        setRepoCommitDialogOpenState(false);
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
        cancelAttempt,
    ]);

    useLayoutEffect(() => {
        mountedRef.current = true;
        return () => {
            mountedRef.current = false;
            invalidateFlowContext();
        };
    }, [invalidateFlowContext]);

    useLayoutEffect(() => {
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
            try { tasks.push(Promise.resolve(refreshRemoteStatus({ branch: frozenBranch }))); } catch { /* ignore sync throw */ }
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

    const executeFlowPushStage = useCallback(async (frozen: FlowAttempt) => {
        if (!canContinue(frozen)) return;
        const standalone = frozen.actionKind === 'standalone';
        setPushingFlow(true);
        if (standalone) {
            setFlowPushDialogErrorSafe(null);
        } else {
            setFlowCommitPushError(null);
            setPhase('pushing');
        }

        const outcome = await runFlowPushRequest(frozen.groupId, frozen.flowPath, frozen.branch, frozen);
        if (!canContinue(frozen)) return;
        releaseAttempt(frozen);
        lastPushAttemptRef.current = null;
        if (outcome.kind === 'success') {
            lastCommitIntentRef.current = null;
            lastCommitContextRef.current = null;
            setFlowFrozenIncludeDeletions(null);
            if (standalone) setFlowPushDialogOpenState(false);
            else {
                setCommitDialogOpenInternal(false);
                setCommitMessage('');
            }
            setPhase('idle');
            setFlowCommitError(null);
            setFlowCommitPushError(null);
            setFlowPushDialogErrorSafe(null);
            emitPushSuccessFeedback({
                branch: outcome.branch,
                fallbackBranch: frozen.branch,
                warning: outcome.warning,
                pendingDeletions: standalone ? [] : remainingDeletionsRef.current,
            });
            triggerDeploymentRefresh();
        } else if (outcome.kind === 'remote-deleted') {
            setFlowCommitPushError(null);
            setFlowCommitError(null);
            if (isGroupAdmin) {
                if (standalone) setFlowPushDialogOpenState(false);
                else {
                    setCommitDialogOpenInternal(false);
                    setCommitMessage('');
                }
                setPhase('idle');
                setRebuildDialogOpen(true);
            } else if (!standalone) {
                setPhase('remote-deleted');
            } else {
                setFlowPushDialogOpenState(false);
                showFeedback({
                    tone: 'warning',
                    title: '远程仓库已不存在，请先在仓库管理中重建远程仓库',
                    detail: '',
                    action: { label: '知道了', onClick: () => {} },
                }, null);
            }
        } else if (standalone) {
            setFlowPushDialogErrorSafe(outcome.message || PUSH_FAILURE_FALLBACK);
        } else {
            lastPushAttemptRef.current = frozen;
            setFlowCommitPushError(outcome.message || PUSH_FAILURE_FALLBACK);
            setPhase('push-error');
        }
        triggerBackgroundStatusRefresh(frozen.branch, { groupId: frozen.groupId, flowPath: frozen.flowPath });
    }, [canContinue, emitPushSuccessFeedback, isGroupAdmin, releaseAttempt, runFlowPushRequest,
        setCommitDialogOpenInternal, setFlowPushDialogErrorSafe, setPhase, setRebuildDialogOpen, showFeedback,
        triggerBackgroundStatusRefresh, triggerDeploymentRefresh]);

    const startFlowCommit = useCallback(async (input: {
        isRetry: boolean;
        mode: CommitMode;
        intent: FlowCommitRetryTarget;
        message: string;
    }) => {
        if (activeAttemptRef.current || repoAttemptRef.current || !mountedRef.current) return;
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
            cancelAttempt();
            lastCommitIntentRef.current = null;
            lastCommitContextRef.current = null;
            setFlowCommitError('分支信息尚未加载完成，请稍后再试');
            setPhase('blocked');
            return;
        }

        const drift = evaluateContextDrift(frozenCtx);
        if (drift.hasDrift) {
            probeSeqRef.current += 1;
            cancelAttempt();
            lastCommitIntentRef.current = null;
            lastCommitContextRef.current = null;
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
        const attempt: FlowAttempt = {
            ...frozenCtx, actionKind: targetIntent, includePendingDeletions,
            isSameBranch: captureOfflineBranchGuard(targetGroupId), isSameSession: captureSessionGuard?.(),
        };
        lastCommitContextRef.current = frozenCtx;
        lastCommitIntentRef.current = { mode: targetMode, intent: targetIntent, includePendingDeletions };
        lastPushAttemptRef.current = null;
        activeAttemptRef.current = attempt;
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
                shouldContinue: () => canContinue(attempt),
                onSuccessResult: (result) => { commitResult = result; },
                onError: (error) => { commitFailure = error; },
            });
        } catch (error) {
            committed = false;
            commitFailure = error;
        }

        if (!canContinue(attempt)) return;
        setCommitting(false);

        try {
            if (!committed) {
                const msg = commitFailure !== undefined
                    ? safeFormatError(commitFailure, COMMIT_FAILURE_FALLBACK, false)
                    : '提交未完成，请检查节点配置或未保存改动后重试';
                releaseAttempt(attempt);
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
                releaseAttempt(attempt);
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

            const push: FlowAttempt = { ...attempt, actionKind: 'push', commitSha: commitResult?.commitSha };
            activeAttemptRef.current = push;
            await executeFlowPushStage(push);
        } catch (unexpected) {
            if (!canContinue(attempt)) return;
            releaseAttempt(attempt);
            setFlowCommitError(safeFormatError(unexpected, COMMIT_FAILURE_FALLBACK, false));
            setPhase('commit-error');
        }
    }, [
        activeFlowPath,
        canContinue,
        cancelAttempt,
        captureSessionGuard,
        commitCurrentFlow,
        effectiveBranch,
        evaluateContextDrift,
        executeFlowPushStage,
        groupId,
        pageBranch,
        setCommitDialogOpenInternal,
        setPendingList,
        setPhase,
        showFeedback,
        triggerBackgroundStatusRefresh,
        releaseAttempt,
    ]);

    const handleFlowCommit = useCallback(async (mode: CommitMode) => {
        await startFlowCommit({ isRetry: false, mode, intent: 'commit', message: commitMessage });
    }, [commitMessage, startFlowCommit]);

    const handleFlowCommitAndPush = useCallback(async (mode: CommitMode) => {
        await startFlowCommit({ isRetry: false, mode, intent: 'commit-and-push', message: commitMessage });
    }, [commitMessage, startFlowCommit]);

    const handleRetryFlowCommit = useCallback(async () => {
        if (flowCommitPhaseRef.current !== 'commit-error' || !lastCommitIntentRef.current || activeAttemptRef.current) return;
        const intent = lastCommitIntentRef.current;
        await startFlowCommit({
            isRetry: true,
            mode: intent.mode,
            intent: intent.intent,
            message: commitMessage,
        });
    }, [commitMessage, startFlowCommit]);

    const handleRetryFlowPush = useCallback(async () => {
        const previous = lastPushAttemptRef.current;
        if (flowCommitPhaseRef.current !== 'push-error' || activeAttemptRef.current || !previous) return;
        const drift = evaluateContextDrift(previous);
        if (drift.hasDrift || previous.isSameSession?.() === false) {
            cancelAttempt();
            setFlowCommitError(drift.messageForRetry);
            setPhase('blocked');
            return;
        }
        const attempt = { ...previous, isSameBranch: captureOfflineBranchGuard(previous.groupId) };
        activeAttemptRef.current = attempt;
        await executeFlowPushStage(attempt);
    }, [cancelAttempt, evaluateContextDrift, executeFlowPushStage, setPhase]);

    const handleConfirmPushCurrentFlow = useCallback(async () => {
        if (!groupId || !activeFlowPath || activeAttemptRef.current || repoAttemptRef.current || !mountedRef.current) return;
        const isRetry = flowPushDialogErrorRef.current !== null;
        const frozen = frozenStandaloneContextRef.current ?? { groupId, branch: pageBranch, flowPath: activeFlowPath };
        if (!frozen.branch || !pageBranch) {
            setFlowPushDialogErrorSafe('分支信息尚未加载完成，请稍后再试');
            return;
        }
        const drift = evaluateContextDrift(frozen);
        if (drift.hasDrift) {
            setFlowPushDialogErrorSafe(isRetry ? drift.messageForRetry : drift.messageForConfirm);
            return;
        }
        const attempt: FlowAttempt = {
            ...frozen, actionKind: 'standalone', isSameBranch: captureOfflineBranchGuard(groupId),
            isSameSession: captureSessionGuard?.(),
        };
        activeAttemptRef.current = attempt;
        await executeFlowPushStage(attempt);
    }, [activeFlowPath, captureSessionGuard, evaluateContextDrift, executeFlowPushStage, groupId, pageBranch, setFlowPushDialogErrorSafe]);

    const setRepoCommitDialogOpen = useCallback((open: boolean) => {
        if (repoAttemptRef.current) return;
        repoDialogRef.current = open && groupId ? { groupId, branch: currentBranch ?? '' } : null;
        setRepoCommitDialogOpenState(open);
    }, [currentBranch, groupId]);

    const handleRepoCommit = useCallback(async (mode: CommitMode) => {
        if (!groupId || activeAttemptRef.current || repoAttemptRef.current) return;
        const attempt = { ...(repoDialogRef.current ?? { groupId, branch: currentBranch ?? '' }) };
        const { branch } = attempt;
        if (!branch || attempt.groupId !== groupId || branch !== currentBranch || branch !== getActiveOfflineBranchForRequest(groupId)) {
            showFeedback({ tone: 'error', title: '仓库分支不一致，已中止提交', detail: '请刷新页面，确认当前分支后再提交' }, null);
            return;
        }
        if (activeFlowPath && sessionBranch !== branch) {
            showFeedback({ tone: 'error', title: '当前任务修改属于其他分支', detail: '请先切换回原任务分支处理修改后再提交' }, null);
            return;
        }
        const isSameSession = captureSessionGuard?.();
        repoAttemptRef.current = attempt;
        const shouldContinue = () => mountedRef.current && repoAttemptRef.current === attempt && isSameSession?.() !== false;
        setCommitting(true);
        const flushBeforeCommit = flushDraftForCommit ?? flushDraftNow;
        try {
            const committed = await commitRepository(commitMessage, {
                branch, shouldContinue,
                saveCurrentFlowBeforeCommit: mode === 'save-and-commit' && activeFlowPath && isDirty && flushBeforeCommit
                    ? () => flushBeforeCommit(branch)
                    : undefined,
                afterCommit: () => refreshFlowCommitStatus({ branch }),
            });
            if (!shouldContinue() || !committed) return;
            repoDialogRef.current = null;
            setRepoCommitDialogOpenState(false);
            setCommitMessage('');
        } finally {
            if (repoAttemptRef.current === attempt) {
                repoAttemptRef.current = null;
                setCommitting(false);
            }
        }
    }, [groupId, currentBranch, sessionBranch, activeFlowPath, captureSessionGuard, commitMessage,
        isDirty, flushDraftForCommit, flushDraftNow, commitRepository, refreshFlowCommitStatus, showFeedback]);

    // Single open-commit initialization shared by all entry points.
    const openFlowCommitSession = useCallback(() => {
        if (!groupId || !activeFlowPath) return;
        const openBranch = pageBranch || effectiveBranch;
        frozenCommitContextRef.current = { groupId, branch: openBranch, flowPath: activeFlowPath };
        lastCommitIntentRef.current = null;
        lastCommitContextRef.current = null;
        cancelAttempt();
        remainingDeletionsRef.current = [];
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
        cancelAttempt,
        runDeletionProbe,
        setCommitDialogOpenInternal,
        setFlowIncludePendingDeletions,
        setPendingList,
        setPhase,
        setProbeState,
    ]);

    const resetFlowCommitDialogState = useCallback(() => {
        probeSeqRef.current += 1;
        cancelAttempt();
        lastCommitIntentRef.current = null;
        lastCommitContextRef.current = null;
        frozenCommitContextRef.current = null;
        remainingDeletionsRef.current = [];
        setPhase('idle');
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        setFlowCommitRetryTarget('commit-and-push');
        setFlowFrozenIncludeDeletions(null);
        setCommitDialogOpenInternal(false);
    }, [cancelAttempt, setCommitDialogOpenInternal, setPhase]);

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
        if (isPushBusyLive()) return;
        cancelAttempt();
        setFlowPushDialogOpenState(open);
        setFlowPushDialogErrorSafe(null);
        if (!open || !groupId || !activeFlowPath) {
            frozenStandaloneContextRef.current = null;
            return;
        }
        frozenStandaloneContextRef.current = {
            groupId,
            branch: pageBranch || effectiveBranch,
            flowPath: activeFlowPath,
        };
    }, [activeFlowPath, cancelAttempt, effectiveBranch, groupId, isPushBusyLive, pageBranch, setFlowPushDialogErrorSafe]);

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
    }, [groupId, setRepoCommitDialogOpen]);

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
        && isAttemptCurrent(activeAttemptNow),
    );
    return {
        flowInFlightBusy,
        isFlowDialogBusyLive,
        isPushBusyLive,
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
