import { useCallback, useEffect, useRef, useState } from 'react';
import { AxiosError } from 'axios';
import {
    commitOfflineRepo,
    createBranch,
    getOfflineRepoRemote,
    getOfflineRepoStatus,
    listBranches,
    pushOfflineRepo,
    rebuildOfflineRepo,
    switchBranch,
    syncBranchFromMain,
    type BranchItem,
    type DirtyFlowChange,
    type DirtyWorkingTreeResponse,
    type OfflineRepoStatus,
    type RemoteStatus,
} from '../../../api/offline';
import { captureOfflineBranchGuard, getActiveOfflineBranchForRequest, setSelectedOfflineBranch } from '../../../utils/offlineBranchStore';
import { getErrorMessage, getPushErrorMessage, getSafeDisplayText } from '../../../utils/error';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import { buildPushWarningDetail } from './pushFeedback';

interface UseOfflineRepositoryWorkflowParams {
    groupId: number | null;
    canManageBranches: boolean;
    canSwitchBranches?: boolean;
    canCreateBranch?: boolean;
    canSyncFromMain?: boolean;
    hasUnsavedFlowDraft?: boolean;
    showFeedback: (payload: FeedbackPayload, durationMs?: number | null) => void;
}

export interface BranchDirtyState {
    action?: 'switch' | 'sync-main';
    targetBranch?: string;
    changedFlows: string[];
    changedFlowDetails: DirtyFlowChange[];
    otherFileCount: number;
}

interface BranchSwitchCallbacks {
    canApply?: () => boolean;
    discardDraft?: () => void | Promise<void>;
    afterSwitch?: (branchName: string) => void | Promise<void>;
}

interface RequestBranchSwitchOptions extends BranchSwitchCallbacks {
    hasUnsavedDraft?: boolean;
}

export interface CommitRepoOptions {
    branch?: string;
    shouldContinue?: () => boolean;
    saveCurrentFlowBeforeCommit?: () => Promise<boolean>;
    afterCommit?: () => Promise<void>;
}

function readDirtyFlowChanges(details: Record<string, unknown>, changedFlows: string[]): DirtyFlowChange[] {
    if (Array.isArray(details.changedFlowDetails)) {
        return details.changedFlowDetails.flatMap((item): DirtyFlowChange[] => {
            if (!item || typeof item !== 'object') {
                return [];
            }
            const candidate = item as Record<string, unknown>;
            if (typeof candidate.path !== 'string') {
                return [];
            }
            const status = candidate.status === 'ADDED' || candidate.status === 'DELETED' ? candidate.status : 'MODIFIED';
            return [{ path: candidate.path, status }];
        });
    }
    return changedFlows.map((path) => ({ path, status: 'MODIFIED' }));
}

function readDirtyWorkingTreeDetails(error: unknown): DirtyWorkingTreeResponse | null {
    if (!(error instanceof AxiosError) || error.response?.status !== 409) {
        return null;
    }
    const details = error.response.data?.data;
    if (!details || typeof details !== 'object') {
        return null;
    }
    const detailRecord = details as Record<string, unknown>;
    const changedFlows = Array.isArray(detailRecord.changedFlows)
        ? detailRecord.changedFlows.filter((item: unknown): item is string => typeof item === 'string')
        : [];
    return {
        changedFlows,
        changedFiles: Array.isArray(details.changedFiles)
            ? details.changedFiles.filter((item: unknown): item is string => typeof item === 'string')
            : [],
        otherFileCount: typeof details.otherFileCount === 'number' ? details.otherFileCount : 0,
        changedFlowDetails: readDirtyFlowChanges(detailRecord, changedFlows),
    };
}

export function useOfflineRepositoryWorkflow({
    groupId,
    canManageBranches,
    canSwitchBranches,
    canCreateBranch,
    canSyncFromMain,
    hasUnsavedFlowDraft = false,
    showFeedback,
}: UseOfflineRepositoryWorkflowParams) {
    const [repoStatus, setRepoStatus] = useState<OfflineRepoStatus | null>(null);
    const [repoLoading, setRepoLoading] = useState(false);
    const [remoteStatus, setRemoteStatus] = useState<RemoteStatus | null>(null);
    const [pushLoading, setPushLoading] = useState(false);
    const [pushDialogOpen, setPushDialogOpenState] = useState(false);
    const pushDialogOpenRef = useRef(false);
    const frozenRepoPushContextRef = useRef<{ groupId: number; branch: string } | null>(null);
    const setPushDialogOpenStateSync = useCallback((open: boolean) => {
        pushDialogOpenRef.current = open;
        setPushDialogOpenState(open);
    }, []);
    const [pushError, setPushError] = useState<string | null>(null);
    const [pushDriftBlocked, setPushDriftBlocked] = useState(false);
    const pushInFlightRef = useRef(false);
    const pushOpSeqRef = useRef(0);
    const lastRepoPushAttemptRef = useRef<{ groupId: number; branch: string; opSeq: number } | null>(null);
    const repoStatusSeqRef = useRef(0);
    const remoteStatusSeqRef = useRef(0);
    const mountedRef = useRef(true);
    const repoStatusRef = useRef<OfflineRepoStatus | null>(null);
    repoStatusRef.current = repoStatus;
    const lastBranchContextRef = useRef<{ groupId: number | null; branch: string } | null>(null);
    const [rebuildLoading, setRebuildLoading] = useState(false);
    const [rebuildDialogOpen, setRebuildDialogOpen] = useState(false);
    const [branchMenuOpen, setBranchMenuOpen] = useState(false);
    const [branchTooltipOpen, setBranchTooltipOpen] = useState(false);
    const [branchLoading, setBranchLoading] = useState(false);
    const [branches, setBranches] = useState<BranchItem[]>([]);
    const [branchSwitching, setBranchSwitching] = useState(false);
    const [createBranchDialogOpen, setCreateBranchDialogOpen] = useState(false);
    const [branchCreating, setBranchCreating] = useState(false);
    const [branchSyncing, setBranchSyncing] = useState(false);
    const [branchDirtyState, setBranchDirtyState] = useState<BranchDirtyState | null>(null);
    const [branchDirtyDialogOpen, setBranchDirtyDialogOpen] = useState(false);
    const [pendingBranchSwitch, setPendingBranchSwitch] = useState<string | null>(null);
    const [discardBranchSwitchOpen, setDiscardBranchSwitchOpen] = useState(false);
    const groupIdRef = useRef(groupId);
    const actionVersionRef = useRef(0);
    const pendingBranchSwitchCallbacksRef = useRef<BranchSwitchCallbacks | null>(null);

    useEffect(() => {
        mountedRef.current = true;
        return () => {
            mountedRef.current = false;
            pushOpSeqRef.current += 1;
            repoStatusSeqRef.current += 1;
            remoteStatusSeqRef.current += 1;
        };
    }, []);

    useEffect(() => {
        if (groupIdRef.current !== groupId) {
            groupIdRef.current = groupId;
            actionVersionRef.current += 1;
            pushOpSeqRef.current += 1;
            lastRepoPushAttemptRef.current = null;
            repoStatusSeqRef.current += 1;
            remoteStatusSeqRef.current += 1;
            setRepoStatus(null);
            setRemoteStatus(null);
            pushInFlightRef.current = false;
            setPushLoading(false);
            setPushDialogOpenStateSync(false);
            setPushError(null);
            setPushDriftBlocked(false);
            setRebuildDialogOpen(false);
            setBranchMenuOpen(false);
            setCreateBranchDialogOpen(false);
            setBranches([]);
            setBranchDirtyState(null);
            setBranchDirtyDialogOpen(false);
            setPendingBranchSwitch(null);
            setDiscardBranchSwitchOpen(false);
            pendingBranchSwitchCallbacksRef.current = null;
        }
    }, [groupId, setPushDialogOpenStateSync]);

    const captureGroupActionGuard = useCallback((expectedGroupId: number | null) => {
        const version = actionVersionRef.current;
        return () => groupIdRef.current === expectedGroupId && actionVersionRef.current === version;
    }, []);

    const refreshRepoStatus = useCallback(async (options?: { branch?: string }) => {
        if (!groupId) return;
        const isCurrentGroupAction = captureGroupActionGuard(groupId);
        const reqSeq = ++repoStatusSeqRef.current;
        const requestedBranch = options?.branch ?? getActiveOfflineBranchForRequest(groupId);
        setRepoLoading(true);
        try {
            const nextStatus = options?.branch
                ? await getOfflineRepoStatus(groupId, { branch: options.branch })
                : await getOfflineRepoStatus(groupId);
            if (reqSeq !== repoStatusSeqRef.current || !isCurrentGroupAction()) return;
            // Cross-tab branch drift while GET in flight (closure branch vs current store branch) -> skip writeback.
            const storeBranchNow = getActiveOfflineBranchForRequest(groupId);
            if (requestedBranch !== null && storeBranchNow !== null && storeBranchNow !== requestedBranch) {
                return;
            }
            if (nextStatus.gitInitialized && nextStatus.branch) {
                setSelectedOfflineBranch(groupId, nextStatus.branch);
            }
            setRepoStatus(nextStatus);
        } catch {
            // Keep last trusted repoStatus (ahead/dirty) on transient read failure; never toast over push results.
        } finally {
            if (reqSeq === repoStatusSeqRef.current && isCurrentGroupAction()) {
                setRepoLoading(false);
            }
        }
    }, [captureGroupActionGuard, groupId]);

    const refreshRemoteStatus = useCallback(async (options?: { branch?: string }) => {
        if (!groupId) return;
        const isCurrentGroupAction = captureGroupActionGuard(groupId);
        const reqSeq = ++remoteStatusSeqRef.current;
        try {
            const nextRemoteStatus = options?.branch
                ? await getOfflineRepoRemote(groupId, options)
                : await getOfflineRepoRemote(groupId);
            if (reqSeq === remoteStatusSeqRef.current && isCurrentGroupAction()) {
                setRemoteStatus(nextRemoteStatus);
            }
        } catch {
            // Keep last known remote status on transient refresh failure.
        }
    }, [captureGroupActionGuard, groupId]);

    const branchLabel = repoStatus?.gitInitialized ? repoStatus.branch ?? 'main' : '未初始化';
    const canSwitchBranch = (canSwitchBranches ?? canManageBranches) && !!groupId && !!repoStatus?.gitInitialized;
    const canCreateBranchFlag = (canCreateBranch ?? canManageBranches) && !!groupId && !!repoStatus?.gitInitialized;
    const canSyncFromMainFlag = (canSyncFromMain ?? canManageBranches)
        && !!groupId
        && !!repoStatus?.gitInitialized
        && (repoStatus?.branch ?? 'main') !== 'main';
    const canCommitRepo = !!groupId && !!repoStatus?.gitInitialized && (hasUnsavedFlowDraft || !!repoStatus?.dirty);
    const canPush = !!groupId
        && !!repoStatus?.gitInitialized
        && !!repoStatus?.headCommitId
        && !(repoStatus?.hasRemote && !repoStatus?.ahead && repoStatus?.hasUpstream);

    const loadBranchList = useCallback(async () => {
        if (!groupId || !canSwitchBranch) return;
        setBranchLoading(true);
        try {
            const response = await listBranches(groupId);
            setBranches(response.branches);
        } catch (error) {
            showFeedback({
                tone: 'error',
                title: '分支列表读取失败',
                detail: getErrorMessage(error, ''),
            });
        } finally {
            setBranchLoading(false);
        }
    }, [canSwitchBranch, groupId, showFeedback]);

    const toggleBranchMenu = useCallback(() => {
        if (!canSwitchBranch) return;
        setBranchMenuOpen((open) => {
            const nextOpen = !open;
            if (nextOpen) {
                void loadBranchList();
            }
            return nextOpen;
        });
    }, [canSwitchBranch, loadBranchList]);

    const resetBranchList = useCallback(() => {
        setBranchMenuOpen(false);
        setBranches([]);
    }, []);

    const resetBranchSwitchState = useCallback(() => {
        setBranchDirtyState(null);
        setBranchDirtyDialogOpen(false);
        setPendingBranchSwitch(null);
        setDiscardBranchSwitchOpen(false);
        pendingBranchSwitchCallbacksRef.current = null;
    }, []);

    const executeBranchSwitch = useCallback(async (
        branchName: string,
        options: { discardDraft?: boolean; callbacks?: BranchSwitchCallbacks } = {},
    ) => {
        if (!groupId || !canSwitchBranch || branchName === branchLabel) return;
        const isCurrentGroupAction = captureGroupActionGuard(groupId);

        setBranchSwitching(true);
        try {
            if (options.discardDraft) {
                await options.callbacks?.discardDraft?.();
            }

            await switchBranch(groupId, branchName);
            if (!isCurrentGroupAction() || options.callbacks?.canApply?.() === false) return;

            setSelectedOfflineBranch(groupId, branchName);
            setBranchDirtyState(null);
            setBranchDirtyDialogOpen(false);
            setBranchMenuOpen(false);
            setPendingBranchSwitch(null);
            setDiscardBranchSwitchOpen(false);
            pendingBranchSwitchCallbacksRef.current = null;
            window.dispatchEvent(new CustomEvent('wbdata:offline-branch-changed', {
                detail: { groupId, branch: branchName, source: 'workbench' },
            }));
            await options.callbacks?.afterSwitch?.(branchName);
            if (!isCurrentGroupAction()) return;
            showFeedback({ tone: 'success', title: '分支已切换', detail: branchName });
        } catch (error) {
            if (!isCurrentGroupAction()) return;
            const dirtyDetails = readDirtyWorkingTreeDetails(error);
            if (dirtyDetails) {
                setBranchDirtyState({
                    action: 'switch',
                    targetBranch: branchName,
                    changedFlows: dirtyDetails.changedFlows,
                    changedFlowDetails: dirtyDetails.changedFlowDetails ?? dirtyDetails.changedFlows.map((path) => ({ path, status: 'MODIFIED' })),
                    otherFileCount: dirtyDetails.otherFileCount,
                });
                setBranchMenuOpen(false);
                setBranchDirtyDialogOpen(true);
                return;
            }
            setBranchDirtyState(null);
            showFeedback({
                tone: 'error',
                title: '切换分支失败',
                detail: getErrorMessage(error, ''),
            });
        } finally {
            if (isCurrentGroupAction()) {
                setBranchSwitching(false);
            }
        }
    }, [branchLabel, canSwitchBranch, captureGroupActionGuard, groupId, showFeedback]);

    const openCreateBranchDialog = useCallback(() => {
        setBranchMenuOpen(false);
        setCreateBranchDialogOpen(true);
        if (branches.length === 0) {
            void loadBranchList();
        }
    }, [branches.length, loadBranchList]);

    const createBranchAndSwitch = useCallback(async (
        name: string,
        baseBranch: string,
        callbacks: BranchSwitchCallbacks = {},
    ) => {
        const trimmedName = name.trim();
        if (!groupId || !canCreateBranchFlag) return false;
        if (!trimmedName) {
            showFeedback({ tone: 'error', title: '请输入分支名称', detail: '' });
            return false;
        }
        const isCurrentGroupAction = captureGroupActionGuard(groupId);
        setBranchCreating(true);
        try {
            await createBranch(groupId, trimmedName, baseBranch || 'main');
            if (!isCurrentGroupAction() || callbacks.canApply?.() === false) return false;
            setSelectedOfflineBranch(groupId, trimmedName);
            setBranchDirtyState(null);
            setBranchDirtyDialogOpen(false);
            setBranchMenuOpen(false);
            setCreateBranchDialogOpen(false);
            window.dispatchEvent(new CustomEvent('wbdata:offline-branch-changed', {
                detail: { groupId, branch: trimmedName, source: 'workbench' },
            }));
            await callbacks.afterSwitch?.(trimmedName);
            if (!isCurrentGroupAction()) return false;
            showFeedback({ tone: 'success', title: '分支已创建并切换', detail: trimmedName });
            return true;
        } catch (error) {
            if (!isCurrentGroupAction()) return false;
            showFeedback({
                tone: 'error',
                title: '创建分支失败',
                detail: getErrorMessage(error, ''),
            });
            return false;
        } finally {
            if (isCurrentGroupAction()) {
                setBranchCreating(false);
            }
        }
    }, [canCreateBranchFlag, captureGroupActionGuard, groupId, showFeedback]);

    const syncFromMain = useCallback(async (callbacks: { canApply?: () => boolean; afterSync?: () => void | Promise<void> } = {}) => {
        if (!groupId || !canSyncFromMainFlag || branchLabel === 'main') return;
        const isCurrentGroupAction = captureGroupActionGuard(groupId);
        setBranchSyncing(true);
        try {
            const res = await syncBranchFromMain(groupId, branchLabel);
            if (!isCurrentGroupAction() || callbacks.canApply?.() === false) return;
            setBranchMenuOpen(false);
            if (res.upToDate) {
                showFeedback({ tone: 'info', title: '当前分支已是最新', detail: res.message });
                return;
            }
            await callbacks.afterSync?.();
            if (!isCurrentGroupAction()) return;
            showFeedback({ tone: 'success', title: '已同步 main 最新改动', detail: res.message });
        } catch (error) {
            if (!isCurrentGroupAction()) return;
            const dirtyDetails = readDirtyWorkingTreeDetails(error);
            if (dirtyDetails) {
                setBranchDirtyState({
                    action: 'sync-main',
                    targetBranch: 'main',
                    changedFlows: dirtyDetails.changedFlows,
                    changedFlowDetails: dirtyDetails.changedFlowDetails ?? dirtyDetails.changedFlows.map((path) => ({ path, status: 'MODIFIED' })),
                    otherFileCount: dirtyDetails.otherFileCount,
                });
                setBranchMenuOpen(false);
                setBranchDirtyDialogOpen(true);
                return;
            }
            showFeedback({
                tone: 'error',
                title: '同步 main 失败',
                detail: getErrorMessage(error, ''),
            });
        } finally {
            if (isCurrentGroupAction()) {
                setBranchSyncing(false);
            }
        }
    }, [branchLabel, canSyncFromMainFlag, captureGroupActionGuard, groupId, showFeedback]);

    const requestBranchSwitch = useCallback((branchName: string, options: RequestBranchSwitchOptions = {}) => {
        if (!canSwitchBranch || branchName === branchLabel) return;
        if (options.hasUnsavedDraft) {
            pendingBranchSwitchCallbacksRef.current = {
                discardDraft: options.discardDraft,
                afterSwitch: options.afterSwitch,
            };
            setPendingBranchSwitch(branchName);
            setDiscardBranchSwitchOpen(true);
            return;
        }
        pendingBranchSwitchCallbacksRef.current = null;
        return executeBranchSwitch(branchName, { callbacks: options });
    }, [branchLabel, canSwitchBranch, executeBranchSwitch]);

    const confirmDiscardDraftAndSwitchBranch = useCallback(() => {
        if (!pendingBranchSwitch) {
            setDiscardBranchSwitchOpen(false);
            pendingBranchSwitchCallbacksRef.current = null;
            return;
        }
        void executeBranchSwitch(pendingBranchSwitch, {
            discardDraft: true,
            callbacks: pendingBranchSwitchCallbacksRef.current ?? undefined,
        });
    }, [executeBranchSwitch, pendingBranchSwitch]);

    const setDiscardBranchSwitchDialogOpen = useCallback((open: boolean) => {
        setDiscardBranchSwitchOpen(open);
        if (!open) {
            setPendingBranchSwitch(null);
            pendingBranchSwitchCallbacksRef.current = null;
        }
    }, []);

    useEffect(() => {
        if (!repoStatus?.dirty) {
            setBranchDirtyState(null);
            setBranchDirtyDialogOpen(false);
        }
    }, [repoStatus?.dirty]);

    // Reset push attempt state on same-group branch switch so old branch retry/lock never leaks.
    const resetRepoPushContext = useCallback(() => {
        pushOpSeqRef.current += 1;
        repoStatusSeqRef.current += 1;
        remoteStatusSeqRef.current += 1;
        pushInFlightRef.current = false;
        lastRepoPushAttemptRef.current = null;
        frozenRepoPushContextRef.current = null;
        if (!mountedRef.current) return;
        setPushLoading(false);
        setPushDialogOpenStateSync(false);
        setPushError(null);
    }, [setPushDialogOpenStateSync]);

    useEffect(() => {
        const nextBranch = groupId
            ? (getActiveOfflineBranchForRequest(groupId) ?? repoStatus?.branch ?? '')
            : '';
        if (lastBranchContextRef.current === null) {
            lastBranchContextRef.current = { groupId, branch: nextBranch };
            return;
        }
        const prev = lastBranchContextRef.current;
        lastBranchContextRef.current = { groupId, branch: nextBranch };
        if (prev.groupId === groupId && prev.branch && nextBranch && prev.branch !== nextBranch) {
            resetRepoPushContext();
        }
    }, [groupId, repoStatus?.branch, resetRepoPushContext]);

    useEffect(() => {
        const onBranchChanged = (event: Event) => {
            const detail = (event as CustomEvent<{ groupId?: number; branch?: string }>).detail;
            if (!groupId || !detail || detail.groupId !== groupId) return;
            const nextBranch = detail.branch || getActiveOfflineBranchForRequest(groupId) || '';
            const prev = lastBranchContextRef.current;
            lastBranchContextRef.current = { groupId, branch: nextBranch };
            if (prev && prev.branch !== nextBranch) {
                resetRepoPushContext();
            }
        };
        window.addEventListener('wbdata:offline-branch-changed', onBranchChanged);
        return () => window.removeEventListener('wbdata:offline-branch-changed', onBranchChanged);
    }, [groupId, resetRepoPushContext]);

    const pageBranchRef = useRef<string>(repoStatus?.branch ?? '');
    pageBranchRef.current = repoStatus?.branch ?? '';

    const setPushDialogOpen = useCallback((open: boolean) => {
        if (!open) {
            if (pushInFlightRef.current) return;
            setPushDialogOpenStateSync(false);
            setPushError(null);
            setPushDriftBlocked(false);
            lastRepoPushAttemptRef.current = null;
            frozenRepoPushContextRef.current = null;
            return;
        }
        if (pushDialogOpenRef.current) return;
        // Freeze the branch displayed on the page (repoStatus.branch), never raw localStorage.
        const openBranch = groupId ? pageBranchRef.current : '';
        frozenRepoPushContextRef.current = groupId ? { groupId, branch: openBranch } : null;
        setPushDialogOpenStateSync(true);
        setPushError(null);
        setPushDriftBlocked(false);
    }, [groupId, setPushDialogOpenStateSync]);

    const push = useCallback(async () => {
        if (!groupId || pushInFlightRef.current || !mountedRef.current) return;
        const storageBranch = getActiveOfflineBranchForRequest(groupId) ?? '';
        const pageBranchNow = pageBranchRef.current;
        const frozenAtOpen = frozenRepoPushContextRef.current;
        const frozenTarget = pushDialogOpenRef.current && frozenAtOpen
            ? frozenAtOpen
            : { groupId, branch: pageBranchNow };

        // Confirm/retry drift check: frozen page branch must be non-empty and equal current storage branch.
        if (!frozenTarget.branch
            || frozenTarget.branch !== pageBranchNow
            || frozenTarget.groupId !== groupId
            || storageBranch !== frozenTarget.branch) {
            pushOpSeqRef.current += 1;
            pushInFlightRef.current = false;
            lastRepoPushAttemptRef.current = null;
            setPushLoading(false);
            setPushDriftBlocked(true);
            setPushError(`页面显示分支为 ${frozenTarget.branch || '未知'}，当前分支状态已变化为 ${storageBranch || '未知'}，为避免推错分支请刷新页面或重新选择分支后再操作`);
            return;
        }

        const targetGroupId = frozenTarget.groupId;
        const targetBranch = frozenTarget.branch;
        const opSeq = ++pushOpSeqRef.current;
        const isSameBranch = captureOfflineBranchGuard(targetGroupId);
        const isOpActive = () => mountedRef.current
            && pushOpSeqRef.current === opSeq
            && groupIdRef.current === targetGroupId
            && isSameBranch() && getActiveOfflineBranchForRequest(targetGroupId) === targetBranch;

        pushInFlightRef.current = true;
        lastRepoPushAttemptRef.current = { groupId: targetGroupId, branch: targetBranch, opSeq };
        setPushLoading(true);
        setPushError(null);
        setPushDriftBlocked(false);

        const triggerBackgroundRefresh = () => {
            try {
                const pRemote = refreshRemoteStatus({ branch: targetBranch });
                const pRepo = refreshRepoStatus({ branch: targetBranch });
                void Promise.allSettled([pRemote, pRepo]).catch(() => undefined);
            } catch { /* background refresh must never disturb push dialog state */ }
        };

        try {
            const result = await pushOfflineRepo(targetGroupId, { branch: targetBranch });
            if (!isOpActive()) return;
            const pushed = typeof result.pushed === 'boolean' ? result.pushed : result.success === true;
            if (pushed) {
                pushInFlightRef.current = false;
                lastRepoPushAttemptRef.current = null;
                setPushLoading(false);
                setPushDialogOpenStateSync(false);
                setPushError(null);
                try {
                    const warningDetail = buildPushWarningDetail({
                        warning: result.warning,
                        syncTriggered: result.syncTriggered,
                    });
                    if (warningDetail) {
                        showFeedback({
                            tone: 'warning',
                            title: '推送成功',
                            detail: warningDetail,
                            action: { label: '知道了', onClick: () => {} },
                        }, null);
                    } else {
                        showFeedback({ tone: 'success', title: '推送成功', detail: '' });
                    }
                } catch { /* keep unlocked closed state even if toast sink fails */ }
                triggerBackgroundRefresh();
            } else if (result.remoteDeleted) {
                pushInFlightRef.current = false;
                setPushLoading(false);
                setPushDialogOpenStateSync(false);
                setPushError(null);
                setRebuildDialogOpen(true);
            } else {
                const detail = getSafeDisplayText(result.message, '') || '推送未完成，请重试推送';
                pushInFlightRef.current = false;
                setPushLoading(false);
                setPushError(detail);
                try {
                    showFeedback({ tone: 'error', title: '推送失败', detail });
                } catch { /* inline error already persisted */ }
            }
        } catch (error) {
            if (!isOpActive()) return;
            // Compatibility: structured remoteDeleted=true on non-2xx envelope still routes to rebuild dialog.
            let structuredRemoteDeleted = false;
            if (typeof error === 'object' && error !== null && 'response' in error) {
                const resp = error.response;
                if (typeof resp === 'object' && resp !== null && 'data' in resp) {
                    const payload: unknown = resp.data;
                    if (typeof payload === 'object' && payload !== null) {
                        const nested = 'data' in payload ? payload.data : undefined;
                        structuredRemoteDeleted = ('remoteDeleted' in payload && payload.remoteDeleted === true)
                            || (typeof nested === 'object' && nested !== null && 'remoteDeleted' in nested && nested.remoteDeleted === true);
                    }
                }
            }
            if (structuredRemoteDeleted) {
                pushInFlightRef.current = false;
                lastRepoPushAttemptRef.current = null;
                setPushLoading(false);
                setPushDialogOpenStateSync(false);
                setPushError(null);
                setRebuildDialogOpen(true);
                return;
            }
            let detail = '推送失败，请检查网络或远端分支状态后重试推送';
            try { detail = getPushErrorMessage(error) || detail; } catch { /* use safe fallback */ }
            pushInFlightRef.current = false;
            setPushLoading(false);
            setPushError(detail);
            try {
                showFeedback({ tone: 'error', title: '推送失败', detail });
            } catch { /* inline error already persisted */ }
        } finally {
            // Only release lock when this attempt is still the active one.
            if (pushOpSeqRef.current === opSeq) {
                pushInFlightRef.current = false;
                if (mountedRef.current) setPushLoading(false);
            }
        }
    }, [groupId, refreshRemoteStatus, refreshRepoStatus, setPushDialogOpenStateSync, showFeedback]);

    const commitRepo = useCallback(async (message: string, options: CommitRepoOptions = {}) => {
        if (!groupId) return false;
        const branch = options.branch ?? pageBranchRef.current;
        const isSameBranch = captureOfflineBranchGuard(groupId);
        const isSameGroup = captureGroupActionGuard(groupId);
        const canContinue = () => {
            if (!mountedRef.current || !isSameGroup() || options.shouldContinue?.() === false) return false;
            if (branch && isSameBranch() && branch === pageBranchRef.current
                && getActiveOfflineBranchForRequest(groupId) === branch) return true;
            showFeedback({ tone: 'error', title: '仓库分支已变化，已中止提交', detail: '请刷新页面，确认当前分支后再提交' }, null);
            return false;
        };
        if (!canContinue()) return false;
        try {
            if (options.saveCurrentFlowBeforeCommit) {
                const saved = await options.saveCurrentFlowBeforeCommit();
                if (!canContinue() || !saved) return false;
            }
            const result = await commitOfflineRepo(groupId, message, { branch });
            if (!canContinue() || !result.success) return false;
            await Promise.all([refreshRepoStatus({ branch }), options.afterCommit?.()]);
            if (!canContinue()) return false;
            showFeedback({ tone: 'success', title: getSafeDisplayText(result.message, '仓库提交成功'), detail: '' });
            return true;
        } catch (error) {
            if (canContinue()) showFeedback({ tone: 'error', title: '仓库提交失败', detail: getErrorMessage(error, '') });
            return false;
        }
    }, [captureGroupActionGuard, groupId, refreshRepoStatus, showFeedback]);

    const rebuildRemote = useCallback(async () => {
        if (!groupId) return;
        setRebuildLoading(true);
        try {
            const result = await rebuildOfflineRepo(groupId);
            if (result.success) {
                setRebuildDialogOpen(false);
                showFeedback({ tone: 'success', title: '推送成功', detail: '' });
                await refreshRemoteStatus();
                await refreshRepoStatus();
            } else {
                showFeedback({ tone: 'error', title: '推送失败', detail: getSafeDisplayText(result.message, '') });
            }
        } catch (error) {
            showFeedback({ tone: 'error', title: '推送失败', detail: getErrorMessage(error, '') });
        } finally {
            setRebuildLoading(false);
        }
    }, [groupId, refreshRemoteStatus, refreshRepoStatus, showFeedback]);

    return {
        repoStatus,
        repoLoading,
        remoteStatus,
        branchLabel,
        canSwitchBranch,
        canCreateBranch: canCreateBranchFlag,
        canSyncFromMain: canSyncFromMainFlag,
        canCommitRepo,
        canPush,
        pushLoading,
        pushDialogOpen,
        pushError,
        pushDriftBlocked,
        setPushDialogOpen,
        rebuildLoading,
        rebuildDialogOpen,
        setRebuildDialogOpen,
        branchMenuOpen,
        setBranchMenuOpen,
        branchTooltipOpen,
        setBranchTooltipOpen,
        branchLoading,
        branches,
        loadBranchList,
        toggleBranchMenu,
        resetBranchList,
        branchSwitching,
        createBranchDialogOpen,
        setCreateBranchDialogOpen,
        openCreateBranchDialog,
        branchCreating,
        createBranchAndSwitch,
        branchSyncing,
        syncFromMain,
        branchDirtyState,
        branchDirtyDialogOpen,
        setBranchDirtyDialogOpen,
        pendingBranchSwitch,
        discardBranchSwitchOpen,
        setDiscardBranchSwitchOpen: setDiscardBranchSwitchDialogOpen,
        requestBranchSwitch,
        confirmDiscardDraftAndSwitchBranch,
        resetBranchSwitchState,
        refreshRepoStatus,
        refreshRemoteStatus,
        commitRepo,
        push,
        rebuildRemote,
    };
}
