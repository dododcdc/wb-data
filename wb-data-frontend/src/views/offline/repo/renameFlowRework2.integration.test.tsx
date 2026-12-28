import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { AxiosError } from 'axios';
import { MemoryRouter, useLocation, useSearchParams } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { MutableRefObject } from 'react';

import type { OfflineFlowDocument, OfflineRepoTreeNode } from '../../../api/offline';
import { getOfflineFlowCommitStatus, getOfflineFlowDocument, moveOfflineFlow, saveOfflineFlowDocument } from '../../../api/offline';
import { useFeedbackStore, useOperationFeedback } from '../../../hooks/useOperationFeedback';
import { useFlowEditingSession } from '../draft/useFlowEditingSession';
import type { FlowDraftSession } from '../draft/flowDraftController';
import { readRecoverySnapshot } from '../draft/recoverySnapshotStore';
import { OfflineTreeActionDialogs } from './OfflineTreeActionDialogs';
import { useOfflineTreeMutations } from './useOfflineTreeMutations';
import { useRenamedFlowUrlSync, useOfflineWorkbenchUrlRestore } from '../OfflineWorkbenchLifecycle';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        getOfflineFlowDocument: vi.fn(),
        saveOfflineFlowDocument: vi.fn(),
        moveOfflineFlow: vi.fn(),
        getOfflineFlowCommitStatus: vi.fn(),
        getOfflineRepoTreeChildren: vi.fn().mockResolvedValue({ childrenByParent: {} }),
        searchOfflineRepoTree: vi.fn().mockResolvedValue({ root: null }),
    };
});

function makeDeferred<T>() {
    const ctor = Promise as unknown as { withResolvers<U>(): { promise: Promise<U>; resolve: (value: U) => void; reject: (reason?: unknown) => void } };
    return ctor.withResolvers<T>();
}

async function flushMicrotasks(times = 10) {
    for (let i = 0; i < times; i++) await Promise.resolve();
}

function clearPrefix(prefix: string) {
    for (const key of Object.keys(localStorage)) {
        if (key.startsWith(prefix)) localStorage.removeItem(key);
    }
}

function makeFlowDoc(path: string, sql: string, groupId: number, overrides: Partial<OfflineFlowDocument> = {}): OfflineFlowDocument {
    return {
        groupId,
        path,
        flowId: path.split('/').slice(-2, -1)[0] ?? 'flow',
        namespace: 'ns_team',
        documentHash: `hash-${path}-${sql}`,
        documentUpdatedAt: 10,
        runtimeTimezone: 'Asia/Shanghai',
        stages: [{
            stageId: 'main',
            parallel: false,
            nodes: [{
                taskId: 'sql_1',
                kind: 'SQL',
                scriptPath: `scripts/${path.split('/').slice(-2, -1)[0]}/sql_1.sql`,
                scriptContent: sql,
                dataSourceId: 1,
                dataSourceType: 'MYSQL',
            }],
        }],
        edges: [],
        layout: { sql_1: { x: 0, y: 0 } },
        ...overrides,
    };
}

function nodeOf(session: FlowDraftSession | null) {
    return session?.workingDraft.stages[0]?.nodes[0] ?? null;
}

function makeAxiosStatusError(status: number, message: string) {
    const err = new AxiosError(`Request failed with status code ${status}`);
    err.response = {
        status,
        statusText: status === 409 ? 'Conflict' : 'Bad Request',
        headers: {},
        config: {} as never,
        data: { code: status, message },
    };
    return err;
}

function makeTreeNode(path: string): OfflineRepoTreeNode {
    return {
        id: path,
        name: path.split('/').slice(-2, -1)[0] || path,
        path,
        kind: 'FLOW',
        children: [],
        hasChildren: false,
        scheduleState: 'NONE',
        schedulePeriod: null,
        dependencyCount: 0,
    };
}

const refreshMockHolder = vi.hoisted(() => ({ fn: vi.fn() }));

interface Rework2Handle {
    openFlow: (path: string) => Promise<boolean>;
    getActivePath: () => string | null;
    getSession: () => FlowDraftSession | null;
    getIsDirty: () => boolean;
    getIsSaving: () => boolean;
    getHasSaveConflict: () => boolean;
    isNodeEditorOpen: () => boolean;
    flowEditingApi: {
        openNodeEditor: (taskId: string) => void;
        setNodeEditorOpen: (open: boolean) => void;
        saveNodeEditorDraft: (content: string) => void;
        updateNodeEditorContent: (content: string) => void;
        flushDraftNow: () => Promise<boolean>;
        flushPendingDraftIfDirty: () => Promise<boolean>;
    };
    treeMutations: {
        openRenameFlowDialogFromContext: (node: OfflineRepoTreeNode) => void;
        setRenameFlowName: (name: string) => void;
        handleRenameFlow: () => Promise<void>;
        renameFlowDialogOpen: boolean;
        renameFlowError: string;
        renameFlowLoading: boolean;
    };
}

function Harness({ groupId, handleRef }: { groupId: number; handleRef: MutableRefObject<Rework2Handle | null> }) {
    const { showFeedback } = useOperationFeedback();
    const [searchParams, setSearchParams] = useSearchParams();
    const location = useLocation();
    const flowEditing = useFlowEditingSession({
        groupId,
        loadScheduleSnapshot: vi.fn().mockResolvedValue(undefined),
        showFeedback,
        refreshRepoStatus: vi.fn().mockResolvedValue(undefined),
    });
    const { handleFlowPathRenamed, consumedFlowPathRef } = useRenamedFlowUrlSync({
        groupId,
        searchParams,
        setSearchParams,
    });
    useOfflineWorkbenchUrlRestore({
        groupId,
        repoTree: { ready: true } as never,
        searchParams,
        openFlowDocument: flowEditing.openFlowDocument,
        consumedFlowPathRef,
    });

    const refreshDirectories = refreshMockHolder.fn;
    const treeMutations = useOfflineTreeMutations({
        groupId,
        currentUserId: 16,
        activeFlowPath: flowEditing.activeFlowPath,
        draftSession: flowEditing.draftSession,
        defaultTimezone: 'Asia/Shanghai',
        refreshRepoTree: vi.fn().mockResolvedValue(undefined),
        refreshDirectories,
        onTreeStructureChanged: () => {},
        openFlowDocument: flowEditing.openFlowDocument,
        leaveCurrentFlow: flowEditing.leaveCurrentFlow,
        setActiveFlowPath: flowEditing.setActiveFlowPath,
        setDraftSession: flowEditing.setDraftSession,
        showFeedback,
        resolveTreeNode: () => null,
        flushPendingDraftIfDirty: flowEditing.flushPendingDraftIfDirty,
        onFlowPathRenamed: handleFlowPathRenamed,
        getDraftRenameSnapshot: flowEditing.getDraftRenameSnapshot,
        setDraftPersistencePaused: flowEditing.setDraftPersistencePaused,
    });

    handleRef.current = {
        openFlow: flowEditing.openFlowDocument,
        getActivePath: () => flowEditing.activeFlowPath,
        getSession: () => flowEditing.draftSession,
        getIsDirty: () => flowEditing.isDirty,
        getIsSaving: () => flowEditing.savingFlow,
        getHasSaveConflict: () => flowEditing.saveConflictState !== null,
        isNodeEditorOpen: () => flowEditing.nodeEditorOpen,
        flowEditingApi: {
            openNodeEditor: flowEditing.openNodeEditor,
            setNodeEditorOpen: flowEditing.setNodeEditorOpen,
            saveNodeEditorDraft: flowEditing.saveNodeEditorDraft,
            updateNodeEditorContent: flowEditing.updateNodeEditorContent,
            flushDraftNow: flowEditing.flushDraftNow,
            flushPendingDraftIfDirty: flowEditing.flushPendingDraftIfDirty,
        },
        treeMutations,
    };

    return (
        <>
            <div data-testid="active-path">{flowEditing.activeFlowPath ?? ''}</div>
            <div data-testid="canvas-sql">{nodeOf(flowEditing.draftSession)?.scriptContent ?? ''}</div>
            <div data-testid="dirty-state">{String(flowEditing.isDirty)}</div>
            <div data-testid="location-search">{location.search}</div>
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


function renderHarness(groupId = 1, initialUrl = '/offline', handleRef: MutableRefObject<Rework2Handle | null>) {
    return render(
        <MemoryRouter initialEntries={[initialUrl]}>
            <Harness groupId={groupId} handleRef={handleRef} />
        </MemoryRouter>,
    );
}

function openRenameDialogFor(path: string, newName: string, handleRef: MutableRefObject<Rework2Handle | null>) {
    act(() => {
        handleRef.current!.treeMutations.openRenameFlowDialogFromContext(makeTreeNode(path));
        handleRef.current!.treeMutations.setRenameFlowName(newName);
    });
}

beforeEach(() => {
    vi.useFakeTimers();
    clearPrefix('wb-data:offline-recovery:');
    clearPrefix('wb-data:offline-branch:');
    useFeedbackStore.getState().dismiss();
    refreshMockHolder.fn.mockReset();
    refreshMockHolder.fn.mockResolvedValue(undefined);
    vi.mocked(getOfflineFlowCommitStatus).mockReset();
    vi.mocked(getOfflineFlowDocument).mockReset();
    vi.mocked(saveOfflineFlowDocument).mockReset();
    vi.mocked(moveOfflineFlow).mockReset();
    vi.mocked(getOfflineFlowCommitStatus).mockResolvedValue({ groupId: 1, flowPath: '', dirty: false, ahead: false } as never);
    vi.mocked(moveOfflineFlow).mockResolvedValue(undefined as never);
});

afterEach(() => {
    cleanup();
    clearPrefix('wb-data:offline-recovery:');
    clearPrefix('wb-data:offline-branch:');
    vi.useRealTimers();
});

describe('P1⑤ 旧中文任务带稿改名自救闭环（真实 useFlowEditingSession + localStorage + DOM）', () => {
    it('旧中文任务 SQL 改成 select 2 未保存：旧路径 PUT 400 不阻断改名，改名后画布保留 select 2 与新 flowId，随后自动保存 PUT 新路径成功且 dirty 归零', async () => {
        const oldPath = '_flows/旧中文名/flow.yaml';
        const newPath = '_flows/legacy_rescued/flow.yaml';
        vi.mocked(getOfflineFlowDocument).mockImplementation(async (_gid, path) => {
            if (path === newPath) return makeFlowDoc(newPath, 'select 1', 1, { flowId: 'legacy_rescued', documentHash: 'hash-new-server' });
            return makeFlowDoc(oldPath, 'select 1', 1, { flowId: '旧中文名', documentHash: 'hash-old-server' });
        });
        const savedRequests: Array<{ path: string; sql: string | undefined }> = [];
        vi.mocked(saveOfflineFlowDocument).mockImplementation(async (request) => {
            const sql = request.stages[0]?.nodes[0]?.scriptContent;
            savedRequests.push({ path: request.path, sql });
            if (request.path === oldPath) {
                throw makeAxiosStatusError(400, '任务名称需以字母或数字开头，仅包含字母、数字、点、下划线和短横线');
            }
            return makeFlowDoc(request.path, sql ?? '', request.groupId, { flowId: 'legacy_rescued', documentHash: 'hash-saved-after-rename' });
        });

        const handleRef: MutableRefObject<Rework2Handle | null> = { current: null };
        renderHarness(1, '/offline', handleRef);
        await act(async () => {
            await handleRef.current!.openFlow(oldPath);
        });
        act(() => {
            handleRef.current!.flowEditingApi.openNodeEditor('sql_1');
            handleRef.current!.flowEditingApi.saveNodeEditorDraft('select 2');
        });
        expect(handleRef.current!.getIsDirty()).toBe(true);
        expect(screen.getByTestId('canvas-sql').textContent).toBe('select 2');
        expect(handleRef.current!.isNodeEditorOpen()).toBe(false);

        openRenameDialogFor(oldPath, 'legacy_rescued', handleRef);
        await act(async () => {
            fireEvent.click(within(screen.getByRole('dialog', { name: '重命名任务' })).getByRole('button', { name: '重命名' }));
            await flushMicrotasks(20);
        });

        expect(vi.mocked(moveOfflineFlow)).toHaveBeenCalledTimes(1);
        expect(vi.mocked(moveOfflineFlow)).toHaveBeenCalledWith(1, oldPath, newPath, { branch: 'main' });
        expect(screen.queryByRole('dialog', { name: '重命名任务' })).toBeNull();
        expect(screen.getByTestId('active-path').textContent).toBe(newPath);
        expect(handleRef.current!.getSession()?.path).toBe(newPath);
        expect(handleRef.current!.getSession()?.workingDraft.flowId).toBe('legacy_rescued');
        expect(handleRef.current!.getSession()?.baseDocument.flowId).toBe('legacy_rescued');
        // 用户画布上的 SQL 仍是 select 2（本地未保存修改没丢），基线仍是服务端 'select 1'
        expect(screen.getByTestId('canvas-sql').textContent).toBe('select 2');
        expect(nodeOf(handleRef.current!.getSession())?.scriptContent).toBe('select 2');
        expect(handleRef.current!.getSession()?.baseDocument.stages[0].nodes[0].scriptContent).toBe('select 1');
        expect(handleRef.current!.getIsDirty()).toBe(true);
        // 改名完成后旧路径恢复键已清理；若写新键则 flowId 是新英文名
        expect(readRecoverySnapshot(1, oldPath)).toBeNull();
        const newSnapshot = readRecoverySnapshot(1, newPath);
        if (newSnapshot) expect(newSnapshot.document.flowId).toBe('legacy_rescued');

        // 解除暂停后 2s 自动保存打到新英文路径 PUT 200 -> dirty 归零
        await act(async () => {
            await vi.advanceTimersByTimeAsync(2100);
            await flushMicrotasks(20);
        });
        expect(savedRequests.some((item) => item.path === newPath && item.sql === 'select 2')).toBe(true);
        const lastPut = savedRequests[savedRequests.length - 1];
        expect(lastPut.path).toBe(newPath);
        expect(lastPut.sql).toBe('select 2');
        expect(screen.getByTestId('dirty-state').textContent).toBe('false');
    });

    it('在途旧路径 PUT 被 400 拒绝时，改名等待其 settle 后仍照常 move 且不自发新的旧路径 PUT（deferred 驱动）', async () => {
        const oldPath = '_flows/旧中文名/flow.yaml';
        const newPath = '_flows/legacy_rescued/flow.yaml';
        const oldPut = makeDeferred<OfflineFlowDocument>();
        let oldPathPutCalls = 0;
        vi.mocked(getOfflineFlowDocument).mockImplementation(async (_gid, path) => (
            path === newPath
                ? makeFlowDoc(newPath, 'select 1', 1, { flowId: 'legacy_rescued', documentHash: 'hash-new-server' })
                : makeFlowDoc(oldPath, 'select 1', 1, { flowId: '旧中文名', documentHash: 'hash-old-server' })
        ));
        vi.mocked(saveOfflineFlowDocument).mockImplementation((request) => {
            if (request.path === oldPath) {
                oldPathPutCalls += 1;
                return oldPut.promise;
            }
            const sql = request.stages[0]?.nodes[0]?.scriptContent;
            return Promise.resolve(makeFlowDoc(request.path, sql ?? '', 1, { flowId: 'legacy_rescued' }));
        });

        const handleRef: MutableRefObject<Rework2Handle | null> = { current: null };
        renderHarness(1, '/offline', handleRef);
        await act(async () => { await handleRef.current!.openFlow(oldPath); });
        act(() => {
            handleRef.current!.flowEditingApi.openNodeEditor('sql_1');
            handleRef.current!.flowEditingApi.saveNodeEditorDraft('select 2');
        });

        let inFlightFlush!: Promise<boolean>;
        act(() => {
            inFlightFlush = handleRef.current!.flowEditingApi.flushDraftNow();
        });
        await act(async () => { await flushMicrotasks(); });
        expect(oldPathPutCalls).toBe(1);
        expect(handleRef.current!.getIsSaving()).toBe(true);

        openRenameDialogFor(oldPath, 'legacy_rescued', handleRef);
        let renamePromise!: Promise<void>;
        act(() => {
            renamePromise = handleRef.current!.treeMutations.handleRenameFlow();
        });
        await act(async () => {
            await vi.advanceTimersByTimeAsync(100);
            await flushMicrotasks();
        });
        // 在途保存尚未 settle 时仍在等待，且没有发出新的旧路径 PUT
        expect(vi.mocked(moveOfflineFlow)).not.toHaveBeenCalled();
        expect(oldPathPutCalls).toBe(1);

        await act(async () => {
            oldPut.reject(makeAxiosStatusError(400, '中文任务名禁止保存'));
            await renamePromise;
            await inFlightFlush;
            await flushMicrotasks(20);
        });

        expect(vi.mocked(moveOfflineFlow)).toHaveBeenCalledTimes(1);
        expect(oldPathPutCalls).toBe(1);
        expect(screen.getByTestId('active-path').textContent).toBe(newPath);
        expect(screen.getByTestId('canvas-sql').textContent).toBe('select 2');
        expect(handleRef.current!.getSession()?.workingDraft.flowId).toBe('legacy_rescued');
    });

    it('原本干净无未保存改动的旧中文任务改名后 dirty=false 且不额外产生无意义 PUT', async () => {
        const oldPath = '_flows/旧中文名/flow.yaml';
        const newPath = '_flows/legacy_rescued/flow.yaml';
        vi.mocked(getOfflineFlowDocument).mockImplementation(async (_gid, path) => (
            path === newPath
                ? makeFlowDoc(newPath, 'select 1', 1, { flowId: 'legacy_rescued', documentHash: 'hash-new-server' })
                : makeFlowDoc(oldPath, 'select 1', 1, { flowId: '旧中文名' })
        ));
        const handleRef: MutableRefObject<Rework2Handle | null> = { current: null };
        renderHarness(1, '/offline', handleRef);
        await act(async () => { await handleRef.current!.openFlow(oldPath); });
        openRenameDialogFor(oldPath, 'legacy_rescued', handleRef);

        await act(async () => {
            await handleRef.current!.treeMutations.handleRenameFlow();
            await flushMicrotasks();
        });
        expect(screen.getByTestId('active-path').textContent).toBe(newPath);
        expect(handleRef.current!.getSession()?.workingDraft.flowId).toBe('legacy_rescued');
        expect(handleRef.current!.getIsDirty()).toBe(false);
        expect(saveOfflineFlowDocument).not.toHaveBeenCalled();
        expect(vi.mocked(getOfflineFlowDocument).mock.calls.filter(([, p]) => p === newPath)).toHaveLength(1);
    });

    it('正常 happy path 回归：普通合法英文名带少量脏改动改名也可自救保留并保存到新路径', async () => {
        const oldPath = '_flows/old_name/flow.yaml';
        const newPath = '_flows/new_name/flow.yaml';
        vi.mocked(getOfflineFlowDocument).mockImplementation(async (_gid, path) => (
            path === newPath
                ? makeFlowDoc(newPath, 'select old', 1, { flowId: 'new_name', documentHash: 'hash-server-new' })
                : makeFlowDoc(oldPath, 'select old', 1, { flowId: 'old_name' })
        ));
        vi.mocked(saveOfflineFlowDocument).mockImplementation(async (request) => {
            const sql = request.stages[0]?.nodes[0]?.scriptContent;
            return makeFlowDoc(request.path, sql ?? '', request.groupId, { flowId: 'new_name', documentHash: 'hash-saved-new' });
        });
        const handleRef: MutableRefObject<Rework2Handle | null> = { current: null };
        renderHarness(1, '/offline', handleRef);
        await act(async () => { await handleRef.current!.openFlow(oldPath); });
        act(() => {
            handleRef.current!.flowEditingApi.openNodeEditor('sql_1');
            handleRef.current!.flowEditingApi.saveNodeEditorDraft('select old plus 1');
        });
        openRenameDialogFor(oldPath, 'new_name', handleRef);
        await act(async () => {
            await handleRef.current!.treeMutations.handleRenameFlow();
            await flushMicrotasks(20);
        });
        expect(screen.getByTestId('active-path').textContent).toBe(newPath);
        expect(screen.getByTestId('canvas-sql').textContent).toBe('select old plus 1');
        expect(handleRef.current!.getSession()?.workingDraft.flowId).toBe('new_name');
        await act(async () => {
            await vi.advanceTimersByTimeAsync(2100);
            await flushMicrotasks(20);
        });
        expect(vi.mocked(saveOfflineFlowDocument)).toHaveBeenLastCalledWith(expect.objectContaining({ path: newPath }), { branch: 'main' });
        expect(handleRef.current!.getIsDirty()).toBe(false);
    });

    it('未裁决服务端保存冲突（hasSaveConflict，真实 409）仍拦截改名并内联提示', async () => {
        const oldPath = '_flows/legacy_name/flow.yaml';
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDoc(oldPath, 'select 1', 1));
        vi.mocked(saveOfflineFlowDocument).mockRejectedValue(makeAxiosStatusError(409, '服务端版本冲突'));
        const handleRef: MutableRefObject<Rework2Handle | null> = { current: null };
        renderHarness(1, '/offline', handleRef);
        await act(async () => { await handleRef.current!.openFlow(oldPath); });
        act(() => {
            handleRef.current!.flowEditingApi.openNodeEditor('sql_1');
            handleRef.current!.flowEditingApi.saveNodeEditorDraft('select 2');
        });
        await act(async () => {
            await handleRef.current!.flowEditingApi.flushDraftNow();
        });
        expect(handleRef.current!.getHasSaveConflict()).toBe(true);

        openRenameDialogFor(oldPath, 'renamed_name', handleRef);
        await act(async () => {
            await handleRef.current!.treeMutations.handleRenameFlow();
        });
        expect(vi.mocked(moveOfflineFlow)).not.toHaveBeenCalled();
        expect(handleRef.current!.treeMutations.renameFlowDialogOpen).toBe(true);
        expect(handleRef.current!.treeMutations.renameFlowError).toContain('保存冲突');
        expect(handleRef.current!.getSession()?.path).toBe(oldPath);
    });

    it('节点编辑器窗口正打开时拦截改名并提示先关闭（nodeEditorOpen=true）', async () => {
        const oldPath = '_flows/legacy_name/flow.yaml';
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDoc(oldPath, 'select 1', 1));
        const handleRef: MutableRefObject<Rework2Handle | null> = { current: null };
        renderHarness(1, '/offline', handleRef);
        await act(async () => { await handleRef.current!.openFlow(oldPath); });
        act(() => {
            handleRef.current!.flowEditingApi.openNodeEditor('sql_1');
        });
        expect(handleRef.current!.isNodeEditorOpen()).toBe(true);

        openRenameDialogFor(oldPath, 'renamed_name', handleRef);
        await act(async () => {
            await handleRef.current!.treeMutations.handleRenameFlow();
        });
        expect(vi.mocked(moveOfflineFlow)).not.toHaveBeenCalled();
        expect(handleRef.current!.treeMutations.renameFlowDialogOpen).toBe(true);
        expect(handleRef.current!.treeMutations.renameFlowError).toBe('请先关闭正在编辑的节点窗口后再重命名');
        expect(handleRef.current!.isNodeEditorOpen()).toBe(true);
    });
});

describe('P1④ 切组后迟到结果不得污染新组会话/URL/快照且新组自动保存不被暂停锁卡死', () => {
    it('组 1 改名 GET B 挂起期间切到组 2 并打开同路径 A：组 1 迟到 resolve 后组 2 会话/SQL/URL/快照不变且组 2 自动保存正常触发', async () => {
        const pathA = '_flows/same_a/flow.yaml';
        const pathB = '_flows/same_b/flow.yaml';
        const getBDeferred = makeDeferred<OfflineFlowDocument>();
        vi.mocked(getOfflineFlowDocument).mockImplementation((gid, path) => {
            if (path === pathB) return getBDeferred.promise;
            return Promise.resolve(makeFlowDoc(path, gid === 2 ? 'select group 2' : 'select group 1', gid));
        });
        vi.mocked(saveOfflineFlowDocument).mockImplementation(async (request) => {
            const sql = request.stages[0]?.nodes[0]?.scriptContent;
            return makeFlowDoc(request.path, sql ?? '', request.groupId, { documentHash: `saved-${request.groupId}` });
        });

        const handleRef: MutableRefObject<Rework2Handle | null> = { current: null };
        const view = render(
            <MemoryRouter initialEntries={[`/offline?flowPath=${encodeURIComponent(pathA)}`]}>
                <Harness groupId={1} handleRef={handleRef} />
            </MemoryRouter>,
        );

        openRenameDialogFor(pathA, 'same_b', handleRef);
        // 组 1 会话未开时先开 A 再改名
        await act(async () => { await handleRef.current!.openFlow(pathA); });
        openRenameDialogFor(pathA, 'same_b', handleRef);
        let renamePromise!: Promise<void>;
        act(() => {
            renamePromise = handleRef.current!.treeMutations.handleRenameFlow();
        });
        await act(async () => { await flushMicrotasks(15); });
        expect(vi.mocked(moveOfflineFlow)).toHaveBeenCalledWith(1, pathA, pathB, { branch: 'main' });
        expect(vi.mocked(getOfflineFlowDocument)).toHaveBeenCalledWith(1, pathB, { branch: 'main' });

        // 切换到组 2 并在组 2 打开同路径 A
        await act(async () => {
            view.rerender(
                <MemoryRouter initialEntries={[`/offline?flowPath=${encodeURIComponent(pathA)}`]}>
                    <Harness groupId={2} handleRef={handleRef} />
                </MemoryRouter>,
            );
            await flushMicrotasks();
        });
        await act(async () => { await handleRef.current!.openFlow(pathA); });
        expect(handleRef.current!.getSession()?.baseDocument.groupId).toBe(2);
        expect(nodeOf(handleRef.current!.getSession())?.scriptContent).toBe('select group 2');

        // 组 1 迟到的 GET B 现在 resolve
        await act(async () => {
            getBDeferred.resolve(makeFlowDoc(pathB, 'select group 1 B', 1, { flowId: 'same_b' }));
            await renamePromise;
            await flushMicrotasks(20);
        });

        expect(handleRef.current!.getActivePath()).toBe(pathA);
        expect(handleRef.current!.getSession()?.baseDocument.groupId).toBe(2);
        expect(handleRef.current!.getSession()?.path).toBe(pathA);
        expect(nodeOf(handleRef.current!.getSession())?.scriptContent).toBe('select group 2');
        expect(screen.getByTestId('location-search').textContent).not.toContain(encodeURIComponent(pathB));
        expect(useFeedbackStore.getState().current?.title ?? '').not.toContain('画布重新打开失败');

        // 快照键隔离：组 1 键里不能出现组 2 会话内容，组 2 键里不能出现组 1 B 内容
        for (const key of Object.keys(localStorage).filter((k) => k.startsWith('wb-data:offline-recovery:'))) {
            const parsed = JSON.parse(localStorage.getItem(key) || 'null') as { document?: { groupId?: number } } | null;
            if (key.startsWith('wb-data:offline-recovery:1:')) expect(parsed?.document?.groupId).toBe(1);
            if (key.startsWith('wb-data:offline-recovery:2:')) expect(parsed?.document?.groupId).toBe(2);
        }

        // 关键：旧组暂停锁不得残留卡死组 2 自动保存——组 2 编辑 SQL 后推进 >2s 应自动发出 PUT
        vi.mocked(saveOfflineFlowDocument).mockClear();
        act(() => {
            handleRef.current!.flowEditingApi.openNodeEditor('sql_1');
            handleRef.current!.flowEditingApi.saveNodeEditorDraft('select group 2 edited');
        });
        expect(handleRef.current!.getIsDirty()).toBe(true);
        await act(async () => {
            await vi.advanceTimersByTimeAsync(2200);
            await flushMicrotasks(20);
        });
        expect(vi.mocked(saveOfflineFlowDocument)).toHaveBeenCalledWith(expect.objectContaining({ groupId: 2, path: pathA }), { branch: 'main' });
    });
});

describe('P2⑥ 重开失败提示不被树刷新错误覆盖 + 「被新请求取代」不误判为重开失败', () => {
    it('move 成功但 GET B 失败且目录刷新也报错时，单槽 feedback 最终展示重开失败提示而非刷新失败提示', async () => {
        const oldPath = '_flows/a/flow.yaml';
        const newPath = '_flows/b/flow.yaml';
        vi.mocked(getOfflineFlowDocument).mockImplementation((_gid, path) => {
            if (path === newPath) return Promise.reject(new Error('GET B 网络失败'));
            return Promise.resolve(makeFlowDoc(oldPath, 'select a', 1, { flowId: 'a' }));
        });
        refreshMockHolder.fn.mockImplementation(async () => {
            // 模拟后台刷新接口失败时自行弹出全局 error 提示（单槽覆盖源）
            useFeedbackStore.getState().show({ tone: 'error', title: '刷新目录失败', detail: '500' });
            throw new Error('目录刷新 500');
        });

        const handleRef: MutableRefObject<Rework2Handle | null> = { current: null };
        renderHarness(1, '/offline', handleRef);
        await act(async () => { await handleRef.current!.openFlow(oldPath); });
        openRenameDialogFor(oldPath, 'b', handleRef);

        await act(async () => {
            await handleRef.current!.treeMutations.handleRenameFlow();
            await flushMicrotasks(20);
        });

        expect(vi.mocked(moveOfflineFlow)).toHaveBeenCalledTimes(1);
        expect(refreshMockHolder.fn).toHaveBeenCalled();
        const rawRefreshOptions: unknown = refreshMockHolder.fn.mock.calls[0]?.[1];
        const silentValue = rawRefreshOptions && typeof rawRefreshOptions === 'object' && 'silent' in rawRefreshOptions
            ? rawRefreshOptions.silent
            : undefined;
        expect(silentValue).toBe(true);
        expect(useFeedbackStore.getState().current?.title).toBe('任务已重命名为 b，但画布重新打开失败，请点击左侧新任务重试打开');
    });

    it.each(['resolve', 'reject'] as const)('先发 GET B，B 未返回前用户打开 C（C 的 GET 也挂起），B 随后 %s：不清会话、不弹重开失败 60s 提示，C 可正常打开', async (mode) => {
        const oldPath = '_flows/a/flow.yaml';
        const pathB = '_flows/b/flow.yaml';
        const pathC = '_flows/c/flow.yaml';
        const getBDeferred = makeDeferred<OfflineFlowDocument>();
        const getCDeferred = makeDeferred<OfflineFlowDocument>();
        vi.mocked(getOfflineFlowDocument).mockImplementation((_gid, path) => {
            if (path === pathB) return getBDeferred.promise;
            if (path === pathC) return getCDeferred.promise;
            return Promise.resolve(makeFlowDoc(oldPath, 'select a', 1, { flowId: 'a' }));
        });

        const handleRef: MutableRefObject<Rework2Handle | null> = { current: null };
        renderHarness(1, '/offline', handleRef);
        await act(async () => { await handleRef.current!.openFlow(oldPath); });
        openRenameDialogFor(oldPath, 'b', handleRef);
        let renamePromise!: Promise<void>;
        act(() => {
            renamePromise = handleRef.current!.treeMutations.handleRenameFlow();
        });
        await act(async () => { await flushMicrotasks(15); });
        expect(vi.mocked(getOfflineFlowDocument)).toHaveBeenCalledWith(1, pathB, { branch: 'main' });

        // 用户发起打开 C（C 的 GET 仍在挂起，activeFlowPath 可能仍是 oldPath）
        let openCPromise!: Promise<boolean>;
        act(() => {
            openCPromise = handleRef.current!.openFlow(pathC);
        });
        await act(async () => { await flushMicrotasks(10); });
        expect(vi.mocked(getOfflineFlowDocument)).toHaveBeenCalledWith(1, pathC, { branch: 'main' });

        // B 晚于 C 发起之后才 resolve 或 reject
        await act(async () => {
            if (mode === 'resolve') {
                getBDeferred.resolve(makeFlowDoc(pathB, 'select b', 1, { flowId: 'b' }));
            } else {
                getBDeferred.reject(new Error('B 请求被中断'));
            }
            await renamePromise;
            await flushMicrotasks(20);
        });

        const currentTitle = useFeedbackStore.getState().current?.title ?? '';
        expect(currentTitle).not.toContain('画布重新打开失败');
        expect(currentTitle).not.toBe('任务打开失败');
        // 未被重命名失败分支清空会话或改写为 B
        expect(handleRef.current!.getSession()).not.toBeNull();
        expect(handleRef.current!.getSession()?.path).not.toBe(pathB);

        await act(async () => {
            getCDeferred.resolve(makeFlowDoc(pathC, 'select c', 1, { flowId: 'c' }));
            await openCPromise;
            await flushMicrotasks(20);
        });
        expect(handleRef.current!.getSession()?.path).toBe(pathC);
        expect(screen.getByTestId('canvas-sql').textContent).toBe('select c');
    });
});
