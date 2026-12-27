import { describe, expect, it } from 'vitest';
import type { OfflineRepoStatus } from '../../../api/offline';
import {
    buildPushWarningDetail,
    extractPendingDeletionPaths,
    isPushResultSuccessful,
} from './pushFeedback';

function baseStatus(overrides: Partial<OfflineRepoStatus> = {}): OfflineRepoStatus {
    return {
        groupId: 1,
        repoPath: '/repo',
        exists: true,
        gitInitialized: true,
        dirty: true,
        ahead: false,
        hasRemote: true,
        hasUpstream: true,
        branch: 'main',
        headCommitId: 'abc',
        headCommitMessage: 'init',
        headCommitAt: '2026-12-27T00:00:00Z',
        ...overrides,
    };
}

describe('pushFeedback helpers', () => {
    it('prefers pushed flag and falls back to legacy success', () => {
        expect(isPushResultSuccessful({ pushed: false, success: true })).toBe(false);
        expect(isPushResultSuccessful({ pushed: true, success: false })).toBe(true);
        expect(isPushResultSuccessful({ success: true })).toBe(true);
        expect(isPushResultSuccessful({ success: false })).toBe(false);
        expect(isPushResultSuccessful(undefined)).toBe(false);
    });

    it('extracts deduplicated deletion paths from supported optional fields and porcelain entries', () => {
        const status = baseStatus({
            pendingDeletions: ['_flows/a/flow.yaml'],
            deletedFiles: ['_flows/a/flow.yaml', 'scripts/a/run.sql'],
            changedFlowDetails: [
                { path: '_flows/b/flow.yaml', status: 'DELETED' },
                { path: '_flows/c/flow.yaml', status: 'MODIFIED' },
            ],
            changedFiles: [' D scripts/d/run.sql', ' M scripts/e/run.sql'],
        });

        expect(extractPendingDeletionPaths(status)).toEqual([
            '_flows/a/flow.yaml',
            'scripts/a/run.sql',
            '_flows/b/flow.yaml',
            'scripts/d/run.sql',
        ]);
        expect(extractPendingDeletionPaths(baseStatus({ dirty: true }))).toEqual([]);
        expect(extractPendingDeletionPaths(null)).toEqual([]);
    });

    it('builds warning detail only from non-empty warning and remaining deletions', () => {
        expect(buildPushWarningDetail({
            warning: '自动同步触发失败',
            syncTriggered: false,
            pendingDeletions: ['_flows/a/flow.yaml'],
        })).toBe('自动同步触发失败；仍有 1 个已删除文件未提交，可在仓库提交中一并处理');
        expect(buildPushWarningDetail({ warning: null, syncTriggered: false, pendingDeletions: [] })).toBe('');
        expect(buildPushWarningDetail({ warning: null, syncTriggered: true, pendingDeletions: [] })).toBe('');
        expect(buildPushWarningDetail({
            warning: null,
            syncTriggered: false,
            pendingDeletions: ['_flows/a/flow.yaml'],
        })).toBe('仍有 1 个已删除文件未提交，可在仓库提交中一并处理');
    });
});
