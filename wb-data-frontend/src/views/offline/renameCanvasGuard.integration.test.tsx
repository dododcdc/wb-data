import { useState, type MutableRefObject, type ReactNode } from 'react';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { FlowParameterBinding, OfflineFlowDependencySettings, OfflineFlowDocument, OfflineRepoTreeNode } from '../../api/offline';
import { getOfflineFlowCommitStatus, getOfflineFlowDocument, moveOfflineFlow, saveOfflineFlowDocument } from '../../api/offline';
import type { FlowDraftSession } from './draft/flowDraftController';
import { useFeedbackStore, useOperationFeedback } from '../../hooks/useOperationFeedback';
import { useOfflineWorkbenchSession } from './useOfflineWorkbenchSession';
import { useOfflineTreeMutations } from './repo/useOfflineTreeMutations';
import { OfflineWorkbenchMainPanel } from './OfflineWorkbenchMainPanel';

vi.mock('../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../api/offline')>('../../api/offline');
    return {
        ...actual,
        getOfflineFlowDocument: vi.fn(),
        saveOfflineFlowDocument: vi.fn(),
        moveOfflineFlow: vi.fn(),
        getOfflineFlowCommitStatus: vi.fn(),
        getOfflineRepoTreeChildren: vi.fn().mockResolvedValue({ childrenByParent: {} }),
        searchOfflineRepoTree: vi.fn().mockResolvedValue({ root: null }),
        getOfflineSchedule: vi.fn().mockResolvedValue(null),
        listOfflineExecutions: vi.fn().mockResolvedValue([]),
    };
});

vi.mock('../../api/environments', () => ({
    listEnvironments: vi.fn().mockResolvedValue([]),
}));

vi.mock('../../components/ui/tooltip', () => ({
    Tooltip: ({ children }: { children: ReactNode }) => <>{children}</>,
    TooltipTrigger: ({ children }: { children: ReactNode }) => <>{children}</>,
    TooltipContent: ({ children }: { children: ReactNode }) => <>{children}</>,
}));

vi.mock('../../components/owner/OwnerCell', () => ({
    OwnerCell: () => null,
}));

vi.mock('./version/OfflineDeploymentBadge', () => ({
    OfflineDeploymentBadge: () => null,
}));

const latestReactFlowProps: { current: Record<string, unknown> } = { current: {} };

vi.mock('@xyflow/react', async () => {
    const React = await vi.importActual<typeof import('react')>('react');
    return {
        ReactFlowProvider: ({ children }: { children: ReactNode }) => <>{children}</>,
        ReactFlow: (props: Record<string, unknown>) => {
            latestReactFlowProps.current = props;
            const nodes = (props.nodes as Array<{ id: string }>) ?? [];
            const onNodeDoubleClick = props.onNodeDoubleClick as ((e: unknown, n: { id: string }) => void) | undefined;
            return (
                <div data-testid="mock-react-flow">
                    {nodes.map((node) => (
                        <div
                            key={node.id}
                            data-testid={`canvas-node-${node.id}`}
                            onDoubleClick={(e) => onNodeDoubleClick?.(e, node)}
                        >
                            {node.id}
                        </div>
                    ))}
                    {props.children as ReactNode}
                </div>
            );
        },
        Background: () => null,
        Controls: ({ children }: { children?: ReactNode }) => <>{children}</>,
        BackgroundVariant: { Dots: 'dots' },
        useNodesState: <T,>(initial: T[]) => {
            const [nodes, setNodes] = React.useState(initial);
            return [nodes, setNodes, vi.fn()] as const;
        },
        useEdgesState: <T,>(initial: T[]) => {
            const [edges, setEdges] = React.useState(initial);
            return [edges, setEdges, vi.fn()] as const;
        },
        addEdge: vi.fn((_, eds) => eds),
        reconnectEdge: vi.fn((_, __, eds) => eds),
        useReactFlow: () => ({
            fitView: vi.fn(),
            screenToFlowPosition: vi.fn(() => ({ x: 0, y: 0 })),
        }),
    };
});

function makeDeferred<T>() {
    const ctor = Promise as unknown as { withResolvers<U>(): { promise: Promise<U>; resolve: (value: U) => void; reject: (reason?: unknown) => void } };
    return ctor.withResolvers<T>();
}

async function flushMicrotasks(times = 12) {
    for (let i = 0; i < times; i++) await Promise.resolve();
}

const A_PATH = '_flows/a/flow.yaml';
const B_PATH = '_flows/b/flow.yaml';

function makeDoc(path: string, sql = 'select 1'): OfflineFlowDocument {
    return {
        groupId: 1,
        path,
        flowId: path.split('/').slice(-2, -1)[0] ?? 'a',
        namespace: 'ns1',
        documentHash: `hash-${path}-${sql}`,
        documentUpdatedAt: 10,
        runtimeTimezone: 'Asia/Shanghai',
        stages: [{
            stageId: 'main',
            parallel: false,
            nodes: [{ taskId: 'sql_1', kind: 'SQL', scriptPath: 'scripts/a/sql_1.sql', scriptContent: sql, dataSourceId: 1, dataSourceType: 'MYSQL' }],
        }],
        edges: [],
        layout: { sql_1: { x: 0, y: 0 } },
    };
}

function makeFlowTreeNode(path: string): OfflineRepoTreeNode {
    return {
        id: path,
        name: path.split('/').slice(-2, -1)[0] || path,
        path,
        kind: 'FLOW',
        children: [],
        scheduleState: 'NONE',
        schedulePeriod: null,
        dependencyCount: 0,
    };
}

interface PanelHarnessApi {
    openFlow: (path: string) => Promise<boolean>;
    getNodeEditorOpen: () => boolean;
    getSession: () => FlowDraftSession | null;
    openRenameDialog: (path: string, newName: string) => void;
    submitRename: () => Promise<void>;
    stageDep: (config: OfflineFlowDependencySettings) => void;
    stageParam: (binding: FlowParameterBinding | null) => void;
    handleEditorDraftChange: (content: string) => void;
    closeEditor: () => void;
    openNodeEditorDirect: (taskId: string) => void;
}

const showSuccessSpy = vi.fn();
const onlineInspectSpy = vi.fn();

function Harness({ apiRef }: { apiRef: MutableRefObject<PanelHarnessApi | null> }) {
    const { showFeedback, showSuccess } = useOperationFeedback();
    const showSuccessWrapped = (title: string, detail?: string) => {
        showSuccessSpy(title, detail);
        showSuccess(title, detail);
    };
    const [depDialogOpen, setDepDialogOpen] = useState(false);
    void depDialogOpen;
    const session = useOfflineWorkbenchSession({
        groupId: 1,
        canWrite: true,
        defaultTimezone: 'Asia/Shanghai',
        showFeedback,
        showSuccess: showSuccessWrapped,
        refreshRepoStatus: vi.fn().mockResolvedValue(undefined),
    });
    const flowEditing = session.flowEditing;
    const treeMutations = useOfflineTreeMutations({
        groupId: 1,
        currentUserId: 16,
        activeFlowPath: flowEditing.activeFlowPath,
        draftSession: flowEditing.draftSession,
        defaultTimezone: 'Asia/Shanghai',
        refreshRepoTree: vi.fn().mockResolvedValue(undefined),
        refreshDirectories: vi.fn().mockResolvedValue(undefined),
        openFlowDocument: flowEditing.openFlowDocument,
        leaveCurrentFlow: flowEditing.leaveCurrentFlow,
        setActiveFlowPath: flowEditing.setActiveFlowPath,
        setDraftSession: flowEditing.setDraftSession,
        showFeedback,
        resolveTreeNode: () => null,
        flushPendingDraftIfDirty: flowEditing.flushPendingDraftIfDirty,
        getDraftRenameSnapshot: flowEditing.getDraftRenameSnapshot,
        setDraftPersistencePaused: flowEditing.setDraftPersistencePaused,
    });

    apiRef.current = {
        openFlow: (path) => flowEditing.openFlowDocument(path),
        getNodeEditorOpen: () => flowEditing.nodeEditorOpen,
        getSession: () => flowEditing.draftSession,
        openRenameDialog: (path, newName) => {
            treeMutations.openRenameFlowDialogFromContext(makeFlowTreeNode(path));
            treeMutations.setRenameFlowName(newName);
        },
        submitRename: () => treeMutations.handleRenameFlow(),
        stageDep: (config) => session.stageDependencyConfig(config),
        stageParam: (binding) => session.stageParameterBinding(binding),
        handleEditorDraftChange: (content) => session.handleNodeEditorDraftChange(content),
        closeEditor: () => flowEditing.setNodeEditorOpen(false),
        openNodeEditorDirect: (taskId) => flowEditing.openNodeEditor(taskId),
    };

    return (
        <OfflineWorkbenchMainPanel
            activeFlowPath={flowEditing.activeFlowPath}
            groupId={1}
            branch="feature/test"
            canvasMode="dev"
            onlineStatus="ready"
            onlineDocument={makeDoc('_flows/online_view/flow.yaml', 'select online')}
            flowDocument={flowEditing.flowDocument}
            canWrite={true}
            canvasReadOnly={treeMutations.renameFlowInProgress}
            canConfigureParameters={true}
            timezone="Asia/Shanghai"
            nodeCount={1}
            selectedTaskIds={flowEditing.selectedTaskIds}
            activeNodeId={flowEditing.activeNodeId}
            nodeIssues={{}}
            nodeStatuses={{}}
            dirty={flowEditing.isDirty}
            commitDirty={false}
            committing={false}
            staleDraft={false}
            draftSaveState={flowEditing.draftSaveState}
            draftSavedAt={null}
            draftSaveError={null}
            onSelectAllNodes={session.selectAllNodes}
            onOpenFlowCommitDialog={() => {}}
            onOpenScheduleDialog={() => {}}
            onOpenDependencyDialog={() => setDepDialogOpen(true)}
            onOpenParameterDialog={() => {}}
            onExecute={() => {}}
            onOpenExecutionDialog={() => {}}
            onOpenVersions={() => {}}
            onDiscardStaleDraft={flowEditing.discardStaleDraft}
            onRestoreStaleDraft={flowEditing.restoreStaleDraft}
            onNodesChange={flowEditing.updateCanvasNodes}
            onEdgesChange={flowEditing.updateCanvasEdges}
            onNodeLayoutCommit={flowEditing.commitCanvasLayout}
            onSelectNode={flowEditing.setSelectedNodeId}
            onToggleTaskSelection={session.toggleTaskSelection}
            onReplaceTaskSelection={session.replaceTaskSelection}
            onDoubleClickNode={flowEditing.openNodeEditor}
            onAddNode={flowEditing.addNode}
            onRenameNode={flowEditing.renameNode}
            onOpenOnlineNodeEditor={onlineInspectSpy}
        />
    );
}

beforeEach(() => {
    vi.clearAllMocks();
    onlineInspectSpy.mockReset();
    showSuccessSpy.mockReset();
    for (const key of Object.keys(localStorage)) {
        if (key.startsWith('wb-data:offline-recovery:') || key.startsWith('wb-data:offline-branch:')) {
            localStorage.removeItem(key);
        }
    }
    useFeedbackStore.getState().dismiss();
    vi.mocked(getOfflineFlowCommitStatus).mockResolvedValue({ groupId: 1, flowPath: '', dirty: false, ahead: false } as never);
    vi.mocked(moveOfflineFlow).mockResolvedValue(undefined as never);
    vi.mocked(getOfflineFlowDocument).mockImplementation(async (_g, path) => makeDoc(path));
    vi.mocked(saveOfflineFlowDocument).mockImplementation(async (request) => makeDoc(request.path));
});

afterEach(() => {
    cleanup();
});

const depConfigStaged: OfflineFlowDependencySettings = { dependencies: [{ groupId: 2, flowId: 'upstream_flow' }], failurePolicy: 'CONTINUE', crossGroupDependency: 'ALLOW' };

describe('P0① 改名等待新路径期间开发态画布编辑/暂存源头守卫（工作台层真实接线）', () => {
    it('move 完成、GET B 挂起期间：双击开发态节点/结构回调/依赖与参数及编辑器草稿暂存均不生效；接管后恢复可用', async () => {
        const getBDeferred = makeDeferred<OfflineFlowDocument>();
        vi.mocked(getOfflineFlowDocument).mockImplementation(async (_g, path) => {
            if (path === B_PATH) return getBDeferred.promise;
            return makeDoc(path);
        });

        const apiRef: MutableRefObject<PanelHarnessApi | null> = { current: null };
        render(<Harness apiRef={apiRef} />);
        await act(async () => {
            await apiRef.current!.openFlow(A_PATH);
        });
        expect(screen.getByTestId('canvas-node-sql_1')).toBeTruthy();

        act(() => {
            apiRef.current!.openRenameDialog(A_PATH, 'b');
        });
        await act(async () => { await flushMicrotasks(2); });
        let renamePromise!: Promise<void>;
        act(() => {
            renamePromise = apiRef.current!.submitRename();
        });
        await act(async () => {
            await flushMicrotasks(20);
        });
        expect(vi.mocked(moveOfflineFlow)).toHaveBeenCalledTimes(1);
        expect(vi.mocked(getOfflineFlowDocument)).toHaveBeenCalledWith(1, B_PATH, { branch: 'main' });
        expect(apiRef.current!.getNodeEditorOpen()).toBe(false);

        // 1. DOM 双击开发态节点与直接调用 ReactFlow onNodeDoubleClick 都打不开可写编辑器
        fireEvent.doubleClick(screen.getByTestId('canvas-node-sql_1'));
        const rfOnNodeDoubleClick = latestReactFlowProps.current.onNodeDoubleClick;
        act(() => {
            if (typeof rfOnNodeDoubleClick === 'function') rfOnNodeDoubleClick({}, { id: 'sql_1' });
            apiRef.current!.openNodeEditorDirect('sql_1');
        });
        expect(apiRef.current!.getNodeEditorOpen()).toBe(false);
        expect(latestReactFlowProps.current.onConnect).toBeUndefined();
        expect(latestReactFlowProps.current.nodesConnectable).toBe(false);

        // 2. 依赖暂存 / 参数暂存 / 编辑器草稿暂存 handler 直接调用也不生效（防绕过 props）
        const beforeDraft = apiRef.current!.getSession();
        const beforeDep = JSON.stringify(beforeDraft?.workingDraft.dependencyConfig);
        const beforeScript = beforeDraft?.workingDraft.stages[0]?.nodes[0]?.scriptContent;
        act(() => {
            apiRef.current!.stageDep(depConfigStaged);
            apiRef.current!.stageParam(null);
            apiRef.current!.handleEditorDraftChange('select hacked');
        });
        const afterDraft = apiRef.current!.getSession();
        expect(JSON.stringify(afterDraft?.workingDraft.dependencyConfig)).toBe(beforeDep);
        expect(afterDraft?.workingDraft.stages[0]?.nodes[0]?.scriptContent).toBe(beforeScript);
        expect(showSuccessSpy).not.toHaveBeenCalledWith('依赖配置已暂存', expect.anything());

        // 放行 GET B 完成改名接管
        await act(async () => {
            getBDeferred.resolve(makeDoc(B_PATH, 'select 1'));
            await renamePromise;
            await flushMicrotasks(20);
        });
        expect(apiRef.current!.getSession()?.path).toBe(B_PATH);

        // 3. 接管后开发态双击与暂存恢复正常
        fireEvent.doubleClick(screen.getByTestId('canvas-node-sql_1'));
        expect(apiRef.current!.getNodeEditorOpen()).toBe(true);
        act(() => {
            apiRef.current!.handleEditorDraftChange('select after rename');
            apiRef.current!.closeEditor();
        });
        expect(apiRef.current!.getSession()?.workingDraft.stages[0]?.nodes[0]?.scriptContent).toBe('select after rename');
        act(() => {
            apiRef.current!.stageDep(depConfigStaged);
        });
        expect(apiRef.current!.getSession()?.workingDraft.dependencyConfig?.dependencies).toEqual(depConfigStaged.dependencies);
        expect(showSuccessSpy).toHaveBeenCalledWith('依赖配置已暂存', expect.anything());
    });

    it('线上 onlineMode 只读快照双击查看回调不受开发态改名暂停/readOnly 影响', () => {
        render(
            <OfflineWorkbenchMainPanel
                activeFlowPath="_flows/online_view/flow.yaml"
                groupId={1}
                branch="main"
                canvasMode="online"
                onlineStatus="ready"
                onlineDocument={makeDoc('_flows/online_view/flow.yaml', 'select online')}
                flowDocument={makeDoc('_flows/online_view/flow.yaml', 'select online')}
                canWrite={true}
                canvasReadOnly={true}
                canConfigureParameters={false}
                nodeCount={1}
                selectedTaskIds={[]}
                activeNodeId={null}
                nodeIssues={{}}
                nodeStatuses={{}}
                dirty={false}
                commitDirty={false}
                committing={false}
                staleDraft={false}
                draftSaveState="idle"
                draftSavedAt={null}
                draftSaveError={null}
                onSelectAllNodes={() => {}}
                onOpenFlowCommitDialog={() => {}}
                onOpenScheduleDialog={() => {}}
                onOpenDependencyDialog={() => {}}
                onOpenParameterDialog={() => {}}
                onExecute={() => {}}
                onOpenExecutionDialog={() => {}}
                onOpenVersions={() => {}}
                onDiscardStaleDraft={() => {}}
                onRestoreStaleDraft={() => {}}
                onNodesChange={() => {}}
                onEdgesChange={() => {}}
                onNodeLayoutCommit={() => {}}
                onSelectNode={() => {}}
                onToggleTaskSelection={() => {}}
                onReplaceTaskSelection={() => {}}
                onDoubleClickNode={() => {}}
                onAddNode={() => {}}
                onRenameNode={() => {}}
                onOpenOnlineNodeEditor={onlineInspectSpy}
            />,
        );
        fireEvent.doubleClick(screen.getByTestId('canvas-node-sql_1'));
        expect(onlineInspectSpy).toHaveBeenCalledWith('sql_1');
    });
});
