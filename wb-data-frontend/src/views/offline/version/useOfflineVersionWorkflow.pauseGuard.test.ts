import { act, renderHook } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import type { VersionSelection } from './OfflineVersionCompareDialog';
import { useOfflineVersionWorkflow } from './useOfflineVersionWorkflow';

const WORKTREE_SELECTION: VersionSelection = { revision: 'WORKTREE', label: '当前工作区' };
const COMMIT_SELECTION: VersionSelection = { revision: 'rev1111', label: 'rev1111' };

function makeParams(draftPersistencePaused: boolean) {
    return {
        groupId: 4,
        activeFlowPath: '_flows/demo/flow.yaml',
        flowDocument: null,
        draftSession: null,
        canWrite: true,
        savingFlow: false,
        isDirty: false,
        flowCommitDirty: false,
        flushPendingDraftIfDirty: vi.fn().mockResolvedValue(true),
        applyFlowDocumentPayload: vi.fn(),
        loadScheduleSnapshot: vi.fn().mockResolvedValue(undefined),
        refreshRepoStatus: vi.fn().mockResolvedValue(undefined),
        refreshFlowCommitStatus: vi.fn().mockResolvedValue(undefined),
        onSwitchToDevMode: vi.fn(),
        showFeedback: vi.fn(),
        showSuccess: vi.fn(),
        draftPersistencePaused,
    };
}

describe('useOfflineVersionWorkflow draft persistence pause guard', () => {
    it('blocks the worktree comparison and reports the rename-in-progress hint while persistence is paused', async () => {
        const params = makeParams(true);
        const { result } = renderHook(() => useOfflineVersionWorkflow(params));

        await act(async () => {
            await result.current.handleCompareVersions(COMMIT_SELECTION, WORKTREE_SELECTION);
        });

        expect(params.flushPendingDraftIfDirty).not.toHaveBeenCalled();
        expect(result.current.versionCompare).toBeNull();
        expect(params.showFeedback).toHaveBeenCalledTimes(1);
        expect(params.showFeedback).toHaveBeenCalledWith(expect.objectContaining({
            tone: 'info',
            title: '任务正在重命名，请稍后',
        }));
    });

    it('blocks a commit-to-commit comparison and reports the rename hint while persistence is paused', async () => {
        const params = makeParams(true);
        const { result } = renderHook(() => useOfflineVersionWorkflow(params));

        await act(async () => {
            await result.current.handleCompareVersions(COMMIT_SELECTION, {
                revision: 'rev2222',
                label: 'rev2222',
            });
        });

        expect(params.flushPendingDraftIfDirty).not.toHaveBeenCalled();
        expect(result.current.versionCompare).toBeNull();
        expect(params.showFeedback).toHaveBeenCalledWith(expect.objectContaining({
            tone: 'info',
            title: '任务正在重命名，请稍后',
        }));
    });

    it('reports a failed flush instead of the rename hint when persistence is not paused', async () => {
        const params = makeParams(false);
        params.flushPendingDraftIfDirty = vi.fn().mockResolvedValue(false);
        const { result } = renderHook(() => useOfflineVersionWorkflow(params));

        await act(async () => {
            await result.current.handleCompareVersions(COMMIT_SELECTION, WORKTREE_SELECTION);
        });

        expect(params.flushPendingDraftIfDirty).toHaveBeenCalledTimes(1);
        expect(result.current.versionCompare).toBeNull();
        expect(params.showFeedback).not.toHaveBeenCalled();
    });

    it('opens the comparison after a successful flush when persistence is not paused', async () => {
        const params = makeParams(false);
        const { result } = renderHook(() => useOfflineVersionWorkflow(params));

        await act(async () => {
            await result.current.handleCompareVersions(COMMIT_SELECTION, WORKTREE_SELECTION);
        });

        expect(params.flushPendingDraftIfDirty).toHaveBeenCalledTimes(1);
        expect(result.current.versionCompare?.open).toBe(true);
        expect(result.current.versionCompare?.base).toEqual(COMMIT_SELECTION);
        expect(result.current.versionCompare?.target).toEqual(WORKTREE_SELECTION);
        expect(params.showFeedback).not.toHaveBeenCalled();
    });

    it('refuses to flush the worktree draft while persistence is paused', async () => {
        const params = makeParams(true);
        const { result } = renderHook(() => useOfflineVersionWorkflow(params));

        let flushed = true;
        await act(async () => {
            flushed = await result.current.ensureWorktreeFlushed();
        });

        expect(flushed).toBe(false);
        expect(params.flushPendingDraftIfDirty).not.toHaveBeenCalled();
    });

    it('flushes the worktree draft while persistence is not paused', async () => {
        const params = makeParams(false);
        const { result } = renderHook(() => useOfflineVersionWorkflow(params));

        let flushed = false;
        await act(async () => {
            flushed = await result.current.ensureWorktreeFlushed();
        });

        expect(flushed).toBe(true);
        expect(params.flushPendingDraftIfDirty).toHaveBeenCalledTimes(1);
    });
});
