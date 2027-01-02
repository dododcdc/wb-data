import type { CommitResult, PushResult } from '../../../api/offline';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import { getPushErrorMessage, getSafeDisplayText, getUserFacingErrorMessage } from '../../../utils/error';
import { RETRY_DRIFT_MESSAGE, type WorkbenchFlowContext } from '../workbenchContextGuard';
import type { FlowCommitPhase } from './OfflineCommitDialogs';
import {
    buildPushWarningDetail,
    extractPendingDeletionPaths,
    formatPendingDeletionsNote,
    isPushResultSuccessful,
} from './pushFeedback';

export type FlowPushOutcome =
    | { kind: 'success'; branch: string; warning: string | null; syncTriggered: boolean | undefined }
    | { kind: 'remote-deleted' }
    | { kind: 'failed'; message: string };

export interface FeedbackInstruction {
    payload: FeedbackPayload;
    durationMs?: number | null;
}

export const PUSH_FAILURE_FALLBACK = '推送失败，请稍后重试';
export const COMMIT_FAILURE_FALLBACK = '提交失败，请稍后重试';

export function safeFormatPublishError(error: unknown, fallback: string, isPush: boolean): string {
    try {
        const value = isPush
            ? getPushErrorMessage(error, fallback)
            : getUserFacingErrorMessage(error, fallback);
        return typeof value === 'string' && value.trim() ? value : fallback;
    } catch {
        return fallback;
    }
}

export function buildFlowPushRequestOptions(
    targetBranch: string,
    pushExtras?: { commitSha?: string | null; includePendingDeletions?: boolean } | null,
): { branch?: string; commitSha?: string; includePendingDeletions?: boolean } | undefined {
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
    return Object.keys(pushOptions).length > 0 ? pushOptions : undefined;
}

export function classifyFlowPushResult(result: PushResult): FlowPushOutcome {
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
    } catch {
        businessMessage = '';
    }
    return {
        kind: 'failed',
        message: businessMessage
            ? safeFormatPublishError(new Error(businessMessage), fallbackText, false)
            : fallbackText,
    };
}

export function classifyFlowPushError(error: unknown): FlowPushOutcome {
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
    return { kind: 'failed', message: safeFormatPublishError(error, PUSH_FAILURE_FALLBACK, true) };
}

export function buildPushSuccessFeedback(options: {
    branch: string;
    fallbackBranch?: string;
    warning?: unknown;
    pendingDeletions?: string[];
}): FeedbackInstruction {
    const resolvedBranch = options.branch.trim() || options.fallbackBranch?.trim() || '';
    const title = resolvedBranch ? `已推送到远端分支 ${resolvedBranch}` : '已推送到远端分支';
    let warningDetail = '';
    try {
        warningDetail = buildPushWarningDetail({
            warning: options.warning,
            pendingDeletions: options.pendingDeletions,
        });
    } catch {
        warningDetail = '';
    }
    if (warningDetail) {
        return {
            payload: {
                tone: 'warning',
                title,
                detail: warningDetail,
                action: { label: '知道了', onClick: () => {} },
            },
            durationMs: null,
        };
    }
    return { payload: { tone: 'success', title, detail: '' } };
}

export function buildCommitOnlySuccessFeedback(
    commitResult: CommitResult | undefined,
    remainingPendingDeletions: string[],
): FeedbackInstruction {
    const title = getSafeDisplayText(commitResult?.message, '') || '当前任务提交成功';
    if (remainingPendingDeletions.length > 0) {
        return {
            payload: {
                tone: 'warning',
                title,
                detail: `${formatPendingDeletionsNote(remainingPendingDeletions.length)}，未提交删除仍保留在本地`,
                action: { label: '知道了', onClick: () => {} },
            },
            durationMs: null,
        };
    }
    return { payload: { tone: 'success', title, detail: '' } };
}

export function resolveRemainingPendingDeletions(
    commitResult: CommitResult | undefined,
    includePendingDeletions: boolean,
    previousRemaining: string[],
): string[] {
    if (Array.isArray(commitResult?.pendingDeletions)) {
        return extractPendingDeletionPaths({ pendingDeletions: commitResult.pendingDeletions });
    }
    return includePendingDeletions ? [] : previousRemaining;
}

export function validateRepoCommitBranchConsistency(input: {
    attempt: { groupId: number; branch: string };
    groupId: number;
    currentBranch: string | null | undefined;
    storeBranch: string | null;
    activeFlowPath: string | null;
    sessionBranch: string | undefined;
}): FeedbackPayload | null {
    const { attempt, groupId, currentBranch, storeBranch, activeFlowPath, sessionBranch } = input;
    const { branch } = attempt;
    if (!branch || attempt.groupId !== groupId || branch !== currentBranch || branch !== storeBranch) {
        return {
            tone: 'error',
            title: '仓库分支不一致，已中止提交',
            detail: '请刷新页面，确认当前分支后再提交',
        };
    }
    if (activeFlowPath && sessionBranch !== branch) {
        return {
            tone: 'error',
            title: '当前任务修改属于其他分支',
            detail: '请先切换回原任务分支处理修改后再提交',
        };
    }
    return null;
}

export function computeFlowRetryBlockedReason(input: {
    phase: FlowCommitPhase;
    dialogOpen: boolean;
    lastPushAttempt: WorkbenchFlowContext | null;
    groupId: number | null;
    activeFlowPath: string | null;
    effectiveBranch: string;
}): string | null {
    const { phase, dialogOpen, lastPushAttempt, groupId, activeFlowPath, effectiveBranch } = input;
    if (phase !== 'push-error' || !dialogOpen || !lastPushAttempt) return null;
    const mismatch = lastPushAttempt.groupId !== groupId
        || lastPushAttempt.flowPath !== activeFlowPath
        || Boolean(effectiveBranch && lastPushAttempt.branch !== effectiveBranch);
    return mismatch ? RETRY_DRIFT_MESSAGE : null;
}
