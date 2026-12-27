import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { AxiosError } from 'axios';
import { afterEach, beforeEach, describe, expect, it, vi, type Mock } from 'vitest';
import {
    getOfflineRepoStatus,
    pushOfflineCurrentFlow,
    type OfflineFlowDocument,
    type OfflineRepoStatus,
    type PushResult,
} from '../../../api/offline';
import { OperationFeedback } from '../../../components/OperationFeedback';
import { useFeedbackStore } from '../../../hooks/useOperationFeedback';
import type { CommitCurrentFlowOptions } from '../draft/useFlowEditingSession';
import { OfflineCommitDialogs, type CommitMode } from './OfflineCommitDialogs';
import { useOfflinePublishWorkflow } from './useOfflinePublishWorkflow';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        pushOfflineCurrentFlow: vi.fn(),
        getOfflineRepoStatus: vi.fn(),
    };
});

type CommitFlowFn = (
    message: string,
    mode: CommitMode,
    options?: CommitCurrentFlowOptions,
) => Promise<boolean>;
type CommitFlowMock = Mock<CommitFlowFn>;

function makeFlowDocument(): OfflineFlowDocument {
    return {
        groupId: 1,
        path: '_flows/demo/flow.yaml',
        flowId: 'demo',
        namespace: 'demo',
        documentHash: 'hash-1',
        documentUpdatedAt: 1,
        runtimeTimezone: 'Asia/Shanghai',
        stages: [{ stageId: 'main', parallel: false, nodes: [] }],
        edges: [],
        layout: {},
    };
}

function makeRepoStatus(overrides: Partial<OfflineRepoStatus> = {}): OfflineRepoStatus {
    return {
        groupId: 1,
        repoPath: '/repo',
        exists: true,
        gitInitialized: true,
        dirty: false,
        ahead: false,
        hasRemote: true,
        hasUpstream: true,
        branch: 'feature/demo',
        headCommitId: 'sha-1',
        headCommitMessage: 'init',
        headCommitAt: '2026-12-27T00:00:00Z',
        ...overrides,
    };
}

function makeFlowPushResult(overrides: Partial<PushResult> = {}): PushResult {
    return {
        success: true,
        message: '当前任务推送成功',
        remoteUrl: 'https://example.com/repo.git',
        remoteCreated: false,
        remoteDeleted: false,
        pushed: true,
        branch: 'feature/demo',
        afterSha: 'sha-2',
        syncTriggered: true,
        warning: null,
        ...overrides,
    };
}

function deferred<T>() {
    let resolve!: (value: T) => void;
    let reject!: (reason?: unknown) => void;
    const promise = new Promise<T>((res, rej) => {
        resolve = res;
        reject = rej;
    });
    return { promise, resolve, reject };
}

function renderPublishHarness(options?: {
    commitCurrentFlow?: CommitFlowMock;
    flowDraftDirty?: boolean;
}) {
    const commitCurrentFlow = options?.commitCurrentFlow ?? vi.fn().mockImplementation(async (
        _message: string,
        _mode: CommitMode,
        commitOptions?: CommitCurrentFlowOptions,
    ) => {
        commitOptions?.onSuccessResult?.({ success: true, message: '当前任务 版本提交成功' });
        return true;
    });
    const refreshRemoteStatus = vi.fn().mockResolvedValue(undefined);
    const refreshRepoStatus = vi.fn().mockResolvedValue(undefined);
    const refreshFlowCommitStatus = vi.fn().mockResolvedValue(undefined);
    const refreshDeployment = vi.fn();

    function Harness() {
        const showFeedback = useFeedbackStore((s) => s.show);
        const wf = useOfflinePublishWorkflow({
            groupId: 1,
            activeFlowPath: '_flows/demo/flow.yaml',
            flowDocument: makeFlowDocument(),
            branchLabel: 'feature/demo',
            isGroupAdmin: true,
            isDirty: Boolean(options?.flowDraftDirty),
            activeRollbackIssues: {},
            validateDocumentForAction: () => true,
            flushDraftNow: vi.fn().mockResolvedValue(true),
            commitCurrentFlow,
            commitRepository: vi.fn().mockResolvedValue(true),
            refreshRemoteStatus,
            refreshRepoStatus,
            refreshFlowCommitStatus,
            refreshDeployment,
            setRebuildDialogOpen: vi.fn(),
            showFeedback,
        });

        return (
            <>
                <button type="button" onClick={wf.handleOpenFlowCommitDialog}>提交当前任务</button>
                <OfflineCommitDialogs
                    flowCommitOpen={wf.flowCommitDialogOpen}
                    repoCommitOpen={wf.repoCommitDialogOpen}
                    commitMessage={wf.commitMessage}
                    committing={wf.committing}
                    flowDraftDirty={Boolean(options?.flowDraftDirty)}
                    flowCommitDirty
                    repoDraftDirty={false}
                    repoDirty={false}
                    onFlowCommitOpenChange={wf.handleFlowCommitDialogOpenChange}
                    onRepoCommitOpenChange={wf.setRepoCommitDialogOpen}
                    onCommitMessageChange={wf.setCommitMessage}
                    onCommitFlow={(mode) => void wf.handleFlowCommit(mode)}
                    onCommitAndPushFlow={(mode) => void wf.handleFlowCommitAndPush(mode)}
                    onCommitRepo={(mode) => void wf.handleRepoCommit(mode)}
                    flowCommitPhase={wf.flowCommitPhase}
                    flowCommitError={wf.flowCommitError}
                    flowCommitPushError={wf.flowCommitPushError}
                    flowCommitRetryTarget={wf.flowCommitRetryTarget}
                    flowPendingDeletions={wf.flowPendingDeletions}
                    flowIncludePendingDeletions={wf.flowIncludePendingDeletions}
                    onFlowIncludePendingDeletionsChange={wf.setFlowIncludePendingDeletions}
                    onRetryFlowPush={() => void wf.handleRetryFlowPush()}
                />
                <OperationFeedback />
            </>
        );
    }

    render(<Harness />);
    return { commitCurrentFlow, refreshRemoteStatus, refreshRepoStatus, refreshFlowCommitStatus, refreshDeployment };
}

async function openFlowCommitDialogAndFill(message = '更新任务配置') {
    fireEvent.click(screen.getByRole('button', { name: '提交当前任务' }));
    const dialog = await screen.findByRole('dialog', { name: '提交改动' });
    fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: message } });
    return dialog;
}

describe('useOfflinePublishWorkflow commit-and-push dialog states', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        useFeedbackStore.setState({ current: null, timerId: null });
        vi.mocked(pushOfflineCurrentFlow).mockReset();
        vi.mocked(getOfflineRepoStatus).mockReset().mockResolvedValue(makeRepoStatus());
    });

    afterEach(() => {
        cleanup();
        useFeedbackStore.getState().dismiss();
    });

    it('keeps dialog open without fake success toast while push is pending, blocks Esc, closes and refreshes only after pushed=true', async () => {
        const pushDeferred = deferred<PushResult>();
        vi.mocked(pushOfflineCurrentFlow).mockReturnValueOnce(pushDeferred.promise);
        const spies = renderPublishHarness();

        const dialog = await openFlowCommitDialogAndFill('更新 cron');
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        await screen.findByText('本地提交已完成，正在推送到远端…');
        expect(screen.getByRole('dialog', { name: '提交改动' })).toBeTruthy();
        expect((within(dialog).getByRole('button', { name: '推送中…' }) as HTMLButtonElement).disabled).toBe(true);
        expect(within(dialog).queryByRole('button', { name: '关闭' })).toBeNull();
        // Commit success alone must not emit any success toast
        expect(useFeedbackStore.getState().current).toBeNull();
        expect(screen.queryByText(/版本提交成功/)).toBeNull();

        fireEvent.keyDown(document.body, { key: 'Escape', code: 'Escape' });
        expect(screen.getByRole('dialog', { name: '提交改动' })).toBeTruthy();

        await act(async () => {
            pushDeferred.resolve(makeFlowPushResult({ pushed: true, branch: 'feature/demo' }));
            await pushDeferred.promise;
        });

        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
        });
        expect(screen.getByText('已推送到远端分支 feature/demo')).toBeTruthy();
        expect(spies.refreshRemoteStatus).toHaveBeenCalled();
        expect(spies.refreshRepoStatus).toHaveBeenCalled();
        expect(spies.refreshFlowCommitStatus).toHaveBeenCalled();
        expect(spies.refreshDeployment).toHaveBeenCalled();
        expect(spies.commitCurrentFlow).toHaveBeenCalledTimes(1);
        expect(pushOfflineCurrentFlow).toHaveBeenCalledTimes(1);
        expect(pushOfflineCurrentFlow).toHaveBeenCalledWith(1, '_flows/demo/flow.yaml');
    });

    it('keeps dialog open on push rejection with persistent inline alert and retries push only (never re-commits)', async () => {
        const reason = '远端仓库连接失败：远端返回 502 Bad Gateway，请稍后重试推送';
        const longTail = '。请确认远端服务与网络链路可用后点击重试推送'.repeat(8);
        const pushError = new AxiosError('Bad Gateway', 'ERR_BAD_RESPONSE', undefined, undefined, {
            status: 502,
            statusText: 'Bad Gateway',
            headers: {},
            config: {} as never,
            data: { code: 502, message: `${reason}${longTail}` },
        });
        vi.mocked(pushOfflineCurrentFlow)
            .mockRejectedValueOnce(pushError)
            .mockResolvedValueOnce(makeFlowPushResult({ pushed: true }));

        const spies = renderPublishHarness();
        const dialog = await openFlowCommitDialogAndFill();
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        const alertBlock = await within(dialog).findByRole('alert');
        expect(alertBlock.textContent).toContain('已提交，但推送失败');
        expect(alertBlock.textContent).toContain(reason);
        expect(alertBlock.textContent).toContain(longTail.trim());
        expect(alertBlock.textContent).not.toContain('"code":502');
        expect(screen.getByRole('dialog', { name: '提交改动' })).toBeTruthy();
        expect(within(dialog).getByRole('button', { name: '重试推送' })).toBeTruthy();
        expect(within(dialog).queryByRole('button', { name: '提交并推送' })).toBeNull();
        expect(within(dialog).queryByRole('button', { name: '保存并提交' })).toBeNull();

        // Allow closing deliberately via footer 关闭 too — but first retry to success.
        const footer = dialog.querySelector('.dialog-footer') as HTMLElement;
        expect(within(footer).getByRole('button', { name: '关闭' })).toBeTruthy();

        fireEvent.click(within(dialog).getByRole('button', { name: '重试推送' }));

        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
        });
        expect(pushOfflineCurrentFlow).toHaveBeenCalledTimes(2);
        expect(spies.commitCurrentFlow).toHaveBeenCalledTimes(1);
    });

    it('treats pushed=false on HTTP 200 as failure and lets user close dialog via 关闭', async () => {
        vi.mocked(pushOfflineCurrentFlow).mockResolvedValueOnce(makeFlowPushResult({
            success: false,
            pushed: false,
            message: '远端分支存在新提交，本次推送未生效到远端',
        }));
        renderPublishHarness();
        const dialog = await openFlowCommitDialogAndFill();
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        const alertBlock = await within(dialog).findByRole('alert');
        expect(alertBlock.textContent).toContain('远端分支存在新提交，本次推送未生效到远端');

        const footer = dialog.querySelector('.dialog-footer') as HTMLElement;
        fireEvent.click(within(footer).getByRole('button', { name: '关闭' }));
        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
        });
        expect(vi.mocked(pushOfflineCurrentFlow)).toHaveBeenCalledTimes(1);
    });

    it('shows explicit timeout guidance inline when push request times out', async () => {
        vi.mocked(pushOfflineCurrentFlow).mockRejectedValueOnce(
            new AxiosError('timeout of 90000ms exceeded', 'ECONNABORTED'),
        );
        renderPublishHarness();
        const dialog = await openFlowCommitDialogAndFill();
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        const alertBlock = await within(dialog).findByRole('alert');
        expect(alertBlock.textContent).toContain(
            '推送请求超时，远端可能已收到或仍在处理，请先查看分支状态或重试推送',
        );
        expect(screen.getByRole('button', { name: '重试推送' })).toBeTruthy();
    });

    it('shows 提交失败 inline when stage-1 commit fails and offers 重新提交并推送 instead of 重试推送', async () => {
        const commitMock = vi.fn()
            .mockRejectedValueOnce(new AxiosError('Conflict', 'ERR_BAD_REQUEST', undefined, undefined, {
                status: 409,
                statusText: 'Conflict',
                headers: {},
                config: {} as never,
                data: { code: 409, message: '当前任务存在未解决的冲突改动，请先处理后再提交' },
            }))
            .mockImplementationOnce(async (_m: string, _mode: CommitMode, opts?: CommitCurrentFlowOptions) => {
                opts?.onSuccessResult?.({ success: true, message: '提交成功' });
                return true;
            });
        vi.mocked(pushOfflineCurrentFlow).mockResolvedValueOnce(makeFlowPushResult({ pushed: true }));
        renderPublishHarness({ commitCurrentFlow: commitMock });

        const dialog = await openFlowCommitDialogAndFill();
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        const alertBlock = await within(dialog).findByRole('alert');
        expect(alertBlock.textContent).toContain('提交失败');
        expect(alertBlock.textContent).toContain('当前任务存在未解决的冲突改动，请先处理后再提交');
        expect(within(dialog).queryByRole('button', { name: '重试推送' })).toBeNull();
        expect(pushOfflineCurrentFlow).not.toHaveBeenCalled();

        fireEvent.click(within(dialog).getByRole('button', { name: '重新提交并推送' }));
        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
        });
        expect(commitMock).toHaveBeenCalledTimes(2);
        expect(pushOfflineCurrentFlow).toHaveBeenCalledTimes(1);
    });

    it('shows persistent warning feedback with branch push info when warning is non-empty and syncTriggered=false, never claiming 已发布生效', async () => {
        vi.mocked(pushOfflineCurrentFlow).mockResolvedValueOnce(makeFlowPushResult({
            pushed: true,
            syncTriggered: false,
            warning: '已推送到远端，但自动同步触发失败，请稍后手动同步',
        }));
        renderPublishHarness();

        const dialog = await openFlowCommitDialogAndFill();
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
        });
        const toast = screen.getByRole('alert');
        expect(toast.getAttribute('data-tone')).toBe('warning');
        expect(toast.textContent).toContain('已推送到远端分支 feature/demo');
        expect(toast.textContent).toContain('自动同步触发失败');
        expect(useFeedbackStore.getState().timerId).toBeNull();
        expect(document.body.textContent).not.toContain('已发布生效');
        expect(document.body.textContent).not.toContain('已生效');

        fireEvent.click(within(toast).getByRole('button', { name: '知道了' }));
        expect(useFeedbackStore.getState().current).toBeNull();
    });

    it('treats pushed=true with syncTriggered=false and warning=null as normal success without persistent warning card', async () => {
        vi.mocked(pushOfflineCurrentFlow).mockResolvedValueOnce(makeFlowPushResult({
            pushed: true,
            syncTriggered: false,
            warning: null,
        }));
        renderPublishHarness();

        const dialog = await openFlowCommitDialogAndFill();
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
        });
        expect(screen.queryByRole('alert')).toBeNull();
        expect(document.querySelector('section[data-tone="warning"]')).toBeNull();
        const toast = screen.getByRole('status');
        expect(toast.getAttribute('data-tone')).toBe('success');
        expect(toast.textContent).toContain('已推送到远端分支 feature/demo');
        expect(toast.textContent).not.toContain('自动同步未触发');
        expect(useFeedbackStore.getState().timerId).not.toBeNull();
        expect(document.body.textContent).not.toContain('已发布生效');
        expect(document.body.textContent).not.toContain('已生效');
    });

    it('falls back to legacy success field when pushed is omitted in push response', async () => {
        vi.mocked(pushOfflineCurrentFlow).mockResolvedValueOnce({
            success: true,
            message: '当前任务推送成功',
            remoteUrl: null,
            remoteCreated: false,
            remoteDeleted: false,
        });
        renderPublishHarness();
        const dialog = await openFlowCommitDialogAndFill();
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
        });
        expect(screen.getByText('已推送到远端分支 feature/demo')).toBeTruthy();
    });
});

describe('useOfflinePublishWorkflow pending deletions scope transparency', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        useFeedbackStore.setState({ current: null, timerId: null });
        vi.mocked(pushOfflineCurrentFlow).mockReset();
        vi.mocked(getOfflineRepoStatus).mockReset();
        vi.mocked(pushOfflineCurrentFlow).mockResolvedValue(makeFlowPushResult({ pushed: true }));
    });

    afterEach(() => {
        cleanup();
        useFeedbackStore.getState().dismiss();
    });

    it('shows deletion count and paths with checkbox default checked and passes includePendingDeletions=true', async () => {
        const deleted = ['_flows/旧任务/flow.yaml', 'scripts/旧任务/query.sql'];
        vi.mocked(getOfflineRepoStatus).mockResolvedValue(makeRepoStatus({ dirty: true, pendingDeletions: deleted }));
        const spies = renderPublishHarness();

        const dialog = await openFlowCommitDialogAndFill();
        await within(dialog).findByText('检测到本地有 2 个已删除文件');
        for (const path of deleted) {
            expect(within(dialog).getByText(path).getAttribute('title')).toBe(path);
        }
        const checkbox = within(dialog).getByRole('checkbox', { name: '一并提交这些已删除的文件' }) as HTMLInputElement;
        expect(checkbox.checked).toBe(true);
        expect(within(dialog).getByText(/勾选后推送会同步删除远端对应文件；不勾选这些删除会留在本地/)).toBeTruthy();

        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));
        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
        });
        expect(spies.commitCurrentFlow.mock.calls[0]?.[2]).toMatchObject({ includePendingDeletions: true });
    });

    it('passes includePendingDeletions=false when unchecked and reports remaining pendingDeletions after commit', async () => {
        vi.mocked(getOfflineRepoStatus).mockResolvedValue(makeRepoStatus({
            dirty: true,
            pendingDeletions: ['scripts/旧任务/query.sql'],
        }));
        const commitMock: CommitFlowMock = vi.fn<CommitFlowFn>().mockImplementation(async (
            _m: string,
            _mode: CommitMode,
            opts?: CommitCurrentFlowOptions,
        ) => {
            opts?.onSuccessResult?.({
                success: true,
                message: '当前任务提交成功',
                pendingDeletions: ['scripts/旧任务/query.sql'],
            });
            return true;
        });
        renderPublishHarness({ commitCurrentFlow: commitMock });

        const dialog = await openFlowCommitDialogAndFill();
        const checkbox = await within(dialog).findByRole('checkbox', { name: '一并提交这些已删除的文件' }) as HTMLInputElement;
        fireEvent.click(checkbox);
        expect(checkbox.checked).toBe(false);

        fireEvent.click(within(dialog).getByRole('button', { name: '提交' }));

        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
        });
        expect(commitMock.mock.calls[0]?.[2]).toMatchObject({ includePendingDeletions: false });
        expect(screen.getByRole('alert').textContent).toContain('仍有 1 个已删除文件未提交');
    });

    it('does not render deletion block when repo status has no deletion details', async () => {
        vi.mocked(getOfflineRepoStatus).mockResolvedValue(makeRepoStatus({ dirty: true }));
        renderPublishHarness();
        const dialog = await openFlowCommitDialogAndFill();
        await act(async () => {
            await Promise.resolve();
        });

        expect(within(dialog).queryByText(/检测到本地有/)).toBeNull();
        expect(within(dialog).queryByRole('checkbox', { name: '一并提交这些已删除的文件' })).toBeNull();
    });

    it('supports scrolling long deletion lists (>5) without unbounded rows and extracts DELETED change details', async () => {
        const changedFlowDetails = Array.from({ length: 8 }, (_, i) => ({
            path: `_flows/非常长的任务目录名称用于测试路径截断场景_${i}/flow.yaml`,
            status: 'DELETED' as const,
        }));
        vi.mocked(getOfflineRepoStatus).mockResolvedValue(makeRepoStatus({
            dirty: true,
            changedFlowDetails,
        }));
        renderPublishHarness();
        const dialog = await openFlowCommitDialogAndFill();

        await within(dialog).findByText('检测到本地有 8 个已删除文件');
        const list = within(dialog).getByRole('list', { name: '本地已删除文件列表' });
        const items = within(list).getAllByRole('listitem');
        expect(items).toHaveLength(8);
        expect(items[0].getAttribute('title')).toBe(changedFlowDetails[0].path);
    });
});
