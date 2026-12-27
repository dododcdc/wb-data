import { act, renderHook } from '@testing-library/react';
import { AxiosError } from 'axios';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as offlineApi from '../../../api/offline';
import type { OfflineRepoStatus, PushResult } from '../../../api/offline';
import { clearSelectedOfflineBranch, getSelectedOfflineBranch, setSelectedOfflineBranch } from '../../../utils/offlineBranchStore';
import { useOfflineRepositoryWorkflow } from './useOfflineRepositoryWorkflow';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        commitOfflineRepo: vi.fn(),
        createBranch: vi.fn(),
        getOfflineRepoStatus: vi.fn(),
        getOfflineRepoRemote: vi.fn(),
        listBranches: vi.fn(),
        pushOfflineRepo: vi.fn(),
        rebuildOfflineRepo: vi.fn(),
        switchBranch: vi.fn(),
        syncBranchFromMain: vi.fn(),
    };
});

function makeRepoStatus() {
    return {
        groupId: 1,
        repoPath: '/repo',
        exists: true,
        gitInitialized: true,
        dirty: false,
        ahead: false,
        hasRemote: true,
        hasUpstream: true,
        branch: 'main',
        headCommitId: 'abc',
        headCommitMessage: 'init',
        headCommitAt: '2026-04-23T00:00:00Z',
    };
}

describe('useOfflineRepositoryWorkflow', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        vi.mocked(offlineApi.pushOfflineRepo).mockReset();
        vi.mocked(offlineApi.getOfflineRepoStatus).mockReset();
        vi.mocked(offlineApi.getOfflineRepoRemote).mockReset();
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue(makeRepoStatus());
        clearSelectedOfflineBranch(1);
        clearSelectedOfflineBranch(2);
    });

    afterEach(() => {
        clearSelectedOfflineBranch(1);
        clearSelectedOfflineBranch(2);
    });

    function renderRepositoryWorkflow(showFeedback = vi.fn(), groupId = 1) {
        return renderHook(
            ({ gid }: { gid: number }) => useOfflineRepositoryWorkflow({
                groupId: gid,
                canManageBranches: true,
                hasUnsavedFlowDraft: false,
                showFeedback,
            }),
            { initialProps: { gid: groupId } },
        );
    }

    function deferredRepoPush() {
        let resolve!: (value: PushResult) => void;
        let reject!: (reason?: unknown) => void;
        const promise = new Promise<PushResult>((res, rej) => {
            resolve = res;
            reject = rej;
        });
        return { promise, resolve, reject };
    }

    it('refreshes repository status for the current group', async () => {
        const offlineApi = await import('../../../api/offline');
        const showFeedback = vi.fn();
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue(makeRepoStatus());

        const { result } = renderRepositoryWorkflow(showFeedback);

        await act(async () => {
            await result.current.refreshRepoStatus();
        });

        expect(offlineApi.getOfflineRepoStatus).toHaveBeenCalledWith(1);
        expect(result.current.repoStatus?.branch).toBe('main');
        expect(result.current.repoLoading).toBe(false);
        expect(showFeedback).not.toHaveBeenCalled();
    });

    it('surfaces backend reason when repo commit or push fails with 403 (SIM-015)', async () => {
        const offlineApi = await import('../../../api/offline');
        const AxiosError = (await import('axios')).AxiosError;
        const forbidden = new AxiosError('Forbidden', 'ERR_BAD_REQUEST', undefined, undefined, {
            status: 403,
            statusText: 'Forbidden',
            headers: {},
            config: { headers: {} as never },
            data: { code: 403, message: '当前项目组下无此操作权限: group.settings' },
        });
        vi.mocked(offlineApi.commitOfflineRepo).mockRejectedValue(forbidden);
        vi.mocked(offlineApi.pushOfflineRepo).mockRejectedValue(forbidden);
        const showFeedback = vi.fn();
        const { result } = renderRepositoryWorkflow(showFeedback);

        await act(async () => {
            await result.current.refreshRepoStatus();
        });
        await act(async () => {
            await result.current.commitRepo('test commit');
        });
        expect(showFeedback).toHaveBeenCalledWith({
            tone: 'error',
            title: '仓库提交失败',
            detail: '当前项目组下无此操作权限: group.settings',
        });

        await act(async () => {
            await result.current.refreshRepoStatus();
        });
        await act(async () => {
            await result.current.push();
        });
        expect(showFeedback).toHaveBeenCalledWith({
            tone: 'error',
            title: '推送失败',
            detail: '当前项目组下无此操作权限: group.settings',
        });
    });

    it('pushes and refreshes remote and repository status on success', async () => {
        const offlineApi = await import('../../../api/offline');
        const showFeedback = vi.fn();
        vi.mocked(offlineApi.pushOfflineRepo).mockResolvedValue({
            success: true,
            message: 'pushed',
            remoteUrl: 'https://github.example/team/wb-data-1',
            remoteCreated: false,
            remoteDeleted: false,
        });
        vi.mocked(offlineApi.getOfflineRepoRemote).mockResolvedValue({ hasRemote: true, remoteUrl: 'origin-url' });
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), ahead: false });

        const { result } = renderRepositoryWorkflow(showFeedback);

        await act(async () => {
            await result.current.refreshRepoStatus();
        });
        await act(async () => {
            result.current.setPushDialogOpen(true);
        });
        await act(async () => {
            await result.current.push();
        });

        expect(offlineApi.pushOfflineRepo).toHaveBeenCalledWith(1, expect.objectContaining({ branch: expect.any(String) }));
        expect(offlineApi.getOfflineRepoRemote).toHaveBeenCalledWith(1, { branch: 'main' });
        expect(offlineApi.getOfflineRepoStatus).toHaveBeenLastCalledWith(1, { branch: 'main' });
        expect(result.current.pushDialogOpen).toBe(false);
        expect(result.current.remoteStatus?.hasRemote).toBe(true);
        expect(showFeedback).toHaveBeenCalledWith({ tone: 'success', title: '推送成功', detail: '' });
    });

    it('keeps push dialog open with persistent inline pushError on failure and retry succeeds without reopening', async () => {
        const showFeedback = vi.fn();
        vi.mocked(offlineApi.pushOfflineRepo)
            .mockRejectedValueOnce(new AxiosError('Server Error', 'ERR_BAD_RESPONSE', undefined, undefined, {
                status: 500,
                statusText: 'Internal Server Error',
                headers: {},
                config: {} as never,
                data: { code: 500, message: '远端分支已更新，请先拉取后再推送' },
            }))
            .mockResolvedValueOnce({
                success: true,
                message: 'pushed',
                remoteUrl: 'https://github.example/team/wb-data-1',
                remoteCreated: false,
                remoteDeleted: false,
            });
        vi.mocked(offlineApi.getOfflineRepoRemote).mockResolvedValue({ hasRemote: true, remoteUrl: 'origin-url' });
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue(makeRepoStatus());

        const { result } = renderRepositoryWorkflow(showFeedback);
        await act(async () => {
            await result.current.refreshRepoStatus();
        });
        await act(async () => {
            result.current.setPushDialogOpen(true);
        });

        await act(async () => {
            await result.current.push();
        });

        expect(result.current.pushDialogOpen).toBe(true);
        expect(result.current.pushLoading).toBe(false);
        expect(result.current.pushError).toBe('远端分支已更新，请先拉取后再推送');

        // Closing while not pushing clears stale error
        await act(async () => {
            result.current.setPushDialogOpen(false);
        });
        expect(result.current.pushError).toBeNull();
        await act(async () => {
            await result.current.refreshRepoStatus();
        });
        await act(async () => {
            result.current.setPushDialogOpen(true);
        });

        await act(async () => {
            await result.current.push();
        });

        expect(result.current.pushDialogOpen).toBe(false);
        expect(result.current.pushError).toBeNull();
        expect(offlineApi.pushOfflineRepo).toHaveBeenCalledTimes(2);
        expect(showFeedback).toHaveBeenLastCalledWith({ tone: 'success', title: '推送成功', detail: '' });
    });

    it('blocks closing repo push dialog while push is in flight and shows timeout hint on timeout', async () => {
        let rejectPush!: (reason: unknown) => void;
        const pendingPush = new Promise<never>((_resolve, reject) => { rejectPush = reject; });
        vi.mocked(offlineApi.pushOfflineRepo).mockReturnValueOnce(pendingPush);

        const { result } = renderRepositoryWorkflow();
        await act(async () => {
            await result.current.refreshRepoStatus();
        });
        await act(async () => {
            result.current.setPushDialogOpen(true);
        });

        let pushPromise!: Promise<void>;
        await act(async () => {
            pushPromise = result.current.push();
        });
        expect(result.current.pushLoading).toBe(true);

        await act(async () => {
            result.current.setPushDialogOpen(false);
        });
        expect(result.current.pushDialogOpen).toBe(true);

        await act(async () => {
            rejectPush(new AxiosError('timeout of 90000ms exceeded', 'ECONNABORTED'));
            await pushPromise;
        });

        expect(result.current.pushDialogOpen).toBe(true);
        expect(result.current.pushError).toBe('推送请求超时，远端可能已收到或仍在处理，请先查看分支状态或重试推送');
        expect(result.current.pushLoading).toBe(false);
    });

    it('pins frozen branch for repo push and old group finally never releases new group push lock', async () => {
        setSelectedOfflineBranch(1, 'branch-A');
        vi.mocked(offlineApi.getOfflineRepoStatus).mockImplementation(async (gid: number) => ({ ...makeRepoStatus(), branch: gid === 2 ? 'branch-B' : 'branch-A' }));
        const { result, rerender } = renderRepositoryWorkflow(vi.fn(), 1);
        await act(async () => { await result.current.refreshRepoStatus(); });
        const dOld = deferredRepoPush();
        const dNew = deferredRepoPush();
        vi.mocked(offlineApi.pushOfflineRepo)
            .mockImplementationOnce(() => dOld.promise)
            .mockImplementationOnce(() => dNew.promise);

        await act(async () => { result.current.setPushDialogOpen(true); });
        let pOld!: Promise<void>;
        await act(async () => { pOld = result.current.push(); });

        expect(offlineApi.pushOfflineRepo).toHaveBeenCalledTimes(1);
        expect(offlineApi.pushOfflineRepo).toHaveBeenCalledWith(1, expect.objectContaining({ branch: 'branch-A' }));
        expect(result.current.pushLoading).toBe(true);

        setSelectedOfflineBranch(2, 'branch-B');
        await act(async () => { rerender({ gid: 2 }); });
        await act(async () => { await result.current.refreshRepoStatus(); });
        await act(async () => { result.current.setPushDialogOpen(true); });
        let pNew!: Promise<void>;
        await act(async () => { pNew = result.current.push(); });
        expect(result.current.pushLoading).toBe(true);
        expect(offlineApi.pushOfflineRepo).toHaveBeenCalledTimes(2);

        await act(async () => {
            dOld.reject(new Error('旧组推送晚到失败'));
            await pOld;
        });

        // Old group finally must NOT release new group's lock or set error/loading state.
        expect(result.current.pushLoading).toBe(true);
        await act(async () => { void result.current.push(); });
        expect(offlineApi.pushOfflineRepo).toHaveBeenCalledTimes(2);

        await act(async () => {
            dNew.resolve({
                success: true,
                pushed: true,
                message: 'ok',
                remoteUrl: null,
                remoteCreated: false,
                remoteDeleted: false,
            });
            await pNew;
        });
        expect(result.current.pushLoading).toBe(false);
        expect(result.current.pushDialogOpen).toBe(false);
    });

    it('keeps repo push unlocked with string pushError when backend message is an object', async () => {
        vi.mocked(offlineApi.pushOfflineRepo).mockRejectedValueOnce(new AxiosError('Server Error', 'ERR_BAD_RESPONSE', undefined, undefined, {
            status: 500,
            statusText: 'Internal Server Error',
            headers: {},
            config: {} as never,
            data: { code: 500, message: { detail: 1 } },
        }));

        const { result } = renderRepositoryWorkflow();
        await act(async () => { await result.current.refreshRepoStatus(); });
        await act(async () => { result.current.setPushDialogOpen(true); });
        const settled = result.current.push().then(() => null, (err: unknown) => err);
        let escapedError: unknown = 'unsettled';
        await act(async () => {
            escapedError = await settled;
        });
        expect(escapedError).toBeNull();

        expect(result.current.pushDialogOpen).toBe(true);
        expect(result.current.pushLoading).toBe(false);
        expect(typeof result.current.pushError).toBe('string');
        expect(result.current.pushError!.length).toBeGreaterThan(0);
        expect(result.current.pushError).not.toContain('[object Object]');
    });

    it('keeps last trusted repoStatus on GET failure and drops out-of-order status responses without error toast', async () => {
        const showFeedback = vi.fn();
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValueOnce({
            ...makeRepoStatus(),
            ahead: true,
            dirty: true,
        });
        const { result } = renderRepositoryWorkflow(showFeedback);
        await act(async () => { await result.current.refreshRepoStatus(); });
        expect(result.current.repoStatus?.ahead).toBe(true);
        expect(result.current.repoStatus?.dirty).toBe(true);

        let resolveOld!: (value: OfflineRepoStatus) => void;
        let resolveNew!: (value: OfflineRepoStatus) => void;
        const pOldData = new Promise<OfflineRepoStatus>((res) => { resolveOld = res; });
        const pNewData = new Promise<OfflineRepoStatus>((res) => { resolveNew = res; });
        vi.mocked(offlineApi.getOfflineRepoStatus)
            .mockImplementationOnce(() => pOldData)
            .mockImplementationOnce(() => pNewData);

        let r1!: Promise<void>;
        let r2!: Promise<void>;
        await act(async () => {
            r1 = result.current.refreshRepoStatus();
            r2 = result.current.refreshRepoStatus();
        });
        await act(async () => {
            resolveNew({ ...makeRepoStatus(), ahead: false, dirty: false });
            await r2;
        });
        await act(async () => {
            resolveOld({ ...makeRepoStatus(), ahead: true, dirty: true });
            await r1;
        });
        expect(result.current.repoStatus?.ahead).toBe(false);
        expect(result.current.repoStatus?.dirty).toBe(false);

        vi.mocked(offlineApi.getOfflineRepoStatus).mockRejectedValueOnce(new Error('状态查询暂时失败'));
        await act(async () => { await result.current.refreshRepoStatus(); });
        expect(result.current.repoStatus).not.toBeNull();
        expect(result.current.repoStatus?.ahead).toBe(false);
        expect(showFeedback.mock.calls.some(([p]) => p?.tone === 'error')).toBe(false);
    });

    it('does not overwrite push warning card when background refresh GETs fail afterwards', async () => {
        const showFeedback = vi.fn();
        vi.mocked(offlineApi.pushOfflineRepo).mockResolvedValueOnce({
            success: true,
            pushed: true,
            message: 'ok',
            remoteUrl: null,
            remoteCreated: false,
            remoteDeleted: false,
            warning: '已推送成功，但自动同步触发失败，请稍后手动同步',
        });
        vi.mocked(offlineApi.getOfflineRepoStatus).mockReset();
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValueOnce(makeRepoStatus()).mockRejectedValue(new Error('后台状态查询失败'));
        vi.mocked(offlineApi.getOfflineRepoRemote).mockRejectedValue(new Error('后台远端查询失败'));

        const { result } = renderRepositoryWorkflow(showFeedback);
        await act(async () => { await result.current.refreshRepoStatus(); });
        await act(async () => { result.current.setPushDialogOpen(true); });
        const settled = result.current.push().then(() => null, (err: unknown) => err);
        await act(async () => {
            await settled;
        });

        expect(showFeedback.mock.calls.some(([p]) => p?.tone === 'warning')).toBe(true);
        expect(showFeedback.mock.calls.some(([p]) => p?.tone === 'error')).toBe(false);
        expect(result.current.pushDialogOpen).toBe(false);
        expect(result.current.pushLoading).toBe(false);
    });

    it('allows the first push when the repo has a remote but no upstream yet', async () => {
        const offlineApi = await import('../../../api/offline');
        const showFeedback = vi.fn();
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({
            ...makeRepoStatus(),
            hasRemote: true,
            hasUpstream: false,
            ahead: true,
        });

        const { result } = renderRepositoryWorkflow(showFeedback);

        await act(async () => {
            await result.current.refreshRepoStatus();
        });

        expect(result.current.canPush).toBe(true);
    });

    it('saves the current Flow before committing the repository when requested', async () => {
        const offlineApi = await import('../../../api/offline');
        const showFeedback = vi.fn();
        const saveCurrentFlowBeforeCommit = vi.fn().mockResolvedValue(true);
        const afterCommit = vi.fn().mockResolvedValue(undefined);
        vi.mocked(offlineApi.commitOfflineRepo).mockResolvedValue({ success: true, message: 'repo committed' });
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue(makeRepoStatus());

        const { result } = renderRepositoryWorkflow(showFeedback);

        await act(async () => {
            await result.current.refreshRepoStatus();
        });
        await act(async () => {
            const committed = await result.current.commitRepo('repo commit', {
                saveCurrentFlowBeforeCommit,
                afterCommit,
            });
            expect(committed).toBe(true);
        });

        expect(saveCurrentFlowBeforeCommit).toHaveBeenCalled();
        expect(offlineApi.commitOfflineRepo).toHaveBeenCalledWith(1, 'repo commit', { branch: 'main' });
        expect(afterCommit).toHaveBeenCalled();
        expect(offlineApi.getOfflineRepoStatus).toHaveBeenLastCalledWith(1, { branch: 'main' });
        expect(showFeedback).toHaveBeenCalledWith({ tone: 'success', title: 'repo committed', detail: '' });
    });

    it('opens the rebuild dialog when push reports a deleted remote (HTTP 200 pushed=false remoteDeleted=true)', async () => {
        const offlineApi = await import('../../../api/offline');
        const showFeedback = vi.fn();
        vi.mocked(offlineApi.pushOfflineRepo).mockResolvedValue({
            success: false,
            pushed: false,
            message: '远程仓库已不存在',
            remoteUrl: null,
            remoteCreated: false,
            remoteDeleted: true,
        });

        const { result } = renderRepositoryWorkflow(showFeedback);

        await act(async () => {
            await result.current.refreshRepoStatus();
        });
        await act(async () => {
            result.current.setPushDialogOpen(true);
        });
        await act(async () => {
            await result.current.push();
        });

        expect(result.current.pushDialogOpen).toBe(false);
        expect(result.current.rebuildDialogOpen).toBe(true);
        expect(result.current.pushLoading).toBe(false);
        expect(result.current.pushError).toBeNull();
        expect(showFeedback).not.toHaveBeenCalled();
    });

    it('also normalizes non-2xx error payload carrying structured remoteDeleted=true to rebuild dialog instead of error retry loop', async () => {
        const offlineApi = await import('../../../api/offline');
        const showFeedback = vi.fn();
        vi.mocked(offlineApi.pushOfflineRepo).mockRejectedValueOnce(new AxiosError('Bad Request', 'ERR_BAD_REQUEST', undefined, undefined, {
            status: 400,
            statusText: 'Bad Request',
            headers: {},
            config: {} as never,
            data: { code: 400, message: '远程仓库已不存在', data: { remoteDeleted: true, pushed: false } },
        }));

        const { result } = renderRepositoryWorkflow(showFeedback);
        await act(async () => {
            await result.current.refreshRepoStatus();
        });
        await act(async () => {
            result.current.setPushDialogOpen(true);
        });
        await act(async () => {
            await result.current.push();
        });

        expect(result.current.rebuildDialogOpen).toBe(true);
        expect(result.current.pushDialogOpen).toBe(false);
        expect(result.current.pushLoading).toBe(false);
        expect(result.current.pushError).toBeNull();
        expect(showFeedback.mock.calls.some(([p]) => p?.tone === 'error')).toBe(false);
    });

    it('rebuilds the remote and refreshes statuses on success', async () => {
        const offlineApi = await import('../../../api/offline');
        const showFeedback = vi.fn();
        vi.mocked(offlineApi.rebuildOfflineRepo).mockResolvedValue({
            success: true,
            message: 'rebuilt',
            remoteUrl: 'https://github.example/team/wb-data-1',
            remoteCreated: true,
            remoteDeleted: false,
        });
        vi.mocked(offlineApi.getOfflineRepoRemote).mockResolvedValue({ hasRemote: true, remoteUrl: 'origin-url' });
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue(makeRepoStatus());

        const { result } = renderRepositoryWorkflow(showFeedback);

        await act(async () => {
            result.current.setRebuildDialogOpen(true);
        });
        await act(async () => {
            await result.current.rebuildRemote();
        });

        expect(offlineApi.rebuildOfflineRepo).toHaveBeenCalledWith(1);
        expect(result.current.rebuildDialogOpen).toBe(false);
        expect(result.current.rebuildLoading).toBe(false);
        expect(showFeedback).toHaveBeenCalledWith({ tone: 'success', title: '推送成功', detail: '' });
    });

    it('loads branch list when the branch menu opens', async () => {
        const offlineApi = await import('../../../api/offline');
        const showFeedback = vi.fn();
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue(makeRepoStatus());
        vi.mocked(offlineApi.listBranches).mockResolvedValue({
            branches: [
                { name: 'main', current: true, local: true, remote: true, remoteName: 'origin/main', trackingBranch: 'origin/main' },
                { name: 'dev', current: false, local: true, remote: true, remoteName: 'origin/dev', trackingBranch: 'origin/dev' },
            ],
        });

        const { result } = renderRepositoryWorkflow(showFeedback);

        await act(async () => {
            await result.current.refreshRepoStatus();
        });
        await act(async () => {
            result.current.toggleBranchMenu();
        });

        await act(async () => {
            await Promise.resolve();
        });

        expect(offlineApi.listBranches).toHaveBeenCalledWith(1);
        expect(result.current.branchMenuOpen).toBe(true);
        expect(result.current.branches.map((branch) => branch.name)).toEqual(['main', 'dev']);
    });

    it('returns branch dirty state when branch switch hits a dirty working tree', async () => {
        const offlineApi = await import('../../../api/offline');
        const { AxiosError } = await import('axios');
        const showFeedback = vi.fn();
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue(makeRepoStatus());
        vi.mocked(offlineApi.switchBranch).mockRejectedValue(new AxiosError(
            'dirty',
            undefined,
            undefined,
            undefined,
            {
                status: 409,
                statusText: 'Conflict',
                headers: {},
                config: {} as never,
                data: {
                    data: {
                        changedFlows: ['_flows/example/flow.yaml'],
                        changedFiles: ['_flows/example/flow.yaml'],
                        otherFileCount: 0,
                        changedFlowDetails: [{ path: '_flows/example/flow.yaml', status: 'MODIFIED' }],
                    },
                },
            },
        ));

        const { result } = renderRepositoryWorkflow(showFeedback);

        await act(async () => {
            await result.current.refreshRepoStatus();
        });
        await act(async () => {
            result.current.requestBranchSwitch('dev');
            await Promise.resolve();
        });

        expect(offlineApi.switchBranch).toHaveBeenCalledWith(1, 'dev');
        expect(result.current.branchDirtyState?.changedFlows).toEqual(['_flows/example/flow.yaml']);
        expect(result.current.branchDirtyState?.targetBranch).toBe('dev');
        expect(result.current.branchDirtyDialogOpen).toBe(true);
        expect(result.current.branchMenuOpen).toBe(false);
        expect(showFeedback).not.toHaveBeenCalled();
    });

    it('confirms draft discard before switching branches', async () => {
        const offlineApi = await import('../../../api/offline');
        const showFeedback = vi.fn();
        const discardDraft = vi.fn();
        const afterSwitch = vi.fn();
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue(makeRepoStatus());
        vi.mocked(offlineApi.switchBranch).mockResolvedValue(null);

        const { result } = renderRepositoryWorkflow(showFeedback);

        await act(async () => {
            await result.current.refreshRepoStatus();
        });
        await act(async () => {
            result.current.requestBranchSwitch('dev', {
                hasUnsavedDraft: true,
                discardDraft,
                afterSwitch,
            });
        });

        expect(result.current.discardBranchSwitchOpen).toBe(true);
        expect(offlineApi.switchBranch).not.toHaveBeenCalled();

        await act(async () => {
            result.current.confirmDiscardDraftAndSwitchBranch();
            await Promise.resolve();
        });

        expect(discardDraft).toHaveBeenCalled();
        expect(offlineApi.switchBranch).toHaveBeenCalledWith(1, 'dev');
        expect(getSelectedOfflineBranch(1)).toBe('dev');
        expect(afterSwitch).toHaveBeenCalledWith('dev');
        expect(result.current.discardBranchSwitchOpen).toBe(false);
    });

    it('creates a new branch, persists selection and switches to it', async () => {
        const offlineApi = await import('../../../api/offline');
        const showFeedback = vi.fn();
        const afterSwitch = vi.fn();
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue(makeRepoStatus());
        vi.mocked(offlineApi.createBranch).mockResolvedValue(null);

        const { result } = renderRepositoryWorkflow(showFeedback);
        await act(async () => {
            await result.current.refreshRepoStatus();
        });

        let created = false;
        await act(async () => {
            created = await result.current.createBranchAndSwitch('feature/a', 'main', { afterSwitch });
        });

        expect(created).toBe(true);
        expect(offlineApi.createBranch).toHaveBeenCalledWith(1, 'feature/a', 'main');
        expect(getSelectedOfflineBranch(1)).toBe('feature/a');
        expect(afterSwitch).toHaveBeenCalledWith('feature/a');
        expect(showFeedback).toHaveBeenCalledWith(expect.objectContaining({ tone: 'success', title: '分支已创建并切换' }));
    });

    it('syncs active feature branch from main and opens dirty dialog on 409 dirty error', async () => {
        const { AxiosError } = await import('axios');
        const offlineApi = await import('../../../api/offline');
        const showFeedback = vi.fn();
        const afterSync = vi.fn();
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({
            ...makeRepoStatus(),
            branch: 'feature/a',
        });
        vi.mocked(offlineApi.syncBranchFromMain).mockResolvedValueOnce({
            sourceBranch: 'main',
            targetBranch: 'feature/a',
            upToDate: false,
            headCommitId: 'def456',
            message: '已同步 main 最新改动',
        });

        const { result } = renderRepositoryWorkflow(showFeedback);
        await act(async () => {
            await result.current.refreshRepoStatus();
        });

        await act(async () => {
            await result.current.syncFromMain({ afterSync });
        });

        expect(offlineApi.syncBranchFromMain).toHaveBeenCalledWith(1, 'feature/a');
        expect(afterSync).toHaveBeenCalled();
        expect(showFeedback).toHaveBeenCalledWith(expect.objectContaining({ tone: 'success', title: '已同步 main 最新改动' }));

        vi.mocked(offlineApi.syncBranchFromMain).mockRejectedValueOnce(new AxiosError(
            'Conflict',
            undefined,
            undefined,
            undefined,
            {
                status: 409,
                statusText: 'Conflict',
                headers: {},
                config: {} as never,
                data: {
                    data: {
                        changedFlows: ['_flows/example/flow.yaml'],
                        changedFiles: ['_flows/example/flow.yaml'],
                        otherFileCount: 0,
                        changedFlowDetails: [{ path: '_flows/example/flow.yaml', status: 'MODIFIED' }],
                    },
                },
            },
        ));

        await act(async () => {
            await result.current.syncFromMain({ afterSync });
        });

        expect(result.current.branchDirtyDialogOpen).toBe(true);
        expect(result.current.branchDirtyState?.action).toBe('sync-main');
    });
});
