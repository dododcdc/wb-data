import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { AxiosError, AxiosHeaders } from 'axios';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as branchApi from '../../api/offline';
import type { OfflineRepoTreeNode, OfflineFlowDocument } from '../../api/offline';
import { createMemoryRouter, RouterProvider } from 'react-router-dom';

import OfflineWorkbench from './OfflineWorkbench';
import { OfflineCanvasToolbar } from './canvas/OfflineCanvasToolbar';
import { readRecoverySnapshot, removeRecoverySnapshot } from './draft/recoverySnapshotStore';
import type { OfflineFlowNodeKind } from '../../api/offline';

const { authState, feedbackSpy, showSuccessSpy, showErrorSpy, flowCanvasRenderSpy } = vi.hoisted(() => ({
    authState: {
        token: 'token',
        userInfo: { id: 7 },
        systemAdmin: false,
        currentGroup: { id: 1, name: 'Team' } as { id: number; name: string } | null,
        permissions: ['offline.write'],
    },
    feedbackSpy: vi.fn(),
    showSuccessSpy: vi.fn(),
    showErrorSpy: vi.fn(),
    flowCanvasRenderSpy: vi.fn(),
}));

const authListeners = new Set<() => void>();
const authStoreListeners = new Set<(state: typeof authState, previousState: typeof authState) => void>();

function setCurrentGroup(group: { id: number; name: string } | null) {
    const previousState = {
        ...authState,
        currentGroup: authState.currentGroup ? { ...authState.currentGroup } : authState.currentGroup,
    };
    authState.currentGroup = group;
    authStoreListeners.forEach((listener) => listener(authState, previousState));
    authListeners.forEach((listener) => listener());
}

vi.mock('@xyflow/react', () => ({
    ReactFlowProvider: ({ children }: { children: React.ReactNode }) => <>{children}</>,
}));

vi.mock('./repo/OfflineRepoTree', () => import('./repo/offlineRepoTreeDouble.test-helper'));

vi.mock('../../components/ui/tooltip', () => ({
    TooltipProvider: ({ children }: { children: React.ReactNode }) => <>{children}</>,
    Tooltip: ({ children }: { children: React.ReactNode }) => <>{children}</>,
    TooltipTrigger: ({ children }: { children: React.ReactNode }) => <>{children}</>,
    TooltipContent: ({ children }: { children: React.ReactNode }) => <>{children}</>,
}));

vi.mock('./canvas/FlowCanvas', () => ({
    default: ({
        flowDocument,
        readOnly,
        nodeIssues,
        onAddNode,
        onEdgesChange,
        onNodeLayoutCommit,
        onRenameNode,
        onDoubleClickNode,
    }: {
        flowDocument: {
            path: string;
            stages: Array<{ nodes: Array<{ taskId: string; kind: string }> }>;
        };
        readOnly?: boolean;
        nodeIssues?: Record<string, string | null>;
        onAddNode: (kind: OfflineFlowNodeKind, position: { x: number; y: number }) => void;
        onEdgesChange: (edges: Array<{ id: string; source: string; target: string }>) => void;
        onNodeLayoutCommit: (nodes: Array<{ id: string; position: { x: number; y: number } }>) => void;
        onRenameNode: (oldId: string, newId: string) => void;
        onDoubleClickNode: (taskId: string) => void;
    }) => {
        flowCanvasRenderSpy(flowDocument);
        const allNodes = flowDocument.stages.flatMap((stage) => stage.nodes);
        const transferNode = allNodes.find((node) => node.kind === 'TRANSFER');
        const firstNode = allNodes[0];
        return (
            <div
                data-testid="flow-canvas"
                data-readonly={String(Boolean(readOnly))}
                data-node-issues={JSON.stringify(nodeIssues ?? {})}
                onDragOver={(event) => event.preventDefault()}
                onDrop={(event) => {
                    const kind = event.dataTransfer.getData('nodeKind');
                    if (kind) {
                        onAddNode(kind as OfflineFlowNodeKind, { x: 120, y: 80 });
                    }
                }}
            >
                {flowDocument.path}
                <span data-testid="flow-canvas-node-ids">
                    {allNodes.map((node) => node.taskId).join(',')}
                </span>
                <span data-testid="transfer-node-count">
                    {allNodes.filter((node) => node.kind === 'TRANSFER').length}
                </span>
                {firstNode && (
                    <button type="button" aria-label="打开首个节点" onClick={() => onDoubleClickNode(firstNode.taskId)}>
                        open-first-node
                    </button>
                )}
                {transferNode && (
                    <button type="button" aria-label="打开传输节点" onClick={() => onDoubleClickNode(transferNode.taskId)}>
                        open-transfer
                    </button>
                )}
                <button
                    type="button"
                    aria-label="模拟画布修改"
                    onClick={() => onNodeLayoutCommit([{ id: 'node_1', position: { x: 32, y: 48 } }])}
                >
                    mutate
                </button>
                <button
                    type="button"
                    aria-label="模拟连续新增和重命名"
                    onClick={() => {
                        onAddNode('SHELL', { x: 100, y: 120 });
                        onEdgesChange([{ id: 'node_1->shell_node_1', source: 'node_1', target: 'shell_node_1' }]);
                        onRenameNode('node_1', 'renamed_node');
                    }}
                >
                    add-and-rename
                </button>
                <button
                    type="button"
                    aria-label="模拟新增后重命名新增节点"
                    onClick={() => {
                        onAddNode('SHELL', { x: 100, y: 120 });
                        onRenameNode('shell_node_1', 'created_node');
                        onEdgesChange([{ id: 'node_1->created_node', source: 'node_1', target: 'created_node' }]);
                    }}
                >
                    add-rename-created
                </button>
                <button
                    type="button"
                    aria-label="模拟连续新增超过上限"
                    onClick={() => {
                        onAddNode('SHELL', { x: 100, y: 120 });
                        onAddNode('SHELL', { x: 140, y: 160 });
                    }}
                >
                    add-past-limit
                </button>
                <button
                    type="button"
                    aria-label="模拟悬空连线"
                    onClick={() => {
                        onEdgesChange([{ id: 'node_1->missing_node', source: 'node_1', target: 'missing_node' }]);
                    }}
                >
                    dangling-edge
                </button>
            </div>
        );
    },
}));

vi.mock('./editor/useNodeEditorDataSources', () => ({
    prefetchNodeEditorDataSources: vi.fn(() => Promise.resolve()),
    useNodeEditorDataSources: () => ({
        currentDataSourceId: undefined,
        selectedDataSource: null,
        options: [],
        loading: false,
        loadingMore: false,
        hasMore: false,
        handleSearchKeywordChange: vi.fn(),
        loadMore: vi.fn(),
        setCurrentDataSourceId: vi.fn(),
    }),
}));

vi.mock('../../hooks/useOperationFeedback', () => ({
    useOperationFeedback: () => ({
        showFeedback: feedbackSpy,
        showSuccess: showSuccessSpy,
        showError: showErrorSpy,
        dismissFeedback: vi.fn(),
    }),
}));

vi.mock('../../api/gitSettings', () => ({
    getGitSyncConfigs: vi.fn(() => Promise.resolve({ configs: [], availableBranches: [], syncCron: '*/5 * * * *' })),
}));

vi.mock('../../api/datasource', () => ({
    getDataSourceById: vi.fn(() => Promise.reject(new Error('not found'))),
    getDataSourcePage: vi.fn(() => Promise.resolve({ records: [], total: 0, size: 200, current: 1, pages: 0 })),
}));

vi.mock('../../api/transfer', () => ({
    getTransferDatabases: vi.fn(() => Promise.resolve([])),
    getTransferTables: vi.fn(() => Promise.resolve({ data: [], total: 0, page: 1, size: 200 })),
    getTransferTableMetadata: vi.fn(() => Promise.resolve({
        columns: [{ name: 'id', type: 'BIGINT', size: 0, nullable: false, remarks: '', primaryKey: false }],
        partitionColumns: [],
        partitioned: false,
        writeModes: [{ value: 'append', label: 'Append' }],
    })),
}));

vi.mock('../../api/parameterGroups', async () => {
    const actual = await vi.importActual<typeof import('../../api/parameterGroups')>('../../api/parameterGroups');
    return {
        ...actual,
        getParameterGroupPage: vi.fn(),
        getAvailableParameterGroups: vi.fn(),
        getParameterGroup: vi.fn(),
    };
});

vi.mock('../../utils/auth', async () => {
    const React = await vi.importActual<typeof import('react')>('react');
    const useAuthStore = Object.assign(
        (selector: (state: typeof authState) => unknown) =>
            React.useSyncExternalStore(
                (listener) => {
                    authListeners.add(listener);
                    return () => authListeners.delete(listener);
                },
                () => selector(authState),
            ),
        {
            subscribe: (listener: (state: typeof authState, previousState: typeof authState) => void) => {
                authStoreListeners.add(listener);
                return () => authStoreListeners.delete(listener);
            },
            getState: () => authState,
        },
    );
    return {
        useAuthStore,
    };
});

vi.mock('../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../api/offline')>('../../api/offline');
    return {
        ...actual,
        getOfflineRepoStatus: vi.fn(),
        getOfflineRepoTree: vi.fn(),
        getOfflineRepoTreeChildren: vi.fn(),
        searchOfflineRepoTree: vi.fn(),
        getOfflineFlowOwners: vi.fn().mockResolvedValue([]),
        getOfflineRepoRemote: vi.fn(),
        getOfflineFlowDocument: vi.fn(),
        getOfflineFlowSnapshot: vi.fn(),
        getOfflineSchedule: vi.fn(),
        getOfflineDependents: vi.fn().mockResolvedValue([]),
        searchOfflineDependencyCandidates: vi.fn().mockResolvedValue([]),
        saveOfflineFlowDocument: vi.fn(),
        deleteOfflineFlow: vi.fn(),
        deleteOfflineFolder: vi.fn(),
        listOfflineExecutions: vi.fn(),
        getOfflineExecution: vi.fn(),
        getOfflineFlowCommitStatus: vi.fn(),
        getOfflineFlowVersions: vi.fn(),
        rollbackOfflineFlow: vi.fn(),
        commitOfflineCurrentFlow: vi.fn(),
        commitOfflineRepo: vi.fn(),
        pushOfflineCurrentFlow: vi.fn(),
        pushOfflineRepo: vi.fn(),
        listBranches: vi.fn(),
        createBranch: vi.fn(),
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
        hasRemote: false,
        hasUpstream: false,
        branch: 'main',
        headCommitId: 'abc',
        headCommitMessage: 'init',
        headCommitAt: '2026-04-23T00:00:00Z',
    };
}

function makeRepoTree(options?: { includeFolder?: boolean; includeSecondFlow?: boolean }) {
    const children: OfflineRepoTreeNode[] = [
        {
            id: 'flow-1',
            kind: 'FLOW',
            name: 'Example Flow',
            path: '_flows/example/flow.yaml',
            children: [],
            scheduleState: 'NONE',
            schedulePeriod: null,
            dependencyCount: 0,
        },
    ];
    if (options?.includeSecondFlow) {
        children.push({
            id: 'flow-2',
            kind: 'FLOW',
            name: 'Second Flow',
            path: '_flows/second/flow.yaml',
            children: [],
            scheduleState: 'NONE',
            schedulePeriod: null,
            dependencyCount: 0,
        });
    }
    if (options?.includeFolder) {
        children.push({
            id: 'folder-1',
            kind: 'DIRECTORY',
            name: 'Sub Folder',
            path: '_flows/sub',
            children: [],
            scheduleState: 'NONE',
            schedulePeriod: null,
            dependencyCount: 0,
        });
    }
    return {
        groupId: 1,
        root: {
            id: 'root',
            kind: 'ROOT' as const,
            name: '_flows',
            path: '_flows',
            children,
            scheduleState: 'NONE' as const,
            schedulePeriod: null,
            dependencyCount: 0,
        },
    };
}

function makeFlowDocument() {
    return makeFlowDocumentForPath('_flows/example/flow.yaml');
}

function makeFlowDocumentForPath(path: string) {
    const flowId = path.includes('/second/') ? 'second' : 'example';
    return {
        ...makeFlowDocumentBase(path, flowId),
        documentHash: 'base-hash',
        documentUpdatedAt: 100,
        runtimeTimezone: 'Asia/Shanghai',
    };
}

function makeFlowDocumentWithNodeCount(nodeCount: number) {
    const nodes = Array.from({ length: nodeCount }, (_, index) => {
        const taskId = `node_${index + 1}`;
        return {
            taskId,
            kind: 'SHELL' as const,
            scriptPath: `scripts/example/${taskId}.sh`,
            scriptContent: `echo ${index + 1}`,
        };
    });

    return {
        ...makeFlowDocument(),
        stages: [
            {
                stageId: 'main',
                parallel: false,
                nodes,
            },
        ],
        layout: Object.fromEntries(nodes.map((node, index) => [
            node.taskId,
            { x: index * 40, y: 0 },
        ])),
    };
}

function makeFlowDocumentWithTransferNode() {
    return {
        ...makeFlowDocument(),
        stages: [
            {
                stageId: 'main',
                parallel: false,
                nodes: [
                    {
                        taskId: 'transfer_orders',
                        kind: 'TRANSFER' as const,
                        scriptPath: 'transfers/example/transfer_orders.transfer.json',
                        scriptContent: '',
                        transfer: {
                            source: { dataSourceId: 1, dataSourceType: 'MYSQL' as const, table: 'orders' },
                            target: { dataSourceId: 2, dataSourceType: 'HIVE' as const, table: 'dwd_orders', writeMode: 'append' as const },
                            fieldMappings: [{ target: 'id', kind: 'source_field' as const, source: 'id' }],
                            partitions: [],
                        },
                    },
                ],
            },
        ],
        layout: {
            transfer_orders: { x: 0, y: 0 },
        },
    };
}

function makeFlowDocumentBase(path = '_flows/example/flow.yaml', flowId = 'example') {
    return {
        groupId: 1,
        path,
        flowId,
        namespace: `team.${flowId}`,
        documentHash: 'base-hash',
        documentUpdatedAt: 100,
        stages: [
            {
                stageId: 'main',
                parallel: false,
                nodes: [
                    {
                        taskId: 'node_1',
                        kind: 'SHELL' as const,
                        scriptPath: 'scripts/example/node_1.sh',
                        scriptContent: 'echo 1',
                    },
                ],
            },
        ],
        edges: [],
        layout: {
            node_1: { x: 0, y: 0 },
        },
    };
}

function createDeferred<T>() {
    let resolve!: (value: T) => void;
    let reject!: (reason?: unknown) => void;
    const promise = new Promise<T>((res, rej) => {
        resolve = res;
        reject = rej;
    });
    return { promise, resolve, reject };
}

function createApiDeferred<TResponse>() {
    return createDeferred<TResponse>();
}

function makeDeleteResponse() {
    return {
        data: undefined,
        status: 204,
        statusText: 'No Content',
        headers: AxiosHeaders.from({}),
        config: {
            headers: AxiosHeaders.from({}),
        },
    };
}

function makeBranchList() {
    return {
        branches: [
            { name: 'main', current: true, local: true, remote: true, remoteName: 'origin/main', trackingBranch: 'origin/main' },
            { name: 'dev', current: false, local: true, remote: true, remoteName: 'origin/dev', trackingBranch: 'origin/dev' },
        ],
    };
}

function makeDirtyWorkingTreeError() {
    return new AxiosError(
        'Conflict',
        undefined,
        undefined,
        undefined,
        {
            data: {
                code: 409,
                message: '工作区有未提交改动',
                data: {
                    changedFlows: ['_flows/example/flow.yaml'],
                    changedFlowDetails: [
                        { path: '_flows/example/flow.yaml', status: 'MODIFIED' },
                    ],
                    changedFiles: ['_flows/example/flow.yaml'],
                    otherFileCount: 0,
                },
            },
            status: 409,
            statusText: 'Conflict',
            headers: AxiosHeaders.from({}),
            config: {
                headers: AxiosHeaders.from({}),
            },
        },
    );
}

function renderOfflineWorkbench() {
    const router = createMemoryRouter(
        [
            {
                path: '/offline',
                element: <OfflineWorkbench />,
            },
        ],
        {
            initialEntries: ['/offline'],
        },
    );
    return render(<RouterProvider router={router} />);
}

async function openFlowDeleteDialog() {
    fireEvent.contextMenu(await screen.findByRole('button', { name: 'Example Flow' }), {
        clientX: 120,
        clientY: 80,
    });
    fireEvent.click(await screen.findByRole('button', { name: '删除' }));
    return screen.findByRole('dialog', { name: '确认删除任务' });
}

async function openFolderDeleteDialog() {
    fireEvent.contextMenu(await screen.findByRole('button', { name: 'Sub Folder' }), {
        clientX: 120,
        clientY: 80,
    });
    fireEvent.click(await screen.findByRole('button', { name: '删除' }));
    return screen.findByRole('dialog', { name: '确认删除文件夹' });
}

describe('OfflineWorkbench commit UI', () => {
    afterEach(() => {
        cleanup();
        vi.unstubAllGlobals();
    });

    beforeEach(async () => {
        vi.clearAllMocks();
        const { clearSelectedOfflineBranch } = await import('../../utils/offlineBranchStore');
        clearSelectedOfflineBranch(1);
        clearSelectedOfflineBranch(1, 1);
        setCurrentGroup({ id: 1, name: 'Team' });
        removeRecoverySnapshot(1, '_flows/example/flow.yaml', 'main');
        removeRecoverySnapshot(1, '_flows/example/flow.yaml', 'dev');
        removeRecoverySnapshot(1, '_flows/example/flow.yaml', 'feature/dev');
        const offlineApi = await import('../../api/offline');
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue(makeRepoStatus());
        vi.mocked(offlineApi.getOfflineRepoTree).mockResolvedValue(makeRepoTree());
        vi.mocked(offlineApi.getOfflineRepoRemote).mockResolvedValue({ hasRemote: false, remoteUrl: null });
        vi.mocked(offlineApi.getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        vi.mocked(offlineApi.getOfflineSchedule).mockResolvedValue({
            groupId: 1,
            path: '_flows/example/flow.yaml',
            triggerId: 'trigger-1',
            cron: '',
            timezone: null,
            enabled: false,
            period: 'CUSTOM',
            contentHash: 'schedule-hash',
            fileUpdatedAt: 100,
        });
        vi.mocked(offlineApi.getOfflineFlowCommitStatus).mockResolvedValue({ groupId: 1, flowPath: '_flows/example/flow.yaml', dirty: true });
        vi.mocked(offlineApi.listBranches).mockResolvedValue(makeBranchList());
        const parameterApi = await import('../../api/parameterGroups');
        const paramPageResult = {
            records: [{
                id: 8,
                scope: 'GROUP' as const,
                code: 'daily_common',
                name: '日常公共参数',
                description: '公共日期参数',
                version: 3,
                revision: 4,
                status: 'ACTIVE' as const,
                parameterCount: 1,
                createdBy: 7,
                updatedBy: 7,
                createdAt: '2026-08-16T00:00:00Z',
                updatedAt: '2026-08-16T00:00:00Z',
            }],
            total: 1,
            size: 100,
            current: 1,
            pages: 1,
        };
        vi.mocked(parameterApi.getParameterGroupPage).mockResolvedValue(paramPageResult);
        vi.mocked(parameterApi.getAvailableParameterGroups).mockResolvedValue(paramPageResult);
        vi.mocked(parameterApi.getParameterGroup).mockResolvedValue({
            id: 8,
            code: 'daily_common',
            name: '日常公共参数',
            description: '公共日期参数',
            version: 3,
            revision: 4,
            status: 'ACTIVE',
            parameterCount: 1,
            createdBy: 7,
            updatedBy: 7,
            createdAt: '2026-08-16T00:00:00Z',
            updatedAt: '2026-08-16T00:00:00Z',
            definitions: [{
                id: 11,
                key: 'v_day',
                valueSource: 'SYSTEM_TIME',
                constantValue: null,
                timeBasis: 'PLANNED_TIME',
                format: 'yyyyMMdd',
                offsetDays: 0,
                description: '业务日期',
                sortOrder: 0,
            }],
        });
    });

    it.each([true, false])('copies the displayed task name without opening it (write access: %s)', async (canWrite) => {
        authState.systemAdmin = false;
        authState.permissions = canWrite ? ['offline.write'] : [];
        const writeText = vi.fn().mockResolvedValue(undefined);
        vi.stubGlobal('navigator', Object.create(navigator, { clipboard: { value: { writeText } } }));
        const api = await import('../../api/offline');
        vi.mocked(api.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });
        vi.mocked(api.getOfflineRepoTree).mockResolvedValue(makeRepoTree({ includeFolder: true }));
        renderOfflineWorkbench();
        fireEvent.contextMenu(await screen.findByRole('button', { name: 'Example Flow' }), { clientX: 120, clientY: 80 });
        const copy = await screen.findByRole('button', { name: '复制任务名称' });
        expect(!!screen.queryByRole('button', { name: '重命名' })).toBe(canWrite);
        expect(!!screen.queryByRole('button', { name: '删除' })).toBe(canWrite);
        fireEvent.click(copy);
        await waitFor(() => expect(writeText).toHaveBeenCalledWith('Example Flow'));
        expect(feedbackSpy).toHaveBeenCalledWith({ tone: 'success', title: '任务名称已复制', detail: '' });
        expect(screen.queryByRole('button', { name: '复制任务名称' })).toBeNull();
        expect(api.getOfflineFlowDocument).not.toHaveBeenCalled();
        expect(api.saveOfflineFlowDocument).not.toHaveBeenCalled();
        fireEvent.contextMenu(screen.getByRole('button', { name: 'Sub Folder' }));
        expect(screen.queryByRole('button', { name: '复制任务名称' })).toBeNull();
        if (!canWrite) expect(document.querySelector('.offline-context-menu')).toBeNull();
    });

    it.each(['denied', 'unavailable'])('reports a clipboard %s error without claiming success', async (outcome) => {
        authState.systemAdmin = false;
        authState.permissions = ['offline.write'];
        const clipboard = outcome === 'denied'
            ? { writeText: vi.fn().mockRejectedValue(new Error('NotAllowedError')) }
            : undefined;
        vi.stubGlobal('navigator', Object.create(navigator, { clipboard: { value: clipboard } }));
        renderOfflineWorkbench();
        fireEvent.contextMenu(await screen.findByRole('button', { name: 'Example Flow' }));
        fireEvent.click(await screen.findByRole('button', { name: '复制任务名称' }));
        await waitFor(() => expect(feedbackSpy).toHaveBeenCalledWith({
            tone: 'error', title: '复制失败', detail: '请检查浏览器剪贴板权限',
        }));
        expect(feedbackSpy).not.toHaveBeenCalledWith(expect.objectContaining({ title: '任务名称已复制' }));
        expect(screen.queryByRole('button', { name: '复制任务名称' })).toBeNull();
    });

    it('searches and selects a directory in the create dialog without flow callbacks', async () => {
        authState.permissions = ['offline.write'];
        const api = await import('../../api/offline');
        vi.mocked(api.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });
        vi.mocked(api.getOfflineRepoTree).mockResolvedValue(makeRepoTree({ includeFolder: true }));
        renderOfflineWorkbench();
        await screen.findByRole('button', { name: 'Sub Folder' });
        fireEvent.click(screen.getByRole('button', { name: '新建' }));
        fireEvent.click(screen.getByRole('button', { name: '新建文件夹' }));
        const dialog = within(await screen.findByRole('dialog', { name: '新建文件夹' }));
        expect(dialog.queryByRole('button', { name: 'Example Flow' })).toBeNull();
        const search = dialog.getByPlaceholderText('搜索目录...');
        fireEvent.change(search, { target: { value: 'missing' } });
        expect(dialog.getByRole('status').textContent).toBe('没有匹配的目录');
        expect(dialog.queryByRole('button', { name: 'Sub Folder' })).toBeNull();
        fireEvent.change(search, { target: { value: '' } });
        expect(dialog.queryByRole('status')).toBeNull();
        fireEvent.change(search, { target: { value: 'sub' } });
        fireEvent.contextMenu(dialog.getByRole('button', { name: 'Sub Folder' }));
        fireEvent.click(dialog.getByRole('button', { name: 'Sub Folder' }));
        expect(dialog.getByText(/已选：sub/)).toBeTruthy();
        expect(api.getOfflineFlowDocument).not.toHaveBeenCalled();
        fireEvent.click(dialog.getByRole('button', { name: '取消' }));
        expect(screen.queryByRole('dialog', { name: '新建文件夹' })).toBeNull();
    });

    it.each(['success', 'error'] as const)('ignores stale tree %s after changing group', async (outcome) => {
        const api = await import('../../api/offline');
        let resolve!: (tree: ReturnType<typeof makeRepoTree>) => void;
        let reject!: (error: Error) => void;
        vi.mocked(api.getOfflineRepoTree).mockReturnValueOnce(new Promise((done, fail) => { resolve = done; reject = fail; }));
        renderOfflineWorkbench();
        await waitFor(() => expect(api.getOfflineRepoTree).toHaveBeenCalledWith(1));
        const betaTree = makeRepoTree();
        betaTree.groupId = 2;
        betaTree.root.children[0].name = 'Beta Flow';
        vi.mocked(api.getOfflineRepoTree).mockResolvedValue(betaTree);
        act(() => setCurrentGroup({ id: 2, name: 'Beta' }));
        await screen.findByRole('button', { name: 'Beta Flow' });
        await act(async () => {
            if (outcome === 'success') resolve(makeRepoTree());
            else reject(new Error('stale failure'));
        });
        expect(screen.queryByRole('button', { name: 'Example Flow' })).toBeNull();
        expect(screen.getByRole('button', { name: 'Beta Flow' })).toBeTruthy();
        expect(showErrorSpy).not.toHaveBeenCalledWith(expect.anything(), '项目树读取失败', expect.anything());
    });

    it('does not end the new group loading state when an old request completes', async () => {
        const api = await import('../../api/offline');
        let resolve!: (tree: ReturnType<typeof makeRepoTree>) => void;
        vi.mocked(api.getOfflineRepoTree).mockReturnValueOnce(new Promise((done) => { resolve = done; }))
            .mockImplementation(() => new Promise(() => {}));
        renderOfflineWorkbench();
        await waitFor(() => expect(api.getOfflineRepoTree).toHaveBeenCalledWith(1));
        act(() => setCurrentGroup({ id: 2, name: 'Beta' }));
        await waitFor(() => expect(api.getOfflineRepoTree).toHaveBeenCalledWith(2));
        await act(async () => { resolve(makeRepoTree()); });
        expect(screen.getByText('正在加载项目树')).toBeTruthy();
        expect(screen.queryByRole('button', { name: 'Example Flow' })).toBeNull();
    });

    it('clears a loaded tree when the user no longer has an accessible group', async () => {
        renderOfflineWorkbench();
        await screen.findByRole('button', { name: 'Example Flow' });
        act(() => setCurrentGroup(null));
        expect(screen.queryByRole('button', { name: 'Example Flow' })).toBeNull();
    });

    it.each(['session', 'group-round-trip'] as const)('invalidates an in-flight tree across a %s change even with the same final group', async (change) => {
        const api = await import('../../api/offline');
        let resolve!: (tree: ReturnType<typeof makeRepoTree>) => void;
        vi.mocked(api.getOfflineRepoTree).mockReturnValueOnce(new Promise((done) => { resolve = done; }));
        renderOfflineWorkbench();
        await waitFor(() => expect(api.getOfflineRepoTree).toHaveBeenCalledWith(1));
        act(() => {
            if (change === 'session') {
                const previous = { ...authState };
                authState.token = 'new-token';
                authStoreListeners.forEach((listener) => listener(authState, previous));
                authListeners.forEach((listener) => listener());
            } else {
                setCurrentGroup({ id: 2, name: 'Beta' });
                setCurrentGroup({ id: 1, name: 'Team' });
            }
        });
        await act(async () => { resolve(makeRepoTree()); });
        expect(screen.queryByRole('button', { name: 'Example Flow' })).toBeNull();
        authState.token = 'token';
    });

    it('keeps the newest same-group tree refresh when requests finish out of order', async () => {
        const api = await import('../../api/offline');
        let resolve!: (tree: ReturnType<typeof makeRepoTree>) => void;
        vi.mocked(api.getOfflineRepoTree).mockReturnValueOnce(new Promise((done) => { resolve = done; }));
        renderOfflineWorkbench();
        await waitFor(() => expect(api.getOfflineRepoTree).toHaveBeenCalledTimes(1));
        const nextTree = makeRepoTree({ includeSecondFlow: true });
        vi.mocked(api.getOfflineRepoTree).mockResolvedValue(nextTree);
        act(() => window.dispatchEvent(new CustomEvent('wbdata:offline-branch-changed', { detail: { groupId: 1 } })));
        await screen.findByRole('button', { name: 'Second Flow' });
        await act(async () => { resolve(makeRepoTree()); });
        expect(screen.getByRole('button', { name: 'Second Flow' })).toBeTruthy();
    });

    it.each([
        { state: 'idle', dirty: true, text: '待自动保存' },
        { state: 'saving', dirty: true, text: '保存中' },
        { state: 'saved', dirty: false, text: '已保存' },
        { state: 'error', dirty: true, text: '保存失败' },
    ] as const)('keeps the $state save indicator after every toolbar action', ({ state, dirty, text }) => {
        render(
            <OfflineCanvasToolbar
                activeFlowPath="_flows/example/flow.yaml"
                groupId={1}
                branch="main"
                canWrite
                canConfigureParameters
                timezone="Asia/Shanghai"
                nodeCount={1}
                selectedNodeCount={0}
                dirty={dirty}
                commitDirty={false}
                committing={false}
                draftSaveState={state}
                draftSavedAt={1000}
                draftSaveError={null}
                onSelectAll={vi.fn()}
                onCommit={vi.fn()}
                onOpenSchedule={vi.fn()}
                onOpenDependencies={vi.fn()}
                onOpenParameters={vi.fn()}
                onExecute={vi.fn()}
                onOpenExecutions={vi.fn()}
                onOpenVersions={vi.fn()}
            />,
        );

        const indicator = screen.getByRole('status');
        expect(indicator.textContent).toContain(text);
        const actions = screen.getAllByRole('button');
        expect(actions).toHaveLength(7);
        for (const action of actions) {
            expect(action.compareDocumentPosition(indicator) & Node.DOCUMENT_POSITION_FOLLOWING).not.toBe(0);
        }
    });

    it('stages dependency settings with canvas edits and keeps business errors out of overwrite recovery', { timeout: 20000 }, async () => {
        const offlineApi = await import('../../api/offline');
        authState.permissions = ['offline.write'];
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });
        const error = new AxiosError('blocked', undefined, undefined, undefined, {
            status: 422, statusText: 'Unprocessable Entity', headers: {}, config: { headers: new AxiosHeaders() },
            data: { message: '存在跨项目组下游依赖，请先解除依赖' },
        });
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockRejectedValue(error);
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');
        fireEvent.click(screen.getByRole('button', { name: '模拟画布修改' }));
        fireEvent.click(screen.getByRole('button', { name: '依赖' }));
        const dialog = await screen.findByRole('dialog');
        const stage = within(dialog).getByRole('button', { name: '暂存配置' });
        await waitFor(() => expect((stage as HTMLButtonElement).disabled).toBe(false));
        fireEvent.click(within(dialog).getByRole('switch', { name: '允许被其他项目组依赖' }));
        fireEvent.click(stage);
        await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
        expect(offlineApi.saveOfflineFlowDocument).not.toHaveBeenCalled();

        // 自动保存触发后业务错误进入状态指示而不是 toast 打断
        await waitFor(() => {
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalledWith(expect.objectContaining({
                dependencyConfig: { dependencies: [], failurePolicy: 'CONTINUE', crossGroupDependency: 'DENY' },
                layout: { node_1: { x: 32, y: 48 } },
                documentHash: 'base-hash',
            }), expect.objectContaining({ branch: expect.any(String) }));
        }, { timeout: 10000 });
        expect(await screen.findByText('保存失败')).toBeTruthy();
        expect(feedbackSpy).not.toHaveBeenCalledWith(expect.objectContaining({ tone: 'error' }));
        expect(showErrorSpy).not.toHaveBeenCalled();
    });

    it('cancels dependency edits without making the Flow dirty', async () => {
        const offlineApi = await import('../../api/offline');
        authState.permissions = ['offline.write'];
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');
        fireEvent.click(screen.getByRole('button', { name: '依赖' }));
        const dialog = await screen.findByRole('dialog');
        await waitFor(() => expect((within(dialog).getByRole('button', { name: '暂存配置' }) as HTMLButtonElement).disabled).toBe(false));
        fireEvent.click(within(dialog).getByRole('switch', { name: '允许被其他项目组依赖' }));
        fireEvent.click(within(dialog).getByRole('button', { name: '取消' }));
        await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
        // 取消后草稿无变化，不出现待自动保存状态
        expect(screen.queryByText('待自动保存')).toBeNull();
    });

    it('stages and saves a parameter group binding from the Flow toolbar', async () => {
        const offlineApi = await import('../../api/offline');
        authState.permissions = ['offline.write', 'parameter.read'];
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });
        vi.mocked(offlineApi.getOfflineFlowDocument).mockResolvedValue({
            ...makeFlowDocument(),
            schedule: {
                cron: '0 2 * * *',
                timezone: 'Asia/Shanghai',
                enabled: true,
                period: 'DAILY',
            },
        });
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue({
            ...makeFlowDocument(),
            documentHash: 'saved-hash',
            documentUpdatedAt: 101,
            parameterBinding: {
                parameterGroupId: 8,
                code: 'daily_common',
                name: '日常公共参数',
                boundVersion: 3,
                currentVersion: 3,
                status: 'CURRENT',
                definitions: [],
            },
        });

        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        fireEvent.click(screen.getByRole('button', { name: '参数' }));
        const dialog = await screen.findByRole('dialog', { name: '任务参数' });
        fireEvent.click(within(dialog).getByRole('combobox', { name: '参数组' }));
        fireEvent.click(await screen.findByRole('option', { name: /日常公共参数/ }));
        await within(dialog).findByText('日常公共参数');
        fireEvent.click(within(dialog).getByText('日常公共参数'));
        await within(dialog).findByText('v_day');
        fireEvent.click(within(dialog).getByRole('button', { name: '暂存绑定' }));

        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '任务参数' })).toBeNull();
        });

        // 自动保存在防抖后把暂存的参数绑定写入草稿
        await waitFor(() => {
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalledWith(expect.objectContaining({
                parameterBinding: {
                    parameterGroupId: 8,
                    expectedVersion: 3,
                },
            }), expect.objectContaining({ branch: expect.any(String) }));
        }, { timeout: 10000 });
    }, 15000);

    it('hides repo commit and push from developers', async () => {
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write'];

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        expect(screen.getByRole('button', { name: '提交当前任务' })).toBeTruthy();
        expect(screen.queryByRole('button', { name: '提交仓库改动' })).toBeNull();
        expect(screen.queryByRole('button', { name: '推送' })).toBeNull();
    });

    it('adds a transfer node by dragging from the node palette', async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write'];
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });

        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        const dataTransfer = {
            data: {} as Record<string, string>,
            setData(type: string, value: string) {
                this.data[type] = value;
            },
            getData(type: string) {
                return this.data[type] ?? '';
            },
            effectAllowed: 'uninitialized',
            dropEffect: 'none',
        };
        fireEvent.dragStart(screen.getByLabelText('Transfer，拖到画布添加'), { dataTransfer });
        fireEvent.drop(screen.getByTestId('flow-canvas'), { dataTransfer });

        await waitFor(() => {
            expect(screen.getByTestId('transfer-node-count').textContent).toBe('1');
        });
    });

    it('stabilizes transfer draft reporting when opening a transfer node editor', { timeout: 15000 }, async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write'];
        vi.mocked(offlineApi.getOfflineFlowDocument).mockResolvedValue(makeFlowDocumentWithTransferNode());

        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');
        flowCanvasRenderSpy.mockClear();

        fireEvent.click(screen.getByRole('button', { name: '打开传输节点' }));
        await screen.findByTestId('transfer-node-dialog', {}, { timeout: 10000 });

        await waitFor(() => {
            expect(flowCanvasRenderSpy.mock.calls.length).toBeGreaterThan(0);
        });
        const renderCountAfterOpen = flowCanvasRenderSpy.mock.calls.length;

        await act(async () => {
            await Promise.resolve();
        });

        expect(flowCanvasRenderSpy.mock.calls.length).toBe(renderCountAfterOpen);
    });

    it('shows repo commit and push for group admins', async () => {
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write', 'group.settings'];

        renderOfflineWorkbench();

        expect(screen.getByRole('button', { name: '提交仓库改动' })).toBeTruthy();
        expect(screen.getByRole('button', { name: '推送' })).toBeTruthy();
    });

    it('allows first push when the current branch has no upstream yet', async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write', 'group.settings'];
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({
            ...makeRepoStatus(),
            hasRemote: true,
            hasUpstream: false,
            ahead: false,
        });

        renderOfflineWorkbench();

        await waitFor(() => {
            expect((screen.getByRole('button', { name: '推送' }) as HTMLButtonElement).disabled).toBe(false);
        });
    });

    it('allows developers to switch branches, keeps main read-only, and unlocks writes on dev branch', async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write'];

        const { unmount } = renderOfflineWorkbench();

        expect(await screen.findByText('main 分支仅只读查看')).toBeTruthy();
        expect(screen.queryByRole('button', { name: '提交仓库改动' })).toBeNull();
        expect(screen.queryByRole('button', { name: '推送' })).toBeNull();

        const branchSelector = await screen.findByRole('button', { name: /切换分支，当前 main/ });
        fireEvent.click(branchSelector);
        const branchDialog = await screen.findByRole('dialog', { name: '切换分支' });
        expect(within(branchDialog).getByRole('button', { name: '新建分支' })).toBeTruthy();

        unmount();

        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({
            ...makeRepoStatus(),
            branch: 'feature/dev',
            dirty: true,
        });
        renderOfflineWorkbench();

        await screen.findByRole('button', { name: /切换分支，当前 feature\/dev/ });
        expect(screen.queryByText('main 分支仅只读查看')).toBeNull();
        // 仓库级提交/推送需要 group.settings 权限：非管理员禁用并给出原因提示（SIM-015）
        expect((screen.getByRole('button', { name: '提交仓库改动' }) as HTMLButtonElement).disabled).toBe(true);
        expect((screen.getByRole('button', { name: '推送' }) as HTMLButtonElement).disabled).toBe(true);
        expect(screen.getByText(/才能提交仓库改动/)).toBeTruthy();
        expect(screen.getByText(/才能推送仓库/)).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: /切换分支，当前 feature\/dev/ }));
        await screen.findByRole('dialog', { name: '切换分支' });
        expect(screen.getByRole('button', { name: '从 main 同步最新改动' })).toBeTruthy();
    });

    it('lets group admins switch branch from the left rail branch selector', async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write', 'group.settings'];
        vi.mocked(offlineApi.switchBranch).mockResolvedValueOnce(null);
        const branchChangedListener = vi.fn();
        window.addEventListener('wbdata:offline-branch-changed', branchChangedListener);

        renderOfflineWorkbench();

        expect(screen.queryByText('工作分支')).toBeNull();
        const branchSelector = await screen.findByRole('button', { name: /切换分支，当前 main/ });
        expect(branchSelector.getAttribute('title')).toBeNull();
        fireEvent.mouseEnter(branchSelector);
        expect(branchSelector.getAttribute('aria-expanded')).toBe('false');
        expect(offlineApi.listBranches).not.toHaveBeenCalled();
        fireEvent.click(branchSelector);

        await screen.findByRole('dialog', { name: '切换分支' });
        expect(screen.queryByText('切换分支')).toBeNull();
        expect(screen.queryByText('本地分支')).toBeNull();
        expect(screen.queryByText('远程分支')).toBeNull();
        expect(screen.queryByText('origin/main')).toBeNull();
        expect(screen.queryByLabelText('当前分支')).toBeNull();
        fireEvent.click(await screen.findByRole('button', { name: /切换到 dev/ }));

        await waitFor(() => {
            expect(offlineApi.switchBranch).toHaveBeenCalledWith(1, 'dev');
        });
        await waitFor(() => {
            expect(offlineApi.getOfflineRepoStatus).toHaveBeenCalledTimes(2);
            expect(offlineApi.getOfflineRepoTree).toHaveBeenCalledTimes(2);
        });
        expect(branchChangedListener).toHaveBeenCalledWith(expect.objectContaining({
            detail: expect.objectContaining({ groupId: 1, branch: 'dev' }),
        }));
        window.removeEventListener('wbdata:offline-branch-changed', branchChangedListener);
    });

    it('closes the branch menu when clicking outside or pressing Escape', async () => {
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write', 'group.settings'];

        renderOfflineWorkbench();

        const branchSelector = await screen.findByRole('button', { name: /切换分支，当前 main/ });
        fireEvent.click(branchSelector);
        expect(await screen.findByRole('dialog', { name: '切换分支' })).toBeTruthy();
        expect(branchSelector.getAttribute('aria-expanded')).toBe('true');

        fireEvent.mouseDown(document.body);

        await waitFor(() => {
            expect(branchSelector.getAttribute('aria-expanded')).toBe('false');
        });
        expect(screen.queryByRole('dialog', { name: '切换分支' })).toBeNull();

        fireEvent.click(branchSelector);
        expect(await screen.findByRole('dialog', { name: '切换分支' })).toBeTruthy();
        expect(branchSelector.getAttribute('aria-expanded')).toBe('true');

        fireEvent.keyDown(document, { key: 'Escape' });

        await waitFor(() => {
            expect(branchSelector.getAttribute('aria-expanded')).toBe('false');
        });
        expect(screen.queryByRole('dialog', { name: '切换分支' })).toBeNull();
    });

    it('renders the no-switchable-branches message as a passive branch menu note', async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write', 'group.settings'];
        vi.mocked(offlineApi.listBranches).mockResolvedValueOnce({
            branches: [
                { name: 'main', current: true, local: true, remote: true, remoteName: 'origin/main', trackingBranch: 'origin/main' },
            ],
        });

        renderOfflineWorkbench();

        fireEvent.click(await screen.findByRole('button', { name: /切换分支，当前 main/ }));

        expect(await screen.findByRole('note', { name: '暂无其他可切换分支' })).toBeTruthy();
        expect(screen.queryByRole('button', { name: /暂无其他可切换分支/ })).toBeNull();
    });

    it('blocks branch switching when saved Flow changes are not committed', async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write', 'group.settings'];
        vi.mocked(offlineApi.switchBranch).mockRejectedValueOnce(makeDirtyWorkingTreeError());

        renderOfflineWorkbench();

        fireEvent.click(await screen.findByRole('button', { name: /切换分支，当前 main/ }));
        fireEvent.click(await screen.findByRole('button', { name: /切换到 dev/ }));

        expect(await screen.findByRole('dialog', { name: '切换分支前请先提交改动' })).toBeTruthy();
        expect(screen.getByText('example')).toBeTruthy();
        expect(screen.getByText('已修改')).toBeTruthy();
        const commitBtn = screen.getByRole('button', { name: '打开提交仓库改动' });
        expect(commitBtn).toBeTruthy();

        fireEvent.click(commitBtn);
        expect(screen.queryByRole('dialog', { name: '切换分支前请先提交改动' })).toBeNull();
        expect(await screen.findByRole('dialog', { name: '提交仓库' })).toBeTruthy();
    });

    it.each(['switch', 'create', 'sync'])('P1⑤ cancels %s on failed flush and keeps the added node', async (action) => {
        const api = branchApi;
        authState.permissions = ['offline.write', 'group.settings'];
        const branch = action === 'sync' ? 'feature/dev' : 'main';
        vi.mocked(api.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch });
        vi.mocked(api.saveOfflineFlowDocument).mockRejectedValueOnce(new AxiosError('500', undefined, undefined, undefined, {
            status: 500, data: {}, statusText: 'Error', headers: {}, config: { headers: new AxiosHeaders() },
        }));
        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        fireEvent.click(await screen.findByRole('button', { name: '模拟新增后重命名新增节点' }));
        fireEvent.click(screen.getByRole('button', { name: `切换分支，当前 ${branch}` }));
        if (action === 'create') {
            fireEvent.click(await screen.findByRole('button', { name: '新建分支' }));
            fireEvent.change(await screen.findByLabelText('分支名称'), { target: { value: 'other' } });
            fireEvent.click(screen.getByRole('button', { name: '创建并切换' }));
        } else {
            fireEvent.click(await screen.findByRole('button', { name: action === 'sync' ? '从 main 同步最新改动' : /切换到 dev/ }));
        }
        await act(async () => { await Promise.resolve(); });
        expect(api.saveOfflineFlowDocument).toHaveBeenCalledOnce();
        expect(api.switchBranch).not.toHaveBeenCalled();
        expect(api.createBranch).not.toHaveBeenCalled();
        expect(api.syncBranchFromMain).not.toHaveBeenCalled();
        expect(screen.getByTestId('flow-canvas-node-ids').textContent).toContain('created_node');
        expect(readRecoverySnapshot(1, makeFlowDocument().path, branch)?.document.stages[0].nodes[1].taskId).toBe('created_node');
        expect(feedbackSpy).toHaveBeenCalledWith(expect.objectContaining({ tone: 'error', title: expect.stringContaining('尚未保存') }), null);
    });

    it('P1⑤ reloads the added node after a successful flush and branch round trip', async () => {
        const api = branchApi;
        authState.permissions = ['offline.write', 'group.settings'];
        let branch = 'main';
        let saved: OfflineFlowDocument = makeFlowDocument();
        vi.mocked(api.getOfflineRepoStatus).mockImplementation(async () => ({ ...makeRepoStatus(), branch }));
        vi.mocked(api.listBranches).mockImplementation(async () => ({ branches: makeBranchList().branches.map(b => ({ ...b, current: b.name === branch })) }));
        vi.mocked(api.switchBranch).mockImplementation(async (_, target) => { branch = target; return null; });
        vi.mocked(api.getOfflineFlowDocument).mockImplementation(async () => saved);
        vi.mocked(api.saveOfflineFlowDocument).mockImplementationOnce(async body => {
            saved = { ...saved, stages: body.stages as typeof saved.stages, documentHash: 'saved' };
            return saved;
        });
        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        fireEvent.click(await screen.findByRole('button', { name: '模拟新增后重命名新增节点' }));
        for (const target of ['dev', 'main']) {
            fireEvent.click(await screen.findByRole('button', { name: `切换分支，当前 ${branch}` }));
            fireEvent.click(await screen.findByRole('button', { name: new RegExp(`切换到 ${target}`) }));
            await screen.findByRole('button', { name: `切换分支，当前 ${target}` });
            expect(screen.queryByTestId('flow-canvas')).toBeNull();
        }
        expect(api.saveOfflineFlowDocument).toHaveBeenCalledWith(expect.anything(), { branch: 'main' });
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        expect((await screen.findByTestId('flow-canvas-node-ids')).textContent).toContain('created_node');
    });

    it('flushes the dirty draft before switching branch without a discard dialog', { timeout: 15000 }, async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write', 'group.settings'];
        vi.mocked(offlineApi.switchBranch).mockResolvedValueOnce(null);
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue({
            ...makeFlowDocument(),
            documentHash: 'saved-hash',
            documentUpdatedAt: 101,
        });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');
        fireEvent.click(screen.getByRole('button', { name: '模拟画布修改' }));

        fireEvent.click(screen.getByRole('button', { name: /切换分支，当前 main/ }));
        fireEvent.click(await screen.findByRole('button', { name: /切换到 dev/ }));

        // 自动保存模型下不再要求放弃草稿：先 flush 再切换
        expect(screen.queryByRole('dialog', { name: '放弃画布草稿并切换分支' })).toBeNull();
        await waitFor(() => {
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalled();
        });
        await waitFor(() => {
            expect(offlineApi.switchBranch).toHaveBeenCalledWith(1, 'dev');
        });
    });

    it('routes current-flow commit through the Flow-scoped API', async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write'];
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });
        vi.mocked(offlineApi.getOfflineFlowCommitStatus).mockResolvedValue({ groupId: 1, flowPath: '_flows/example/flow.yaml', dirty: true });
        vi.mocked(offlineApi.commitOfflineCurrentFlow).mockResolvedValue({ success: true, message: 'ok' });

        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        fireEvent.click(screen.getByRole('button', { name: '提交当前任务' }));
        fireEvent.change(await screen.findByPlaceholderText(/简要描述本次修改/), { target: { value: 'flow commit' } });
        await waitFor(() => expect((screen.getByRole('button', { name: '提交' }) as HTMLButtonElement).disabled).toBe(false));
        fireEvent.click(screen.getByRole('button', { name: '提交' }));

        await waitFor(() => {
            expect(offlineApi.commitOfflineCurrentFlow).toHaveBeenCalledWith(1, '_flows/example/flow.yaml', 'flow commit', expect.objectContaining({ includePendingDeletions: false }));
        });
    });

    it('routes repo commit through the repo-scoped API', async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write', 'group.settings'];
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({
            ...makeRepoStatus(),
            dirty: true,
        });
        vi.mocked(offlineApi.commitOfflineRepo).mockResolvedValue({ success: true, message: 'ok' });

        renderOfflineWorkbench();

        // Select a flow first so the component is in a loaded state
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        // Now click repo commit
        fireEvent.click(screen.getByRole('button', { name: '提交仓库改动' }));
        const input = await screen.findByPlaceholderText(/简要描述本次修改/);
        fireEvent.change(input, { target: { value: 'repo commit' } });
        fireEvent.click(screen.getByRole('button', { name: '提交' }));

        await waitFor(() => {
            expect(offlineApi.commitOfflineRepo).toHaveBeenCalledWith(1, 'repo commit', { branch: 'main' });
        });
    });

    it('preserves queued add and rename canvas mutations in the saved payload', { timeout: 15000 }, async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write'];
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue({
            ...makeFlowDocument(),
            documentHash: 'saved-hash',
            documentUpdatedAt: 101,
        });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        fireEvent.click(screen.getByRole('button', { name: '模拟连续新增和重命名' }));

        await waitFor(() => {
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalled();
        }, { timeout: 10000 });

        const payload = vi.mocked(offlineApi.saveOfflineFlowDocument).mock.calls[0][0];
        const savedNodes = payload.stages.flatMap((stage) => stage.nodes);
        expect(savedNodes).toEqual(expect.arrayContaining([
            expect.objectContaining({
                taskId: 'renamed_node',
                scriptPath: 'scripts/example/renamed_node.sh',
            }),
            expect.objectContaining({
                taskId: 'shell_node_1',
                scriptPath: 'scripts/example/shell_node_1.sh',
            }),
        ]));
        expect(payload.edges).toEqual([{ source: 'renamed_node', target: 'shell_node_1' }]);
    });

    it('renames a newly added canvas node before saving when both happen in one canvas event', { timeout: 15000 }, async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write'];
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue({
            ...makeFlowDocument(),
            documentHash: 'saved-hash',
            documentUpdatedAt: 101,
        });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        fireEvent.click(screen.getByRole('button', { name: '模拟新增后重命名新增节点' }));

        await waitFor(() => {
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalled();
        }, { timeout: 10000 });

        const payload = vi.mocked(offlineApi.saveOfflineFlowDocument).mock.calls[0][0];
        const savedNodes = payload.stages.flatMap((stage) => stage.nodes);
        expect(savedNodes).toEqual(expect.arrayContaining([
            expect.objectContaining({
                taskId: 'created_node',
                scriptPath: 'scripts/example/created_node.sh',
            }),
        ]));
        expect(savedNodes.some((node) => node.taskId === 'shell_node_1')).toBe(false);
        expect(payload.edges).toEqual([{ source: 'node_1', target: 'created_node' }]);
    });

    it('shows max-node feedback when consecutive canvas adds exceed the latest draft limit', async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write'];
        vi.mocked(offlineApi.getOfflineFlowDocument).mockResolvedValue(makeFlowDocumentWithNodeCount(19));

        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        fireEvent.click(screen.getByRole('button', { name: '模拟连续新增超过上限' }));

        await waitFor(() => {
            expect(feedbackSpy).toHaveBeenCalledWith({
                tone: 'info',
                title: '节点数量已达上限',
                detail: '单任务最多支持 20 个节点',
            });
        });
    });

    it('blocks opening the commit dialog and shows concise feedback when a Transfer node is incomplete', async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write'];
        const baseDoc = makeFlowDocument();
        vi.mocked(offlineApi.getOfflineFlowDocument).mockResolvedValue({
            ...baseDoc,
            stages: [{
                ...baseDoc.stages[0],
                nodes: [
                    ...baseDoc.stages[0].nodes,
                    {
                        taskId: 'transfer_node_6',
                        kind: 'TRANSFER',
                        scriptPath: 'scripts/example/transfer_node_6.json',
                        scriptContent: '{}',
                    },
                ],
            }],
        });
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });
        vi.mocked(offlineApi.getOfflineFlowCommitStatus).mockResolvedValue({ groupId: 1, flowPath: '_flows/example/flow.yaml', dirty: true });

        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        fireEvent.click(screen.getByRole('button', { name: '提交当前任务' }));

        expect(feedbackSpy).toHaveBeenCalledWith({
            tone: 'error',
            title: 'Transfer 配置未完成',
            detail: '请完善节点「transfer_node_6」的配置',
        });
        expect(screen.queryByRole('dialog', { name: '提交改动' })).toBeNull();
    });

    it('persists drafts with a dangling edge as valid intermediate state', { timeout: 15000 }, async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write'];
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue({
            ...makeFlowDocument(),
            documentHash: 'saved-hash',
            documentUpdatedAt: 101,
        });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        fireEvent.click(screen.getByRole('button', { name: '模拟悬空连线' }));

        // 草稿允许中间态：悬空连线也可持久化，不再拦截保存
        await waitFor(() => {
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalled();
        }, { timeout: 10000 });
    });

    it('stages schedule changes before saving, committing, and pushing the current Flow', { timeout: 20000 }, async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write', 'group.settings'];
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue({
            ...makeFlowDocument(),
            documentHash: 'saved-hash',
            documentUpdatedAt: 101,
            schedule: {
                cron: '0 * * * *',
                timezone: 'Asia/Shanghai',
                enabled: true,
                period: 'HOURLY',
            },
        });
        vi.mocked(offlineApi.commitOfflineCurrentFlow).mockResolvedValue({ success: true, message: 'flow committed' });
        vi.mocked(offlineApi.pushOfflineRepo).mockResolvedValue({
            success: true,
            message: 'pushed',
            remoteUrl: 'https://github.example/team/wb-data-1',
            remoteCreated: false,
            remoteDeleted: false,
        });

        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        fireEvent.click(screen.getByRole('button', { name: '调度' }));
        const scheduleDialog = await screen.findByRole('dialog', { name: '调度配置' });
        expect(within(scheduleDialog).getByText('任务时区：Asia/Shanghai')).toBeTruthy();
        expect(within(scheduleDialog).getByText('暂存后自动保存草稿，提交并推送、同步成功后生效')).toBeTruthy();
        await waitFor(() => {
            expect(within(scheduleDialog).getByText('尚未配置 Git 远程，暂时无法发布调度')).toBeTruthy();
        });
        // 存量非标准 cron：提示覆盖并禁止暂存，选择标准周期后放开
        expect(within(scheduleDialog).getByText(/非标准 Cron 表达式/)).toBeTruthy();
        expect((within(scheduleDialog).getByRole('button', { name: '暂存配置' }) as HTMLButtonElement).disabled).toBe(true);
        expect((within(scheduleDialog).getByRole('switch', { name: '启用调度' }) as HTMLButtonElement).disabled).toBe(false);
        fireEvent.click(within(scheduleDialog).getByRole('radio', { name: '每小时' }));
        expect((within(scheduleDialog).getByRole('button', { name: '暂存配置' }) as HTMLButtonElement).disabled).toBe(false);
        fireEvent.click(within(scheduleDialog).getByRole('switch', { name: '启用调度' }));
        fireEvent.click(within(scheduleDialog).getByRole('button', { name: '暂存配置' }));

        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '调度配置' })).toBeNull();
        });

        // 暂存的调度配置经自动保存写入草稿
        await waitFor(() => {
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalledWith(expect.objectContaining({
                groupId: 1,
                path: '_flows/example/flow.yaml',
                schedule: {
                    cron: '0 * * * *',
                    timezone: 'Asia/Shanghai',
                    enabled: true,
                    period: 'HOURLY',
                    retryEnabled: false,
                    retryCount: null,
                    retryIntervalMinutes: null,
                },
            }), expect.objectContaining({ branch: expect.any(String) }));
        }, { timeout: 10000 });

        fireEvent.click(screen.getByRole('button', { name: '提交当前任务' }));
        fireEvent.change(await screen.findByPlaceholderText(/简要描述本次修改/), { target: { value: 'schedule flow commit' } });
        await waitFor(() => expect((screen.getByRole('button', { name: '提交' }) as HTMLButtonElement).disabled).toBe(false));
        fireEvent.click(screen.getByRole('button', { name: '提交' }));

        await waitFor(() => {
            expect(offlineApi.commitOfflineCurrentFlow).toHaveBeenCalledWith(1, '_flows/example/flow.yaml', 'schedule flow commit', expect.objectContaining({ includePendingDeletions: false }));
        });

        fireEvent.click(screen.getByRole('button', { name: '推送' }));
        const pushDialog = await screen.findByRole('dialog', { name: '推送' });
        fireEvent.click(within(pushDialog).getByRole('button', { name: '推送' }));

        await waitFor(() => {
            expect(offlineApi.pushOfflineRepo).toHaveBeenCalledWith(1, expect.objectContaining({ branch: expect.any(String) }));
        });
    });

    it('flushes the dirty draft and opens the target Flow without any navigation dialog', { timeout: 15000 }, async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write'];
        vi.mocked(offlineApi.getOfflineRepoTree).mockResolvedValue(makeRepoTree({ includeSecondFlow: true }));
        vi.mocked(offlineApi.getOfflineFlowDocument).mockImplementation(async (_groupId, path) => makeFlowDocumentForPath(path));
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue({
            ...makeFlowDocumentForPath('_flows/example/flow.yaml'),
            documentHash: 'saved-hash',
            documentUpdatedAt: 101,
        });

        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        expect((await screen.findByTestId('flow-canvas')).textContent).toContain('_flows/example/flow.yaml');

        fireEvent.click(screen.getByRole('button', { name: '模拟画布修改' }));
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Second Flow' }));

        // 自动保存模型下不再弹「未保存的更改」：切换前自动 flush，随后直接打开目标任务
        expect(screen.queryByRole('dialog', { name: '您有未保存的更改' })).toBeNull();
        await waitFor(() => {
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalledWith(expect.objectContaining({
                groupId: 1,
                path: '_flows/example/flow.yaml',
            }), expect.objectContaining({ branch: expect.any(String) }));
            expect(offlineApi.getOfflineFlowDocument).toHaveBeenCalledWith(1, '_flows/second/flow.yaml', { branch: 'feature/dev' });
        });
        expect((await screen.findByTestId('flow-canvas')).textContent).toContain('_flows/second/flow.yaml');
        expect(screen.getByTestId('repo-tree-double').getAttribute('data-recent-flows')).toBe(
            '_flows/second/flow.yaml,_flows/example/flow.yaml',
        );
    });
});

describe('OfflineWorkbench branch menu motion', () => {
    function cssBlock(css: string, selector: string) {
        const escapedSelector = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
        return css.match(new RegExp(`${escapedSelector}\\s*\\{[^}]*\\}`))?.[0] ?? '';
    }

    it('matches the navbar dropdown expansion pattern with a reduced-motion override', () => {
        const css = readFileSync(join(process.cwd(), 'src/views/offline/OfflineWorkbench.css'), 'utf8');

        expect(css).toMatch(/\.offline-branch-menu\s*\{[\s\S]*grid-template-rows:\s*0fr/);
        expect(css).toMatch(/\.offline-branch-menu\.open\s*\{[\s\S]*grid-template-rows:\s*1fr/);
        expect(css).toMatch(/\.offline-branch-menu-inner\s*\{[\s\S]*overflow:\s*hidden/);
        expect(css).toMatch(/@media\s*\(prefers-reduced-motion:\s*reduce\)\s*\{[\s\S]*\.offline-branch-menu\s*\{[\s\S]*transition:\s*none/);
    });

    it('keeps the branch menu compact and free of redundant labels', () => {
        const css = readFileSync(join(process.cwd(), 'src/views/offline/OfflineWorkbench.css'), 'utf8');
        const menuBlock = cssBlock(css, '.offline-branch-menu');
        const surfaceBlock = cssBlock(css, '.offline-branch-menu-surface');
        const rowBlock = cssBlock(css, '.offline-branch-row');

        expect(css).not.toContain('.offline-branch-menu-header');
        expect(css).not.toContain('.offline-branch-current-mark');
        expect(menuBlock).toContain('width: max-content');
        expect(menuBlock).toContain('min-width: 176px');
        expect(menuBlock).toContain('max-width: 268px');
        expect(surfaceBlock).not.toContain('min-height');
        expect(surfaceBlock).toContain('padding: 6px');
        expect(rowBlock).toContain('min-height: 32px');
        expect(rowBlock).toContain('justify-content: flex-start');
    });

    it('keeps the branch switcher as a compact neutral toolbar control', () => {
        const css = readFileSync(join(process.cwd(), 'src/views/offline/OfflineWorkbench.css'), 'utf8');
        const toolbarBlock = cssBlock(css, '.offline-rail-toolbar');
        const switcherBlock = cssBlock(css, '.offline-branch-switcher');
        const selectorBlock = cssBlock(css, '.offline-branch-selector');
        const readonlyBlock = cssBlock(css, '.offline-branch-selector-readonly');

        expect(css).not.toContain('.offline-branch-strip');
        expect(css).not.toContain('.offline-branch-strip-label');
        expect(toolbarBlock).toContain('justify-content: space-between');
        expect(switcherBlock).toContain('display: flex');
        expect(switcherBlock).toContain('flex: 1 1 auto');
        expect(switcherBlock).not.toContain('display: none');
        expect(selectorBlock).toContain('height: 28px');
        expect(selectorBlock).toContain('border-radius: 7px');
        expect(selectorBlock).toContain('var(--font-sans)');
        expect(selectorBlock).not.toContain('var(--color-success)');
        expect(readonlyBlock).toContain('border-color: transparent');
        expect(readonlyBlock).toContain('background: transparent');
    });

    it('does not move the branch selector on hover', () => {
        const css = readFileSync(join(process.cwd(), 'src/views/offline/OfflineWorkbench.css'), 'utf8');

        expect(css).not.toMatch(/\.offline-branch-selector-button:hover[^{]*\{[^}]*transform:/);
        expect(css).not.toMatch(/\.offline-branch-selector-button\s*\{[^}]*transition:[^}]*transform/);
    });

    it('does not mark the current branch with a side stripe', () => {
        const css = readFileSync(join(process.cwd(), 'src/views/offline/OfflineWorkbench.css'), 'utf8');

        expect(css).not.toContain('.offline-branch-row.is-current::before');
        expect(css).not.toContain('#166534');
    });
});

describe('OfflineWorkbench destructive confirmations', () => {
    beforeEach(async () => {
        vi.clearAllMocks();
        const { clearSelectedOfflineBranch } = await import('../../utils/offlineBranchStore');
        clearSelectedOfflineBranch(1);
        setCurrentGroup({ id: 1, name: 'Team' });
        const offlineApi = await import('../../api/offline');
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });
        vi.mocked(offlineApi.getOfflineRepoTree).mockResolvedValue(makeRepoTree({ includeFolder: true }));
        vi.mocked(offlineApi.getOfflineRepoRemote).mockResolvedValue({ hasRemote: false, remoteUrl: null });
        vi.mocked(offlineApi.getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        vi.mocked(offlineApi.getOfflineSchedule).mockResolvedValue({
            groupId: 1,
            path: '_flows/example/flow.yaml',
            triggerId: 'trigger-1',
            cron: '',
            timezone: null,
            enabled: false,
            period: 'CUSTOM',
            contentHash: 'schedule-hash',
            fileUpdatedAt: 100,
        });
        vi.mocked(offlineApi.getOfflineFlowCommitStatus).mockResolvedValue({ groupId: 1, flowPath: '_flows/example/flow.yaml', dirty: true });
    });

    afterEach(() => {
        cleanup();
    });

    it('keeps the flow delete dialog open while the request is pending and closes it after success', async () => {
        const offlineApi = await import('../../api/offline');
        const deleteDeferred = createApiDeferred<Awaited<ReturnType<typeof offlineApi.deleteOfflineFlow>>>();
        vi.mocked(offlineApi.deleteOfflineFlow).mockReturnValueOnce(deleteDeferred.promise);

        renderOfflineWorkbench();

        const dialog = await openFlowDeleteDialog();
        expect(screen.getByRole('heading', { name: '确认删除任务' })).toBeTruthy();
        await waitFor(() => {
            expect((within(dialog).getByRole('button', { name: '删除' }) as HTMLButtonElement).disabled).toBe(false);
        });
        fireEvent.click(within(dialog).getByRole('button', { name: '删除' }));

        await waitFor(() => {
            expect((screen.getByRole('button', { name: '删除中…' }) as HTMLButtonElement).disabled).toBe(true);
            expect((screen.getByRole('button', { name: '取消' }) as HTMLButtonElement).disabled).toBe(true);
        });

        fireEvent.keyDown(dialog, { key: 'Escape' });
        expect(screen.getByRole('dialog', { name: '确认删除任务' })).toBeTruthy();

        await act(async () => {
            deleteDeferred.resolve(makeDeleteResponse());
            await deleteDeferred.promise;
        });

        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '确认删除任务' })).toBeNull();
        });
    });

    it('keeps the folder delete dialog open after failure, blocks dismissal while retrying, and closes it after success', async () => {
        const offlineApi = await import('../../api/offline');
        const firstAttempt = createApiDeferred<Awaited<ReturnType<typeof offlineApi.deleteOfflineFolder>>>();
        const retryDeferred = createApiDeferred<Awaited<ReturnType<typeof offlineApi.deleteOfflineFolder>>>();
        vi.mocked(offlineApi.deleteOfflineFolder)
            .mockReturnValueOnce(firstAttempt.promise)
            .mockReturnValueOnce(retryDeferred.promise);

        renderOfflineWorkbench();

        await openFolderDeleteDialog();
        expect(screen.getByRole('heading', { name: '确认删除文件夹' })).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: '删除' }));

        await act(async () => {
            firstAttempt.reject(new Error('delete failed'));
            try {
                await firstAttempt.promise;
            } catch {
                // ignore
            }
        });

        await waitFor(() => {
            const dlg = screen.getByRole('dialog', { name: '确认删除文件夹' });
            const btn = within(dlg).getByRole('button', { name: '删除' }) as HTMLButtonElement;
            if (btn.disabled) throw new Error('confirm button still disabled');
        });

        expect(screen.getByRole('dialog', { name: '确认删除文件夹' })).toBeTruthy();

        fireEvent.click(within(screen.getByRole('dialog', { name: '确认删除文件夹' })).getByRole('button', { name: '删除' }));

        await waitFor(() => {
            expect((within(screen.getByRole('dialog', { name: '确认删除文件夹' })).getByRole('button', { name: '处理中...' }) as HTMLButtonElement).disabled).toBe(true);
        });

        await act(async () => {
            retryDeferred.resolve(makeDeleteResponse());
            await retryDeferred.promise;
        });

        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '确认删除文件夹' })).toBeNull();
        });
    });
});

describe('OfflineWorkbench online mode', () => {
    beforeEach(async () => {
        vi.clearAllMocks();
        removeRecoverySnapshot(1, '_flows/example/flow.yaml');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write', 'parameter.read', 'group.settings'];
        setCurrentGroup({ id: 1, name: 'Team' });

        const offlineApi = await import('../../api/offline');
        const gitSettingsApi = await import('../../api/gitSettings');
        vi.mocked(gitSettingsApi.getGitSyncConfigs).mockResolvedValue({
            configs: [],
            availableBranches: ['main'],
            syncCron: '*/5 * * * *',
        });
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue(makeRepoStatus());
        vi.mocked(offlineApi.getOfflineRepoTree).mockResolvedValue(makeRepoTree());
        vi.mocked(offlineApi.getOfflineRepoRemote).mockResolvedValue({ hasRemote: true, remoteUrl: 'https://git.example.com/repo.git' });
        vi.mocked(offlineApi.getOfflineFlowDocument).mockResolvedValue(makeFlowDocumentBase());
        vi.mocked(offlineApi.getOfflineFlowSnapshot).mockReset();
        vi.mocked(offlineApi.getOfflineDependents).mockResolvedValue([]);
        vi.mocked(offlineApi.searchOfflineDependencyCandidates).mockResolvedValue([]);
        vi.mocked(offlineApi.getOfflineSchedule).mockResolvedValue({
            groupId: 1,
            path: '_flows/example/flow.yaml',
            triggerId: 'schedule',
            cron: '0 2 * * *',
            timezone: 'Asia/Shanghai',
            enabled: false,
            period: 'DAILY',
            contentHash: 'schedule-hash',
            fileUpdatedAt: 100,
        });
        vi.mocked(offlineApi.getOfflineFlowCommitStatus).mockResolvedValue({
            groupId: 1,
            flowPath: '_flows/example/flow.yaml',
            dirty: false,
        });
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue({
            ...makeFlowDocumentBase(),
            documentHash: 'saved-hash',
            documentUpdatedAt: 200,
        });
    });

    afterEach(() => {
        cleanup();
    });

    it('shows unconfirmed online notice when deploymentEvidence is UNKNOWN without fetching snapshot', async () => {
        const offlineApi = await import('../../api/offline');
        const gitSettingsApi = await import('../../api/gitSettings');
        vi.mocked(gitSettingsApi.getGitSyncConfigs).mockResolvedValue({
            configs: [
                {
                    id: 1,
                    groupId: 1,
                    branch: 'main',
                    namespace: 'pg-1',
                    syncFlowId: 'git-sync-main',
                    enabled: true,
                    lastSyncAt: '2026-11-14T10:00:00Z',
                    lastSyncStatus: 'SUCCESS',
                    lastSyncMessage: null,
                    lastDeployedSha: null,
                    lastDeployedAt: null,
                    deploymentEvidence: 'UNKNOWN',
                },
            ],
            availableBranches: ['main'],
            syncCron: '*/5 * * * *',
        });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        const devCanvas = await screen.findByTestId('flow-canvas');
        expect(devCanvas.getAttribute('data-readonly')).toBe('false');
        expect(screen.getByText('拖到画布添加')).toBeTruthy();

        fireEvent.click(screen.getByRole('tab', { name: '线上模式' }));

        expect(await screen.findByText('暂无已确认的线上快照')).toBeTruthy();
        expect(offlineApi.getOfflineFlowSnapshot).not.toHaveBeenCalled();
        expect(screen.queryByTestId('flow-canvas')).toBeNull();
        expect(screen.queryByText('拖到画布添加')).toBeNull();
        expect(screen.queryByRole('button', { name: '提交当前任务' })).toBeNull();
        expect(screen.queryByRole('button', { name: '执行' })).toBeNull();
        expect((screen.getByRole('button', { name: '调度' }) as HTMLButtonElement).disabled).toBe(true);
        expect((screen.getByRole('button', { name: '依赖' }) as HTMLButtonElement).disabled).toBe(true);
        expect((screen.getByRole('button', { name: '参数' }) as HTMLButtonElement).disabled).toBe(true);
        expect((screen.getByRole('button', { name: '版本' }) as HTMLButtonElement).disabled).toBe(false);
        expect((screen.getByRole('button', { name: '执行结果' }) as HTMLButtonElement).disabled).toBe(false);

        fireEvent.click(screen.getByRole('button', { name: '返回开发模式' }));
        const restoredCanvas = await screen.findByTestId('flow-canvas');
        expect(restoredCanvas.getAttribute('data-readonly')).toBe('false');
        expect(screen.getByText('拖到画布添加')).toBeTruthy();
    });

    it('renders confirmed online snapshot in read-only mode and inspects schedule, dependencies, parameters, and nodes without mutating dev draft', async () => {
        const rev = 'a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2';
        const offlineApi = await import('../../api/offline');
        const gitSettingsApi = await import('../../api/gitSettings');
        vi.mocked(gitSettingsApi.getGitSyncConfigs).mockResolvedValue({
            configs: [
                {
                    id: 1,
                    groupId: 1,
                    branch: 'main',
                    namespace: 'pg-1',
                    syncFlowId: 'git-sync-main',
                    enabled: true,
                    lastSyncAt: '2026-11-14T10:00:00Z',
                    lastSyncStatus: 'SUCCESS',
                    lastSyncMessage: null,
                    lastDeployedSha: rev,
                    lastDeployedAt: '2026-11-14T10:00:05Z',
                    deploymentEvidence: 'CONFIRMED',
                },
            ],
            availableBranches: ['main'],
            syncCron: '*/5 * * * *',
        });
        vi.mocked(offlineApi.searchOfflineDependencyCandidates).mockResolvedValue([
            {
                groupId: 1,
                groupName: 'Team',
                flowId: 'upstream_online',
                path: '_flows/upstream/flow.yaml',
                hasSchedule: true,
                period: 'HOURLY',
                cron: '0 * * * *',
                timezone: 'UTC',
                enabled: true,
                crossGroupDependency: 'DENY',
            },
        ]);
        vi.mocked(offlineApi.getOfflineFlowSnapshot).mockResolvedValue({
            revision: rev,
            document: {
                ...makeFlowDocumentBase(),
                runtimeTimezone: 'UTC',
                schedule: {
                    period: 'HOURLY',
                    cron: '15 * * * *',
                    timezone: 'UTC',
                    enabled: true,
                },
                dependencyConfig: {
                    dependencies: [{ groupId: 1, flowId: 'upstream_online' }],
                    failurePolicy: 'PAUSE',
                    crossGroupDependency: 'DENY',
                },
                parameterBinding: {
                    parameterGroupId: null,
                    code: 'online_params',
                    name: '线上环境参数',
                    boundVersion: 3,
                    currentVersion: null,
                    status: 'CURRENT',
                    definitions: [
                        {
                            key: 'biz_date',
                            valueSource: 'CONSTANT',
                            constantValue: '2026-11-14',
                            offsetDays: 0,
                            description: '业务日',
                            sortOrder: 1,
                        },
                    ],
                },
                stages: [
                    {
                        stageId: 'main',
                        parallel: false,
                        nodes: [
                            {
                                taskId: 'online_sql',
                                kind: 'HIVE_SQL',
                                scriptPath: 'scripts/example/online_sql.sql',
                                scriptContent: 'SELECT online_col FROM tbl',
                                dataSourceId: 9,
                                hiveConf: { 'hive.merge.mapfiles': 'true' },
                            },
                        ],
                    },
                ],
                layout: {
                    online_sql: { x: 40, y: 60 },
                },
            },
            files: [],
            nodeMetadata: {},
        });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');
        expect(screen.getByTestId('flow-canvas-node-ids').textContent).toBe('node_1');

        fireEvent.click(screen.getByRole('tab', { name: '线上模式' }));

        await waitFor(() => {
            const canvas = screen.getByTestId('flow-canvas');
            expect(canvas.getAttribute('data-readonly')).toBe('true');
            expect(screen.getByTestId('flow-canvas-node-ids').textContent).toBe('online_sql');
        });
        expect(offlineApi.getOfflineFlowSnapshot).toHaveBeenCalledWith(1, '_flows/example/flow.yaml', rev);
        expect(screen.getByText('线上快照 · 只读')).toBeTruthy();

        // Inspect Schedule read-only dialog
        fireEvent.click(screen.getByRole('button', { name: '调度' }));
        const scheduleDlg = await screen.findByRole('dialog', { name: '调度配置' });
        expect(within(scheduleDlg).getByText('线上只读')).toBeTruthy();
        expect(within(scheduleDlg).getByText(/a1b2c3d/)).toBeTruthy();
        expect(within(scheduleDlg).getByText('已开启')).toBeTruthy();
        expect(within(scheduleDlg).queryByRole('button', { name: '暂存配置' })).toBeNull();
        fireEvent.click(within(scheduleDlg).getAllByRole('button', { name: '关闭' })[0]);
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '调度配置' })).toBeNull());

        // Inspect Dependency read-only dialog
        fireEvent.click(screen.getByRole('button', { name: '依赖' }));
        const depDlg = await screen.findByRole('dialog', { name: '依赖配置' });
        expect(within(depDlg).getByText('线上只读')).toBeTruthy();
        await waitFor(() => expect(within(depDlg).getByText('upstream_online')).toBeTruthy());
        expect(within(depDlg).queryByRole('searchbox')).toBeNull();
        expect(within(depDlg).queryByRole('button', { name: '暂存配置' })).toBeNull();
        fireEvent.click(within(depDlg).getAllByRole('button', { name: '关闭' })[0]);
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '依赖配置' })).toBeNull());

        // Inspect Parameter read-only dialog
        fireEvent.click(screen.getByRole('button', { name: '参数' }));
        const paramDlg = await screen.findByRole('dialog', { name: '任务参数' });
        expect(within(paramDlg).getByText('线上只读')).toBeTruthy();
        expect(within(paramDlg).getByText('线上环境参数')).toBeTruthy();
        expect(within(paramDlg).queryByRole('button', { name: '暂存绑定' })).toBeNull();
        fireEvent.click(within(paramDlg).getAllByRole('button', { name: '关闭' })[0]);
        await waitFor(() => expect(screen.queryByRole('dialog', { name: '任务参数' })).toBeNull());

        // Inspect read-only Node Editor dialog + Hive config drawer
        fireEvent.click(screen.getByRole('button', { name: '打开首个节点' }));
        const nodeDlg = await screen.findByRole('dialog', { name: 'online_sql' });
        expect(within(nodeDlg).getByText('线上只读')).toBeTruthy();
        expect(within(nodeDlg).queryByTestId('sql-format-button')).toBeNull();
        fireEvent.click(within(nodeDlg).getByTestId('hive-conf-drawer-toggle'));
        expect((within(nodeDlg).getByLabelText('参数名 1') as HTMLInputElement).readOnly).toBe(true);
        fireEvent.click(within(nodeDlg).getByRole('button', { name: '关闭' }));
        await waitFor(() => expect(screen.queryByRole('dialog', { name: 'online_sql' })).toBeNull());

        expect(offlineApi.saveOfflineFlowDocument).not.toHaveBeenCalled();

        // Switch back to dev mode and confirm dev document is intact
        fireEvent.click(screen.getByRole('tab', { name: '开发模式' }));
        await waitFor(() => {
            const devCanvas = screen.getByTestId('flow-canvas');
            expect(devCanvas.getAttribute('data-readonly')).toBe('false');
            expect(screen.getByTestId('flow-canvas-node-ids').textContent).toBe('node_1');
        });
    });

    it('shows not-in-revision notice when confirmed snapshot endpoint returns 404', async () => {
        const rev = 'f0e1d2c3b4a5f0e1d2c3b4a5f0e1d2c3b4a5f0e1';
        const offlineApi = await import('../../api/offline');
        const gitSettingsApi = await import('../../api/gitSettings');
        vi.mocked(gitSettingsApi.getGitSyncConfigs).mockResolvedValue({
            configs: [
                {
                    id: 1,
                    groupId: 1,
                    branch: 'main',
                    namespace: 'pg-1',
                    syncFlowId: 'git-sync-main',
                    enabled: true,
                    lastSyncAt: '2026-11-14T10:00:00Z',
                    lastSyncStatus: 'SUCCESS',
                    lastSyncMessage: null,
                    lastDeployedSha: rev,
                    lastDeployedAt: '2026-11-14T10:00:05Z',
                    deploymentEvidence: 'CONFIRMED',
                },
            ],
            availableBranches: ['main'],
            syncCron: '*/5 * * * *',
        });
        vi.mocked(offlineApi.getOfflineFlowSnapshot).mockRejectedValue(
            new AxiosError('Not Found', 'ERR_BAD_REQUEST', undefined, undefined, {
                status: 404,
                statusText: 'Not Found',
                headers: AxiosHeaders.from({}),
                config: { headers: AxiosHeaders.from({}) },
                data: { message: '任务文件不存在' },
            }),
        );

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        fireEvent.click(screen.getByRole('tab', { name: '线上模式' }));

        expect(await screen.findByText('当前任务尚未存在于已确认线上版本')).toBeTruthy();
        expect(screen.getByText('f0e1d2c')).toBeTruthy();
    });

    it('rolls back worktree via confirm dialog, surfaces warnings/nodeIssues, blocks commit until resolved, and supports compare first', async () => {
        const offlineApi = await import('../../api/offline');
        const v1Sha = '1111111111111111111111111111111111111111';
        vi.mocked(offlineApi.getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue({
            ...makeFlowDocument(),
            documentHash: 'saved-hash',
            documentUpdatedAt: 200,
        });
        vi.mocked(offlineApi.getOfflineFlowCommitStatus).mockResolvedValue({
            groupId: 1,
            flowPath: '_flows/example/flow.yaml',
            dirty: true,
        });
        vi.mocked(offlineApi.getOfflineFlowVersions).mockResolvedValue({
            branch: 'main',
            total: 2,
            page: 1,
            size: 50,
            items: [
                {
                    revision: 'WORKTREE',
                    kind: 'DEVELOPMENT',
                    message: null,
                    authorName: null,
                    committedAt: null,
                    dirty: true,
                    publications: [],
                },
                {
                    revision: v1Sha,
                    kind: 'COMMIT',
                    message: '历史提交 v1',
                    authorName: 'alice',
                    committedAt: '2026-11-08T01:00:00Z',
                    dirty: false,
                    publications: [],
                },
            ],
        });

        const rolledBackTransferDoc = {
            ...makeFlowDocumentWithTransferNode(),
            documentHash: 'rollback-hash-v1',
            documentUpdatedAt: 202,
        };
        vi.mocked(offlineApi.rollbackOfflineFlow).mockResolvedValue({
            document: rolledBackTransferDoc,
            warnings: ['传输节点「transfer_orders」引用的数据源已不存在，请重新配置传输节点'],
            nodeIssues: { transfer_orders: '引用的数据源已不存在，请重新配置传输规则' },
        });
        vi.mocked(offlineApi.getOfflineFlowSnapshot).mockImplementation((_g, _p, rev) => Promise.resolve({
            revision: rev,
            document: rev === v1Sha ? rolledBackTransferDoc : makeFlowDocument(),
            files: [],
            nodeMetadata: {},
        }));

        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        // Make a dirty change so dirty warning shows inside rollback confirm dialog
        fireEvent.click(screen.getByRole('button', { name: '模拟画布修改' }));

        // Open version history drawer and click "回滚到此版本"
        fireEvent.click(screen.getByRole('button', { name: '版本' }));
        const rollbackRowBtn = await screen.findByRole('button', { name: '回滚到此版本' });
        fireEvent.click(rollbackRowBtn);

        const confirmDialog = await screen.findByRole('dialog', { name: /确认回滚到版本 1111111/ });
        expect(within(confirmDialog).getByText('当前工作区有未保存或未提交的修改')).toBeTruthy();

        // Verify "先与工作区对比" switches into compare dialog for v1Sha vs WORKTREE
        fireEvent.click(within(confirmDialog).getByRole('button', { name: '先与工作区对比' }));
        await waitFor(() => {
            expect(offlineApi.getOfflineFlowSnapshot).toHaveBeenCalledWith(1, '_flows/example/flow.yaml', v1Sha);
        });
        const compareRollbackBtn = await screen.findByRole('button', { name: '回滚到 1111111' });
        fireEvent.click(compareRollbackBtn);

        const secondConfirm = await screen.findByRole('dialog', { name: /确认回滚到版本 1111111/ });
        fireEvent.click(within(secondConfirm).getByRole('button', { name: '确认回滚' }));

        await waitFor(() => {
            expect(offlineApi.rollbackOfflineFlow).toHaveBeenCalledWith({
                groupId: 1,
                path: '_flows/example/flow.yaml',
                revision: v1Sha,
                documentHash: 'saved-hash',
                documentUpdatedAt: 200,
            });
        });

        await waitFor(() => {
            expect(screen.getByTestId('flow-canvas-node-ids').textContent).toBe('transfer_orders');
            expect(screen.getByTestId('flow-canvas').getAttribute('data-node-issues'))
                .toContain('引用的数据源已不存在');
        });
        expect(feedbackSpy).toHaveBeenCalledWith(expect.objectContaining({
            tone: 'info',
            title: expect.stringContaining('已回滚到版本 1111111'),
        }));

        // Trying to commit while unresolved transfer rollback issue exists blocks commit dialog
        fireEvent.click(screen.getByRole('button', { name: '提交当前任务' }));
        expect(feedbackSpy).toHaveBeenCalledWith(expect.objectContaining({
            tone: 'error',
            title: '请先修复节点数据源配置',
        }));
        expect(screen.queryByRole('dialog', { name: /提交当前任务/ })).toBeNull();
    });

    it('lets developers push only the current flow from toolbar or commit-and-push action', async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write'];
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });
        vi.mocked(offlineApi.getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue({
            ...makeFlowDocument(),
            documentHash: 'saved-hash',
            documentUpdatedAt: 200,
        });
        vi.mocked(offlineApi.getOfflineFlowCommitStatus).mockResolvedValue({
            groupId: 1,
            flowPath: '_flows/example/flow.yaml',
            dirty: false,
            ahead: true,
        });
        vi.mocked(offlineApi.commitOfflineCurrentFlow).mockResolvedValue({ success: true, message: '当前任务 版本提交成功' });
        vi.mocked(offlineApi.pushOfflineCurrentFlow).mockResolvedValue({
            success: true,
            message: '当前任务推送成功',
            remoteUrl: 'https://github.example/team/wb-data-1',
            remoteCreated: false,
            remoteDeleted: false,
        });

        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/dev' });

        renderOfflineWorkbench();
        fireEvent.doubleClick(await screen.findByRole('button', { name: 'Example Flow' }));
        await screen.findByTestId('flow-canvas');

        // On a feature branch, single-flow push calls pushOfflineCurrentFlow without calling repo-wide push
        const flowPushBtn = await screen.findByRole('button', { name: '推送当前任务' });
        await waitFor(() => expect((flowPushBtn as HTMLButtonElement).disabled).toBe(false));

        fireEvent.click(flowPushBtn);
        const pushDialog = await screen.findByRole('dialog', { name: '推送当前任务' });
        fireEvent.click(within(pushDialog).getByRole('button', { name: '确认推送' }));

        await waitFor(() => {
            expect(offlineApi.pushOfflineCurrentFlow).toHaveBeenCalledWith(1, '_flows/example/flow.yaml', expect.objectContaining({ branch: expect.any(String) }));
        });
        expect(offlineApi.pushOfflineRepo).not.toHaveBeenCalled();

        // Developer can also commit and push in one step after modifying the canvas
        fireEvent.click(screen.getByRole('button', { name: '模拟画布修改' }));
        fireEvent.click(screen.getByRole('button', { name: '提交当前任务' }));
        const commitDialog = await screen.findByRole('dialog', { name: '提交改动' });
        fireEvent.change(within(commitDialog).getByPlaceholderText(/简要描述本次修改/), { target: { value: 'one step flow push' } });
        await waitFor(() => {
            expect((within(commitDialog).getByRole('button', { name: '保存、提交并推送' }) as HTMLButtonElement).disabled).toBe(false);
        });
        fireEvent.click(within(commitDialog).getByRole('button', { name: '保存、提交并推送' }));

        await waitFor(() => {
            expect(offlineApi.commitOfflineCurrentFlow).toHaveBeenCalledWith(1, '_flows/example/flow.yaml', 'one step flow push', expect.objectContaining({ includePendingDeletions: false }));
            expect(offlineApi.pushOfflineCurrentFlow).toHaveBeenCalledTimes(2);
        });
    });

    it('loads directories lazily via getOfflineRepoTreeChildren and does not refetch flow owners on save or expand', async () => {
        const offlineApi = await import('../../api/offline');
        authState.currentGroup = { id: 1, name: 'Team' };
        authState.permissions = ['offline.write', 'group.settings'];
        vi.mocked(offlineApi.getOfflineRepoStatus).mockResolvedValue({ ...makeRepoStatus(), branch: 'feature/lazy' });
        vi.mocked(offlineApi.getOfflineFlowOwners).mockResolvedValue([
            { userId: 7, displayName: 'Dev', username: 'dev', status: 'ACTIVE', count: 2 },
        ]);
        vi.mocked(offlineApi.getOfflineRepoTreeChildren)
            .mockResolvedValueOnce({
                groupId: 1,
                rootName: 'Team',
                parentPath: '_flows',
                children: [
                    {
                        id: '_flows/ods',
                        kind: 'DIRECTORY',
                        name: 'ods',
                        path: '_flows/ods',
                        children: [],
                        scheduleState: 'NONE',
                        schedulePeriod: null,
                        dependencyCount: 0,
                        hasChildren: true,
                    },
                    {
                        id: 'flow-1',
                        kind: 'FLOW',
                        name: 'Example Flow',
                        path: '_flows/example/flow.yaml',
                        children: [],
                        scheduleState: 'NONE',
                        schedulePeriod: null,
                        dependencyCount: 0,
                    },
                ],
                childrenByParent: {
                    _flows: [
                        {
                            id: '_flows/ods',
                            kind: 'DIRECTORY',
                            name: 'ods',
                            path: '_flows/ods',
                            children: [],
                            scheduleState: 'NONE',
                            schedulePeriod: null,
                            dependencyCount: 0,
                            hasChildren: true,
                        },
                        {
                            id: 'flow-1',
                            kind: 'FLOW',
                            name: 'Example Flow',
                            path: '_flows/example/flow.yaml',
                            children: [],
                            scheduleState: 'NONE',
                            schedulePeriod: null,
                            dependencyCount: 0,
                        },
                    ],
                },
                recentFlowNodes: [
                    {
                        id: 'flow-1',
                        kind: 'FLOW',
                        name: 'Example Flow',
                        path: '_flows/example/flow.yaml',
                        children: [],
                        scheduleState: 'NONE',
                        schedulePeriod: null,
                        dependencyCount: 0,
                    },
                ],
            })
            .mockResolvedValueOnce({
                groupId: 1,
                rootName: 'Team',
                parentPath: '_flows/ods',
                children: [
                    {
                        id: '_flows/ods/child_task/flow.yaml',
                        kind: 'FLOW',
                        name: 'child_task',
                        path: '_flows/ods/child_task/flow.yaml',
                        children: [],
                        scheduleState: 'NONE',
                        schedulePeriod: null,
                        dependencyCount: 0,
                    },
                ],
                childrenByParent: {
                    '_flows/ods': [
                        {
                            id: '_flows/ods/child_task/flow.yaml',
                            kind: 'FLOW',
                            name: 'child_task',
                            path: '_flows/ods/child_task/flow.yaml',
                            children: [],
                            scheduleState: 'NONE',
                            schedulePeriod: null,
                            dependencyCount: 0,
                        },
                    ],
                },
                recentFlowNodes: [],
            });
        vi.mocked(offlineApi.getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue({
            ...makeFlowDocument(),
            documentHash: 'saved-hash-2',
            documentUpdatedAt: 201,
        });

        try {
            renderOfflineWorkbench();

            const expandBtn = await screen.findByRole('button', { name: '展开 ods' });
            const ownerCallsBeforeExpand = vi.mocked(offlineApi.getOfflineFlowOwners).mock.calls.length;
            fireEvent.click(expandBtn);

            await screen.findByRole('button', { name: 'child_task' });
            expect(offlineApi.getOfflineRepoTreeChildren).toHaveBeenCalledWith(1, {
                parentPath: '_flows/ods',
                includeRecent: false,
            });
            expect(vi.mocked(offlineApi.getOfflineFlowOwners).mock.calls.length).toBe(ownerCallsBeforeExpand);

            fireEvent.doubleClick(screen.getByRole('button', { name: 'Example Flow' }));
            await screen.findByTestId('flow-canvas');
            fireEvent.click(screen.getByRole('button', { name: '模拟画布修改' }));

            await waitFor(() => {
                expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalled();
            }, { timeout: 3000 });
            expect(vi.mocked(offlineApi.getOfflineFlowOwners).mock.calls.length).toBe(ownerCallsBeforeExpand);
        } finally {
            vi.mocked(offlineApi.getOfflineRepoTreeChildren).mockReset();
        }
    });
});
