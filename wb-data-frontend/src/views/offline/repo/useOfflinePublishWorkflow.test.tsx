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
import { clearSelectedOfflineBranch, setSelectedOfflineBranch } from '../../../utils/offlineBranchStore';
import type { CommitCurrentFlowOptions } from '../draft/useFlowEditingSession';
import { OfflineCommitDialogs, type CommitMode } from './OfflineCommitDialogs';
import { OfflineFlowPushDialog } from './OfflineFlowPushDialog';
import { useOfflinePublishWorkflow } from './useOfflinePublishWorkflow';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        pushOfflineCurrentFlow: vi.fn(),
        getOfflineRepoStatus: vi.fn(),
    };
});

const errorSpies = vi.hoisted(() => ({
    getPushErrorMessage: vi.fn(),
    getUserFacingErrorMessage: vi.fn(),
    realPush: null as null | ((error: unknown, fallback?: string) => string),
    realUserFacing: null as null | ((error: unknown, fallback: string) => string),
}));

vi.mock('../../../utils/error', async () => {
    const actual = await vi.importActual<typeof import('../../../utils/error')>('../../../utils/error');
    errorSpies.realPush = actual.getPushErrorMessage;
    errorSpies.realUserFacing = actual.getUserFacingErrorMessage;
    return {
        ...actual,
        getPushErrorMessage: errorSpies.getPushErrorMessage,
        getUserFacingErrorMessage: errorSpies.getUserFacingErrorMessage,
    };
});

type CommitFlowFn = (
    message: string,
    mode: CommitMode,
    options?: CommitCurrentFlowOptions,
) => Promise<boolean>;
type CommitFlowMock = Mock<CommitFlowFn>;
type PublishWorkflow = ReturnType<typeof useOfflinePublishWorkflow>;

function makeFlowDocument(path = '_flows/demo/flow.yaml'): OfflineFlowDocument {
    return {
        groupId: 1,
        path,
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
        pendingDeletions: [],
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

interface HarnessProps {
    groupId?: number;
    activeFlowPath?: string | null;
    branchLabel?: string;
    commitCurrentFlow?: CommitFlowMock;
    flowDraftDirty?: boolean;
    standaloneHasUncommitted?: boolean;
    isGroupAdmin?: boolean;
}

function renderPublishHarness(options: HarnessProps = {}) {
    const defaultCommitMock: CommitFlowMock = vi.fn<CommitFlowFn>().mockImplementation(async (
        _message: string,
        _mode: CommitMode,
        commitOptions?: CommitCurrentFlowOptions,
    ) => {
        commitOptions?.onSuccessResult?.({ success: true, message: '当前任务 版本提交成功' });
        return true;
    });
    const commitCurrentFlow = options.commitCurrentFlow ?? defaultCommitMock;
    const refreshRemoteStatus = vi.fn<() => Promise<void>>().mockResolvedValue(undefined);
    const refreshRepoStatus = vi.fn<() => Promise<void>>().mockResolvedValue(undefined);
    const refreshFlowCommitStatus = vi.fn<() => Promise<void>>().mockResolvedValue(undefined);
    const refreshDeployment = vi.fn();
    const setRebuildDialogOpen = vi.fn();
    const wfRef: { current: PublishWorkflow | null } = { current: null };

    function Harness(props: HarnessProps) {
        const showFeedback = useFeedbackStore((s) => s.show);
        const gid = props.groupId ?? 1;
        const flowPath = props.activeFlowPath === undefined ? '_flows/demo/flow.yaml' : props.activeFlowPath;
        const branch = props.branchLabel ?? 'feature/demo';
        const wf = useOfflinePublishWorkflow({
            groupId: gid,
            activeFlowPath: flowPath,
            flowDocument: flowPath ? makeFlowDocument(flowPath) : null,
            branchLabel: branch,
            currentBranch: branch,
            isGroupAdmin: props.isGroupAdmin ?? true,
            isDirty: Boolean(props.flowDraftDirty),
            activeRollbackIssues: {},
            validateDocumentForAction: () => true,
            flushDraftNow: vi.fn().mockResolvedValue(true),
            commitCurrentFlow: props.commitCurrentFlow ?? commitCurrentFlow,
            commitRepository: vi.fn().mockResolvedValue(true),
            refreshRemoteStatus,
            refreshRepoStatus,
            refreshFlowCommitStatus,
            refreshDeployment,
            setRebuildDialogOpen,
            showFeedback,
        });
        wfRef.current = wf;

        return (
            <>
                <button type="button" onClick={wf.handleOpenFlowCommitDialog}>提交当前任务</button>
                <button type="button" onClick={() => wf.setFlowPushDialogOpen(true)}>打开独立推送</button>
                <OfflineCommitDialogs
                    flowCommitOpen={wf.flowCommitDialogOpen}
                    repoCommitOpen={wf.repoCommitDialogOpen}
                    commitMessage={wf.commitMessage}
                    committing={wf.committing}
                    flowDraftDirty={Boolean(props.flowDraftDirty)}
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
                    flowDeletionProbeState={wf.flowDeletionProbeState}
                    onRetryDeletionProbe={wf.retryFlowDeletionProbe}
                    flowRetryBlockedReason={wf.flowRetryBlockedReason}
                    onRetryFlowCommit={() => wf.handleRetryFlowCommit()}
                    flowFrozenIncludeDeletions={wf.flowFrozenIncludeDeletions}
                />
                <OfflineFlowPushDialog
                    open={wf.flowPushDialogOpen}
                    flowLabel="demo"
                    branchLabel={branch}
                    hasUncommittedChanges={Boolean(props.standaloneHasUncommitted)}
                    pushing={wf.pushingFlow}
                    errorMessage={wf.flowPushDialogError}
                    onClose={() => wf.handleFlowPushDialogOpenChange(false)}
                    onConfirmPush={() => void wf.handleConfirmPushCurrentFlow()}
                />
                <OperationFeedback />
            </>
        );
    }

    const initialProps: HarnessProps = { ...options };
    const view = render(<Harness {...initialProps} />);

    return {
        commitCurrentFlow: options.commitCurrentFlow ?? commitCurrentFlow,
        refreshRemoteStatus,
        refreshRepoStatus,
        refreshFlowCommitStatus,
        refreshDeployment,
        setRebuildDialogOpen,
        wfRef,
        updateHarness: (next: Partial<HarnessProps>) => {
            view.rerender(<Harness {...initialProps} {...next} />);
        },
        unmount: () => view.unmount(),
    };
}

async function openFlowCommitDialogAndFill(message = '更新任务配置') {
    fireEvent.click(screen.getByRole('button', { name: '提交当前任务' }));
    const dialog = await screen.findByRole('dialog', { name: '提交改动' });
    fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: message } });
    await waitFor(() => {
        const btn = within(dialog).getByRole('button', { name: /^(保存、提交并推送|提交并推送)$/ }) as HTMLButtonElement;
        expect(btn.disabled).toBe(false);
    });
    return dialog;
}

function resetCommonMocks() {
    vi.clearAllMocks();
    clearSelectedOfflineBranch(1);
    useFeedbackStore.setState({ current: null, timerId: null });
    errorSpies.getPushErrorMessage.mockReset().mockImplementation(errorSpies.realPush!);
    errorSpies.getUserFacingErrorMessage.mockReset().mockImplementation(errorSpies.realUserFacing!);
    vi.mocked(pushOfflineCurrentFlow).mockReset().mockResolvedValue(makeFlowPushResult({ pushed: true }));
    vi.mocked(getOfflineRepoStatus).mockReset().mockResolvedValue(makeRepoStatus());
}

describe('useOfflinePublishWorkflow commit-and-push dialog states', () => {
    beforeEach(resetCommonMocks);

    afterEach(() => {
        cleanup();
        clearSelectedOfflineBranch(1);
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
        expect(pushOfflineCurrentFlow).toHaveBeenCalledWith(1, '_flows/demo/flow.yaml', expect.objectContaining({ branch: 'feature/demo' }));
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
        expect(toast.getAttribute('role')).toBe('alert');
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
    beforeEach(resetCommonMocks);

    afterEach(() => {
        cleanup();
        clearSelectedOfflineBranch(1);
        useFeedbackStore.getState().dismiss();
    });

    it('shows deletion count and paths with checkbox default checked and passes includePendingDeletions=true', async () => {
        const deleted = ['_flows/旧任务/flow.yaml', 'scripts/旧任务/query.sql'];
        vi.mocked(getOfflineRepoStatus).mockResolvedValue(makeRepoStatus({ dirty: true, pendingDeletions: deleted }));
        const spies = renderPublishHarness();

        const dialog = await openFlowCommitDialogAndFill();
        await within(dialog).findByText('检测到本地有 2 个已删除文件');
        expect(within(dialog).getByText(/涉及文件路径详情/)).toBeTruthy();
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

    it('supports scrolling long authoritative pendingDeletions lists (>5) without unbounded rows', async () => {
        const paths = Array.from({ length: 8 }, (_, i) => `_flows/非常长的任务目录名称用于测试路径截断场景_${i}/flow.yaml`);
        vi.mocked(getOfflineRepoStatus).mockResolvedValue(makeRepoStatus({ dirty: true, pendingDeletions: paths }));
        renderPublishHarness();
        const dialog = await openFlowCommitDialogAndFill();

        await within(dialog).findByText('检测到本地有 8 个已删除文件');
        const list = within(dialog).getByRole('list', { name: '本地已删除文件列表' });
        const items = within(list).getAllByRole('listitem');
        expect(items).toHaveLength(8);
        expect(items[0].getAttribute('title')).toBe(paths[0]);
    });
});

describe('P0-1 deletion probe three states prevent blind deletion commits', () => {
    beforeEach(() => {
        resetCommonMocks();
        vi.mocked(pushOfflineCurrentFlow).mockResolvedValue(makeFlowPushResult({ pushed: true }));
    });

    afterEach(() => {
        cleanup();
        clearSelectedOfflineBranch(1);
        useFeedbackStore.getState().dismiss();
    });

    it('P0-1a: loading state shows checking hint, disables both submit buttons and blocks direct submit calls', async () => {
        const slowProbe = deferred<OfflineRepoStatus>();
        vi.mocked(getOfflineRepoStatus).mockReturnValueOnce(slowProbe.promise);
        const spies = renderPublishHarness();

        fireEvent.click(screen.getByRole('button', { name: '提交当前任务' }));
        const dialog = await screen.findByRole('dialog', { name: '提交改动' });
        await within(dialog).findByText('正在检查未提交的删除文件…');
        fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: '探测中不可提交' } });

        expect((within(dialog).getByRole('button', { name: '提交' }) as HTMLButtonElement).disabled).toBe(true);
        expect((within(dialog).getByRole('button', { name: '提交并推送' }) as HTMLButtonElement).disabled).toBe(true);
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));
        await act(async () => {
            await spies.wfRef.current!.handleFlowCommitAndPush('saved-only');
            await spies.wfRef.current!.handleFlowCommit('saved-only');
        });
        expect(spies.commitCurrentFlow).not.toHaveBeenCalled();
        expect(pushOfflineCurrentFlow).not.toHaveBeenCalled();

        await act(async () => {
            slowProbe.resolve(makeRepoStatus({ pendingDeletions: [] }));
            await slowProbe.promise;
        });
        await waitFor(() => {
            expect((within(dialog).getByRole('button', { name: '提交并推送' }) as HTMLButtonElement).disabled).toBe(false);
        });
        expect(within(dialog).queryByText('正在检查未提交的删除文件…')).toBeNull();
        expect(within(dialog).queryByText(/检测到本地有/)).toBeNull();

        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        expect(spies.commitCurrentFlow.mock.calls[0]?.[2]).toMatchObject({ includePendingDeletions: false });
    });

    it('P0-1b: unknown state (HTTP 500 or non-array field) never passes true, explains scope and retries via read-only GET', async () => {
        vi.mocked(getOfflineRepoStatus)
            .mockRejectedValueOnce(new AxiosError('Server Error', 'ERR_BAD_RESPONSE', undefined, undefined, {
                status: 500,
                statusText: 'Internal Server Error',
                headers: {},
                config: {} as never,
                data: { message: { detail: 1 } },
            }))
            .mockResolvedValueOnce({
                ...makeRepoStatus(),
                pendingDeletions: 'not-array' as never,
            })
            .mockResolvedValueOnce(makeRepoStatus({ dirty: true, pendingDeletions: ['_flows/a/flow.yaml'] }));

        const commitMock: CommitFlowMock = vi.fn<CommitFlowFn>().mockImplementation(async (
            _m: string,
            _mode: CommitMode,
            opts?: CommitCurrentFlowOptions,
        ) => {
            opts?.onSuccessResult?.({ success: true, message: 'ok' });
            return true;
        });
        const spies = renderPublishHarness({ commitCurrentFlow: commitMock });

        const dialog1 = await openFlowCommitDialogAndFill('首次探测失败');
        await within(dialog1).findByText('未能获取当前未提交的删除文件清单');
        expect(within(dialog1).getByText(/未确认清单时，本次仅提交当前任务内容（不包含其他删除）/)).toBeTruthy();
        expect(within(dialog1).queryByRole('checkbox')).toBeNull();
        fireEvent.click(within(dialog1).getByRole('button', { name: '提交' }));

        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        expect(commitMock.mock.calls[0]?.[2]).toMatchObject({ includePendingDeletions: false });

        // Reopen with non-array pendingDeletions -> also unknown, then click 重新检查 recovers without committing
        expect(vi.mocked(getOfflineRepoStatus).mock.calls.length).toBe(1);
        const dialog2 = await (async () => {
            fireEvent.click(screen.getByRole('button', { name: '提交当前任务' }));
            const d = await screen.findByRole('dialog', { name: '提交改动' });
            await within(d).findByText('未能获取当前未提交的删除文件清单');
            return d;
        })();
        expect(within(dialog2).queryByRole('checkbox')).toBeNull();
        const statusCallsBeforeRetry = vi.mocked(getOfflineRepoStatus).mock.calls.length;
        fireEvent.click(within(dialog2).getByRole('button', { name: '重新检查' }));

        await within(dialog2).findByText('检测到本地有 1 个已删除文件');
        expect(vi.mocked(getOfflineRepoStatus).mock.calls.length).toBe(statusCallsBeforeRetry + 1);
        expect(spies.commitCurrentFlow).toHaveBeenCalledTimes(1); // no new commit from 重新检查
        expect(pushOfflineCurrentFlow).not.toHaveBeenCalled();
        expect(within(dialog2).getByRole('checkbox', { name: '一并提交这些已删除的文件' })).toBeTruthy();
    });

    it('P0-1c: out-of-order probe responses and stale probes resolving during submit never overwrite latest state', async () => {
        const firstProbe = deferred<OfflineRepoStatus>();
        const secondProbe = deferred<OfflineRepoStatus>();
        vi.mocked(getOfflineRepoStatus)
            .mockReturnValueOnce(firstProbe.promise)
            .mockReturnValueOnce(secondProbe.promise);

        const slowCommit = deferred<boolean>();
        const commitMock: CommitFlowMock = vi.fn<CommitFlowFn>().mockImplementation(async () => slowCommit.promise);
        const spies = renderPublishHarness({ commitCurrentFlow: commitMock });

        fireEvent.click(screen.getByRole('button', { name: '提交当前任务' }));
        const dialog = await screen.findByRole('dialog', { name: '提交改动' });
        await within(dialog).findByText('正在检查未提交的删除文件…');

        // Trigger a second probe via hook method while first is still pending
        await act(async () => {
            spies.wfRef.current!.retryFlowDeletionProbe();
        });
        expect(getOfflineRepoStatus).toHaveBeenCalledTimes(2);

        await act(async () => {
            secondProbe.resolve(makeRepoStatus({ pendingDeletions: ['_flows/new/flow.yaml'] }));
            await secondProbe.promise;
        });
        await within(dialog).findByText('检测到本地有 1 个已删除文件');

        // Start commit, then resolve the stale first probe while commit is pending
        fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: '慢提交' } });
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));
        await waitFor(() => expect(commitMock).toHaveBeenCalledTimes(1));
        expect(commitMock.mock.calls[0]?.[2]).toMatchObject({ includePendingDeletions: true });

        await act(async () => {
            firstProbe.resolve(makeRepoStatus({ pendingDeletions: ['_flows/stale/flow.yaml'] }));
            await firstProbe.promise;
        });
        // Stale list must not appear
        expect(within(dialog).queryByText('_flows/stale/flow.yaml')).toBeNull();

        await act(async () => {
            slowCommit.resolve(true);
            await slowCommit.promise;
        });
        await waitFor(() => expect(pushOfflineCurrentFlow).toHaveBeenCalledTimes(1));
        expect(pushOfflineCurrentFlow).toHaveBeenCalledWith(1, '_flows/demo/flow.yaml', expect.objectContaining({ branch: 'feature/demo' }));
    });
});

describe('P0-2 frozen context, branch lock and cross-context protection', () => {
    beforeEach(() => {
        resetCommonMocks();
    });

    afterEach(() => {
        cleanup();
        clearSelectedOfflineBranch(1);
        useFeedbackStore.getState().dismiss();
    });

    it('P0-2a: switching flow mid-push ignores late push success (does not close new dialog or emit toast)', async () => {
        const pushDeferred = deferred<PushResult>();
        vi.mocked(pushOfflineCurrentFlow).mockReturnValueOnce(pushDeferred.promise);
        const spies = renderPublishHarness();

        const dialogA = await openFlowCommitDialogAndFill('任务 A 提交');
        fireEvent.click(within(dialogA).getByRole('button', { name: '提交并推送' }));
        await screen.findByText('本地提交已完成，正在推送到远端…');

        // User switches flow on the same page while push is pending
        await act(async () => {
            spies.updateHarness({ activeFlowPath: '_flows/flowB/flow.yaml' });
        });
        // Policy: context switch closes old dialog and clears retry state
        expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();

        // Open fresh commit dialog for flow B
        fireEvent.click(screen.getByRole('button', { name: '提交当前任务' }));
        const dialogB = await screen.findByRole('dialog', { name: '提交改动' });
        fireEvent.change(within(dialogB).getByPlaceholderText(/简要描述本次修改/), { target: { value: '任务 B 的新提交' } });
        await waitFor(() => {
            expect((within(dialogB).getByRole('button', { name: '提交并推送' }) as HTMLButtonElement).disabled).toBe(false);
        });

        // Late push success for flow A arrives AFTER dialog B opened
        await act(async () => {
            pushDeferred.resolve(makeFlowPushResult({ pushed: true, branch: 'feature/demo' }));
            await pushDeferred.promise;
        });
        await new Promise((r) => setTimeout(r, 30));

        expect(screen.getByRole('dialog', { name: '提交改动' })).toBeTruthy();
        expect(useFeedbackStore.getState().current).toBeNull();
        expect(spies.refreshDeployment).not.toHaveBeenCalled();
    });

    it('P0-2b: switching flow mid-push ignores late push failure (does not resurrect error/phase state)', async () => {
        const pushDeferred = deferred<PushResult>();
        vi.mocked(pushOfflineCurrentFlow).mockReturnValueOnce(pushDeferred.promise);
        const spies = renderPublishHarness();

        const dialogA = await openFlowCommitDialogAndFill('任务 A 提交');
        fireEvent.click(within(dialogA).getByRole('button', { name: '提交并推送' }));
        await screen.findByText('本地提交已完成，正在推送到远端…');

        await act(async () => {
            spies.updateHarness({ activeFlowPath: '_flows/flowB/flow.yaml' });
        });
        await act(async () => {
            pushDeferred.reject(new AxiosError('Bad Gateway', 'ERR_BAD_RESPONSE'));
            await pushDeferred.promise.catch(() => undefined);
        });

        expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
        expect(spies.wfRef.current!.flowCommitPhase).toBe('idle');
        expect(spies.wfRef.current!.flowCommitPushError).toBeNull();
        expect(spies.wfRef.current!.pushingFlow).toBe(false);

        // Reopen on flow B must start clean without stale retry state
        const dialogB = await openFlowCommitDialogAndFill('任务 B 内容');
        expect(within(dialogB).queryByRole('button', { name: '重试推送' })).toBeNull();
    });

    it('P0-2c (round2): retry push after branch drift is blocked inline and sends no push request', async () => {
        setSelectedOfflineBranch(1, 'branch-A');
        vi.mocked(pushOfflineCurrentFlow)
            .mockRejectedValueOnce(new AxiosError('Bad Gateway', 'ERR_BAD_RESPONSE', undefined, undefined, {
                status: 502,
                statusText: 'Bad Gateway',
                headers: {},
                config: {} as never,
                data: { message: '第一次推送失败' },
            }))
            .mockResolvedValueOnce(makeFlowPushResult({ pushed: true, branch: 'branch-A' }));
        renderPublishHarness({ branchLabel: 'branch-A' });

        const dialog = await openFlowCommitDialogAndFill('冻结分支重试');
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));
        await within(dialog).findByRole('alert');

        // Another tab changes shared storage branch to B before user clicks retry
        setSelectedOfflineBranch(1, 'branch-B');
        fireEvent.click(within(dialog).getByRole('button', { name: '重试推送' }));
        await new Promise((r) => setTimeout(r, 40));

        // Must NOT push while drifted: push stays 1 call, dialog enters blocked state (only 关闭 button, no retry loop)
        expect(pushOfflineCurrentFlow).toHaveBeenCalledTimes(1);
        const blockedDialog = screen.getByRole('dialog', { name: '提交改动' });
        expect(within(blockedDialog).getByRole('alert').textContent).toContain('当前分支或任务已切换');
        expect(within(blockedDialog).queryByRole('button', { name: '重试推送' })).toBeNull();
        const footerBtns = within(blockedDialog.querySelector('.dialog-footer') as HTMLElement).getAllByRole('button');
        expect(footerBtns.map((b) => b.textContent?.trim())).toEqual(['关闭']);

        // Close blocked dialog safely via footer 关闭 -> switch store back to A -> reopen and push normally on A
        fireEvent.click(footerBtns[0]);
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        setSelectedOfflineBranch(1, 'branch-A');
        const reopenedDialog = await openFlowCommitDialogAndFill('回到A重新提交推送');
        fireEvent.click(within(reopenedDialog).getByRole('button', { name: '提交并推送' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        expect(vi.mocked(pushOfflineCurrentFlow).mock.calls.length).toBeGreaterThanOrEqual(2);
    });

    it('P0-2d: switching branch prop during push closes dialog and prevents cross-branch retry', async () => {
        const pushDeferred = deferred<PushResult>();
        vi.mocked(pushOfflineCurrentFlow).mockReturnValueOnce(pushDeferred.promise);
        const spies = renderPublishHarness({ branchLabel: 'branch-A' });

        const dialog = await openFlowCommitDialogAndFill('分支 A 内容');
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));
        await screen.findByText('本地提交已完成，正在推送到远端…');

        await act(async () => {
            spies.updateHarness({ branchLabel: 'branch-B' });
        });
        await act(async () => {
            pushDeferred.reject(new Error('old branch push failed late'));
            await pushDeferred.promise.catch(() => undefined);
        });

        expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
        expect(spies.wfRef.current!.pushingFlow).toBe(false);

        // Direct retry attempt must not push branch B from branch A retry state
        await act(async () => {
            await spies.wfRef.current!.handleRetryFlowPush();
        });
        expect(pushOfflineCurrentFlow).toHaveBeenCalledTimes(1);
    });

    it('P0-2e: unmounting while push is pending never runs a second push stage or rejects promise', async () => {
        const pushDeferred = deferred<PushResult>();
        vi.mocked(pushOfflineCurrentFlow).mockReturnValueOnce(pushDeferred.promise);
        const spies = renderPublishHarness();

        const dialog = await openFlowCommitDialogAndFill('卸载测试');
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));
        await screen.findByText('本地提交已完成，正在推送到远端…');

        spies.unmount();
        await act(async () => {
            pushDeferred.resolve(makeFlowPushResult({ pushed: true }));
            await pushDeferred.promise;
        });
        expect(pushOfflineCurrentFlow).toHaveBeenCalledTimes(1);
    });

    it('P0-2f: switching task or unmounting while COMMIT is pending never fires the push stage afterwards', async () => {
        const slowCommitA = deferred<boolean>();
        const commitMockA: CommitFlowMock = vi.fn<CommitFlowFn>().mockImplementation(() => slowCommitA.promise);
        const spiesA = renderPublishHarness({ commitCurrentFlow: commitMockA });

        const dialogA = await openFlowCommitDialogAndFill('提交中切任务');
        fireEvent.click(within(dialogA).getByRole('button', { name: '提交并推送' }));
        await waitFor(() => expect(commitMockA).toHaveBeenCalledTimes(1));

        await act(async () => {
            spiesA.updateHarness({ activeFlowPath: '_flows/switched-task/flow.yaml' });
        });
        await act(async () => {
            slowCommitA.resolve(true);
            await slowCommitA.promise;
        });
        await new Promise((r) => setTimeout(r, 20));
        expect(pushOfflineCurrentFlow).not.toHaveBeenCalled();
        expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
        spiesA.unmount();

        // Second scenario: unmount while commit pending
        const slowCommitB = deferred<boolean>();
        const commitMockB: CommitFlowMock = vi.fn<CommitFlowFn>().mockImplementation(() => slowCommitB.promise);
        const spiesB = renderPublishHarness({ commitCurrentFlow: commitMockB });
        const dialogB = await openFlowCommitDialogAndFill('提交中卸载');
        fireEvent.click(within(dialogB).getByRole('button', { name: '提交并推送' }));
        await waitFor(() => expect(commitMockB).toHaveBeenCalledTimes(1));
        spiesB.unmount();
        await act(async () => {
            slowCommitB.resolve(true);
            await slowCommitB.promise;
        });
        await new Promise((r) => setTimeout(r, 20));
        expect(pushOfflineCurrentFlow).not.toHaveBeenCalled();
    });

    it('P0-2g: wbdata:offline-branch-changed event mid-push invalidates attempt and ignores late result', async () => {
        const pushDeferred = deferred<PushResult>();
        vi.mocked(pushOfflineCurrentFlow).mockReturnValueOnce(pushDeferred.promise);
        const spies = renderPublishHarness();

        const dialog = await openFlowCommitDialogAndFill('分支事件切换');
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));
        await screen.findByText('本地提交已完成，正在推送到远端…');

        await act(async () => {
            setSelectedOfflineBranch(1, 'feature/another');
            window.dispatchEvent(new CustomEvent('wbdata:offline-branch-changed', {
                detail: { groupId: 1, branch: 'feature/another' },
            }));
        });
        expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();

        await act(async () => {
            pushDeferred.reject(new Error('branch A push failed late'));
            await pushDeferred.promise.catch(() => undefined);
        });
        expect(spies.wfRef.current!.flowCommitPhase).toBe('idle');
        expect(spies.wfRef.current!.flowCommitPushError).toBeNull();
        expect(spies.wfRef.current!.pushingFlow).toBe(false);
    });
});

describe('P1-3 / P1-4 / P1-5 / P2-9 / P2-10 workflow resilience', () => {
    beforeEach(() => {
        resetCommonMocks();
        vi.mocked(pushOfflineCurrentFlow).mockResolvedValue(makeFlowPushResult({ pushed: true }));
    });

    afterEach(() => {
        cleanup();
        clearSelectedOfflineBranch(1);
        useFeedbackStore.getState().dismiss();
    });

    it('P1-3: retry after 仅提交已保存内容 failure keeps frozen saved-only mode (never saves dirty draft or widens commit)', async () => {
        const saveDraftSpy = vi.fn();
        const commitApiSpy = vi.fn();
        let shouldFail = true;
        const commitMock: CommitFlowMock = vi.fn<CommitFlowFn>().mockImplementation(async (
            _message: string,
            mode: CommitMode,
            opts?: CommitCurrentFlowOptions,
        ) => {
            if (mode === 'save-and-commit') saveDraftSpy();
            commitApiSpy(mode, opts?.includePendingDeletions);
            if (shouldFail) {
                shouldFail = false;
                opts?.onError?.(new Error('后端拒绝提交：存在冲突校验'));
                return false;
            }
            opts?.onSuccessResult?.({ success: true, message: '提交成功' });
            return true;
        });

        renderPublishHarness({ commitCurrentFlow: commitMock, flowDraftDirty: true });
        fireEvent.click(screen.getByRole('button', { name: '提交当前任务' }));
        const dialog = await screen.findByRole('dialog', { name: '提交改动' });
        fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: '仅提交已保存' } });
        await waitFor(() => {
            expect((within(dialog).getByRole('button', { name: '仅提交已保存内容' }) as HTMLButtonElement).disabled).toBe(false);
        });
        fireEvent.click(within(dialog).getByRole('button', { name: '仅提交已保存内容' }));

        await within(dialog).findByRole('alert');
        expect(saveDraftSpy).not.toHaveBeenCalled();
        const retryBtn = within(dialog).getByRole('button', { name: '重新提交' });
        fireEvent.click(retryBtn);

        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        expect(commitMock).toHaveBeenCalledTimes(2);
        expect(commitMock.mock.calls[1]?.[1]).toBe('saved-only');
        expect(saveDraftSpy).not.toHaveBeenCalled();
        expect(commitApiSpy).toHaveBeenNthCalledWith(1, 'saved-only', false);
        expect(commitApiSpy).toHaveBeenNthCalledWith(2, 'saved-only', false);
    });

    it('P1-3b: commit-and-push retry after failure also reuses frozen saved-only mode', async () => {
        let call = 0;
        const commitMock: CommitFlowMock = vi.fn<CommitFlowFn>().mockImplementation(async (
            _m: string,
            _mode: CommitMode,
            opts?: CommitCurrentFlowOptions,
        ) => {
            call += 1;
            if (call === 1) {
                opts?.onError?.(new Error('第一次提交失败'));
                return false;
            }
            opts?.onSuccessResult?.({ success: true, message: 'ok' });
            return true;
        });
        const spies = renderPublishHarness({ commitCurrentFlow: commitMock, flowDraftDirty: true });

        const dialog = await openFlowCommitDialogAndFill();
        const wfRefLocal = spies.wfRef.current!;
        await act(async () => {
            await wfRefLocal.handleFlowCommitAndPush('saved-only');
        });
        await within(dialog).findByRole('alert');
        fireEvent.click(within(dialog).getByRole('button', { name: '重新提交并推送' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        expect(commitMock.mock.calls[0]?.[1]).toBe('saved-only');
        expect(commitMock.mock.calls[1]?.[1]).toBe('saved-only');
    });

    it('P1-4a: object message payload never throws and lands dialog in closable push-error state', async () => {
        vi.mocked(pushOfflineCurrentFlow).mockRejectedValueOnce(new AxiosError('Server Error', 'ERR_BAD_RESPONSE', undefined, undefined, {
            status: 500,
            statusText: 'Internal Server Error',
            headers: {},
            config: {} as never,
            data: { code: 500, message: { detail: 1 } },
        }));
        renderPublishHarness();
        const dialog = await openFlowCommitDialogAndFill();
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        const alertBlock = await within(dialog).findByRole('alert');
        expect(typeof alertBlock.textContent).toBe('string');
        expect(alertBlock.textContent?.length).toBeGreaterThan(0);
        expect(alertBlock.textContent).not.toContain('[object Object]');
        expect(within(dialog).getByRole('button', { name: '重试推送' })).toBeTruthy();
        const footer = dialog.querySelector('.dialog-footer') as HTMLElement;
        fireEvent.click(within(footer).getByRole('button', { name: '关闭' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
    });

    it('P1-4b: even if error formatters throw internally, workflow never rejects and always unlocks into push-error', async () => {
        errorSpies.getPushErrorMessage.mockImplementation(() => { throw new Error('formatter exploded'); });
        errorSpies.getUserFacingErrorMessage.mockImplementation(() => { throw new Error('user facing formatter exploded'); });
        vi.mocked(pushOfflineCurrentFlow).mockRejectedValueOnce(new Error('网络异常'));

        const spies = renderPublishHarness();
        await act(async () => {
            await spies.wfRef.current!.handleOpenFlowCommitDialog();
        });
        const dialog = await screen.findByRole('dialog', { name: '提交改动' });
        fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: '测试格式化器异常' } });
        await waitFor(() => {
            expect((within(dialog).getByRole('button', { name: '提交并推送' }) as HTMLButtonElement).disabled).toBe(false);
        });

        let opError: unknown = 'unsettled';
        const settled = spies.wfRef.current!.handleFlowCommitAndPush('saved-only').then(() => null, (err: unknown) => err);
        await act(async () => {
            opError = await settled;
        });
        expect(opError).toBeNull();
        expect(spies.wfRef.current!.flowCommitPhase).toBe('push-error');
        expect(spies.wfRef.current!.pushingFlow).toBe(false);
        expect(spies.wfRef.current!.committing).toBe(false);

        const alertBlock = within(dialog).getByRole('alert');
        expect(alertBlock.textContent?.length).toBeGreaterThan(0);
        const footer = dialog.querySelector('.dialog-footer') as HTMLElement;
        fireEvent.click(within(footer).getByRole('button', { name: '关闭' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
    });

    it('P1-5: push failure unlocks 关闭/重试推送 immediately without waiting slow 5s status GETs; late refresh never overwrites error', async () => {
        const slowRemote = deferred<void>();
        const slowRepo = deferred<void>();
        const slowFlow = deferred<void>();
        const originalError = '推送未完成：远端分支保护规则拒绝了本次推送，请确认权限后重试推送';
        vi.mocked(pushOfflineCurrentFlow).mockRejectedValueOnce(new AxiosError('Forbidden', 'ERR_BAD_REQUEST', undefined, undefined, {
            status: 403,
            statusText: 'Forbidden',
            headers: {},
            config: {} as never,
            data: { message: originalError },
        }));
        const spies = renderPublishHarness();
        spies.refreshRemoteStatus.mockReturnValue(slowRemote.promise);
        spies.refreshRepoStatus.mockReturnValue(slowRepo.promise);
        spies.refreshFlowCommitStatus.mockReturnValue(slowFlow.promise);

        const dialog = await openFlowCommitDialogAndFill();
        const clickTime = Date.now();
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        // Error and unlocked buttons must appear well before slow GETs settle
        const alertBlock = await within(dialog).findByRole('alert');
        expect(Date.now() - clickTime).toBeLessThan(1000);
        expect(alertBlock.textContent).toContain(originalError);
        const retryBtn = within(dialog).getByRole('button', { name: '重试推送' }) as HTMLButtonElement;
        expect(retryBtn.disabled).toBe(false);
        const footer = dialog.querySelector('.dialog-footer') as HTMLElement;
        expect((within(footer).getByRole('button', { name: '关闭' }) as HTMLButtonElement).disabled).toBe(false);

        // Direct handler promise must also resolve without waiting slow GETs
        const slowPush = deferred<PushResult>();
        vi.mocked(pushOfflineCurrentFlow).mockReturnValueOnce(slowPush.promise);
        fireEvent.click(retryBtn);
        await screen.findByText('本地提交已完成，正在推送到远端…');
        // Close must be blocked during active retry, then reject retry push
        await act(async () => {
            slowPush.reject(new Error('第二次推送仍然失败'));
            await slowPush.promise.catch(() => undefined);
        });
        await within(dialog).findByRole('alert');
        expect((within(dialog).getByRole('button', { name: '重试推送' }) as HTMLButtonElement).disabled).toBe(false);

        // Now reject late background GETs -> must NOT overwrite error text or relock dialog
        await act(async () => {
            slowRemote.reject(new Error('remote GET fail'));
            slowRepo.reject(new Error('repo GET fail'));
            slowFlow.reject(new Error('flow GET fail'));
            await Promise.allSettled([slowRemote.promise, slowRepo.promise, slowFlow.promise]);
        });
        expect(within(dialog).getByRole('alert').textContent).toContain('第二次推送仍然失败');
        expect((within(dialog).getByRole('button', { name: '重试推送' }) as HTMLButtonElement).disabled).toBe(false);
        expect(useFeedbackStore.getState().current?.tone).not.toBe('error');

        // Now slow GETs pending scenario explicitly via handleFlowCommitAndPush promise resolution time
        vi.mocked(pushOfflineCurrentFlow).mockRejectedValueOnce(new Error('第三次推送失败'));
        let handlerDone = false;
        await act(async () => {
            const p = spies.wfRef.current!.handleRetryFlowPush();
            void p.then(() => { handlerDone = true; });
            await Promise.resolve();
            await new Promise((r) => setTimeout(r, 20));
        });
        expect(handlerDone).toBe(true);
    });

    it('P2-9: push success warning card survives subsequent background refresh GET failures and keeps single role=alert semantics', async () => {
        vi.mocked(pushOfflineCurrentFlow).mockResolvedValueOnce(makeFlowPushResult({
            pushed: true,
            warning: '已推送但自动同步触发失败，请稍后手动同步',
        }));
        const spies = renderPublishHarness();
        spies.refreshRepoStatus.mockRejectedValue(new Error('后台仓库状态刷新失败'));
        spies.refreshRemoteStatus.mockRejectedValue(new Error('后台远端状态刷新失败'));

        const dialog = await openFlowCommitDialogAndFill();
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        const warningCard = await screen.findByRole('alert');
        await act(async () => {
            await new Promise((r) => setTimeout(r, 20));
        });
        expect(warningCard.getAttribute('data-tone')).toBe('warning');
        expect(warningCard.getAttribute('role')).toBe('alert');
        expect(screen.getByRole('alert')).toBe(warningCard);
        expect(warningCard.textContent).toContain('自动同步触发失败');
        expect(screen.queryByText(/仓库状态读取失败/)).toBeNull();
    });

    it('P1-5b: standalone push failure unlocks 重试推送 immediately under slow refresh GETs and never shows 推送中 simultaneously', async () => {
        const slowRemote = deferred<void>();
        const slowRepo = deferred<void>();
        const slowFlow = deferred<void>();
        vi.mocked(pushOfflineCurrentFlow).mockRejectedValueOnce(new AxiosError('Bad Gateway', 'ERR_BAD_RESPONSE', undefined, undefined, {
            status: 502,
            statusText: 'Bad Gateway',
            headers: {},
            config: {} as never,
            data: { message: '远端仓库网关超时，推送未完成' },
        }));
        const spies = renderPublishHarness();
        spies.refreshRemoteStatus.mockReturnValue(slowRemote.promise);
        spies.refreshRepoStatus.mockReturnValue(slowRepo.promise);
        spies.refreshFlowCommitStatus.mockReturnValue(slowFlow.promise);

        fireEvent.click(screen.getByRole('button', { name: '打开独立推送' }));
        const dialog = await screen.findByRole('dialog', { name: '推送当前任务' });
        fireEvent.click(within(dialog).getByRole('button', { name: '确认推送' }));

        const alertBlock = await within(dialog).findByRole('alert');
        expect(alertBlock.textContent).toContain('远端仓库网关超时，推送未完成');
        expect(within(dialog).queryByRole('button', { name: '推送中…' })).toBeNull();
        expect((within(dialog).getByRole('button', { name: '重试推送' }) as HTMLButtonElement).disabled).toBe(false);
        expect(spies.wfRef.current!.pushingFlow).toBe(false);
    });

    it('P0-1d: missing pendingDeletions field in /repo/status is unknown and submits includePendingDeletions=false', async () => {
        const noField = { ...makeRepoStatus({ dirty: true }) } as Partial<OfflineRepoStatus>;
        delete noField.pendingDeletions;
        vi.mocked(getOfflineRepoStatus).mockResolvedValueOnce(noField as OfflineRepoStatus);
        const spies = renderPublishHarness();

        fireEvent.click(screen.getByRole('button', { name: '提交当前任务' }));
        const dialog = await screen.findByRole('dialog', { name: '提交改动' });
        await within(dialog).findByText('未能获取当前未提交的删除文件清单');
        expect(within(dialog).queryByText('检测到本地有 0 个已删除文件')).toBeNull();
        expect(within(dialog).queryByRole('checkbox')).toBeNull();
        fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: '缺字段测试' } });
        fireEvent.click(within(dialog).getByRole('button', { name: '提交' }));

        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        expect(spies.commitCurrentFlow.mock.calls[0]?.[2]).toMatchObject({ includePendingDeletions: false });
    });

    it('remoteDeleted=true (admin) opens rebuild remote repo flow, closes push dialog and unlocks (no error retry loop)', async () => {
        vi.mocked(pushOfflineCurrentFlow).mockResolvedValueOnce(makeFlowPushResult({
            success: false,
            pushed: false,
            remoteDeleted: true,
            message: '远程仓库已不存在',
        }));
        const spies = renderPublishHarness({ isGroupAdmin: true });

        const dialog = await openFlowCommitDialogAndFill('远端仓库已删除');
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        expect(spies.setRebuildDialogOpen).toHaveBeenCalledWith(true);
        expect(spies.wfRef.current!.pushingFlow).toBe(false);
        expect(spies.wfRef.current!.committing).toBe(false);
        expect(screen.queryByRole('button', { name: '重试推送' })).toBeNull();
        expect(pushOfflineCurrentFlow).toHaveBeenCalledTimes(1);
    });

    it('remoteDeleted=true (non-admin) shows clear rebuild guidance without meaningless push retry loop and unlocks', async () => {
        vi.mocked(pushOfflineCurrentFlow).mockResolvedValueOnce(makeFlowPushResult({
            success: false,
            pushed: false,
            remoteDeleted: true,
            message: '远程仓库已不存在',
        }));
        const spies = renderPublishHarness({ isGroupAdmin: false });

        const dialog = await openFlowCommitDialogAndFill('非管理员远端已删除');
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        await within(dialog).findByText(/远程仓库已不存在，请先在仓库管理中重建远程仓库/);
        expect(spies.setRebuildDialogOpen).not.toHaveBeenCalled();
        expect(within(dialog).queryByRole('button', { name: '重试推送' })).toBeNull();
        expect(spies.wfRef.current!.pushingFlow).toBe(false);
        expect(spies.wfRef.current!.committing).toBe(false);
        expect(pushOfflineCurrentFlow).toHaveBeenCalledTimes(1);

        const footer = dialog.querySelector('.dialog-footer') as HTMLElement;
        fireEvent.click(within(footer).getByRole('button', { name: '关闭' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
    });

    it('normal 403 push failure keeps dialog open with inline Chinese reason and retry really pushes on frozen branch', async () => {
        vi.mocked(pushOfflineCurrentFlow)
            .mockRejectedValueOnce(new AxiosError('Forbidden', 'ERR_BAD_REQUEST', undefined, undefined, {
                status: 403,
                statusText: 'Forbidden',
                headers: {},
                config: {} as never,
                data: { code: 403, message: '推送失败：远端仓库认证失败或权限不足' },
            }))
            .mockResolvedValueOnce(makeFlowPushResult({ pushed: true }));
        const commitMock = vi.fn().mockImplementation(async (
            _m: string,
            _mode: CommitMode,
            opts?: CommitCurrentFlowOptions,
        ) => {
            opts?.onSuccessResult?.({ success: true, message: 'ok', commitSha: 'sha-403-1' });
            return true;
        });
        renderPublishHarness({ commitCurrentFlow: commitMock });

        const dialog = await openFlowCommitDialogAndFill('普通 403 失败重试');
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));

        const alertBlock = await within(dialog).findByRole('alert');
        expect(alertBlock.textContent).toContain('推送失败：远端仓库认证失败或权限不足');
        const retryBtn = within(dialog).getByRole('button', { name: '重试推送' }) as HTMLButtonElement;
        expect(retryBtn.disabled).toBe(false);

        fireEvent.click(retryBtn);
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        expect(commitMock).toHaveBeenCalledTimes(1);
        expect(pushOfflineCurrentFlow).toHaveBeenCalledTimes(2);
        const opts1 = vi.mocked(pushOfflineCurrentFlow).mock.calls[0]?.[2];
        const opts2 = vi.mocked(pushOfflineCurrentFlow).mock.calls[1]?.[2];
        expect(opts1?.branch).toBe('feature/demo');
        expect(opts2?.branch).toBe('feature/demo');
        expect(opts1?.commitSha).toBe('sha-403-1');
        expect(opts2?.commitSha).toBe(opts1?.commitSha);
        expect('includePendingDeletions' in (opts1 ?? {})).toBe(true);
        expect(opts2?.includePendingDeletions).toBe(opts1?.includePendingDeletions);
    });

    it('commitSha and includePendingDeletions thread through commit-and-push and frozen retry (both true and false); standalone push omits them', async () => {
        // Case 1: includePendingDeletions=true with commitSha
        const deleted = ['_flows/old/flow.yaml'];
        vi.mocked(getOfflineRepoStatus).mockResolvedValueOnce(makeRepoStatus({ dirty: true, pendingDeletions: deleted }));
        const commitMock: CommitFlowMock = vi.fn<CommitFlowFn>().mockImplementation(async (
            _m: string,
            _mode: CommitMode,
            opts?: CommitCurrentFlowOptions,
        ) => {
            opts?.onSuccessResult?.({ success: true, message: 'ok', commitSha: 'sha-thread-1', committedFiles: ['_flows/old/flow.yaml'] });
            return true;
        });
        vi.mocked(pushOfflineCurrentFlow)
            .mockRejectedValueOnce(new AxiosError('Bad Gateway', 'ERR_BAD_RESPONSE'))
            .mockResolvedValueOnce(makeFlowPushResult({ pushed: true }));
        renderPublishHarness({ commitCurrentFlow: commitMock });

        const dialog = await openFlowCommitDialogAndFill('贯穿 commitSha true');
        await within(dialog).findByText('检测到本地有 1 个已删除文件');
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));
        await within(dialog).findByRole('alert');

        expect(pushOfflineCurrentFlow).toHaveBeenNthCalledWith(
            1,
            1,
            '_flows/demo/flow.yaml',
            expect.objectContaining({ commitSha: 'sha-thread-1', includePendingDeletions: true }),
        );

        fireEvent.click(within(dialog).getByRole('button', { name: '重试推送' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        expect(commitMock).toHaveBeenCalledTimes(1);
        expect(pushOfflineCurrentFlow).toHaveBeenCalledTimes(2);
        expect(vi.mocked(pushOfflineCurrentFlow).mock.calls[1]?.[2]).toEqual(vi.mocked(pushOfflineCurrentFlow).mock.calls[0]?.[2]);

        // Case 2: commitSha null + includePendingDeletions=false -> commitSha omitted, includePendingDeletions false kept
        cleanup();
        useFeedbackStore.setState({ current: null, timerId: null });
        vi.mocked(pushOfflineCurrentFlow).mockReset().mockResolvedValueOnce(makeFlowPushResult({ pushed: true }));
        const commitNullSha: CommitFlowMock = vi.fn<CommitFlowFn>().mockImplementation(async (
            _m: string,
            _mode: CommitMode,
            opts?: CommitCurrentFlowOptions,
        ) => {
            opts?.onSuccessResult?.({ success: true, message: 'ok', commitSha: null });
            return true;
        });
        renderPublishHarness({ commitCurrentFlow: commitNullSha });
        const dialog2 = await openFlowCommitDialogAndFill('无新提交 false');
        fireEvent.click(within(dialog2).getByRole('button', { name: '提交并推送' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        const optsFalse = vi.mocked(pushOfflineCurrentFlow).mock.calls[0]?.[2] as Record<string, unknown>;
        expect(optsFalse.includePendingDeletions).toBe(false);
        expect('includePendingDeletions' in optsFalse).toBe(true);
        expect('commitSha' in optsFalse).toBe(false);

        // Case 3: standalone push dialog -> omits both commitSha and includePendingDeletions
        cleanup();
        vi.mocked(pushOfflineCurrentFlow).mockReset().mockResolvedValueOnce(makeFlowPushResult({ pushed: true }));
        renderPublishHarness();
        fireEvent.click(screen.getByRole('button', { name: '打开独立推送' }));
        const pushDialog = await screen.findByRole('dialog', { name: '推送当前任务' });
        fireEvent.click(within(pushDialog).getByRole('button', { name: '确认推送' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '推送当前任务' })).toBeNull());
        const optsStandalone = vi.mocked(pushOfflineCurrentFlow).mock.calls[0]?.[2] as Record<string, unknown>;
        expect('commitSha' in optsStandalone).toBe(false);
        expect('includePendingDeletions' in optsStandalone).toBe(false);
    });

    it('P1⑤: 重新检查 only in idle; commit-error hides it and retry uses exact same includePendingDeletions as shown', async () => {
        vi.mocked(getOfflineRepoStatus)
            .mockRejectedValueOnce(new AxiosError('Server Error', 'ERR_BAD_RESPONSE'))
            .mockResolvedValueOnce(makeRepoStatus({ pendingDeletions: ['_flows/should-not-show/flow.yaml'] }));
        const commitMock: CommitFlowMock = vi.fn<CommitFlowFn>()
            .mockImplementationOnce(async (_m: string, _mode: CommitMode, opts?: CommitCurrentFlowOptions) => {
                opts?.onError?.(new Error('提交冲突失败'));
                return false;
            })
            .mockImplementation(async (_m: string, _mode: CommitMode, opts?: CommitCurrentFlowOptions) => {
                opts?.onSuccessResult?.({ success: true, message: 'ok', pendingDeletions: [] });
                return true;
            });
        renderPublishHarness({ commitCurrentFlow: commitMock });

        const dialog = await openFlowCommitDialogAndFill('首次 unknown 传 false');
        // idle + unknown -> 重新检查 is available in idle
        expect(within(dialog).getByRole('button', { name: '重新检查' })).toBeTruthy();

        // Click plain 提交 (passes includePendingDeletions=false in unknown) -> fails -> commit-error
        fireEvent.click(within(dialog).getByRole('button', { name: '提交' }));
        await within(dialog).findByRole('alert');

        // Error state: 重新检查 must NOT be offered
        expect(within(dialog).queryByRole('button', { name: '重新检查' })).toBeNull();
        expect(dialog.textContent).toContain('本次重试将沿用提交时的范围选择');
        expect(dialog.textContent).not.toContain('_flows/should-not-show/flow.yaml');
        const checkedBoxes = within(dialog).queryAllByRole('checkbox').filter((el) => (el as HTMLInputElement).checked);
        expect(checkedBoxes).toHaveLength(0);

        fireEvent.click(within(dialog).getByRole('button', { name: '重新提交' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        expect(commitMock).toHaveBeenCalledTimes(2);
        expect(commitMock.mock.calls[0]?.[2]).toMatchObject({ includePendingDeletions: false });
        expect(commitMock.mock.calls[1]?.[2]).toMatchObject({ includePendingDeletions: false });
    });

    it('P1⑤b: checkbox display in commit-error matches frozen includePendingDeletions used by retry', async () => {
        vi.mocked(getOfflineRepoStatus).mockResolvedValueOnce(makeRepoStatus({ dirty: true, pendingDeletions: ['_flows/a/flow.yaml'] }));
        const commitMock: CommitFlowMock = vi.fn<CommitFlowFn>()
            .mockImplementationOnce(async (_m: string, _mode: CommitMode, opts?: CommitCurrentFlowOptions) => {
                opts?.onError?.(new Error('第一次提交失败'));
                return false;
            })
            .mockImplementationOnce(async (_m: string, _mode: CommitMode, opts?: CommitCurrentFlowOptions) => {
                opts?.onSuccessResult?.({ success: true, message: 'ok' });
                return true;
            });
        renderPublishHarness({ commitCurrentFlow: commitMock });

        const dialog = await openFlowCommitDialogAndFill();
        const checkbox = await within(dialog).findByRole('checkbox', { name: '一并提交这些已删除的文件' }) as HTMLInputElement;
        fireEvent.click(checkbox); // uncheck -> false
        expect(checkbox.checked).toBe(false);

        fireEvent.click(within(dialog).getByRole('button', { name: '提交' }));
        await within(dialog).findByRole('alert');

        const errCheckboxes = within(dialog).queryAllByRole('checkbox');
        for (const cb of errCheckboxes) expect((cb as HTMLInputElement).checked).toBe(false);

        fireEvent.click(within(dialog).getByRole('button', { name: '重新提交' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        expect(commitMock.mock.calls[1]?.[2]).toMatchObject({ includePendingDeletions: false });
    });

    it('P2-10: standalone push dialog uses 未提交改动 instead of 工作区修改', async () => {
        renderPublishHarness({ standaloneHasUncommitted: true });
        fireEvent.click(screen.getByRole('button', { name: '打开独立推送' }));
        const dialog = await screen.findByRole('dialog', { name: '推送当前任务' });
        expect(dialog.textContent).toContain('未提交改动');
        expect(dialog.textContent).not.toContain('工作区修改');
    });
});
