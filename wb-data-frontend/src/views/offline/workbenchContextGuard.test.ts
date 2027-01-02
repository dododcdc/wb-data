import { describe, expect, it } from 'vitest';
import {
    cleanBranchLabel,
    didWorkbenchContextChange,
    evaluatePublishContextDrift,
    isSameLiveContextKey,
    RETRY_DRIFT_MESSAGE,
} from './workbenchContextGuard';

describe('workbenchContextGuard', () => {
    it('treats uninitialized label as undefined and keeps real branch names', () => {
        expect(cleanBranchLabel('未初始化')).toBeUndefined();
        expect(cleanBranchLabel('')).toBeUndefined();
        expect(cleanBranchLabel(null)).toBeUndefined();
        expect(cleanBranchLabel('feature/retail-dw')).toBe('feature/retail-dw');
    });

    it('detects store branch drift, page branch drift, session drift, and flow switch', () => {
        const frozen = { groupId: 1, branch: 'feature/a', flowPath: '_flows/alpha/flow.yaml' };

        expect(evaluatePublishContextDrift({
            frozen,
            current: { groupId: 1, branch: 'feature/a', flowPath: '_flows/alpha/flow.yaml' },
            storeBranch: 'feature/a',
            sessionBranch: 'feature/a',
        }).hasDrift).toBe(false);

        const branchDrift = evaluatePublishContextDrift({
            frozen,
            current: { groupId: 1, branch: 'feature/a', flowPath: '_flows/alpha/flow.yaml' },
            storeBranch: 'feature/b',
            sessionBranch: 'feature/a',
        });
        expect(branchDrift.hasDrift).toBe(true);
        expect(branchDrift.messageForConfirm).toContain('feature/b');
        expect(branchDrift.messageForRetry).toBe(RETRY_DRIFT_MESSAGE);

        const flowDrift = evaluatePublishContextDrift({
            frozen,
            current: { groupId: 1, branch: 'feature/a', flowPath: '_flows/beta/flow.yaml' },
            storeBranch: 'feature/a',
            sessionBranch: 'feature/a',
        });
        expect(flowDrift.hasDrift).toBe(true);
        expect(flowDrift.messageForConfirm).toContain('当前打开的任务已切换');
    });

    it('does not treat initial empty-to-loaded branch establishment as a user switch', () => {
        expect(didWorkbenchContextChange(
            { groupId: 1, branch: '', flowPath: '_flows/a/flow.yaml' },
            { groupId: 1, branch: 'main', flowPath: '_flows/a/flow.yaml' },
        )).toBe(false);

        expect(didWorkbenchContextChange(
            { groupId: 1, branch: 'main', flowPath: '_flows/a/flow.yaml' },
            { groupId: 1, branch: 'feature/x', flowPath: '_flows/a/flow.yaml' },
        )).toBe(true);

        expect(isSameLiveContextKey(
            { groupId: 1, branch: 'main', flowPath: '_flows/a/flow.yaml' },
            { groupId: 1, branch: 'main', flowPath: '_flows/a/flow.yaml' },
        )).toBe(true);
    });
});
