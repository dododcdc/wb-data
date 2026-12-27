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
import { OfflineFlowPushDialog } from './OfflineFlowPushDialog';
import { readRecoverySnapshot } from '../draft/recoverySnapshotStore';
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
    const originalAdapter = request.defaults.adapter;
    const path = '_flows/a/flow.yaml';
    let beforeDocumentResponse: (method: string) => Promise<number>;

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
            captureSessionGuard: session.captureSessionGuard,
            commitCurrentFlow: session.commitCurrentFlow,
            commitRepository: repo.commitRepo,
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
                <OfflineFlowPushDialog
                    open={publish.flowPushDialogOpen}
                    flowLabel="任务"
                    branchLabel={repo.branchLabel}
                    pushing={publish.pushingFlow}
                    isPushBusyLive={publish.isPushBusyLive}
                    hasUncommittedChanges={false}
                    onClose={() => publish.handleFlowPushDialogOpenChange(false)}
                    onConfirmPush={() => void publish.handleConfirmPushCurrentFlow()}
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
        beforeDocumentResponse = async () => 200;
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
            if (method === 'POST' && pathPart.endsWith('/repo/commit')) {
                return okResponse(config, { success: true, message: '仓库提交成功' });
            }
            if (pathPart.endsWith('/flows/document')) {
                const status = await beforeDocumentResponse(method);
                if (status !== 200) throw errResponse(config, status, { code: status, message: '保存失败' });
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
        request.defaults.adapter = originalAdapter;
        useFeedbackStore.getState().dismiss();
        if (vi.isFakeTimers()) vi.clearAllTimers();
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

    function pauseNextDocument() {
        const gate = deferred<number>();
        beforeDocumentResponse = () => {
            beforeDocumentResponse = async () => 200;
            return gate.promise;
        };
        return gate;
    }

    it.each(['reset', 'storage'])('P0① drops GET A after %s switches to B through debounce', async change => {
        vi.useFakeTimers();
        const { refs } = renderChain();
        const gate = pauseNextDocument();
        let opening!: Promise<boolean>;
        await act(async () => { opening = refs.session!.openFlowDocument(path); });
        expect(log[log.length - 1]?.branchHeader).toBe('branch-A');
        setSelectedOfflineBranch(1, 'branch-B');
        if (change === 'reset') act(() => refs.session!.resetAfterBranchSwitch());
        await act(async () => { gate.resolve(200); await opening; });
        if (refs.session!.flowDocument) act(() => { refs.session!.addNode('SHELL', { x: 0, y: 0 }); });
        await act(async () => { await vi.advanceTimersByTimeAsync(2300); });
        expect(putHeaderHistory).toEqual([]);
        expect(refs.session!.flowDocument).toBeNull();
        expect(refs.session!.flowLoading).toBe(false);
    });

    it('P0① keeps newest GET loading despite late response and rejected empty/dirty opens', async () => {
        const { refs } = renderChain();
        await openLoadedFlowOnBranchA(refs);
        act(() => { refs.session!.addNode('SHELL', { x: 0, y: 0 }); });
        const first = pauseNextDocument();
        let old!: Promise<boolean>;
        await act(async () => { old = refs.session!.openFlowDocument(path); });
        const second = pauseNextDocument();
        let latest!: Promise<boolean>;
        await act(async () => {
            latest = refs.session!.openFlowDocument(path);
            expect(await refs.session!.openFlowDocument(' ')).toBe(false);
            expect(await refs.session!.openFlowDocument('_flows/b/flow.yaml')).toBe(false);
        });
        await act(async () => { first.resolve(200); await old; });
        const loading = refs.session!.flowLoading;
        docByPath[path] = makeDoc(path, 'latest');
        await act(async () => { second.resolve(200); await latest; });
        expect(loading).toBe(true);
        expect(refs.session!.flowDocument?.flowId).toBe('latest');
        expect(refs.session!.flowLoading).toBe(false);
    });

    it('P0① late same-path PUT cannot rebase a reopened dirty session or delete its snapshot', async () => {
        const { refs } = renderChain();
        await openLoadedFlowOnBranchA(refs);
        const gate = pauseNextDocument();
        let saving!: Promise<boolean>;
        await act(async () => { saving = refs.session!.persistDraft(); });
        act(() => refs.session!.resetAfterBranchSwitch());
        docByPath[path] = makeDoc(path, 'reopened');
        await act(async () => { await refs.session!.openFlowDocument(path); });
        act(() => {
            refs.session!.addNode('SHELL', { x: 10, y: 10 });
            refs.session!.leaveCurrentFlow();
        });
        await act(async () => { gate.resolve(200); await saving; });
        expect(refs.session!.draftSession?.baseDocument.documentHash).toBe('hash-reopened');
        expect(refs.session!.isDirty).toBe(true);
        expect(readRecoverySnapshot(1, path, 'branch-A')?.document.stages[0].nodes).toHaveLength(2);
    });

    it.each(['before', 'during', 'none'])('P0② conflict overwrite with drift %s latest GET', async drift => {
        const { refs } = renderChain();
        await openLoadedFlowOnBranchA(refs);
        act(() => { refs.session!.addNode('SHELL', { x: 10, y: 10 }); });
        beforeDocumentResponse = async () => 409;
        await act(async () => { await refs.session!.flushDraftNow(); });
        expect(refs.session!.saveConflictState).not.toBeNull();
        const snapshot = readRecoverySnapshot(1, path, 'branch-A');
        expect(snapshot?.document.stages[0].nodes).toHaveLength(2);
        docByPath[path] = makeDoc(path, 'latest');
        if (drift === 'before') setSelectedOfflineBranch(1, 'branch-B');
        const gate = pauseNextDocument();
        let overwrite!: Promise<void>;
        await act(async () => { overwrite = refs.session!.overwriteSaveConflict(); });
        if (drift === 'during') setSelectedOfflineBranch(1, 'branch-B');
        await act(async () => { gate.resolve(200); await overwrite; });
        const docs = log.filter(r => r.pathPart.endsWith('/flows/document'));
        expect(docs.every(r => r.branchHeader === 'branch-A')).toBe(true);
        expect(refs.session!.nodeCount).toBe(2);
        if (drift === 'none') {
            expect(docs.map(r => r.method)).toEqual(['GET', 'PUT', 'GET', 'PUT']);
            expect(docs[docs.length - 1]?.body?.documentHash).toBe('hash-latest');
            expect(refs.session!.isDirty).toBe(false);
            expect(readRecoverySnapshot(1, path, 'branch-A')).toBeNull();
        } else {
            expect(docs).toHaveLength(drift === 'before' ? 2 : 3);
            expect(refs.session!.isDirty).toBe(true);
            expect(refs.session!.draftSession?.baseDocument.documentHash).toBe('hash-flow_a');
            expect(readRecoverySnapshot(1, path, 'branch-A')).toEqual(snapshot);
            expect(useFeedbackStore.getState().current?.title).toContain('分支');
        }
    });

    it.each(['before', 'during', 'session', 'none'])('P0③ repo save and commit with drift %s', async drift => {
        const { refs, update } = renderChain();
        await openLoadedFlowOnBranchA(refs);
        act(() => { refs.session!.addNode('SHELL', { x: 10, y: 10 }); });
        if (drift === 'before' || drift === 'session') setSelectedOfflineBranch(1, 'branch-B');
        if (drift === 'session') {
            await act(async () => { await refs.repo!.refreshRepoStatus(); });
            update({ currentBranch: 'branch-B' });
        }
        act(() => { refs.publish!.handleOpenRepoCommitDialog(); });
        const gate = pauseNextDocument();
        log = [];
        let committing!: Promise<void>;
        await act(async () => { committing = refs.publish!.handleRepoCommit('save-and-commit'); });
        if (drift === 'during') setSelectedOfflineBranch(1, 'branch-B');
        await act(async () => { gate.resolve(200); await committing; });
        expect(log.filter(r => r.branchHeader !== 'branch-A')).toEqual([]);
        expect(log.filter(r => r.pathPart.endsWith('/repo/commit'))).toHaveLength(drift === 'none' ? 1 : 0);
        expect(log.filter(r => r.pathPart.endsWith('/repo/push'))).toHaveLength(0);
        expect(putHeaderHistory).toEqual(['none', 'during'].includes(drift) ? ['branch-A'] : []);
        expect(refs.publish!.committing).toBe(false);
        if (drift === 'none') {
            expect(refs.publish!.repoCommitDialogOpen).toBe(false);
            expect(useFeedbackStore.getState().current?.tone).toBe('success');
        } else {
            expect(useFeedbackStore.getState().current?.title).toContain('分支');
        }
    });

    it.each(['commit', 'push', 'silent'])('P1④ old %s cannot resume after B → A or close a new dialog', async stage => {
        const { refs } = renderChain();
        await openLoadedFlowOnBranchA(refs);
        const gate = deferred<unknown>();
        if (stage !== 'push') commitBehavior = async () => ({ status: 200, body: await gate.promise });
        else { pushFlowBehavior = 'manual'; pushFlowGate = gate; }
        await act(async () => { refs.publish!.handleOpenFlowCommitDialog(); });
        let action!: Promise<void>;
        await act(async () => { action = refs.publish!.handleFlowCommitAndPush('saved-only'); });
        expect(commitCallCount).toBe(1);
        expect(pushFlowCallCount).toBe(stage === 'push' ? 1 : 0);
        setSelectedOfflineBranch(1, 'branch-B');
        if (stage === 'commit') act(() => { refs.publish!.isFlowDialogBusyLive(); });
        if (stage === 'push') fireEvent.keyDown(document.body, { key: 'Escape' });
        setSelectedOfflineBranch(1, 'branch-A');
        if (stage === 'push') await act(async () => { refs.publish!.handleOpenFlowCommitDialog(); });
        await act(async () => { gate.resolve({ success: true, pushed: true, branch: 'branch-A' }); await action; });
        expect(pushFlowCallCount).toBe(stage === 'push' ? 1 : 0);
        expect(refs.publish!.flowCommitDialogOpen).toBe(true);
        expect(refs.publish!.flowCommitPhase).toBe('idle');
        expect(refs.publish!.pushingFlow).toBe(false);
        expect(useFeedbackStore.getState().current).toBeNull();
    });

    it.each(['Escape', 'close', 'cancel'])('P1⑥ standalone %s checks live attempt without rerender', async close => {
        const { refs } = renderChain();
        await openLoadedFlowOnBranchA(refs);
        act(() => refs.publish!.setFlowPushDialogOpen(true));
        if (close === 'cancel') {
            fireEvent.click(screen.getByRole('button', { name: '取消' }));
            expect(refs.publish!.flowPushDialogOpen).toBe(false);
            return;
        }
        pushFlowBehavior = 'manual';
        pushFlowGate = deferred<unknown>();
        let pushing!: Promise<void>;
        await act(async () => { pushing = refs.publish!.handleConfirmPushCurrentFlow(); });
        fireEvent.keyDown(document.body, { key: 'Escape' });
        expect(refs.publish!.flowPushDialogOpen && refs.publish!.pushingFlow).toBe(true);
        setSelectedOfflineBranch(1, 'branch-B');
        if (close === 'Escape') fireEvent.keyDown(document.body, { key: 'Escape' });
        else fireEvent.click(screen.getByRole('button', { name: '关闭' }));
        const state = [refs.publish!.flowPushDialogOpen, refs.publish!.pushingFlow];
        setSelectedOfflineBranch(1, 'branch-A');
        await act(async () => { pushFlowGate!.resolve({ success: true, pushed: true }); await pushing; });
        expect(state).toEqual([false, false]);
        expect(refs.publish!.flowPushDialogOpen).toBe(false);
        expect(useFeedbackStore.getState().current).toBeNull();
    });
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
        expect(useFeedbackStore.getState().current).toBeNull();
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
