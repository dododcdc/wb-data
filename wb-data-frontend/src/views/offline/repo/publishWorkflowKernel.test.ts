import { describe, expect, it } from 'vitest';
import {
    buildCommitOnlySuccessFeedback,
    buildFlowPushRequestOptions,
    buildPushSuccessFeedback,
    classifyFlowPushError,
    classifyFlowPushResult,
    computeFlowRetryBlockedReason,
    resolveRemainingPendingDeletions,
    validateRepoCommitBranchConsistency,
} from './publishWorkflowKernel';
import { RETRY_DRIFT_MESSAGE } from '../workbenchContextGuard';

describe('publishWorkflowKernel', () => {
    it('builds push request options omitting empty fields', () => {
        expect(buildFlowPushRequestOptions('', null)).toBeUndefined();
        expect(buildFlowPushRequestOptions('feature/a', { commitSha: '  ', includePendingDeletions: false })).toEqual({
            branch: 'feature/a',
            includePendingDeletions: false,
        });
        expect(buildFlowPushRequestOptions('feature/a', { commitSha: 'abc1234', includePendingDeletions: true })).toEqual({
            branch: 'feature/a',
            commitSha: 'abc1234',
            includePendingDeletions: true,
        });
    });

    it('classifies push results and nested remoteDeleted HTTP errors accurately', () => {
        expect(classifyFlowPushResult({
            success: true,
            pushed: true,
            branch: ' feature/a ',
            message: 'ok',
            remoteUrl: 'https://git.example/repo.git',
            remoteCreated: false,
            remoteDeleted: false,
        })).toEqual({
            kind: 'success',
            branch: 'feature/a',
            warning: null,
            syncTriggered: undefined,
        });

        expect(classifyFlowPushResult({
            success: false,
            pushed: false,
            message: 'gone',
            remoteUrl: '',
            remoteCreated: false,
            remoteDeleted: true,
        })).toEqual({ kind: 'remote-deleted' });

        expect(classifyFlowPushError({
            response: { data: { data: { remoteDeleted: true } } },
        })).toEqual({ kind: 'remote-deleted' });
    });

    it('builds warning feedback when warnings or pending deletions remain', () => {
        const pushWarn = buildPushSuccessFeedback({
            branch: 'feature/a',
            warning: '本地分支未自动对齐',
            pendingDeletions: ['_flows/old/flow.yaml'],
        });
        expect(pushWarn.payload.tone).toBe('warning');
        expect(pushWarn.durationMs).toBeNull();
        expect(pushWarn.payload.title).toBe('已推送到远端分支 feature/a');

        const commitOk = buildCommitOnlySuccessFeedback({ success: true, message: '已提交', committedFiles: [] }, []);
        expect(commitOk.payload.tone).toBe('success');

        expect(resolveRemainingPendingDeletions(undefined, true, ['a'])).toEqual([]);
        expect(resolveRemainingPendingDeletions(undefined, false, ['a'])).toEqual(['a']);
    });

    it('validates repo commit branch consistency and retry drift blocking', () => {
        expect(validateRepoCommitBranchConsistency({
            attempt: { groupId: 1, branch: 'feature/a' },
            groupId: 1,
            currentBranch: 'feature/a',
            storeBranch: 'feature/b',
            activeFlowPath: '_flows/x/flow.yaml',
            sessionBranch: 'feature/a',
        })?.title).toBe('仓库分支不一致，已中止提交');

        expect(validateRepoCommitBranchConsistency({
            attempt: { groupId: 1, branch: 'feature/a' },
            groupId: 1,
            currentBranch: 'feature/a',
            storeBranch: 'feature/a',
            activeFlowPath: '_flows/x/flow.yaml',
            sessionBranch: 'feature/old',
        })?.title).toBe('当前任务修改属于其他分支');

        expect(computeFlowRetryBlockedReason({
            phase: 'push-error',
            dialogOpen: true,
            lastPushAttempt: { groupId: 1, branch: 'feature/a', flowPath: '_flows/x/flow.yaml' },
            groupId: 1,
            activeFlowPath: '_flows/y/flow.yaml',
            effectiveBranch: 'feature/a',
        })).toBe(RETRY_DRIFT_MESSAGE);
    });
});
