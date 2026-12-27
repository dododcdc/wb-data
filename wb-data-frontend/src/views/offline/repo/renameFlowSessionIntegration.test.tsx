import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { AxiosError } from 'axios';
import type { Node } from '@xyflow/react';
import { MemoryRouter, useLocation, useSearchParams } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
    getOfflineFlowCommitStatus,
    getOfflineFlowDocument,
    moveOfflineFlow,
    saveOfflineFlowDocument,
    type OfflineFlowDocument,
    type OfflineFlowNode,
    type OfflineRepoTreeNode,
} from '../../../api/offline';
import type { FlowDraftSession } from '../draft/flowDraftController';
import type { TransferConfig } from '../transfer/transferTypes';
import { useFlowEditingSession } from '../draft/useFlowEditingSession';
import {
    readRecoverySnapshot,
    removeRecoverySnapshot,
    writeRecoverySnapshot,
    type RecoverySnapshot,
} from '../draft/recoverySnapshotStore';
import { OfflineTreeActionDialogs } from './OfflineTreeActionDialogs';
import { useOfflineTreeMutations } from './useOfflineTreeMutations';
import {
    useOfflineWorkbenchUrlRestore,
    useRenamedFlowUrlSync,
} from '../OfflineWorkbenchLifecycle';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        getOfflineFlowDocument: vi.fn(),
        getOfflineFlowCommitStatus: vi.fn(),
        saveOfflineFlowDocument: vi.fn(),
        moveOfflineFlow: vi.fn(),
        moveOfflineFolder: vi.fn(),
        createOfflineFolder: vi.fn(),
        deleteOfflineFlow: vi.fn(),
        deleteOfflineFolder: vi.fn(),
        getOfflineRepoTreeChildren: vi.fn().mockResolvedValue({ childrenByParent: {} }),
        searchOfflineRepoTree: vi.fn().mockResolvedValue({ root: null }),
    };
});

vi.mock('./OfflineRepoTree', async () => import('./offlineRepoTreeDouble.test-helper'));

vi.mock('../../../components/owner/OwnerSelect', () => ({
    OwnerSelect: () => <div data-testid="owner-select-stub" />,
}));

function makeDeferred<T>() {
    const ctor = Promise as unknown as {
        withResolvers<U>(): { promise: Promise<U>; resolve: (value: U) => void; reject: (reason?: unknown) => void };
    };
    return ctor.withResolvers<T>();
}

const SAVE_FAIL_TEXT = '本地未保存改动尚未保存成功，请先保存或处理后再重命名';
const CONFLICT_BLOCK_TEXT = '当前任务有未处理的草稿冲突或尚未完成配置的传输节点，请先处理后再重命名';

function makeFlowDoc(path: string, options?: { flowId?: string; documentHash?: string; scriptContent?: string; transferPreSqlNull?: boolean }): OfflineFlowDocument {
    const flowId = options?.flowId ?? path.split('/').slice(-2)[0] ?? 'flow';
    const node: OfflineFlowNode = {
        taskId: 'node_1',
        kind: 'SHELL',
        scriptPath: `scripts/${flowId}/node_1.sql`,
        scriptContent: options?.scriptContent ?? 'select 1',
    };
    const stages = [{ stageId: 'stage_1', parallel: false, nodes: [node] }];
    if (options?.transferPreSqlNull) {
        stages.push({
            stageId: 'stage_transfer',
            parallel: false,
            nodes: [{
                taskId: 'transfer_1',
                kind: 'TRANSFER',
                scriptPath: `transfers/${flowId}/transfer_1.transfer.json`,
                scriptContent: '',
                transfer: {
                    source: { dataSourceId: 1, database: 'db', table: 't1', where: null },
                    target: { dataSourceId: 2, database: 'db', table: 't2', writeMode: 'append', preSql: null, postSql: null },
                    fieldMappings: [],
                    partitions: [],
                },
            } as unknown as OfflineFlowNode],
        });
    }
    return {
        groupId: 1,
        path,
        flowId,
        namespace: 'team.ns',
        documentHash: options?.documentHash ?? `hash-${flowId}`,
        documentUpdatedAt: 1000,
        runtimeTimezone: 'Asia/Shanghai',
        stages,
        edges: [],
        layout: { node_1: { x: 0, y: 0 } },
    };
}

function makeSnapshotFromDoc(doc: OfflineFlowDocument, baseHash: string): RecoverySnapshot {
    return {
        document: {
            ...doc,
            stages: doc.stages.map((s) => ({ ...s, nodes: s.nodes.map((n) => ({ ...n })) })),
            layout: { ...doc.layout },
        },
        baseDocumentHash: baseHash,
        baseDocumentUpdatedAt: doc.documentUpdatedAt,
        selectedNodeId: null,
        selectedTaskIds: [],
        updatedAt: Date.now(),
    };
}

function makeRepoNode(path: string, kind: 'FLOW' | 'DIRECTORY' = 'FLOW'): OfflineRepoTreeNode {
    const name = path.split('/').filter(Boolean).slice(-1)[0] ?? 'node';
    return {
        id: `${kind}-${path}`,
        name,
        path,
        kind,
        children: [],
        scheduleState: 'NONE',
        schedulePeriod: null,
        dependencyCount: 0,
    } as OfflineRepoTreeNode;
}

interface HarnessHandle {
    openFlow: (path: string) => Promise<boolean>;
    getActivePath: () => string | null;
    getSession: () => FlowDraftSession | null;
    getIsDirty: () => boolean;
    getFlowDoc: () => OfflineFlowDocument | null;
    flowEditingApi: {
        openNodeEditor: (taskId: string) => void;
        updateNodeEditorContent: (content: string) => void;
        stageNodeEditorDraft: (
            content: string,
            dataSourceId?: number,
            dataSourceType?: string,
            transfer?: TransferConfig,
            transferDraft?: TransferConfig,
            transferDraftValid?: boolean,
        ) => void;
        updateCanvasNodes: (nodes: Node[]) => void;
        flushDraftNow: () => Promise<boolean>;
        restoreStaleDraft: () => void;
    };
    treeMutations: {
        openRenameFlowDialogFromContext: (node: OfflineRepoTreeNode) => void;
        setRenameFlowName: (name: string) => void;
        handleRenameFlow: () => Promise<void>;
        renameFlowDialogOpen: boolean;
        renameFlowLoading: boolean;
        renameFlowError: string;
        renameFlowName: string;
    };
}

function clearStorageForGroup() {
    for (const key of Object.keys(localStorage)) {
        if (key.startsWith('wb-data:offline-recovery:') || key.startsWith('wb-data:offline-branch:')) {
            localStorage.removeItem(key);
        }
    }
}

function renderHarness(initialUrl = '/offline?flowPath=_flows%2Fa%2Fflow.yaml&foo=bar') {
    const handle: { current: HarnessHandle | null } = { current: null };
    const showFeedback = vi.fn();
    const refreshRepoTree = vi.fn().mockResolvedValue(undefined);

    function Harness() {
        const [searchParams, setSearchParams] = useSearchParams();
        const location = useLocation();
        const flowEditing = useFlowEditingSession({
            groupId: 1,
            loadScheduleSnapshot: vi.fn().mockResolvedValue(undefined),
            showFeedback,
            refreshRepoStatus: vi.fn().mockResolvedValue(undefined),
        });
        const { handleFlowPathRenamed, consumedFlowPathRef } = useRenamedFlowUrlSync({
            groupId: 1,
            searchParams,
            setSearchParams,
        });
        useOfflineWorkbenchUrlRestore({
            groupId: 1,
            repoTree: { ready: true },
            searchParams,
            openFlowDocument: flowEditing.openFlowDocument,
            consumedFlowPathRef,
        });
        const treeMutations = useOfflineTreeMutations({
            groupId: 1,
            activeFlowPath: flowEditing.activeFlowPath,
            draftSession: flowEditing.draftSession,
            refreshRepoTree,
            openFlowDocument: flowEditing.openFlowDocument,
            leaveCurrentFlow: flowEditing.leaveCurrentFlow,
            setActiveFlowPath: flowEditing.setActiveFlowPath,
            setDraftSession: flowEditing.setDraftSession,
            showFeedback,
            resolveTreeNode: () => null,
            flushPendingDraftIfDirty: flowEditing.flushPendingDraftIfDirty,
            getDraftRenameSnapshot: flowEditing.getDraftRenameSnapshot,
            setDraftPersistencePaused: flowEditing.setDraftPersistencePaused,
            onFlowPathRenamed: handleFlowPathRenamed,
        });

        const treeSnapshot = {
            openRenameFlowDialogFromContext: treeMutations.openRenameFlowDialogFromContext,
            setRenameFlowName: treeMutations.setRenameFlowName,
            handleRenameFlow: treeMutations.handleRenameFlow,
            renameFlowDialogOpen: treeMutations.renameFlowDialogOpen,
            renameFlowLoading: treeMutations.renameFlowLoading,
            renameFlowError: treeMutations.renameFlowError,
            renameFlowName: treeMutations.renameFlowName,
        };
        handle.current = {
            openFlow: flowEditing.openFlowDocument,
            getActivePath: () => flowEditing.activeFlowPath,
            getSession: () => flowEditing.draftSession,
            getIsDirty: () => flowEditing.isDirty,
            getFlowDoc: () => flowEditing.flowDocument,
            flowEditingApi: {
                openNodeEditor: flowEditing.openNodeEditor,
                updateNodeEditorContent: flowEditing.updateNodeEditorContent,
                stageNodeEditorDraft: flowEditing.stageNodeEditorDraft,
                updateCanvasNodes: flowEditing.updateCanvasNodes,
                flushDraftNow: flowEditing.flushDraftNow,
                restoreStaleDraft: flowEditing.restoreStaleDraft,
            },
            treeMutations: treeSnapshot,
        };

        return (
            <>
                <div data-testid="active-path">{flowEditing.activeFlowPath ?? ''}</div>
                <div data-testid="location-search">{location.search}</div>
                <div data-testid="location-key">{location.key}</div>
                <OfflineTreeActionDialogs
                    repoTree={null}
                    canWrite
                    createFlow={{
                        open: treeMutations.newFlowDialogOpen,
                        name: treeMutations.newFlowName,
                        parentPath: treeMutations.newFlowParentPath,
                        pending: treeMutations.newFlowCreating,
                        error: treeMutations.newFlowError,
                        onOpenChange: treeMutations.setNewFlowDialogOpen,
                        onNameChange: treeMutations.setNewFlowName,
                        onParentPathChange: treeMutations.setNewFlowParentPath,
                        onSubmit: treeMutations.handleCreateFlow,
                    }}
                    createFolder={{
                        open: false, name: '', parentPath: '', pending: false,
                        onOpenChange: () => {}, onNameChange: () => {}, onParentPathChange: () => {}, onSubmit: () => {},
                    }}
                    deleteFlow={{
                        open: false, name: '', pending: false, groupId: null, path: '',
                        onOpenChange: () => {}, onSubmit: () => {},
                    }}
                    deleteFolder={{
                        open: false, name: '', pending: false, onOpenChange: () => {}, onSubmit: () => {},
                    }}
                    renameFlow={{
                        open: treeMutations.renameFlowDialogOpen,
                        name: treeMutations.renameFlowName,
                        originalName: treeMutations.renameFlowOriginalName,
                        pending: treeMutations.renameFlowLoading,
                        error: treeMutations.renameFlowError,
                        onOpenChange: treeMutations.setRenameFlowDialogOpen,
                        onNameChange: treeMutations.setRenameFlowName,
                        onSubmit: treeMutations.handleRenameFlow,
                    }}
                    renameFolder={{
                        open: false, name: '', originalName: '', pending: false,
                        onOpenChange: () => {}, onNameChange: () => {}, onSubmit: () => {},
                    }}
                    contextMenu={{
                        open: false, position: null, node: null,
                        onOpenChange: () => {}, onCopyFlowName: () => {}, onOpenNewFlow: () => {},
                        onOpenNewFolder: () => {}, onOpenRenameFlow: () => {}, onOpenRenameFolder: () => {},
                        onOpenDeleteFlow: () => {}, onOpenDeleteFolder: () => {},
                    }}
                />
            </>
        );
    }

    const view = render(
        <MemoryRouter initialEntries={[initialUrl]}>
            <Harness />
        </MemoryRouter>,
    );
    return { ...view, handle, showFeedback, refreshRepoTree };
}

function getRenameDialog() {
    return screen.getByRole('dialog', { name: '重命名任务' });
}

describe('重命名会话集成（真实 useFlowEditingSession + 真实快照存储 + 真实 Router/Dialog DOM）', () => {
    beforeEach(() => {
        clearStorageForGroup();
        vi.mocked(getOfflineFlowDocument).mockReset();
        vi.mocked(saveOfflineFlowDocument).mockReset();
        vi.mocked(moveOfflineFlow).mockReset();
        vi.mocked(getOfflineFlowCommitStatus).mockReset();
        vi.mocked(getOfflineFlowCommitStatus).mockImplementation(async (_groupId, path) => ({
            groupId: 1, flowPath: path, dirty: false, ahead: false,
        } as never));
        vi.mocked(getOfflineFlowDocument).mockImplementation(async (_groupId, path) => makeFlowDoc(path));
        vi.mocked(moveOfflineFlow).mockResolvedValue(undefined as never);
        vi.mocked(saveOfflineFlowDocument).mockImplementation(async (body) => makeFlowDoc(body.path));
    });

    afterEach(() => {
        cleanup();
        clearStorageForGroup();
    });

    it('P1 A→B 当前打开任务重命名后 URL replace 到 B 且不二次拉取 B（GET B 只 1 次、保留 foo 参数）', async () => {
        const oldPath = '_flows/a/flow.yaml';
        const newPath = '_flows/b/flow.yaml';
        const { handle } = renderHarness('/offline?flowPath=_flows%2Fa%2Fflow.yaml&foo=bar');

        await waitFor(() => expect(screen.getByTestId('active-path').textContent).toBe(oldPath));
        expect(vi.mocked(getOfflineFlowDocument).mock.calls.filter(([, p]) => p === oldPath)).toHaveLength(1);

        act(() => {
            handle.current!.treeMutations.openRenameFlowDialogFromContext(makeRepoNode(oldPath));
            handle.current!.treeMutations.setRenameFlowName('b');
        });
        await act(async () => {
            await handle.current!.treeMutations.handleRenameFlow();
        });

        expect(vi.mocked(moveOfflineFlow).mock.calls).toEqual([[1, oldPath, newPath]]);
        expect(screen.getByTestId('active-path').textContent).toBe(newPath);
        expect(handle.current!.getSession()?.path).toBe(newPath);
        expect(handle.current!.getFlowDoc()?.flowId).toBe('b');
        expect(vi.mocked(getOfflineFlowDocument).mock.calls.filter(([, p]) => p === newPath)).toHaveLength(1);
        await waitFor(() => {
            const params = new URLSearchParams(screen.getByTestId('location-search').textContent ?? '');
            expect(params.get('flowPath')).toBe(newPath);
        });
        expect(new URLSearchParams(screen.getByTestId('location-search').textContent ?? '').get('foo')).toBe('bar');
        expect(handle.current!.treeMutations.renameFlowDialogOpen).toBe(false);
    });

    it('P1 URL 的 flowPath 不是被改名任务时不调用导航改 URL（search 与 location.key 不变），也不把画布 C 切走', async () => {
        const pathA = '_flows/a/flow.yaml';
        const pathC = '_flows/c/flow.yaml';
        const { handle } = renderHarness('/offline?flowPath=_flows%2Furl_only%2Fflow.yaml&foo=keep');

        await waitFor(() => expect(screen.getByTestId('active-path').textContent).toBe('_flows/url_only/flow.yaml'));
        await act(async () => {
            await handle.current!.openFlow(pathC);
        });
        expect(screen.getByTestId('active-path').textContent).toBe(pathC);
        const beforeSearch = screen.getByTestId('location-search').textContent;
        const beforeKey = screen.getByTestId('location-key').textContent;

        act(() => {
            handle.current!.treeMutations.openRenameFlowDialogFromContext(makeRepoNode(pathA));
            handle.current!.treeMutations.setRenameFlowName('b');
        });
        await act(async () => {
            await handle.current!.treeMutations.handleRenameFlow();
        });

        expect(vi.mocked(moveOfflineFlow)).toHaveBeenCalledTimes(1);
        expect(screen.getByTestId('location-search').textContent).toBe(beforeSearch);
        expect(screen.getByTestId('location-key').textContent).toBe(beforeKey);
        expect(screen.getByTestId('active-path').textContent).toBe(pathC);
        expect(handle.current!.getSession()?.path).toBe(pathC);
    });

    it('P0 flush 409 冲突返回 false（真实 persistDraft）：0 move、真实 DOM 弹窗与内联提示保留、恢复快照与脏草稿保留', async () => {
        const oldPath = '_flows/a/flow.yaml';
        const conflictError = Object.assign(new AxiosError('Conflict'), {
            response: { status: 409, data: { message: '版本冲突' } },
        });
        vi.mocked(saveOfflineFlowDocument).mockRejectedValue(conflictError);
        const { handle } = renderHarness('/offline');
        await act(async () => {
            await handle.current!.openFlow(oldPath);
        });
        act(() => {
            handle.current!.flowEditingApi.openNodeEditor('node_1');
            handle.current!.flowEditingApi.updateNodeEditorContent('select edited by user');
        });
        expect(handle.current!.getSession()?.path).toBe(oldPath);

        act(() => {
            handle.current!.treeMutations.openRenameFlowDialogFromContext(makeRepoNode(oldPath));
            handle.current!.treeMutations.setRenameFlowName('b');
        });
        await act(async () => {
            fireEvent.click(within(getRenameDialog()).getByRole('button', { name: '重命名' }));
        });

        await waitFor(() => {
            expect(within(getRenameDialog()).getByRole('alert').textContent).toContain(SAVE_FAIL_TEXT);
        });
        expect(vi.mocked(moveOfflineFlow)).not.toHaveBeenCalled();
        expect(vi.mocked(saveOfflineFlowDocument).mock.calls.length).toBeGreaterThan(0);
        expect(screen.getByRole('dialog', { name: '重命名任务' })).toBeTruthy();
        expect((getRenameDialog().querySelector('input') as HTMLInputElement).value).toBe('b');
        expect(handle.current!.getSession()?.path).toBe(oldPath);
        expect(readRecoverySnapshot(1, oldPath)).not.toBeNull();
    });

    it('P0 非 409 保存失败（flush 返回 false 且不抛异常）同样 0 move、保留弹窗输入与草稿', async () => {
        const oldPath = '_flows/a/flow.yaml';
        vi.mocked(saveOfflineFlowDocument).mockRejectedValue(
            Object.assign(new AxiosError('Server Error'), { response: { status: 500, data: {} } }),
        );
        const { handle } = renderHarness('/offline');
        await act(async () => {
            await handle.current!.openFlow(oldPath);
        });
        act(() => {
            handle.current!.flowEditingApi.openNodeEditor('node_1');
            handle.current!.flowEditingApi.updateNodeEditorContent('select unsaved edit');
        });
        const draftBefore = handle.current!.getSession();

        act(() => {
            handle.current!.treeMutations.openRenameFlowDialogFromContext(makeRepoNode(oldPath));
            handle.current!.treeMutations.setRenameFlowName('b');
        });
        await act(async () => {
            await handle.current!.treeMutations.handleRenameFlow();
        });

        expect(vi.mocked(moveOfflineFlow)).not.toHaveBeenCalled();
        expect(handle.current!.treeMutations.renameFlowDialogOpen).toBe(true);
        expect(handle.current!.treeMutations.renameFlowError).toContain(SAVE_FAIL_TEXT);
        expect(handle.current!.treeMutations.renameFlowName).toBe('b');
        expect(handle.current!.getSession()).toBeTruthy();
        expect(handle.current!.getSession()?.workingDraft.stages[0].nodes[0].scriptContent).not.toBe(draftBefore?.baseDocument.stages[0].nodes[0].scriptContent);
    });

    it('P0 实时未完成传输草稿（transferDraftValid=false）经真实快照守卫在 DOM 内联拒绝且 0 move 0 PUT', async () => {
        const oldPath = '_flows/a/flow.yaml';
        const doc = makeFlowDoc(oldPath, { transferPreSqlNull: true });
        vi.mocked(getOfflineFlowDocument).mockImplementation(async () => JSON.parse(JSON.stringify(doc)));
        const { handle } = renderHarness('/offline');
        await act(async () => {
            await handle.current!.openFlow(oldPath);
        });
        act(() => {
            handle.current!.flowEditingApi.openNodeEditor('transfer_1');
            handle.current!.flowEditingApi.updateNodeEditorContent('draft content');
        });
        // 通过 stageNodeEditorDraft 写入未通过校验的 transferDraft
        const transferNode = handle.current!.getFlowDoc()!.stages.flatMap((s) => s.nodes).find((n) => n.taskId === 'transfer_1')!;
        act(() => {
            handle.current!.flowEditingApi.stageNodeEditorDraft(
                transferNode.scriptContent ?? '',
                undefined,
                undefined,
                undefined,
                { ...transferNode.transfer!, target: { ...transferNode.transfer!.target, table: '' } },
                false,
            );
        });

        act(() => {
            handle.current!.treeMutations.openRenameFlowDialogFromContext(makeRepoNode(oldPath));
            handle.current!.treeMutations.setRenameFlowName('b');
        });
        await act(async () => {
            await handle.current!.treeMutations.handleRenameFlow();
        });

        expect(vi.mocked(moveOfflineFlow)).not.toHaveBeenCalled();
        expect(vi.mocked(saveOfflineFlowDocument)).not.toHaveBeenCalled();
        expect(handle.current!.treeMutations.renameFlowDialogOpen).toBe(true);
        expect(handle.current!.treeMutations.renameFlowError).toBe(CONFLICT_BLOCK_TEXT);
    });

    it('P0 未裁决 stale-recovery 冲突会话在真实 DOM 下拒绝重命名并保留冲突快照与状态', async () => {
        const oldPath = '_flows/a/flow.yaml';
        const staleDoc = makeFlowDoc(oldPath, { scriptContent: 'select old snapshot content' });
        writeRecoverySnapshot(1, oldPath, makeSnapshotFromDoc(staleDoc, 'older-hash'));
        const { handle } = renderHarness('/offline');
        await act(async () => {
            await handle.current!.openFlow(oldPath);
        });
        expect(handle.current!.getSession()?.conflict?.kind).toBe('stale-recovery');

        act(() => {
            handle.current!.treeMutations.openRenameFlowDialogFromContext(makeRepoNode(oldPath));
            handle.current!.treeMutations.setRenameFlowName('b');
        });
        await act(async () => {
            await handle.current!.treeMutations.handleRenameFlow();
        });

        expect(vi.mocked(moveOfflineFlow)).not.toHaveBeenCalled();
        expect(vi.mocked(saveOfflineFlowDocument)).not.toHaveBeenCalled();
        expect(handle.current!.getSession()?.conflict?.kind).toBe('stale-recovery');
        expect(readRecoverySnapshot(1, oldPath)?.baseDocumentHash).toBe('older-hash');
        await waitFor(() => expect(within(getRenameDialog()).getByRole('alert').textContent).toBe(CONFLICT_BLOCK_TEXT));
    });

    it('P1 红线：move 已成功后新会话 GET 延迟期间（>2s）自动保存与手动 flush/画布编辑均不发 PUT 到 oldPath，接管后才删旧快照', async () => {
        const oldPath = '_flows/a/flow.yaml';
        const newPath = '_flows/b/flow.yaml';
        const newDoc = makeFlowDoc(newPath, { flowId: 'b', documentHash: 'server-new-hash' });
        const deferredNewDoc = makeDeferred<OfflineFlowDocument>();
        vi.mocked(getOfflineFlowDocument).mockImplementation(async (_groupId, path) => {
            if (path === newPath) return deferredNewDoc.promise;
            return makeFlowDoc(path);
        });

        const { handle } = renderHarness('/offline');
        await act(async () => {
            await handle.current!.openFlow(oldPath);
        });
        expect(handle.current!.getIsDirty()).toBe(false);
        writeRecoverySnapshot(1, oldPath, makeSnapshotFromDoc(makeFlowDoc(oldPath, { scriptContent: 'old local' }), 'base-hash'));

        let run!: Promise<void>;
        act(() => {
            handle.current!.treeMutations.openRenameFlowDialogFromContext(makeRepoNode(oldPath));
            handle.current!.treeMutations.setRenameFlowName('b');
        });
        act(() => {
            run = handle.current!.treeMutations.handleRenameFlow();
        });
        await waitFor(() => expect(vi.mocked(moveOfflineFlow)).toHaveBeenCalledTimes(1));
        // move 已成功，newPath GET 尚未返回：旧恢复快照此时绝不能已被删除
        expect(readRecoverySnapshot(1, oldPath)).not.toBeNull();

        // 等超过 2 秒自动保存防抖窗口，并尝试触发画布编辑/手动 flush
        await act(async () => {
            await new Promise((resolve) => setTimeout(resolve, 2300));
            handle.current!.flowEditingApi.updateCanvasNodes([
                { id: 'node_1', position: { x: 999, y: 999 }, data: {}, type: 'flowNode' } as never,
                { id: 'new_node', position: { x: 50, y: 50 }, data: {}, type: 'flowNode' } as never,
            ]);
            await handle.current!.flowEditingApi.flushDraftNow();
        });

        expect(vi.mocked(saveOfflineFlowDocument)).not.toHaveBeenCalled();
        expect(readRecoverySnapshot(1, oldPath)).not.toBeNull();

        await act(async () => {
            deferredNewDoc.resolve(newDoc);
            await run;
        });

        expect(screen.getByTestId('active-path').textContent).toBe(newPath);
        expect(handle.current!.getSession()?.path).toBe(newPath);
        expect(handle.current!.getFlowDoc()?.flowId).toBe('b');
        expect(readRecoverySnapshot(1, oldPath)).toBeNull();
    }, 15000);

    it('P1 晚到的 newPath GET 不覆盖用户在间隙打开的 C（真实 openFlowDocument 序列与 canApply 双重保护）', async () => {
        const oldPath = '_flows/a/flow.yaml';
        const newPath = '_flows/b/flow.yaml';
        const pathC = '_flows/c/flow.yaml';
        const deferredNewDoc = makeDeferred<OfflineFlowDocument>();
        vi.mocked(getOfflineFlowDocument).mockImplementation(async (_groupId, path) => {
            if (path === newPath) return deferredNewDoc.promise;
            return makeFlowDoc(path, { scriptContent: path === pathC ? 'select c' : 'select a' });
        });

        const { handle } = renderHarness('/offline');
        await act(async () => {
            await handle.current!.openFlow(oldPath);
        });
        // 预置一个旧路径恢复稿，验证未接管新会话时不删除用户可恢复副本
        writeRecoverySnapshot(1, oldPath, makeSnapshotFromDoc(makeFlowDoc(oldPath, { scriptContent: 'old recovery copy' }), 'old-hash'));

        let run!: Promise<void>;
        act(() => {
            handle.current!.treeMutations.openRenameFlowDialogFromContext(makeRepoNode(oldPath));
            handle.current!.treeMutations.setRenameFlowName('b');
        });
        act(() => { run = handle.current!.treeMutations.handleRenameFlow(); });
        await waitFor(() => expect(vi.mocked(moveOfflineFlow)).toHaveBeenCalledTimes(1));
        // move 已成功但 newPath GET 尚未返回：重命名流程自身未删旧快照
        expect(readRecoverySnapshot(1, oldPath)).not.toBeNull();

        // 用户在 newPath GET 挂起期间打开任务 C
        await act(async () => {
            await handle.current!.openFlow(pathC);
        });
        expect(handle.current!.getActivePath()).toBe(pathC);

        await act(async () => {
            deferredNewDoc.resolve(makeFlowDoc(newPath, { flowId: 'b' }));
            await run;
        });

        expect(handle.current!.getActivePath()).toBe(pathC);
        expect(handle.current!.getSession()?.path).toBe(pathC);
        expect(handle.current!.getFlowDoc()?.stages[0].nodes[0].scriptContent).toBe('select c');
    });

    it('P0/P1 move 成功后新路径 GET 真实失败：旧恢复快照原样保留、画布会话清空防重建旧目录、持久提示不盖成功 toast 且 0 重发 move', async () => {
        const oldPath = '_flows/a/flow.yaml';
        const newPath = '_flows/b/flow.yaml';
        vi.mocked(getOfflineFlowDocument).mockImplementation(async (_groupId, path) => {
            if (path === newPath) throw new Error('模拟新路径加载超时');
            return makeFlowDoc(path);
        });
        const { handle, showFeedback, refreshRepoTree } = renderHarness('/offline');
        await act(async () => {
            await handle.current!.openFlow(oldPath);
        });
        const seededSnapshot = makeSnapshotFromDoc(makeFlowDoc(oldPath, { scriptContent: 'seeded local snapshot' }), 'seeded-base-hash');
        writeRecoverySnapshot(1, oldPath, seededSnapshot);

        act(() => {
            handle.current!.treeMutations.openRenameFlowDialogFromContext(makeRepoNode(oldPath));
            handle.current!.treeMutations.setRenameFlowName('b');
        });
        await act(async () => {
            await handle.current!.treeMutations.handleRenameFlow();
        });

        expect(vi.mocked(moveOfflineFlow).mock.calls).toEqual([[1, oldPath, newPath]]);
        expect(vi.mocked(getOfflineFlowDocument).mock.calls.filter(([, p]) => p === newPath)).toHaveLength(1);
        const keptSnapshot = readRecoverySnapshot(1, oldPath);
        expect(keptSnapshot).not.toBeNull();
        expect(keptSnapshot!.baseDocumentHash).toBe('seeded-base-hash');
        expect(keptSnapshot!.document.stages[0].nodes[0].scriptContent).toBe('seeded local snapshot');
        // 画布不再指向已移走的旧路径，手动 flush 也不会往 oldPath 发 PUT
        expect(handle.current!.getActivePath()).toBeNull();
        expect(handle.current!.getSession()).toBeNull();
        await act(async () => {
            await handle.current!.flowEditingApi.flushDraftNow();
        });
        expect(vi.mocked(saveOfflineFlowDocument)).not.toHaveBeenCalled();

        const feedbackCalls = showFeedback.mock.calls.map(([p]) => p);
        expect(feedbackCalls.some((p: { title: string }) => p.title === '任务已重命名')).toBe(false);
        expect(feedbackCalls[feedbackCalls.length - 1]).toEqual(expect.objectContaining({
            tone: 'error',
            title: '任务已重命名为 b，但画布重新打开失败，请点击左侧新任务重试打开',
        }));
        // 后处理仍执行了目录树刷新
        expect(refreshRepoTree).toHaveBeenCalled();
        expect(handle.current!.treeMutations.renameFlowLoading).toBe(false);
    });

    it('P0 非激活任务改名迁移快照 flowId，后续打开遇哈希变化不伪造无冲突，恢复草稿后 flowId/path 为新标识且内容保留', async () => {
        const oldPathB = '_flows/用户日汇总统计/flow.yaml';
        const newPathB = '_flows/renamed_b/flow.yaml';
        const pathC = '_flows/c/flow.yaml';
        const localEditedDoc = makeFlowDoc(oldPathB, { flowId: '用户日汇总统计', scriptContent: 'select local unsaved edit' });
        writeRecoverySnapshot(1, oldPathB, makeSnapshotFromDoc(localEditedDoc, 'baseline-hash-before-rename'));

        vi.mocked(getOfflineFlowDocument).mockImplementation(async (_groupId, path) => {
            if (path === newPathB) {
                return makeFlowDoc(newPathB, {
                    flowId: 'renamed_b',
                    scriptContent: 'select server content',
                    documentHash: 'server-hash-after-move-changed',
                });
            }
            return makeFlowDoc(path);
        });

        const { handle } = renderHarness('/offline');
        await act(async () => {
            await handle.current!.openFlow(pathC);
        });
        expect(handle.current!.getActivePath()).toBe(pathC);

        act(() => {
            handle.current!.treeMutations.openRenameFlowDialogFromContext(makeRepoNode(oldPathB));
            handle.current!.treeMutations.setRenameFlowName('renamed_b');
        });
        await act(async () => {
            await handle.current!.treeMutations.handleRenameFlow();
        });

        // 不抢画布 C
        expect(handle.current!.getActivePath()).toBe(pathC);
        expect(handle.current!.getSession()?.path).toBe(pathC);
        // 快照已迁移且 flowId 为新名称、基线哈希未篡改
        const movedSnap = readRecoverySnapshot(1, newPathB);
        expect(movedSnap).not.toBeNull();
        expect(movedSnap!.document.flowId).toBe('renamed_b');
        expect(movedSnap!.document.path).toBe(newPathB);
        expect(movedSnap!.baseDocumentHash).toBe('baseline-hash-before-rename');
        expect(readRecoverySnapshot(1, oldPathB)).toBeNull();

        // 用户之后打开改名后的任务 B
        await act(async () => {
            await handle.current!.openFlow(newPathB);
        });
        expect(handle.current!.getActivePath()).toBe(newPathB);
        expect(handle.current!.getSession()?.conflict?.kind).toBe('stale-recovery');
        expect(handle.current!.getFlowDoc()?.flowId).toBe('renamed_b');

        // 用户点击继续恢复稿
        act(() => {
            handle.current!.flowEditingApi.restoreStaleDraft();
        });
        expect(handle.current!.getSession()?.conflict).toBeNull();
        expect(handle.current!.getFlowDoc()?.flowId).toBe('renamed_b');
        expect(handle.current!.getFlowDoc()?.path).toBe(newPathB);
        expect(handle.current!.getFlowDoc()?.namespace).toBe('team.ns');
        expect(handle.current!.getFlowDoc()?.stages[0].nodes[0].scriptContent).toBe('select local unsaved edit');
        removeRecoverySnapshot(1, newPathB);
    });
});
