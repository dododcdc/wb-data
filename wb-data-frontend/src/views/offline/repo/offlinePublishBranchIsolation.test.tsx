import { act, fireEvent, render, renderHook, screen, waitFor, within } from '@testing-library/react';
import type { AxiosResponse, InternalAxiosRequestConfig } from 'axios';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import request from '../../../utils/request';
import { useFeedbackStore } from '../../../hooks/useOperationFeedback';
import { clearSelectedOfflineBranch, getSelectedOfflineBranch, setSelectedOfflineBranch } from '../../../utils/offlineBranchStore';
import type { OfflineFlowDocument, OfflineRepoStatus, PushResult } from '../../../api/offline';
import { OperationFeedback } from '../../../components/OperationFeedback';
import { useFlowEditingSession } from '../draft/useFlowEditingSession';
import { useOfflinePublishWorkflow } from './useOfflinePublishWorkflow';
import { useOfflineRepositoryWorkflow } from './useOfflineRepositoryWorkflow';
import { OfflineCommitDialogs } from './OfflineCommitDialogs';
import { OfflineRepositoryDialogs } from './OfflineRepositoryDialogs';

interface RecordedRequest {
    method: string;
    url: string;
    path: string;
    query: string;
    body: Record<string, unknown> | null;
    branchHeader: string | null;
}

function makeDoc(path: string, flowId: string): OfflineFlowDocument {
    return {
        groupId: 1,
        path,
        flowId,
        namespace: 'test',
        documentHash: `hash-${flowId}`,
        documentUpdatedAt: 100,
        runtimeTimezone: 'Asia/Shanghai',
        stages: [
            {
                stageId: 'main',
                parallel: false,
                nodes: [
                    {
                        taskId: 'shell_1',
                        kind: 'SHELL',
                        scriptPath: 'scripts/shell_1.sh',
                        scriptContent: 'echo ok',
                    },
                ],
            },
        ],
        edges: [],
        layout: { shell_1: { x: 100, y: 100 } },
    } as unknown as OfflineFlowDocument;
}

function deferred<T>() {
    let resolve!: (v: T) => void;
    let reject!: (e: unknown) => void;
    const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej; });
    return { promise, resolve, reject };
}

function makeStatus(branch: string, overrides: Partial<OfflineRepoStatus> = {}): OfflineRepoStatus {
    return {
        groupId: 1,
        repoPath: '/repo',
        exists: true,
        gitInitialized: true,
        dirty: true,
        ahead: true,
        hasRemote: true,
        hasUpstream: true,
        branch,
        headCommitId: 'sha-base',
        headCommitMessage: 'base',
        headCommitAt: '2026-12-28T00:00:00Z',
        pendingDeletions: [],
        ...overrides,
    };
}

describe('P0①② real axios interceptor + memory adapter branch isolation', () => {
    const originalAdapter = request.defaults.adapter;
    let log: RecordedRequest[];
    let docs: Record<string, OfflineFlowDocument>;
    let putGate: ReturnType<typeof deferred<OfflineFlowDocument>> | null;
    let commitGate: ReturnType<typeof deferred<unknown>> | null;
    let statusGetBehavior: (path: string, branchHeader: string | null) => unknown | Promise<unknown>;

    function okResponse(config: InternalAxiosRequestConfig, data: unknown): AxiosResponse {
        return {
            data: { code: 200, message: 'ok', success: true, data },
            status: 200,
            statusText: 'OK',
            headers: {},
            config,
        };
    }

    beforeEach(() => {
        log = [];
        putGate = null;
        commitGate = null;
        clearSelectedOfflineBranch(1);
        setSelectedOfflineBranch(1, 'branch-A');
        useFeedbackStore.setState({ current: null, timerId: null });
        docs = {
            '_flows/a/flow.yaml': makeDoc('_flows/a/flow.yaml', 'flow_a'),
            '_flows/b/flow.yaml': makeDoc('_flows/b/flow.yaml', 'flow_b'),
        };
        statusGetBehavior = (path) => {
            return { groupId: 1, flowPath: path, dirty: true, ahead: true };
        };

        request.defaults.adapter = async (config) => {
            const fullUrl = config.url ?? '';
            const [pathPart, query = ''] = fullUrl.split('?');
            const method = (config.method ?? 'get').toUpperCase();
            const branchHeader = config.headers && 'X-Offline-Branch' in config.headers
                ? String(config.headers['X-Offline-Branch'] ?? '')
                : null;
            let body: Record<string, unknown> | null = null;
            if (typeof config.data === 'string') {
                try { body = JSON.parse(config.data) as Record<string, unknown>; } catch { body = null; }
            }
            log.push({ method, url: fullUrl, path: pathPart, query, body, branchHeader });

            if (method === 'GET' && pathPart.endsWith('/flows/document')) {
                const flowPath = new URLSearchParams(query).get('path') ?? '_flows/a/flow.yaml';
                return okResponse(config, docs[flowPath] ?? makeDoc(flowPath, 'generic'));
            }
            if (method === 'PUT' && pathPart.endsWith('/flows/document')) {
                const saved = {
                    ...docs[String(body?.path)] ?? makeDoc(String(body?.path), 'saved'),
                    stages: (body?.stages as never) ?? [],
                    edges: (body?.edges as never) ?? [],
                    layout: (body?.layout as never) ?? {},
                    runtimeTimezone: String(body?.runtimeTimezone ?? 'Asia/Shanghai'),
                    documentHash: `saved-hash-${log.length}`,
                    documentUpdatedAt: 200 + log.length,
                } as OfflineFlowDocument;
                if (putGate) {
                    const value = await putGate.promise;
                    return okResponse(config, value);
                }
                return okResponse(config, saved);
            }
            if (method === 'GET' && pathPart.endsWith('/repo/commit/flow/status')) {
                const flowPath = new URLSearchParams(query).get('path') ?? '';
                const result = await statusGetBehavior(flowPath, branchHeader);
                return okResponse(config, result);
            }
            if (method === 'GET' && pathPart.endsWith('/repo/status')) {
                return okResponse(config, makeStatus(branchHeader || getSelectedOfflineBranch(1) || 'branch-A'));
            }
            if (method === 'GET' && pathPart.endsWith('/repo/remote')) {
                return okResponse(config, { hasRemote: true, remoteUrl: 'https://example.com/r.git' });
            }
            if (method === 'POST' && pathPart.endsWith('/repo/commit/flow')) {
                if (commitGate) await commitGate.promise;
                return okResponse(config, {
                    success: true,
                    message: '提交成功',
                    pendingDeletions: [],
                    committedFiles: [String(body?.flowPath)],
                });
            }
            if (method === 'POST' && pathPart.endsWith('/repo/push/flow')) {
                const result: PushResult = {
                    success: true,
                    pushed: true,
                    branch: branchHeader || 'branch-A',
                    afterSha: 'sha-after',
                    syncTriggered: true,
                    warning: null,
                };
                return okResponse(config, result);
            }
            if (method === 'POST' && pathPart.endsWith('/repo/push')) {
                const result: PushResult = {
                    success: true,
                    pushed: true,
                    branch: branchHeader || 'branch-A',
                    message: '推送成功',
                };
                return okResponse(config, result);
            }
            return okResponse(config, {});
        };
    });

    afterEach(() => {
        request.defaults.adapter = originalAdapter;
        clearSelectedOfflineBranch(1);
        useFeedbackStore.setState({ current: null, timerId: null });
    });

    function renderRealChain() {
        const refs: {
            session: ReturnType<typeof useFlowEditingSession> | null;
            publish: ReturnType<typeof useOfflinePublishWorkflow> | null;
            repo: ReturnType<typeof useOfflineRepositoryWorkflow> | null;
        } = { session: null, publish: null, repo: null };

        function Harness() {
            const showFeedback = useFeedbackStore((s) => s.show);
            const repo = useOfflineRepositoryWorkflow({
                groupId: 1,
                canManageBranches: true,
                showFeedback,
            });
            const session = useFlowEditingSession({
                groupId: 1,
                loadScheduleSnapshot: vi.fn().mockResolvedValue(undefined),
                showFeedback,
                refreshRepoStatus: repo.refreshRepoStatus,
            });
            const publish = useOfflinePublishWorkflow({
                groupId: 1,
                activeFlowPath: session.activeFlowPath,
                flowDocument: session.flowDocument,
                branchLabel: repo.branchLabel,
                currentBranch: repo.repoStatus?.branch ?? null,
                isGroupAdmin: true,
                isDirty: session.isDirty,
                activeRollbackIssues: {},
                validateDocumentForAction: session.validateDocumentForAction,
                flushDraftNow: session.flushDraftNow,
                commitCurrentFlow: session.commitCurrentFlow,
                commitRepository: repo.commitRepo,
                refreshRemoteStatus: repo.refreshRemoteStatus,
                refreshRepoStatus: repo.refreshRepoStatus,
                refreshFlowCommitStatus: session.refreshFlowCommitStatus,
                refreshDeployment: () => {},
                setRebuildDialogOpen: repo.setRebuildDialogOpen,
                showFeedback,
            });
            refs.session = session;
            refs.publish = publish;
            refs.repo = repo;

            return (
                <>
                    <button type="button" onClick={publish.handleOpenFlowCommitDialog}>打开提交弹窗</button>
                    <button type="button" onClick={() => repo.setPushDialogOpen(true)}>打开仓库推送</button>
                    <OfflineCommitDialogs
                        flowCommitOpen={publish.flowCommitDialogOpen}
                        repoCommitOpen={publish.repoCommitDialogOpen}
                        commitMessage={publish.commitMessage}
                        committing={publish.committing}
                        flowDraftDirty={session.isDirty}
                        flowCommitDirty={session.flowCommitDirty}
                        repoDraftDirty={false}
                        repoDirty={false}
                        onFlowCommitOpenChange={publish.handleFlowCommitDialogOpenChange}
                        onRepoCommitOpenChange={publish.setRepoCommitDialogOpen}
                        onCommitMessageChange={publish.setCommitMessage}
                        onCommitFlow={(m) => void publish.handleFlowCommit(m)}
                        onCommitAndPushFlow={(m) => void publish.handleFlowCommitAndPush(m)}
                        onCommitRepo={(m) => void publish.handleRepoCommit(m)}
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
                    />
                    <OfflineRepositoryDialogs
                        pushDialogOpen={repo.pushDialogOpen}
                        pushLoading={repo.pushLoading}
                        pushError={repo.pushError}
                        onPushDialogOpenChange={repo.setPushDialogOpen}
                        onPush={() => void repo.push()}
                        discardBranchSwitchOpen={false}
                        branchSwitching={false}
                        pendingBranchSwitch={null}
                        onDiscardBranchSwitchOpenChange={() => {}}
                        onConfirmDiscardDraftAndSwitchBranch={() => {}}
                        currentBranchLabel="branch-A"
                        branchDirtyDialogOpen={false}
                        branchDirtyState={null}
                        onBranchDirtyDialogOpenChange={() => {}}
                        onOpenRepoCommitFromDirtyDialog={() => {}}
                        rebuildDialogOpen={repo.rebuildDialogOpen}
                        rebuildLoading={repo.rebuildLoading}
                        onRebuildDialogOpenChange={repo.setRebuildDialogOpen}
                        onRebuildRemote={() => {}}
                    />
                    <OperationFeedback />
                </>
            );
        }

        render(<Harness />);
        return refs;
    }

    async function flushChainMicrotasks() {
        for (let i = 0; i < 8; i += 1) {
            await act(async () => { await Promise.resolve(); });
        }
    }

    async function openDirtyFlowA(refs: ReturnType<typeof renderRealChain>) {
        await act(async () => {
            await refs.repo!.refreshRepoStatus();
        });
        expect(getSelectedOfflineBranch(1)).toBe('branch-A');
        await act(async () => {
            await refs.session!.openFlowDocument('_flows/a/flow.yaml');
        });
        await act(async () => {
            refs.session!.addNode('SHELL', { x: 260, y: 240 });
        });
        expect(refs.session!.isDirty).toBe(true);
    }

    it('P0①-a: confirm-time branch drift (another tab switched A→B in storage) sends 0 PUT, 0 commit, 0 push and shows inline drift prompt', async () => {
        const refs = renderRealChain();
        await openDirtyFlowA(refs);

        await act(async () => {
            refs.publish!.handleOpenFlowCommitDialog();
        });
        const dialog = await screen.findByRole('dialog', { name: '提交改动' });
        fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: '分支漂移拦截测试' } });
        await waitFor(() => {
            expect((within(dialog).getByRole('button', { name: '保存、提交并推送' }) as HTMLButtonElement).disabled).toBe(false);
        });

        const countWrites = () => log.filter((r) =>
            (r.method === 'PUT' && r.path.endsWith('/flows/document'))
            || (r.method === 'POST' && (r.path.endsWith('/repo/commit/flow') || r.path.endsWith('/repo/push/flow'))),
        ).length;
        const writesBefore = countWrites();
        expect(writesBefore).toBe(0);

        // Another tab silently changes shared store/localStorage branch A -> B while dialog is open.
        setSelectedOfflineBranch(1, 'branch-B');

        fireEvent.click(within(dialog).getByRole('button', { name: '保存、提交并推送' }));
        await new Promise((r) => setTimeout(r, 60));

        expect(countWrites()).toBe(0);
        expect(screen.getByRole('dialog', { name: '提交改动' })).toBeTruthy();
        const alertBlock = within(dialog).getByRole('alert');
        expect(alertBlock.textContent).toContain('页面显示分支为');
        expect(alertBlock.textContent).toContain('branch-A');
        expect(alertBlock.textContent).toContain('branch-B');
        expect(alertBlock.textContent).toContain('为避免推错分支');

        // Dialog is unlocked and can be closed safely via Esc.
        fireEvent.keyDown(document.body, { key: 'Escape', code: 'Escape' });
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull());
    });

    it('P0①-b: confirm on branch A then mid-chain storage switch to B pins headers to A and invalidates further chain steps without half-branch writes', async () => {
        const refs = renderRealChain();
        await openDirtyFlowA(refs);
        log.length = 0; // focus on requests from confirm onwards

        putGate = deferred<OfflineFlowDocument>();
        await act(async () => {
            refs.publish!.handleOpenFlowCommitDialog();
        });
        const dialog = await screen.findByRole('dialog', { name: '提交改动' });
        fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: '确认后另一标签切分支' } });
        await waitFor(() => {
            expect((within(dialog).getByRole('button', { name: '保存、提交并推送' }) as HTMLButtonElement).disabled).toBe(false);
        });

        // Confirm while branch is A
        fireEvent.click(within(dialog).getByRole('button', { name: '保存、提交并推送' }));

        // Wait until PUT /flows/document has been dispatched
        await waitFor(() => {
            expect(log.some((r) => r.method === 'PUT' && r.path.endsWith('/flows/document'))).toBe(true);
        });
        // Now another tab switches shared storage branch to B while PUT is in flight
        setSelectedOfflineBranch(1, 'branch-B');

        const putRecord = log.find((r) => r.method === 'PUT' && r.path.endsWith('/flows/document'))!;
        const putNodes = (putRecord.body?.stages as Array<{ nodes: Array<{ taskId: string }> }>)[0].nodes.map((n) => n.taskId);
        const savedDoc = {
            ...docs['_flows/a/flow.yaml'],
            stages: putRecord.body!.stages as never,
            edges: putRecord.body!.edges as never,
            layout: putRecord.body!.layout as never,
            documentHash: 'hash-after-save-a',
            documentUpdatedAt: 999,
        } as OfflineFlowDocument;
        await act(async () => {
            putGate!.resolve(savedDoc);
            putGate = null;
        });
        await flushChainMicrotasks();

        expect(putNodes.length).toBeGreaterThan(1); // contains added node (dirty draft was saved)
        const puts = log.filter((r) => r.method === 'PUT' && r.path.endsWith('/flows/document'));
        const commits = log.filter((r) => r.method === 'POST' && r.path.endsWith('/repo/commit/flow'));
        const pushes = log.filter((r) => r.method === 'POST' && r.path.endsWith('/repo/push/flow'));

        // Round-3 unified isAttemptCurrent: storage branch drift invalidates in-flight chain -> subsequent commit/push not sent.
        expect(puts.length).toBe(1);
        expect(commits.length).toBe(0);
        expect(pushes.length).toBe(0);
        expect(puts[0].branchHeader).toBe('branch-A');
        // Never leaves dialog permanently stuck in pushing; no request carries B.
        expect(refs.publish!.flowCommitPhase).not.toBe('pushing');
        expect(log.every((r) => r.branchHeader !== 'branch-B')).toBe(true);
    });

    it('P0①-b2: clean branch A full chain (PUT + status GET + commit + push) all carry explicit X-Offline-Branch=A header', async () => {
        const refs = renderRealChain();
        await openDirtyFlowA(refs);
        act(() => { refs.publish!.handleOpenFlowCommitDialog(); });
        const dialog = await screen.findByRole('dialog', { name: '提交改动' });
        fireEvent.change(within(dialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: '纯A链路头锁定' } });
        await waitFor(() => {
            expect((within(dialog).getByRole('button', { name: '保存、提交并推送' }) as HTMLButtonElement).disabled).toBe(false);
        });
        log.length = 0;
        fireEvent.click(within(dialog).getByRole('button', { name: '保存、提交并推送' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull(), { timeout: 3000 });
        const chain = log.filter((r) =>
            (r.method === 'PUT' && r.path.endsWith('/flows/document'))
            || (r.method === 'GET' && r.path.endsWith('/repo/commit/flow/status'))
            || (r.method === 'POST' && r.path.endsWith('/repo/commit/flow'))
            || (r.method === 'POST' && r.path.endsWith('/repo/push/flow')));
        expect(chain.filter((r) => r.method === 'PUT')).toHaveLength(1);
        expect(chain.filter((r) => r.method === 'POST' && r.path.endsWith('/repo/commit/flow'))).toHaveLength(1);
        expect(chain.filter((r) => r.method === 'POST' && r.path.endsWith('/repo/push/flow'))).toHaveLength(1);
        expect(chain.length).toBeGreaterThanOrEqual(4);
        for (const r of chain) {
            expect(r.branchHeader).toBe('branch-A');
        }
    });

    it('P0②: top repo push opened on branch A then storage switched to B blocks confirm with 0 repo/push and recovers on A', async () => {
        const refs = renderRealChain();
        await act(async () => {
            await refs.repo!.refreshRepoStatus();
        });
        expect(getSelectedOfflineBranch(1)).toBe('branch-A');

        fireEvent.click(screen.getByRole('button', { name: '打开仓库推送' }));
        const dialog = await screen.findByRole('dialog', { name: '推送' });

        // Another tab silently changes branch to B while repo push dialog is open
        setSelectedOfflineBranch(1, 'branch-B');
        const repoPushCountBefore = log.filter((r) => r.method === 'POST' && r.path.endsWith('/repo/push')).length;
        fireEvent.click(within(dialog).getByRole('button', { name: '推送' }));
        await new Promise((r) => setTimeout(r, 50));

        expect(log.filter((r) => r.method === 'POST' && r.path.endsWith('/repo/push')).length).toBe(repoPushCountBefore);
        expect(screen.getByRole('dialog', { name: '推送' })).toBeTruthy();
        const alertBlock = within(dialog).getByRole('alert');
        expect(alertBlock.textContent).toContain('页面显示分支为');
        expect(alertBlock.textContent).toContain('为避免推错分支');

        // Close blocked dialog, switch back to A and reopen -> normal push carries frozen branch A header
        fireEvent.click(within(dialog.querySelector('.dialog-footer') as HTMLElement).getByRole('button', { name: '关闭' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '推送' })).toBeNull());
        setSelectedOfflineBranch(1, 'branch-A');
        fireEvent.click(screen.getByRole('button', { name: '打开仓库推送' }));
        const reopened = await screen.findByRole('dialog', { name: '推送' });
        fireEvent.click(within(reopened).getByRole('button', { name: '推送' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '推送' })).toBeNull());

        const repoPushPosts = log.filter((r) => r.method === 'POST' && r.path.endsWith('/repo/push'));
        expect(repoPushPosts).toHaveLength(repoPushCountBefore + 1);
        expect(repoPushPosts[repoPushPosts.length - 1].branchHeader).toBe('branch-A');
    });

    it('P1③-c: stale branch A repo/status response arriving after store switched to B never overwrites store branch or repoStatus', async () => {
        const refs = renderRealChain();
        await act(async () => {
            await refs.repo!.refreshRepoStatus();
        });
        expect(getSelectedOfflineBranch(1)).toBe('branch-A');

        // Install one-shot slow status GET via adapter override
        const original = request.defaults.adapter;
        const slowGate = deferred<void>();
        let slowUsed = false;
        request.defaults.adapter = async (config) => {
            const pathPart = (config.url ?? '').split('?')[0];
            if (!slowUsed && pathPart.endsWith('/repo/status')) {
                slowUsed = true;
                await slowGate.promise;
                return okResponse(config, makeStatus('branch-A', { ahead: true, headCommitId: 'stale-head-from-A' }));
            }
            if (typeof original === 'function') return original(config);
            throw new Error('unexpected non-function adapter');
        };

        let refreshPromise!: Promise<void>;
        await act(async () => {
            refreshPromise = refs.repo!.refreshRepoStatus();
        });
        await waitFor(() => expect(slowUsed).toBe(true));

        // Another tab silently switches storage branch to B while A's GET is in flight
        setSelectedOfflineBranch(1, 'branch-B');
        await act(async () => {
            slowGate.resolve();
            await refreshPromise;
        });
        request.defaults.adapter = original;

        expect(getSelectedOfflineBranch(1)).toBe('branch-B');
        expect(refs.repo!.repoStatus?.headCommitId).not.toBe('stale-head-from-A');
        expect(refs.repo!.repoStatus?.headCommitId).toBe('sha-base');
    });
});

describe('P1③ task commit status key isolation (real session hook)', () => {
    const originalAdapter = request.defaults.adapter;
    let log: RecordedRequest[];
    let commitGate: ReturnType<typeof deferred<void>> | null;
    let statusGetHandler: (flowPath: string) => Promise<unknown> | unknown;

    beforeEach(() => {
        log = [];
        commitGate = null;
        clearSelectedOfflineBranch(1);
        setSelectedOfflineBranch(1, 'branch-A');
        useFeedbackStore.setState({ current: null, timerId: null });
        statusGetHandler = (flowPath) => ({ groupId: 1, flowPath, dirty: false, ahead: false });

        request.defaults.adapter = async (config) => {
            const fullUrl = config.url ?? '';
            const [pathPart, query = ''] = fullUrl.split('?');
            const method = (config.method ?? 'get').toUpperCase();
            log.push({
                method,
                url: fullUrl,
                path: pathPart,
                query,
                body: null,
                branchHeader: config.headers && 'X-Offline-Branch' in config.headers ? String(config.headers['X-Offline-Branch'] ?? '') : null,
            });
            if (method === 'GET' && pathPart.endsWith('/flows/document')) {
                const flowPath = new URLSearchParams(query).get('path') ?? '';
                const ok = (data: unknown) => ({
                    data: { code: 200, success: true, data },
                    status: 200,
                    statusText: 'OK',
                    headers: {},
                    config,
                } as AxiosResponse);
                return ok(makeDoc(flowPath, flowPath.includes('b') ? 'flow_b' : 'flow_a'));
            }
            if (method === 'GET' && pathPart.endsWith('/repo/commit/flow/status')) {
                const flowPath = new URLSearchParams(query).get('path') ?? '';
                const value = await statusGetHandler(flowPath);
                return {
                    data: { code: 200, success: true, data: value },
                    status: 200,
                    statusText: 'OK',
                    headers: {},
                    config,
                } as AxiosResponse;
            }
            if (method === 'POST' && pathPart.endsWith('/repo/commit/flow')) {
                if (commitGate) await commitGate.promise;
                return {
                    data: { code: 200, success: true, data: { success: true, message: '提交成功' } },
                    status: 200,
                    statusText: 'OK',
                    headers: {},
                    config,
                } as AxiosResponse;
            }
            return {
                data: { code: 200, success: true, data: {} },
                status: 200,
                statusText: 'OK',
                headers: {},
                config,
            } as AxiosResponse;
        };
    });

    afterEach(() => {
        request.defaults.adapter = originalAdapter;
        clearSelectedOfflineBranch(1);
    });

    it('P1③-a: switching A(ahead=true) to B with failing GET never carries A ahead/dirty into B and marks stale', async () => {
        statusGetHandler = (flowPath) => {
            if (flowPath === '_flows/a/flow.yaml') return { groupId: 1, flowPath, dirty: true, ahead: true };
            return Promise.reject(new Error('B status GET fail'));
        };
        const { result } = renderHook(() => useFlowEditingSession({
            groupId: 1,
            loadScheduleSnapshot: vi.fn().mockResolvedValue(undefined),
            showFeedback: vi.fn(),
            refreshRepoStatus: vi.fn().mockResolvedValue(undefined),
        }));

        await act(async () => {
            await result.current.openFlowDocument('_flows/a/flow.yaml');
        });
        await waitFor(() => expect(result.current.flowAhead).toBe(true));
        expect(result.current.flowCommitDirty).toBe(true);

        await act(async () => {
            await result.current.openFlowDocument('_flows/b/flow.yaml');
        });
        await waitFor(() => expect(result.current.activeFlowPath).toBe('_flows/b/flow.yaml'));
        await new Promise((r) => setTimeout(r, 30));

        expect(result.current.flowAhead).toBe(false);
        expect(result.current.flowCommitDirty).toBe(false);
        expect(result.current.flowCommitStatusStale).toBe(true);
    });

    it('P1③-b: A commit resolving after switch to B issues no A GET and does not bump seq blocking B in-flight GET', async () => {
        const bGate = deferred<unknown>();
        statusGetHandler = (flowPath) => {
            if (flowPath === '_flows/b/flow.yaml') {
                return bGate.promise.then(() => ({ groupId: 1, flowPath, dirty: false, ahead: true }));
            }
            return { groupId: 1, flowPath, dirty: false, ahead: true };
        };
        const { result } = renderHook(() => useFlowEditingSession({
            groupId: 1,
            loadScheduleSnapshot: vi.fn().mockResolvedValue(undefined),
            showFeedback: vi.fn(),
            refreshRepoStatus: vi.fn().mockResolvedValue(undefined),
        }));

        await act(async () => {
            await result.current.openFlowDocument('_flows/a/flow.yaml');
        });
        await waitFor(() => expect(result.current.flowAhead).toBe(true));

        // Start direct session commit for A (non-suppressed path hits internal post-commit status refresh)
        commitGate = deferred<void>();
        let commitPromise!: Promise<boolean>;
        await act(async () => {
            commitPromise = result.current.commitCurrentFlow('commit A', 'saved-only');
        });
        await waitFor(() => log.some((r) => r.method === 'POST' && r.path.endsWith('/repo/commit/flow')));

        // Switch to flow B while A commit is still in flight
        await act(async () => {
            await result.current.openFlowDocument('_flows/b/flow.yaml');
        });
        await waitFor(() => expect(result.current.activeFlowPath).toBe('_flows/b/flow.yaml'));

        const aStatusGetsBefore = log.filter((r) => r.method === 'GET'
            && r.path.endsWith('/repo/commit/flow/status')
            && new URLSearchParams(r.query).get('path') === '_flows/a/flow.yaml').length;

        // Now A commit finishes late -> its internal refresh must NOT fire GET for stale session key or steal seq
        await act(async () => {
            commitGate!.resolve();
            commitGate = null;
            await commitPromise;
        });
        await new Promise((r) => setTimeout(r, 30));

        const aStatusGetsAfter = log.filter((r) => r.method === 'GET'
            && r.path.endsWith('/repo/commit/flow/status')
            && new URLSearchParams(r.query).get('path') === '_flows/a/flow.yaml').length;
        expect(aStatusGetsAfter).toBe(aStatusGetsBefore);

        // B's earlier in-flight GET resolves NOW -> must apply to B's state (not dropped by seq bumped from A)
        await act(async () => {
            bGate.resolve('ok');
            await bGate.promise;
        });
        await waitFor(() => expect(result.current.flowAhead).toBe(true));
        expect(result.current.flowCommitStatusStale).toBe(false);
    });
});
