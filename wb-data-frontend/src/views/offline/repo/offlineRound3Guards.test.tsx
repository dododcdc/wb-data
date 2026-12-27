import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { AxiosError, type AxiosResponse, type InternalAxiosRequestConfig } from 'axios';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { OperationFeedback } from '../../../components/OperationFeedback';
import { type OfflineFlowDocument, type OfflineRepoStatus } from '../../../api/offline';
import { useFeedbackStore } from '../../../hooks/useOperationFeedback';
import request from '../../../utils/request';
import {
    clearSelectedOfflineBranch,
    getSelectedOfflineBranch,
    setSelectedOfflineBranch,
} from '../../../utils/offlineBranchStore';
import { useFlowEditingSession } from '../draft/useFlowEditingSession';
import { OfflineCommitDialogs } from './OfflineCommitDialogs';
import { OfflineRepositoryDialogs } from './OfflineRepositoryDialogs';
import { useOfflinePublishWorkflow } from './useOfflinePublishWorkflow';
import { useOfflineRepositoryWorkflow } from './useOfflineRepositoryWorkflow';

interface RecordedReq {
    method: string;
    url: string;
    pathPart: string;
    body: Record<string, unknown> | null;
    branchHeader: string | null;
}

function makeDoc(path: string, label: string): OfflineFlowDocument {
    return {
        groupId: 1,
        path,
        flowId: label,
        namespace: `ns.${label}`,
        description: label,
        documentHash: `hash-${label}`,
        documentUpdatedAt: 1,
        stages: [{
            id: `s-${label}`,
            name: '主阶段',
            order: 1,
            parallel: false,
            nodes: [{ taskId: 'shell_1', label: 'Shell', kind: 'SHELL', scriptContent: 'echo ok', scriptPath: 's.sh', scriptType: 'INLINE' }],
        }],
        edges: [],
        layout: [],
        runtimeTimezone: 'Asia/Shanghai',
        parameterBinding: null,
        schedule: null,
        triggerId: null,
    } as unknown as OfflineFlowDocument;
}

function makeStatus(branch: string, extra: Partial<OfflineRepoStatus> = {}): OfflineRepoStatus {
    return {
        groupId: 1,
        branch,
        gitInitialized: true,
        dirty: true,
        ahead: true,
        headCommitId: 'sha-base',
        remoteUrl: 'https://example.com/r.git',
        hasRemote: true,
        ...extra,
    } as OfflineRepoStatus;
}

describe('round-3 cross-branch, blocked-state, unlock and timer guards (real hooks + real interceptor + adapter)', () => {
    const GROUP_ID = 1;
    let log: RecordedReq[] = [];
    let docByPath: Record<string, OfflineFlowDocument>;
    let pendingDeletionsForProbe: string[];
    let putRequestsLog: RecordedReq[];
    let putHeaderHistory: Array<string | null>;
    let commitBehavior: (call: number) => { status: number; body: unknown } | Promise<{ status: number; body: unknown }>;
    let pushFlowGate: ReturnType<typeof deferred<unknown>> | null;
    let pushFlowBehavior: 'ok' | 'fail403' | 'manual';
    let commitCallCount: number;
    let pushFlowCallCount: number;
    let savedCounter: number;

    function deferred<T>() {
        let resolve!: (value: T) => void;
        let reject!: (reason?: unknown) => void;
        const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej; });
        return { promise, resolve, reject };
    }

    const okResponse = (config: InternalAxiosRequestConfig, data: unknown): AxiosResponse => ({
        data: { code: 200, success: true, message: 'ok', data },
        status: 200,
        statusText: 'OK',
        headers: {},
        config,
    });

    const errResponse = (config: InternalAxiosRequestConfig, status: number, body: unknown) => {
        const response: AxiosResponse = { data: body, status, statusText: '', headers: {}, config };
        return new AxiosError('Request failed with status code ' + status, 'ERR_BAD_RESPONSE', config, undefined, response);
    };

    interface HarnessProps {
        currentBranch?: string | null;
        branchLabel?: string;
    }

    function makeRefs() {
        return {
            repo: null as ReturnType<typeof useOfflineRepositoryWorkflow> | null,
            session: null as ReturnType<typeof useFlowEditingSession> | null,
            publish: null as ReturnType<typeof useOfflinePublishWorkflow> | null,
        };
    }

    function ChainApp(props: HarnessProps & { refs: ReturnType<typeof makeRefs>; isAdmin?: boolean }) {
        const { refs } = props;
        const pageBranchProp = props.currentBranch === undefined ? (props.branchLabel ?? 'branch-A') : props.currentBranch;
        const repo = useOfflineRepositoryWorkflow({
            groupId: GROUP_ID,
            canManageBranches: true,
            hasUnsavedFlowDraft: false,
            showFeedback: useFeedbackStore((s) => s.show),
        });
        const session = useFlowEditingSession({
            groupId: GROUP_ID,
            loadScheduleSnapshot: async () => {},
            showFeedback: useFeedbackStore((s) => s.show),
            refreshRepoStatus: repo.refreshRepoStatus,
        });
        const publish = useOfflinePublishWorkflow({
            groupId: GROUP_ID,
            activeFlowPath: session.activeFlowPath,
            flowDocument: session.flowDocument,
            branchLabel: props.branchLabel ?? 'branch-A',
            currentBranch: pageBranchProp,
            sessionBranch: session.sessionBranch,
            isGroupAdmin: props.isAdmin ?? true,
            isDirty: session.isDirty,
            activeRollbackIssues: {},
            validateDocumentForAction: session.validateDocumentForAction,
            flushDraftNow: session.flushDraftNow,
            commitCurrentFlow: session.commitCurrentFlow,
            commitRepository: async () => true,
            refreshRemoteStatus: repo.refreshRemoteStatus,
            refreshRepoStatus: repo.refreshRepoStatus,
            refreshFlowCommitStatus: session.refreshFlowCommitStatus,
            refreshDeployment: () => {},
            setRebuildDialogOpen: repo.setRebuildDialogOpen,
            showFeedback: useFeedbackStore((s) => s.show),
        });
        refs.repo = repo;
        refs.session = session;
        refs.publish = publish;

        return (
            <>
                <OfflineCommitDialogs
                    flowCommitOpen={publish.flowCommitDialogOpen}
                    repoCommitOpen={publish.repoCommitDialogOpen}
                    commitMessage={publish.commitMessage}
                    committing={publish.committing}
                    flowDraftDirty={session.isDirty}
                    flowCommitDirty={session.flowCommitDirty}
                    repoDraftDirty={session.isDirty}
                    repoDirty={!!repo.repoStatus?.dirty}
                    onFlowCommitOpenChange={publish.handleFlowCommitDialogOpenChange}
                    onRepoCommitOpenChange={publish.setRepoCommitDialogOpen}
                    onCommitMessageChange={publish.setCommitMessage}
                    onCommitFlow={(mode) => void publish.handleFlowCommit(mode)}
                    onCommitAndPushFlow={(mode) => void publish.handleFlowCommitAndPush(mode)}
                    onCommitRepo={(mode) => void publish.handleRepoCommit(mode)}
                    flowCommitPhase={publish.flowCommitPhase}
                    flowCommitError={publish.flowCommitError}
                    flowCommitPushError={publish.flowCommitPushError}
                    flowCommitRetryTarget={publish.flowCommitRetryTarget}
                    flowPendingDeletions={publish.flowPendingDeletions}
                    flowIncludePendingDeletions={publish.flowIncludePendingDeletions}
                    onFlowIncludePendingDeletionsChange={publish.setFlowIncludePendingDeletions}
                    onRetryFlowPush={() => void publish.handleRetryFlowPush()}
                    flowDeletionProbeState={publish.flowDeletionProbeState}
                    onRetryDeletionProbe={publish.retryFlowDeletionProbe}
                    flowRetryBlockedReason={publish.flowRetryBlockedReason}
                    onRetryFlowCommit={() => void publish.handleRetryFlowCommit()}
                    flowFrozenIncludeDeletions={publish.flowFrozenIncludeDeletions}
                    flowInFlightBusy={publish.flowInFlightBusy}
                    isFlowBusyLive={publish.isFlowDialogBusyLive}
                />
                <OfflineRepositoryDialogs
                    pushDialogOpen={repo.pushDialogOpen}
                    pushLoading={repo.pushLoading}
                    pushError={repo.pushError}
                    pushDriftBlocked={repo.pushDriftBlocked}
                    onPushDialogOpenChange={repo.setPushDialogOpen}
                    onPush={() => void repo.push()}
                    discardBranchSwitchOpen={repo.discardBranchSwitchOpen}
                    branchSwitching={repo.branchSwitching}
                    pendingBranchSwitch={repo.pendingBranchSwitch}
                    onDiscardBranchSwitchOpenChange={repo.setDiscardBranchSwitchOpen}
                    onConfirmDiscardDraftAndSwitchBranch={repo.confirmDiscardDraftAndSwitchBranch}
                    currentBranchLabel={repo.branchLabel}
                    branchDirtyDialogOpen={repo.branchDirtyDialogOpen}
                    branchDirtyState={repo.branchDirtyState}
                    onBranchDirtyDialogOpenChange={repo.setBranchDirtyDialogOpen}
                    onOpenRepoCommitFromDirtyDialog={() => {}}
                    rebuildDialogOpen={repo.rebuildDialogOpen}
                    rebuildLoading={repo.rebuildLoading}
                    onRebuildDialogOpenChange={repo.setRebuildDialogOpen}
                    onRebuildRemote={() => {}}
                    createBranchDialogOpen={repo.createBranchDialogOpen}
                    branchCreating={repo.branchCreating}
                    branches={repo.branches}
                    onCreateBranchDialogOpenChange={repo.setCreateBranchDialogOpen}
                    onCreateBranch={() => true}
                />
                <OperationFeedback />
            </>
        );
    }

    function renderChain(props: Partial<HarnessProps> = {}, isAdmin = true) {
        const refs = makeRefs();
        const view = render(<ChainApp {...props} refs={refs} isAdmin={isAdmin} />);
        return {
            refs,
            update: (next: Partial<HarnessProps>) => view.rerender(<ChainApp {...props} {...next} refs={refs} isAdmin={isAdmin} />),
            unmount: () => view.unmount(),
        };
    }

    async function flushRealMicrotasks() {
        for (let i = 0; i < 6; i += 1) {
            await act(async () => { await Promise.resolve(); });
        }
    }

    beforeEach(() => {
        clearSelectedOfflineBranch(GROUP_ID);
        localStorage.clear();
        setSelectedOfflineBranch(GROUP_ID, 'branch-A');
        log = [];
        putRequestsLog = [];
        putHeaderHistory = [];
        pendingDeletionsForProbe = [];
        commitCallCount = 0;
        pushFlowCallCount = 0;
        savedCounter = 0;
        pushFlowGate = null;
        pushFlowBehavior = 'ok';
        commitBehavior = (call) => ({ status: 200, body: { success: true, message: '提交成功', commitSha: 'sha-' + call, committedFiles: [], pendingDeletions: [] } });
        docByPath = {
            '_flows/a/flow.yaml': makeDoc('_flows/a/flow.yaml', 'flow_a'),
            '_flows/b/flow.yaml': makeDoc('_flows/b/flow.yaml', 'flow_b'),
        };

        request.defaults.adapter = async (config: InternalAxiosRequestConfig) => {
            const method = (config.method ?? 'get').toUpperCase();
            const url = String(config.url ?? '');
            const pathPart = url.split('?')[0];
            const headersObj = (config.headers ?? {}) as Record<string, unknown>;
            const rawHeader = headersObj['X-Offline-Branch'];
            const branchHeader = typeof rawHeader === 'string' ? rawHeader : null;
            const body = typeof config.data === 'string'
                ? JSON.parse(config.data) as Record<string, unknown>
                : (config.data as Record<string, unknown> | null | undefined) ?? null;
            log.push({ method, url, pathPart, body, branchHeader });

            if (method === 'GET' && pathPart.endsWith('/repo/status')) {
                return okResponse(config, makeStatus(branchHeader ?? getSelectedOfflineBranch(GROUP_ID) ?? 'branch-A', { pendingDeletions: pendingDeletionsForProbe }));
            }
            if (method === 'GET' && pathPart.endsWith('/repo/commit/flow/status')) {
                const q = new URLSearchParams(url.split('?')[1] ?? '').get('path') ?? '';
                return okResponse(config, { groupId: GROUP_ID, flowPath: q, dirty: true, ahead: true });
            }
            if (method === 'GET' && pathPart.endsWith('/repo/remote')) {
                return okResponse(config, { hasRemote: true, remoteUrl: 'https://example.com/r.git' });
            }
            if (method === 'GET' && pathPart.endsWith('/flows/document')) {
                const q = new URLSearchParams(url.split('?')[1] ?? '').get('path') ?? '_flows/a/flow.yaml';
                return okResponse(config, docByPath[q] ?? makeDoc(q, 'q'));
            }
            if (method === 'PUT' && pathPart.endsWith('/flows/document')) {
                putRequestsLog.push(log[log.length - 1]);
                putHeaderHistory.push(branchHeader);
                savedCounter += 1;
                const targetPath = String(body?.path ?? '_flows/a/flow.yaml');
                const savedDoc: OfflineFlowDocument = {
                    ...(docByPath[targetPath] ?? makeDoc(targetPath, 's')),
                    ...body,
                    groupId: GROUP_ID,
                    documentHash: `saved-hash-${savedCounter}`,
                    documentUpdatedAt: 1000 + savedCounter,
                } as unknown as OfflineFlowDocument;
                docByPath[targetPath] = savedDoc;
                return okResponse(config, savedDoc);
            }
            if (method === 'POST' && pathPart.endsWith('/repo/commit/flow')) {
                commitCallCount += 1;
                const res = await commitBehavior(commitCallCount);
                if (res.status !== 200) throw errResponse(config, res.status, res.body);
                return okResponse(config, res.body);
            }
            if (method === 'POST' && pathPart.endsWith('/repo/push/flow')) {
                pushFlowCallCount += 1;
                if (pushFlowBehavior === 'manual') {
                    if (!pushFlowGate) pushFlowGate = deferred<unknown>();
                    const value = await pushFlowGate.promise;
                    return okResponse(config, value);
                }
                if (pushFlowBehavior === 'fail403') {
                    throw errResponse(config, 403, { code: 403, message: '推送失败：远端仓库认证失败或权限不足' });
                }
                return okResponse(config, { pushed: true, success: true, branch: branchHeader ?? 'branch-A', afterSha: 'sha-after', syncTriggered: true, warning: null });
            }
            if (method === 'POST' && pathPart.endsWith('/repo/push')) {
                return okResponse(config, { success: true, pushed: true, message: '推送成功' });
            }
            return okResponse(config, null);
        };
    });

    afterEach(() => {
        vi.useRealTimers();
        localStorage.clear();
    });

    async function openLoadedFlowOnBranchA(refs: ReturnType<typeof makeRefs>) {
        await act(async () => {
            await refs.repo!.refreshRepoStatus();
            await refs.session!.openFlowDocument('_flows/a/flow.yaml');
        });
        await flushRealMicrotasks();
    }

    it('P0 1a: debounce auto-save never PUTs A draft to B during >2100ms drift window and resumes on A after restore', async () => {
        vi.useFakeTimers();
        try {
            const { refs } = renderChain();
            await openLoadedFlowOnBranchA(refs);
            act(() => { refs.session!.addNode('SHELL', { x: 60, y: 60 }); });
            await act(async () => { await vi.advanceTimersByTimeAsync(10); });
            expect(refs.session!.isDirty).toBe(true);

            // External tab silently switches storage branch to B.
            setSelectedOfflineBranch(GROUP_ID, 'branch-B');
            // Open commit dialog and trigger commit-and-push -> blocked by drift.
            act(() => { refs.publish!.handleOpenFlowCommitDialog(); });
            await act(async () => { await vi.advanceTimersByTimeAsync(10); });
            const dialog = screen.getByRole('dialog', { name: '提交改动' });
            fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: '漂移时提交' } });
            await act(async () => { await vi.advanceTimersByTimeAsync(10); });
            await act(async () => {
                await refs.publish!.handleFlowCommitAndPush('save-and-commit');
            });
            await act(async () => { await vi.advanceTimersByTimeAsync(20); });

            // Advance 2500ms (> 2s debounce window): must be zero PUT to B, zero PUT at all while drifted.
            await act(async () => { await vi.advanceTimersByTimeAsync(2500); });
            const putsAfterDriftWindow = log.filter((r) => r.method === 'PUT' && r.pathPart.endsWith('/flows/document'));
            expect(putsAfterDriftWindow.filter((r) => r.branchHeader === 'branch-B')).toHaveLength(0);
            expect(putsAfterDriftWindow).toHaveLength(0);
            expect(putHeaderHistory).not.toContain('branch-B');
            expect(refs.session!.isDirty).toBe(true);
            expect(commitCallCount).toBe(0);
            expect(pushFlowCallCount).toBe(0);

            // Restore localStorage branch back to A -> advancing another 2100ms resumes auto-save on branch A.
            setSelectedOfflineBranch(GROUP_ID, 'branch-A');
            await act(async () => { await vi.advanceTimersByTimeAsync(2100); });
            await act(async () => { await Promise.resolve(); });
            const putsAfterRestore = log.filter((r) => r.method === 'PUT' && r.pathPart.endsWith('/flows/document'));
            expect(putsAfterRestore.length).toBeGreaterThanOrEqual(1);
            expect(putsAfterRestore.every((r) => r.branchHeader === 'branch-A')).toBe(true);
        } finally {
            vi.useRealTimers();
        }
    });

    it('P0 1b: non-drift auto-save still writes once after 2100ms with explicit session branch A header', async () => {
        vi.useFakeTimers();
        try {
            const { refs } = renderChain();
            await openLoadedFlowOnBranchA(refs);
            act(() => { refs.session!.addNode('SHELL', { x: 60, y: 60 }); });
            await act(async () => { await vi.advanceTimersByTimeAsync(10); });
            const putsBefore = log.filter((r) => r.method === 'PUT' && r.pathPart.endsWith('/flows/document')).length;
            await act(async () => { await vi.advanceTimersByTimeAsync(2100); });
            await act(async () => { await Promise.resolve(); });
            const putsAfter = log.filter((r) => r.method === 'PUT' && r.pathPart.endsWith('/flows/document'));
            expect(putsAfter.length).toBe(putsBefore + 1);
            expect(putsAfter[putsAfter.length - 1].branchHeader).toBe('branch-A');
        } finally {
            vi.useRealTimers();
        }
    });

    it('P0 1c: persistDraft without explicit branch option pins write header to session branch A, never current store B', async () => {
        const { refs } = renderChain();
        await openLoadedFlowOnBranchA(refs);
        act(() => { refs.session!.addNode('SHELL', { x: 60, y: 60 }); });
        setSelectedOfflineBranch(GROUP_ID, 'branch-B');
        await act(async () => {
            await refs.session!.persistDraft();
        });
        const puts = log.filter((r) => r.method === 'PUT' && r.pathPart.endsWith('/flows/document'));
        expect(puts.length).toBeGreaterThanOrEqual(1);
        expect(puts[puts.length - 1].branchHeader).toBe('branch-A');
        expect(puts.every((r) => r.branchHeader !== 'branch-B')).toBe(true);
    });

    it('P0 2: page shows branch A loaded, storage switched to B BEFORE opening repo push dialog -> confirm sends 0 repo/push and shows A/B inline prompt; reopen on A pushes', async () => {
        const { refs } = renderChain();
        await act(async () => {
            await refs.repo!.refreshRepoStatus();
        });
        expect(refs.repo!.repoStatus?.branch).toBe('branch-A');
        expect(getSelectedOfflineBranch(GROUP_ID)).toBe('branch-A');

        // Another tab changed storage to B BEFORE user opens push dialog; page still displays A.
        setSelectedOfflineBranch(GROUP_ID, 'branch-B');
        expect(refs.repo!.repoStatus?.branch).toBe('branch-A');

        act(() => { refs.repo!.setPushDialogOpen(true); });
        const dialog = await screen.findByRole('dialog', { name: '推送' });
        const repoPushBefore = log.filter((r) => r.method === 'POST' && r.pathPart.endsWith('/repo/push')).length;
        fireEvent.click(within(dialog).getByRole('button', { name: '推送' }));
        await flushRealMicrotasks();

        expect(log.filter((r) => r.method === 'POST' && r.pathPart.endsWith('/repo/push')).length).toBe(repoPushBefore);
        expect(screen.getByRole('dialog', { name: '推送' })).toBeTruthy();
        const alertBlock = within(screen.getByRole('dialog', { name: '推送' })).getByRole('alert');
        expect(alertBlock.textContent).toContain('branch-A');
        expect(alertBlock.textContent).toContain('branch-B');
        expect(within(alertBlock).queryByText(/重试推送/)).toBeNull();
        const dialogNow = screen.getByRole('dialog', { name: '推送' });
        expect(within(dialogNow).queryByRole('button', { name: '重试推送' })).toBeNull();

        // Close via the sole footer 关闭 button, restore storage A, reopen -> normal push header A.
        fireEvent.click(within(dialogNow.querySelector('.dialog-footer') as HTMLElement).getByRole('button', { name: '关闭' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '推送' })).toBeNull());
        setSelectedOfflineBranch(GROUP_ID, 'branch-A');

        act(() => { refs.repo!.setPushDialogOpen(true); });
        const dialogReopen = await screen.findByRole('dialog', { name: '推送' });
        fireEvent.click(within(dialogReopen).getByRole('button', { name: '推送' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '推送' })).toBeNull());
        const repoPushPosts = log.filter((r) => r.method === 'POST' && r.pathPart.endsWith('/repo/push'));
        expect(repoPushPosts.length).toBe(repoPushBefore + 1);
        expect(repoPushPosts[repoPushPosts.length - 1].branchHeader).toBe('branch-A');
    });

    it('P1 3-①③: plain 提交 blocked by branch drift enters blocked state with only 关闭 button, Esc closes, retry handlers no-op', async () => {
        const { refs } = renderChain();
        await openLoadedFlowOnBranchA(refs);
        act(() => { refs.publish!.handleOpenFlowCommitDialog(); });
        const dialog = await screen.findByRole('dialog', { name: '提交改动' });
        fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: '只想普通提交' } });
        await waitFor(() => {
            expect((within(dialog).getByRole('button', { name: '提交' }) as HTMLButtonElement).disabled).toBe(false);
        });

        setSelectedOfflineBranch(GROUP_ID, 'branch-B');
        fireEvent.click(within(dialog).getByRole('button', { name: '提交' }));
        await flushRealMicrotasks();

        expect(commitCallCount).toBe(0);
        expect(pushFlowCallCount).toBe(0);
        expect(putRequestsLog.length).toBe(0);
        expect(refs.publish!.flowCommitPhase).toBe('blocked');

        const stillOpen = screen.getByRole('dialog', { name: '提交改动' });
        expect(within(stillOpen).queryByRole('button', { name: '重新提交' })).toBeNull();
        expect(within(stillOpen).queryByRole('button', { name: '重新提交并推送' })).toBeNull();
        expect(within(stillOpen).queryByRole('button', { name: '重试推送' })).toBeNull();
        const footerBtns = within(stillOpen.querySelector('.dialog-footer') as HTMLElement).getAllByRole('button');
        expect(footerBtns.map((b) => b.textContent?.trim())).toEqual(['关闭']);

        // Hook-level retry functions also refuse while in blocked state (even if invoked directly).
        await act(async () => {
            await refs.publish!.handleRetryFlowCommit();
            await refs.publish!.handleRetryFlowPush();
        });
        expect(commitCallCount).toBe(0);
        expect(pushFlowCallCount).toBe(0);

        // Esc closes immediately.
        fireEvent.keyDown(document.body, { key: 'Escape', code: 'Escape' });
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
    });

    it('P1 3-②: plain 提交 real 500 failure retries only commit/flow with same params and 0 push/flow calls', async () => {
        commitBehavior = (call) => call === 1
            ? { status: 500, body: { code: 500, message: '本地提交失败：远端分支保护规则冲突' } }
            : { status: 200, body: { success: true, message: '提交成功', commitSha: 'sha-2', committedFiles: [], pendingDeletions: [] } };
        const { refs } = renderChain();
        await openLoadedFlowOnBranchA(refs);
        act(() => { refs.publish!.handleOpenFlowCommitDialog(); });
        const dialog = await screen.findByRole('dialog', { name: '提交改动' });
        fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: '普通提交500重试' } });
        await waitFor(() => expect((within(dialog).getByRole('button', { name: '提交' }) as HTMLButtonElement).disabled).toBe(false));

        fireEvent.click(within(dialog).getByRole('button', { name: '提交' }));
        await screen.findByText('本地提交失败：远端分支保护规则冲突');
        expect(commitCallCount).toBe(1);
        expect(pushFlowCallCount).toBe(0);
        expect(within(dialog).queryByRole('button', { name: '重新提交并推送' })).toBeNull();
        const retryBtn = within(dialog).getByRole('button', { name: '重新提交' });
        fireEvent.click(retryBtn);
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());

        expect(commitCallCount).toBe(2);
        expect(pushFlowCallCount).toBe(0);
        const commitPosts = log.filter((r) => r.method === 'POST' && r.pathPart.endsWith('/repo/commit/flow'));
        expect(commitPosts).toHaveLength(2);
        expect(commitPosts[1].body).toEqual(commitPosts[0].body);
        expect(commitPosts[1].branchHeader).toBe('branch-A');
    });

    it('P1 4-①: empty page branch "" cannot start committing/pushing and sends 0 writes', async () => {
        clearSelectedOfflineBranch(GROUP_ID);
        const { refs } = renderChain({ currentBranch: '', branchLabel: '' });
        await act(async () => {
            await refs.repo!.refreshRepoStatus();
            await refs.session!.openFlowDocument('_flows/a/flow.yaml');
        });
        // Keep pageBranch prop empty while store branch becomes set by refreshRepoStatus -> override by passing currentBranch '' explicitly.
        expect(refs.publish!.flowCommitPhase).toBe('idle');
        act(() => { refs.publish!.setFlowCommitDialogOpen(true); });
        await screen.findByRole('dialog', { name: '提交改动' });
        await act(async () => {
            await refs.publish!.handleFlowCommit('saved-only');
            await refs.publish!.handleFlowCommitAndPush('saved-only');
        });
        await flushRealMicrotasks();
        expect(['committing', 'pushing']).not.toContain(refs.publish!.flowCommitPhase);
        expect(commitCallCount).toBe(0);
        expect(pushFlowCallCount).toBe(0);
        expect(putRequestsLog.length).toBe(0);
    });

    it('P1 4-②③: valid push pending blocks Esc; after storage branch invalidates attempt Esc closes immediately and late push cannot corrupt', async () => {
        const { refs } = renderChain();
        await openLoadedFlowOnBranchA(refs);
        pushFlowBehavior = 'manual';
        pushFlowGate = deferred<unknown>();
        act(() => { refs.publish!.handleOpenFlowCommitDialog(); });
        const dialog = await screen.findByRole('dialog', { name: '提交改动' });
        fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: '联推挂起测关闭' } });
        await waitFor(() => expect((within(dialog).getByRole('button', { name: '提交并推送' }) as HTMLButtonElement).disabled).toBe(false));

        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));
        await screen.findByText('本地提交已完成，正在推送到远端…');
        expect(refs.publish!.flowCommitPhase).toBe('pushing');

        // While genuinely valid and pushing, Esc is prevented.
        fireEvent.keyDown(document.body, { key: 'Escape', code: 'Escape' });
        await act(async () => { await Promise.resolve(); });
        expect(screen.queryByRole('dialog', { name: '提交改动' })).not.toBeNull();

        // Now external global storage branch changes -> attempt invalid -> Esc closes immediately without resolving push.
        setSelectedOfflineBranch(GROUP_ID, 'branch-B');
        fireEvent.keyDown(document.body, { key: 'Escape', code: 'Escape' });
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        expect(refs.publish!.pushingFlow).toBe(false);
        expect(refs.publish!.committing).toBe(false);
        expect(refs.publish!.flowCommitPhase).not.toBe('pushing');

        // Late push completion must not reopen dialog or emit fake success toast.
        await act(async () => {
            pushFlowGate!.resolve({ pushed: true, success: true, branch: 'branch-A', afterSha: 'sha', syncTriggered: true, warning: null });
            await Promise.resolve();
        });
        await flushRealMicrotasks();
        expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
        expect(useFeedbackStore.getState().current?.title).not.toContain('已推送到远端分支');
    });

    it('P1 4-②b: page branch prop change mid-push resets attempt out of busy phase (never leaves unlocked-open pushing limbo)', async () => {
        const { refs, update } = renderChain({ branchLabel: 'branch-A' });
        await openLoadedFlowOnBranchA(refs);
        pushFlowBehavior = 'manual';
        pushFlowGate = deferred<unknown>();
        act(() => { refs.publish!.handleOpenFlowCommitDialog(); });
        const dialog = await screen.findByRole('dialog', { name: '提交改动' });
        fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: '页面切分支联推' } });
        await waitFor(() => expect((within(dialog).getByRole('button', { name: '提交并推送' }) as HTMLButtonElement).disabled).toBe(false));
        fireEvent.click(within(dialog).getByRole('button', { name: '提交并推送' }));
        await screen.findByText('本地提交已完成，正在推送到远端…');

        update({ branchLabel: 'branch-B' });
        await flushRealMicrotasks();
        expect(['committing', 'pushing']).not.toContain(refs.publish!.flowCommitPhase);
        expect(refs.publish!.pushingFlow).toBe(false);
        expect(refs.publish!.isFlowDialogBusyLive()).toBe(false);
        // If dialog still mounted open, Esc or close button must close immediately.
        if (refs.publish!.flowCommitDialogOpen) {
            fireEvent.keyDown(document.body, { key: 'Escape', code: 'Escape' });
            await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
        }
    });
});
