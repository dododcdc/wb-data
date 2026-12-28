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

    it('reads ONLY authoritative pendingDeletions and never guesses bare changedFiles or other fields', () => {
        const barePathsOnly = {
            ...baseStatus(),
            changedFiles: [' Draft.sql', 'D report.sql'],
            deletedFiles: ['_flows/guessed/flow.yaml'],
            changedFlowDetails: [{ path: '_flows/detail-guessed/flow.yaml', status: 'DELETED' }],
        };
        expect(extractPendingDeletionPaths(barePathsOnly)).toEqual([]);

        const authoritative = baseStatus({
            pendingDeletions: ['_flows/a/flow.yaml ', '_flows/a/flow.yaml', '  ', 'scripts/b.sql'],
        });
        expect(extractPendingDeletionPaths(authoritative)).toEqual([
            '_flows/a/flow.yaml',
            'scripts/b.sql',
        ]);

        const mixedTypes = baseStatus({
            pendingDeletions: ['_flows/a/flow.yaml', null, 123, ' scripts/b.sql '] as unknown as string[],
        });
        expect(extractPendingDeletionPaths(mixedTypes)).toEqual([
            '_flows/a/flow.yaml',
            'scripts/b.sql',
        ]);

        expect(extractPendingDeletionPaths(baseStatus({ pendingDeletions: [] }))).toEqual([]);
        expect(extractPendingDeletionPaths(baseStatus())).toEqual([]);
        expect(extractPendingDeletionPaths(null)).toBeDefined();
        expect(extractPendingDeletionPaths(null)).toEqual([]);
    });

    it('builds warning detail only from non-empty warning and remaining deletions, never raw JSON', () => {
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
        expect(buildPushWarningDetail({
            warning: '{"code":502,"error":"upstream"}' as never,
            pendingDeletions: [],
        })).toBe('');
        expect(buildPushWarningDetail({
            warning: '推送已完成，但本地仍有 2 个已删除文件未提交，请及时处理',
            pendingDeletions: ['_flows/a/flow.yaml', '_flows/b/flow.yaml'],
        })).toBe('推送已完成，但本地仍有 2 个已删除文件未提交，请及时处理');
    });
});
