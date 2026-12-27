import { useCallback, useEffect, useRef, useState } from 'react';
import {
    getOfflineRepoStatus,
    pushOfflineCurrentFlow,
    type CommitResult,
    type OfflineFlowDocument,
} from '../../../api/offline';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import { getPushErrorMessage, getUserFacingErrorMessage } from '../../../utils/error';
import type { CommitCurrentFlowOptions } from '../draft/useFlowEditingSession';
import type {
    CommitMode,
    FlowCommitPhase,
    FlowCommitRetryTarget,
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

const PUSH_FAILURE_FALLBACK = '推送失败，请稍后重试';

export function useOfflinePublishWorkflow({
    groupId,
    activeFlowPath,
    flowDocument,
    branchLabel,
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
    const [flowIncludePendingDeletions, setFlowIncludePendingDeletions] = useState(true);

    const flowActionInFlightRef = useRef(false);
    const flowCommitBusyRef = useRef(false);
    const flowPushBusyRef = useRef(false);
    const flowPushRetryableRef = useRef(false);
    const remainingDeletionsRef = useRef<string[]>([]);
    const standalonePushInFlightRef = useRef(false);
    const deletionQuerySeqRef = useRef(0);

    useEffect(() => {
        setFlowPushDialogOpenState(false);
        setFlowPushDialogError(null);
        setFlowCommitPhase('idle');
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        flowPushRetryableRef.current = false;
        deletionQuerySeqRef.current += 1;
    }, [groupId, activeFlowPath]);

    const refreshPushRelatedStatuses = useCallback(async () => {
        await Promise.allSettled([
            refreshRemoteStatus(),
            refreshRepoStatus(),
            refreshFlowCommitStatus(),
        ]);
    }, [refreshFlowCommitStatus, refreshRemoteStatus, refreshRepoStatus]);

    const runFlowPushRequest = useCallback(async (
        targetGroupId: number,
        targetFlowPath: string,
    ): Promise<FlowPushOutcome> => {
        try {
            const result = await pushOfflineCurrentFlow(targetGroupId, targetFlowPath);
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
            const rawMessage = typeof result.message === 'string' ? result.message.trim() : '';
            return {
                kind: 'failed',
                message: rawMessage
                    ? getUserFacingErrorMessage(new Error(rawMessage), PUSH_FAILURE_FALLBACK)
                    : '推送未完成，远端分支可能尚未更新，请重试推送',
            };
        } catch (error) {
            return { kind: 'failed', message: getPushErrorMessage(error) };
        }
    }, []);

    const emitPushSuccessFeedback = useCallback((options: {
        branch: string;
        fallbackBranch?: string;
        warning?: string | null;
        syncTriggered?: boolean;
        pendingDeletions?: string[];
    }) => {
        const resolvedBranch = options.branch.trim() || options.fallbackBranch?.trim() || '';
        const title = resolvedBranch ? `已推送到远端分支 ${resolvedBranch}` : '已推送到远端分支';
        const warningDetail = buildPushWarningDetail({
            warning: options.warning,
            syncTriggered: options.syncTriggered,
            pendingDeletions: options.pendingDeletions,
        });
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
    }, [showFeedback]);

    const handleConfirmPushCurrentFlow = useCallback(async () => {
        if (!groupId || !activeFlowPath || standalonePushInFlightRef.current || flowCommitBusyRef.current) return;
        const targetGroupId = groupId;
        const targetFlowPath = activeFlowPath;
        standalonePushInFlightRef.current = true;
        flowPushBusyRef.current = true;
        setPushingFlow(true);
        setFlowPushDialogError(null);
        try {
            const outcome = await runFlowPushRequest(targetGroupId, targetFlowPath);
            if (outcome.kind === 'success') {
                setFlowPushDialogOpenState(false);
                setFlowPushDialogError(null);
                await refreshPushRelatedStatuses();
                refreshDeployment();
                emitPushSuccessFeedback({
                    branch: outcome.branch,
                    fallbackBranch: branchLabel,
                    warning: outcome.warning,
                    syncTriggered: outcome.syncTriggered,
                });
            } else if (outcome.kind === 'remote-deleted') {
                setFlowPushDialogOpenState(false);
                if (isGroupAdmin) {
                    setRebuildDialogOpen(true);
                } else {
                    showFeedback({
                        tone: 'error',
                        title: '远程仓库已不存在',
                        detail: '请联系项目组管理员在左侧仓库工具栏恢复远程仓库后再推送',
                    });
                }
            } else {
                setFlowPushDialogError(outcome.message);
                await refreshPushRelatedStatuses();
            }
        } finally {
            standalonePushInFlightRef.current = false;
            flowPushBusyRef.current = false;
            setPushingFlow(false);
        }
    }, [
        activeFlowPath,
        branchLabel,
        emitPushSuccessFeedback,
        groupId,
        isGroupAdmin,
        refreshDeployment,
        refreshPushRelatedStatuses,
        runFlowPushRequest,
        setRebuildDialogOpen,
        showFeedback,
    ]);

    const executeFlowPushStage = useCallback(async (
        targetGroupId: number,
        targetFlowPath: string,
        targetBranchLabel: string | undefined,
    ) => {
        flowPushRetryableRef.current = false;
        setFlowCommitPushError(null);
        setFlowCommitPhase('pushing');
        flowPushBusyRef.current = true;
        setPushingFlow(true);
        try {
            const outcome = await runFlowPushRequest(targetGroupId, targetFlowPath);
            if (outcome.kind === 'success') {
                setFlowCommitDialogOpenState(false);
                setFlowCommitPhase('idle');
                setFlowCommitError(null);
                setFlowCommitPushError(null);
                setCommitMessage('');
                await refreshPushRelatedStatuses();
                refreshDeployment();
                emitPushSuccessFeedback({
                    branch: outcome.branch,
                    fallbackBranch: targetBranchLabel,
                    warning: outcome.warning,
                    syncTriggered: outcome.syncTriggered,
                    pendingDeletions: remainingDeletionsRef.current,
                });
            } else if (outcome.kind === 'remote-deleted') {
                if (isGroupAdmin) {
                    setFlowCommitDialogOpenState(false);
                    setFlowCommitPhase('idle');
                    setCommitMessage('');
                    setRebuildDialogOpen(true);
                } else {
                    flowPushRetryableRef.current = true;
                    setFlowCommitPhase('push-error');
                    setFlowCommitPushError('远程仓库已不存在，请联系项目组管理员恢复远程仓库后再推送');
                }
                await refreshPushRelatedStatuses();
            } else {
                flowPushRetryableRef.current = true;
                setFlowCommitPhase('push-error');
                setFlowCommitPushError(outcome.message);
                await refreshPushRelatedStatuses();
            }
        } finally {
            flowPushBusyRef.current = false;
            setPushingFlow(false);
        }
    }, [
        emitPushSuccessFeedback,
        isGroupAdmin,
        refreshDeployment,
        refreshPushRelatedStatuses,
        runFlowPushRequest,
        setRebuildDialogOpen,
    ]);

    const handleFlowCommit = useCallback(async (mode: CommitMode) => {
        if (!groupId || !activeFlowPath || flowActionInFlightRef.current) return;
        flowActionInFlightRef.current = true;
        flowCommitBusyRef.current = true;
        flowPushRetryableRef.current = false;
        setFlowCommitRetryTarget('commit');
        setFlowCommitPhase('committing');
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        setCommitting(true);

        let commitResult: CommitResult | undefined;
        let commitFailure: unknown;
        let committed = false;
        try {
            committed = await commitCurrentFlow(commitMessage, mode, {
                includePendingDeletions: flowIncludePendingDeletions,
                suppressFeedback: true,
                onSuccessResult: (result) => { commitResult = result; },
                onError: (error) => { commitFailure = error; },
            });
        } catch (error) {
            committed = false;
            commitFailure = error;
        } finally {
            setCommitting(false);
        }

        try {
            if (committed) {
                const remaining = commitResult?.pendingDeletions
                    ?? (flowIncludePendingDeletions ? [] : remainingDeletionsRef.current);
                remainingDeletionsRef.current = remaining;
                if (Array.isArray(commitResult?.pendingDeletions)) {
                    setFlowPendingDeletions(commitResult.pendingDeletions);
                }
                setFlowCommitDialogOpenState(false);
                setFlowCommitPhase('idle');
                setCommitMessage('');
                if (remaining.length > 0) {
                    showFeedback({
                        tone: 'warning',
                        title: commitResult?.message || '当前任务提交成功',
                        detail: `${formatPendingDeletionsNote(remaining.length)}，未提交删除仍保留在本地`,
                        action: { label: '知道了', onClick: () => {} },
                    }, null);
                } else {
                    showFeedback({
                        tone: 'success',
                        title: commitResult?.message || '当前任务提交成功',
                        detail: '',
                    });
                }
            } else {
                setFlowCommitPhase('commit-error');
                setFlowCommitError(commitFailure !== undefined
                    ? getUserFacingErrorMessage(commitFailure, '提交失败，请稍后重试')
                    : '提交未完成，请检查节点配置或草稿保存状态后重试');
            }
        } finally {
            flowActionInFlightRef.current = false;
            flowCommitBusyRef.current = false;
        }
    }, [activeFlowPath, commitCurrentFlow, commitMessage, flowIncludePendingDeletions, groupId, showFeedback]);

    const handleFlowCommitAndPush = useCallback(async (mode: CommitMode) => {
        if (!groupId || !activeFlowPath || flowActionInFlightRef.current) return;
        const targetGroupId = groupId;
        const targetFlowPath = activeFlowPath;
        flowActionInFlightRef.current = true;
        flowCommitBusyRef.current = true;
        flowPushRetryableRef.current = false;
        setFlowCommitRetryTarget('commit-and-push');
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        setFlowCommitPhase('committing');
        setCommitting(true);

        let commitResult: CommitResult | undefined;
        let commitFailure: unknown;
        let committed = false;
        try {
            committed = await commitCurrentFlow(commitMessage, mode, {
                includePendingDeletions: flowIncludePendingDeletions,
                suppressFeedback: true,
                onSuccessResult: (result) => { commitResult = result; },
                onError: (error) => { commitFailure = error; },
            });
        } catch (error) {
            committed = false;
            commitFailure = error;
        } finally {
            setCommitting(false);
        }

        if (!committed) {
            setFlowCommitPhase('commit-error');
            setFlowCommitError(commitFailure !== undefined
                ? getUserFacingErrorMessage(commitFailure, '提交失败，请稍后重试')
                : '提交未完成，请检查节点配置或草稿保存状态后重试');
            flowActionInFlightRef.current = false;
            flowCommitBusyRef.current = false;
            return;
        }

        remainingDeletionsRef.current = commitResult?.pendingDeletions
            ?? (flowIncludePendingDeletions ? [] : remainingDeletionsRef.current);
        if (Array.isArray(commitResult?.pendingDeletions)) {
            setFlowPendingDeletions(commitResult.pendingDeletions);
        }

        try {
            await executeFlowPushStage(targetGroupId, targetFlowPath, branchLabel);
        } finally {
            flowActionInFlightRef.current = false;
            flowCommitBusyRef.current = false;
        }
    }, [
        activeFlowPath,
        branchLabel,
        commitCurrentFlow,
        commitMessage,
        executeFlowPushStage,
        flowIncludePendingDeletions,
        groupId,
    ]);

    const handleRetryFlowPush = useCallback(async () => {
        if (!groupId || !activeFlowPath || flowActionInFlightRef.current || !flowPushRetryableRef.current) return;
        flowActionInFlightRef.current = true;
        flowCommitBusyRef.current = true;
        try {
            await executeFlowPushStage(groupId, activeFlowPath, branchLabel);
        } finally {
            flowActionInFlightRef.current = false;
            flowCommitBusyRef.current = false;
        }
    }, [activeFlowPath, branchLabel, executeFlowPushStage, groupId]);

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

    const handleFlowCommitDialogOpenChange = useCallback((open: boolean) => {
        if (!open && flowCommitBusyRef.current) return;
        setFlowCommitDialogOpenState(open);
        if (!open) {
            deletionQuerySeqRef.current += 1;
        }
        setCommitMessage('');
        setFlowCommitPhase('idle');
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        flowPushRetryableRef.current = false;
    }, []);

    const handleFlowPushDialogOpenChange = useCallback((open: boolean) => {
        if (!open && flowPushBusyRef.current) return;
        setFlowPushDialogOpenState(open);
        setFlowPushDialogError(null);
    }, []);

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
        setFlowCommitPhase('idle');
        setFlowCommitError(null);
        setFlowCommitPushError(null);
        flowPushRetryableRef.current = false;
        setFlowIncludePendingDeletions(true);
        setFlowPendingDeletions([]);
        remainingDeletionsRef.current = [];
        setFlowCommitDialogOpenState(true);

        const seq = ++deletionQuerySeqRef.current;
        void getOfflineRepoStatus(groupId)
            .then((status) => {
                if (deletionQuerySeqRef.current !== seq) return;
                const deletions = extractPendingDeletionPaths(status);
                remainingDeletionsRef.current = deletions;
                setFlowPendingDeletions(deletions);
            })
            .catch(() => {
                // Existing repo status may omit detail or fail transiently; commit stays usable.
            });
    }, [activeFlowPath, activeRollbackIssues, flowDocument, groupId, showFeedback, validateDocumentForAction]);

    const handleOpenRepoCommitDialog = useCallback(() => {
        if (!groupId) return;
        setRepoCommitDialogOpen(true);
    }, [groupId]);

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
