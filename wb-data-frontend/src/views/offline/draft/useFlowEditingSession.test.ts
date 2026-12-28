import { act, renderHook, waitFor } from '@testing-library/react';
import { AxiosError, type InternalAxiosRequestConfig } from 'axios';
import type { Node } from '@xyflow/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import type { OfflineFlowDocument } from '../../../api/offline';
import {
    commitOfflineCurrentFlow,
    getOfflineFlowCommitStatus,
    getOfflineFlowDocument,
    saveOfflineFlowDocument,
} from '../../../api/offline';
import {
    readRecoverySnapshot,
    removeRecoverySnapshot,
    writeRecoverySnapshot,
    type RecoverySnapshot,
} from './recoverySnapshotStore';
import { useFlowEditingSession } from './useFlowEditingSession';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        commitOfflineCurrentFlow: vi.fn(),
        getOfflineFlowCommitStatus: vi.fn(),
        getOfflineFlowDocument: vi.fn(),
        saveOfflineFlowDocument: vi.fn(),
    };
});

vi.mock('./recoverySnapshotStore', () => ({
    readRecoverySnapshot: vi.fn(),
    writeRecoverySnapshot: vi.fn(),
    removeRecoverySnapshot: vi.fn(),
}));

function makeFlowDocument(overrides?: Partial<OfflineFlowDocument>): OfflineFlowDocument {
    return {
        groupId: 1,
        path: '_flows/jack/demo/flow.yaml',
        flowId: 'demo',
        namespace: 'jack.demo',
        documentHash: 'server-hash',
        documentUpdatedAt: 10,
        runtimeTimezone: 'Asia/Shanghai',
        stages: [
            {
                stageId: 'main',
                parallel: false,
                nodes: [
                    {
                        taskId: 'shell_node_1',
                        kind: 'SHELL',
                        scriptPath: 'scripts/jack/demo/shell_node_1.sh',
                        scriptContent: 'server content',
                    },
                ],
            },
        ],
        edges: [],
        layout: {
            shell_node_1: { x: 0, y: 0 },
        },
        ...overrides,
    };
}

function makeSnapshot(document: OfflineFlowDocument): RecoverySnapshot {
    return {
        document,
        baseDocumentHash: 'server-hash',
        baseDocumentUpdatedAt: 10,
        selectedNodeId: 'shell_node_1',
        selectedTaskIds: ['shell_node_1'],
        updatedAt: 100,
    };
}

function renderSessionHook(options?: {
    loadScheduleSnapshot?: () => Promise<void>;
    showFeedback?: ReturnType<typeof vi.fn>;
    refreshRepoStatus?: ReturnType<typeof vi.fn>;
    resetExecutionAndSchedule?: ReturnType<typeof vi.fn>;
}) {
    const loadScheduleSnapshot = options?.loadScheduleSnapshot ?? vi.fn().mockResolvedValue(undefined);
    const showFeedback = options?.showFeedback ?? vi.fn();
    const refreshRepoStatus = options?.refreshRepoStatus ?? vi.fn().mockResolvedValue(undefined);
    return renderHook(() => useFlowEditingSession({
        groupId: 1,
        loadScheduleSnapshot,
        showFeedback,
        refreshRepoStatus,
        resetExecutionAndSchedule: options?.resetExecutionAndSchedule,
    }));
}

describe('useFlowEditingSession', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        vi.mocked(getOfflineFlowDocument).mockImplementation(async (_, path) => makeFlowDocument({ path }));
        vi.mocked(readRecoverySnapshot).mockReturnValue(null);
        vi.mocked(getOfflineFlowCommitStatus).mockResolvedValue({
            groupId: 1,
            flowPath: '_flows/jack/demo/flow.yaml',
            dirty: false,
        });
    });

    it('saves by flushing a pending node editor draft and preserving schedule in the payload', async () => {
        const serverDocument = makeFlowDocument({
            schedule: {
                cron: '0 2 * * *',
                timezone: 'Asia/Shanghai',
                enabled: true,
                period: 'DAILY',
            },
        });
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(serverDocument);
        vi.mocked(saveOfflineFlowDocument).mockResolvedValue({
            ...serverDocument,
            documentHash: 'saved-hash',
            documentUpdatedAt: 20,
            stages: [
                {
                    stageId: 'main',
                    parallel: false,
                    nodes: [
                        {
                            taskId: 'shell_node_1',
                            kind: 'SHELL',
                            scriptPath: 'scripts/jack/demo/shell_node_1.sh',
                            scriptContent: 'edited content',
                        },
                    ],
                },
            ],
        });
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        act(() => {
            result.current.openNodeEditor('shell_node_1');
            result.current.updateNodeEditorContent('edited content');
        });

        let saved = false;
        await act(async () => {
            saved = await result.current.flushDraftNow();
        });

        expect(saved).toBe(true);
        expect(saveOfflineFlowDocument).toHaveBeenCalledWith(expect.objectContaining({
            groupId: 1,
            path: '_flows/jack/demo/flow.yaml',
            documentHash: 'server-hash',
            documentUpdatedAt: 10,
            schedule: {
                cron: '0 2 * * *',
                timezone: 'Asia/Shanghai',
                enabled: true,
                period: 'DAILY',
            },
            stages: [
                expect.objectContaining({
                    nodes: [
                        expect.objectContaining({
                            taskId: 'shell_node_1',
                            scriptContent: 'edited content',
                        }),
                    ],
                }),
            ],
        }), { branch: 'main' });
    });

    it('stores conflict state when save returns 409 and overwrites from the latest server document', async () => {
        const serverDocument = makeFlowDocument();
        const latestDocument = makeFlowDocument({
            documentHash: 'latest-hash',
            documentUpdatedAt: 30,
        });
        const savedDocument = makeFlowDocument({
            documentHash: 'overwrite-hash',
            documentUpdatedAt: 40,
            stages: [
                {
                    stageId: 'main',
                    parallel: false,
                    nodes: [
                        {
                            taskId: 'shell_node_1',
                            kind: 'SHELL',
                            scriptPath: 'scripts/jack/demo/shell_node_1.sh',
                            scriptContent: 'edited content',
                        },
                    ],
                },
            ],
        });
        vi.mocked(getOfflineFlowDocument)
            .mockResolvedValueOnce(serverDocument)
            .mockResolvedValueOnce(latestDocument);
        vi.mocked(saveOfflineFlowDocument)
            .mockRejectedValueOnce(new AxiosError('conflict', undefined, undefined, undefined, {
                data: {},
                status: 409,
                statusText: 'Conflict',
                headers: {},
                config: { headers: {} } as InternalAxiosRequestConfig,
            }))
            .mockResolvedValueOnce(savedDocument);
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        act(() => {
            result.current.openNodeEditor('shell_node_1');
            result.current.updateNodeEditorContent('edited content');
        });

        await act(async () => {
            await result.current.flushDraftNow();
        });

        expect(result.current.saveConflictState).toEqual(expect.objectContaining({
            path: '_flows/jack/demo/flow.yaml',
        }));

        await act(async () => {
            await result.current.overwriteSaveConflict();
        });

        expect(saveOfflineFlowDocument).toHaveBeenLastCalledWith(expect.objectContaining({
            documentHash: 'latest-hash',
            documentUpdatedAt: 30,
            stages: [
                expect.objectContaining({
                    nodes: [
                        expect.objectContaining({
                            taskId: 'shell_node_1',
                            scriptContent: 'edited content',
                        }),
                    ],
                }),
            ],
        }), { branch: 'main' });
        expect(result.current.saveConflictState).toBeNull();
    });

    it('commits current Flow and saves first when dirty', async () => {
        const serverDocument = makeFlowDocument();
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(serverDocument);
        vi.mocked(saveOfflineFlowDocument).mockResolvedValue({
            ...serverDocument,
            documentHash: 'saved-hash',
            documentUpdatedAt: 20,
            stages: [
                {
                    stageId: 'main',
                    parallel: false,
                    nodes: [
                        {
                            taskId: 'shell_node_1',
                            kind: 'SHELL',
                            scriptPath: 'scripts/jack/demo/shell_node_1.sh',
                            scriptContent: 'edited content',
                        },
                    ],
                },
            ],
        });
        vi.mocked(commitOfflineCurrentFlow).mockResolvedValue({ success: true, message: 'committed' });
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        act(() => {
            result.current.openNodeEditor('shell_node_1');
            result.current.updateNodeEditorContent('edited content');
        });

        let committed = false;
        await act(async () => {
            committed = await result.current.commitCurrentFlow('save then commit', 'save-and-commit');
        });

        expect(committed).toBe(true);
        expect(vi.mocked(saveOfflineFlowDocument).mock.invocationCallOrder[0])
            .toBeLessThan(vi.mocked(commitOfflineCurrentFlow).mock.invocationCallOrder[0]);
        expect(commitOfflineCurrentFlow).toHaveBeenCalledWith(1, '_flows/jack/demo/flow.yaml', 'save then commit', { branch: 'main' });
    });

    it('passes includePendingDeletions and supports inline feedback callbacks in commitCurrentFlow', async () => {
        vi.mocked(commitOfflineCurrentFlow).mockResolvedValueOnce({
            success: true,
            message: 'committed',
            pendingDeletions: ['_flows/old/flow.yaml'],
        });
        const showFeedback = vi.fn();
        const { result } = renderSessionHook({ showFeedback });

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        const onSuccessResult = vi.fn();
        const onError = vi.fn();
        let committed = false;
        await act(async () => {
            committed = await result.current.commitCurrentFlow('commit with deletions', 'saved-only', {
                includePendingDeletions: false,
                suppressFeedback: true,
                onSuccessResult,
                onError,
            });
        });

        expect(committed).toBe(true);
        expect(commitOfflineCurrentFlow).toHaveBeenCalledWith(
            1,
            '_flows/jack/demo/flow.yaml',
            'commit with deletions',
            { includePendingDeletions: false, branch: 'main' },
        );
        expect(onSuccessResult).toHaveBeenCalledWith(expect.objectContaining({
            pendingDeletions: ['_flows/old/flow.yaml'],
        }));
        expect(onError).not.toHaveBeenCalled();
        expect(showFeedback).not.toHaveBeenCalledWith(expect.objectContaining({ tone: 'success' }));

        vi.mocked(commitOfflineCurrentFlow).mockRejectedValueOnce(new Error('远端拒绝提交'));
        await act(async () => {
            committed = await result.current.commitCurrentFlow('fail commit', 'saved-only', {
                includePendingDeletions: true,
                suppressFeedback: true,
                onError,
            });
        });
        expect(committed).toBe(false);
        expect(onError).toHaveBeenCalledWith(expect.objectContaining({ message: '远端拒绝提交' }));
        expect(showFeedback).not.toHaveBeenCalledWith(expect.objectContaining({ tone: 'error' }));
    });

    it('keeps last trusted flowAhead/flowCommitDirty when commit status GET fails', async () => {
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        vi.mocked(getOfflineFlowCommitStatus).mockResolvedValue({
            groupId: 1,
            flowPath: '_flows/jack/demo/flow.yaml',
            dirty: true,
            ahead: true,
        });
        const { result } = renderSessionHook();
        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });
        await waitFor(() => expect(result.current.flowAhead).toBe(true));
        expect(result.current.flowCommitDirty).toBe(true);

        vi.mocked(getOfflineFlowCommitStatus).mockRejectedValueOnce(new Error('临时网络失败'));
        await act(async () => {
            await result.current.refreshFlowCommitStatus();
        });

        expect(result.current.flowAhead).toBe(true);
        expect(result.current.flowCommitDirty).toBe(true);
    });

    it('ignores out-of-order commit status responses by monotonic request epoch', async () => {
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        vi.mocked(getOfflineFlowCommitStatus).mockResolvedValueOnce({
            groupId: 1,
            flowPath: '_flows/jack/demo/flow.yaml',
            dirty: true,
            ahead: true,
        });

        let resolveOld!: (value: { groupId: number; flowPath: string; dirty: boolean; ahead: boolean }) => void;
        let resolveNew!: (value: { groupId: number; flowPath: string; dirty: boolean; ahead: boolean }) => void;
        const oldPromise = new Promise<{ groupId: number; flowPath: string; dirty: boolean; ahead: boolean }>((res) => { resolveOld = res; });
        const newPromise = new Promise<{ groupId: number; flowPath: string; dirty: boolean; ahead: boolean }>((res) => { resolveNew = res; });
        vi.mocked(getOfflineFlowCommitStatus)
            .mockImplementationOnce(() => oldPromise)
            .mockImplementationOnce(() => newPromise);

        const { result } = renderSessionHook();
        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });
        await waitFor(() => expect(result.current.flowAhead).toBe(true));

        let pOld!: Promise<void>;
        let pNew!: Promise<void>;
        act(() => {
            pOld = result.current.refreshFlowCommitStatus();
            pNew = result.current.refreshFlowCommitStatus();
        });

        await act(async () => {
            resolveNew({ groupId: 1, flowPath: '_flows/jack/demo/flow.yaml', dirty: false, ahead: false });
            await pNew;
        });
        expect(result.current.flowAhead).toBe(false);
        expect(result.current.flowCommitDirty).toBe(false);

        await act(async () => {
            resolveOld({ groupId: 1, flowPath: '_flows/jack/demo/flow.yaml', dirty: true, ahead: true });
            await pOld;
        });
        expect(result.current.flowAhead).toBe(false);
        expect(result.current.flowCommitDirty).toBe(false);
    });

    it('passes frozen branch through commitCurrentFlow to commitOfflineCurrentFlow', async () => {
        vi.mocked(commitOfflineCurrentFlow).mockResolvedValueOnce({ success: true, message: 'ok' });
        const { result } = renderSessionHook();
        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        await act(async () => {
            await result.current.commitCurrentFlow('frozen branch commit', 'saved-only', {
                includePendingDeletions: false,
                branch: 'feature/frozen-a',
                suppressFeedback: true,
            });
        });

        expect(commitOfflineCurrentFlow).toHaveBeenCalledWith(
            1,
            '_flows/jack/demo/flow.yaml',
            'frozen branch commit',
            { includePendingDeletions: false, branch: 'feature/frozen-a' },
        );
    });

    it('persists drafts without datasource as valid intermediate state and keeps the pending draft in the recovery snapshot when leaving', async () => {
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument({
            stages: [
                {
                    stageId: 'main',
                    parallel: false,
                    nodes: [
                        {
                            taskId: 'sql_node_1',
                            kind: 'SQL',
                            scriptPath: 'scripts/jack/demo/sql_node_1.sql',
                            scriptContent: 'select 1',
                        },
                    ],
                },
            ],
            layout: {
                sql_node_1: { x: 0, y: 0 },
            },
        }));
        vi.mocked(saveOfflineFlowDocument).mockImplementation(async (request) => makeFlowDocument({
            documentHash: 'saved-hash',
            documentUpdatedAt: 20,
            stages: request.stages.map((stage) => ({ parallel: false, ...stage })),
            edges: request.edges,
            layout: request.layout,
        }));
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        act(() => {
            result.current.openNodeEditor('sql_node_1');
            result.current.updateNodeEditorContent('select 2');
        });

        // 草稿允许中间态（SQL 节点未选数据源也可持久化），校验只在提交/执行前发生
        let saved = false;
        await act(async () => {
            saved = await result.current.flushDraftNow();
            result.current.leaveCurrentFlow();
        });

        expect(saved).toBe(true);
        expect(saveOfflineFlowDocument).toHaveBeenCalled();
    });

    it('ignores a commit status response after the group changes while the request is in flight', async () => {
        let resolveCommitStatus: (value: {
            groupId: number;
            flowPath: string;
            dirty: boolean;
        }) => void = () => undefined;
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        vi.mocked(getOfflineFlowCommitStatus).mockImplementation(() => new Promise((resolve) => {
            resolveCommitStatus = resolve;
        }));
        const { result, rerender } = renderHook(
            ({ groupId }: { groupId: number }) => useFlowEditingSession({
                groupId,
                loadScheduleSnapshot: vi.fn().mockResolvedValue(undefined),
                showFeedback: vi.fn(),
                refreshRepoStatus: vi.fn().mockResolvedValue(undefined),
            }),
            { initialProps: { groupId: 1 } },
        );

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        act(() => {
            rerender({ groupId: 2 });
        });

        await act(async () => {
            resolveCommitStatus({
                groupId: 1,
                flowPath: '_flows/jack/demo/flow.yaml',
                dirty: true,
            });
        });

        expect(result.current.flowCommitDirty).toBe(false);
    });

    it('opens a Flow using a matching recovery snapshot before the server draft', async () => {
        const serverDocument = makeFlowDocument();
        const recoveredDocument = makeFlowDocument({
            stages: [
                {
                    stageId: 'main',
                    parallel: false,
                    nodes: [
                        {
                            taskId: 'shell_node_1',
                            kind: 'SHELL',
                            scriptPath: 'scripts/jack/demo/shell_node_1.sh',
                            scriptContent: 'recovered content',
                        },
                    ],
                },
            ],
        });
        const loadScheduleSnapshot = vi.fn().mockResolvedValue(undefined);
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(serverDocument);
        vi.mocked(readRecoverySnapshot).mockReturnValue(makeSnapshot(recoveredDocument));

        const { result } = renderHook(() => useFlowEditingSession({
            groupId: 1,
            loadScheduleSnapshot,
            showFeedback: vi.fn(),
            refreshRepoStatus: vi.fn().mockResolvedValue(undefined),
        }));

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        expect(result.current.flowDocument?.stages[0].nodes[0].scriptContent).toBe('recovered content');
        expect(loadScheduleSnapshot).toHaveBeenCalledWith('_flows/jack/demo/flow.yaml');
    });

    it('leaves a dirty Flow by flushing the pending node editor draft into a recovery snapshot', async () => {
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        act(() => {
            result.current.openNodeEditor('shell_node_1');
            result.current.updateNodeEditorContent('edited content');
        });

        act(() => {
            result.current.leaveCurrentFlow();
        });

        expect(writeRecoverySnapshot).toHaveBeenCalledWith(
            1,
            '_flows/jack/demo/flow.yaml',
            expect.objectContaining({
                document: expect.objectContaining({
                    stages: [
                        expect.objectContaining({
                            nodes: [
                                expect.objectContaining({
                                    taskId: 'shell_node_1',
                                    scriptContent: 'edited content',
                                }),
                            ],
                        }),
                    ],
                }),
            }),
            'main',
        );
    });

    it('discards the current dirty Flow by clearing recovery without writing a snapshot', async () => {
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        act(() => {
            result.current.openNodeEditor('shell_node_1');
            result.current.updateNodeEditorContent('discarded content');
            result.current.discardCurrentFlowDraft();
        });

        expect(writeRecoverySnapshot).not.toHaveBeenCalled();
        expect(removeRecoverySnapshot).toHaveBeenCalledWith(1, '_flows/jack/demo/flow.yaml', 'main');
    });

    it('resets execution and schedule state when opening a different Flow', async () => {
        const resetExecutionAndSchedule = vi.fn();
        vi.mocked(getOfflineFlowDocument)
            .mockResolvedValueOnce(makeFlowDocument())
            .mockResolvedValueOnce(makeFlowDocument({
                path: '_flows/jack/next/flow.yaml',
                flowId: 'next',
            }));
        const { result } = renderSessionHook({ resetExecutionAndSchedule });

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });
        expect(resetExecutionAndSchedule).not.toHaveBeenCalled();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/next/flow.yaml');
        });
        expect(resetExecutionAndSchedule).toHaveBeenCalledTimes(1);
        expect(result.current.activeFlowPath).toBe('_flows/jack/next/flow.yaml');
    });

    it('does not reset execution state when reopening the current Flow', async () => {
        const resetExecutionAndSchedule = vi.fn();
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        const { result } = renderSessionHook({ resetExecutionAndSchedule });

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });
        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        expect(resetExecutionAndSchedule).not.toHaveBeenCalled();
    });

    it('resetAfterBranchSwitch clears active path, draft session, loading, node editor state, and pending draft', async () => {
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        act(() => {
            result.current.openNodeEditor('shell_node_1');
            result.current.updateNodeEditorContent('edited content');
            result.current.resetAfterBranchSwitch();
        });

        expect(result.current.activeFlowPath).toBeNull();
        expect(result.current.flowDocument).toBeNull();
        expect(result.current.draftSession).toBeNull();
        expect(result.current.flowLoading).toBe(false);
        expect(result.current.nodeEditorOpen).toBe(false);
        expect(result.current.nodeEditorContent).toBe('');
        expect(removeRecoverySnapshot).not.toHaveBeenCalled();
    });

    it('blocks opening a different dirty current Flow when not forced or allowed and does not fetch the next document', async () => {
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        act(() => {
            result.current.openNodeEditor('shell_node_1');
            result.current.stageNodeEditorDraft('dirty content');
        });

        let opened = true;
        await act(async () => {
            opened = await result.current.openFlowDocument('_flows/jack/next/flow.yaml');
        });

        expect(opened).toBe(false);
        expect(result.current.activeFlowPath).toBe('_flows/jack/demo/flow.yaml');
        expect(getOfflineFlowDocument).toHaveBeenCalledTimes(1);
    });

    it('opens the server draft when preferRecoverySnapshot is false even if a matching recovery snapshot exists', async () => {
        const serverDocument = makeFlowDocument();
        const recoveredDocument = makeFlowDocument({
            stages: [
                {
                    stageId: 'main',
                    parallel: false,
                    nodes: [
                        {
                            taskId: 'shell_node_1',
                            kind: 'SHELL',
                            scriptPath: 'scripts/jack/demo/shell_node_1.sh',
                            scriptContent: 'recovered content',
                        },
                    ],
                },
            ],
        });
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(serverDocument);
        vi.mocked(readRecoverySnapshot).mockReturnValue(makeSnapshot(recoveredDocument));
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml', { preferRecoverySnapshot: false });
        });

        expect(result.current.flowDocument?.stages[0].nodes[0].scriptContent).toBe('server content');
    });

    it('creates a conflict for a stale recovery snapshot instead of applying it as the working draft', async () => {
        const serverDocument = makeFlowDocument();
        const staleDocument = makeFlowDocument({
            stages: [
                {
                    stageId: 'main',
                    parallel: false,
                    nodes: [
                        {
                            taskId: 'shell_node_1',
                            kind: 'SHELL',
                            scriptPath: 'scripts/jack/demo/shell_node_1.sh',
                            scriptContent: 'stale local content',
                        },
                    ],
                },
            ],
        });
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(serverDocument);
        vi.mocked(readRecoverySnapshot).mockReturnValue({
            ...makeSnapshot(staleDocument),
            baseDocumentHash: 'older-hash',
            baseDocumentUpdatedAt: 1,
        });
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        expect(result.current.flowDocument?.stages[0].nodes[0].scriptContent).toBe('server content');
        expect(result.current.draftSession?.conflict).toEqual(expect.objectContaining({
            kind: 'stale-recovery',
        }));
    });

    it('preserves datasource fields from staged node editor draft in a recovery snapshot when leaving', async () => {
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        act(() => {
            result.current.openNodeEditor('shell_node_1');
            result.current.stageNodeEditorDraft('select * from demo', 42, 'MYSQL');
            result.current.leaveCurrentFlow();
        });

        expect(writeRecoverySnapshot).toHaveBeenCalledWith(
            1,
            '_flows/jack/demo/flow.yaml',
            expect.objectContaining({
                document: expect.objectContaining({
                    stages: [
                        expect.objectContaining({
                            nodes: [
                                expect.objectContaining({
                                    taskId: 'shell_node_1',
                                    scriptContent: 'select * from demo',
                                    dataSourceId: 42,
                                    dataSourceType: 'MYSQL',
                                }),
                            ],
                        }),
                    ],
                }),
            }),
            'main',
        );
    });

    it('renames a node through the editing session and preserves selection', async () => {
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument({
            stages: [
                {
                    stageId: 'main',
                    parallel: false,
                    nodes: [
                        {
                            taskId: 'shell_node_1',
                            kind: 'SHELL',
                            scriptPath: 'scripts/jack/demo/shell_node_1.sh',
                            scriptContent: 'server content',
                        },
                        {
                            taskId: 'shell_node_2',
                            kind: 'SHELL',
                            scriptPath: 'scripts/jack/demo/shell_node_2.sh',
                            scriptContent: 'second content',
                        },
                    ],
                },
            ],
            edges: [{ source: 'shell_node_1', target: 'shell_node_2' }],
            layout: {
                shell_node_1: { x: 10, y: 20 },
                shell_node_2: { x: 30, y: 40 },
            },
        }));
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });
        act(() => {
            result.current.setSelectedNodeId('shell_node_1');
            result.current.setSelectedTaskIds(['shell_node_1']);
        });

        act(() => {
            result.current.renameNode('shell_node_1', 'renamed_node');
        });

        expect(result.current.flowDocument?.stages[0].nodes.map((node) => node.taskId)).toEqual([
            'renamed_node',
            'shell_node_2',
        ]);
        expect(result.current.flowDocument?.stages[0].nodes[0].scriptPath).toBe('scripts/jack/demo/renamed_node.sh');
        expect(result.current.flowDocument?.edges).toEqual([{ source: 'renamed_node', target: 'shell_node_2' }]);
        expect(result.current.flowDocument?.layout).toEqual({
            renamed_node: { x: 10, y: 20 },
            shell_node_2: { x: 30, y: 40 },
        });
        expect(result.current.activeNodeId).toBe('renamed_node');
        expect(result.current.selectedTaskIds).toEqual(['renamed_node']);
    });

    it('adds a shell node through the editing session', async () => {
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        act(() => {
            result.current.addNode('SHELL', { x: 100, y: 200 });
        });

        const nodes = result.current.flowDocument?.stages[0].nodes ?? [];
        expect(nodes.map((node) => node.taskId)).toEqual(['shell_node_1', 'shell_node_2']);
        expect(nodes[1]).toEqual(expect.objectContaining({
            taskId: 'shell_node_2',
            kind: 'SHELL',
            scriptPath: 'scripts/jack/demo/shell_node_2.sh',
        }));
        expect(result.current.flowDocument?.layout.shell_node_2).toEqual({ x: 100, y: 200 });
        expect(result.current.activeNodeId).toBe('shell_node_2');
    });

    it('synchronizes canvas refs immediately after hook-owned add and rename commands', async () => {
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument({
            stages: [
                {
                    stageId: 'main',
                    parallel: false,
                    nodes: [
                        {
                            taskId: 'shell_node_1',
                            kind: 'SHELL',
                            scriptPath: 'scripts/jack/demo/shell_node_1.sh',
                            scriptContent: 'server content',
                        },
                        {
                            taskId: 'shell_node_2',
                            kind: 'SHELL',
                            scriptPath: 'scripts/jack/demo/shell_node_2.sh',
                            scriptContent: 'second content',
                        },
                    ],
                },
            ],
            edges: [{ source: 'shell_node_1', target: 'shell_node_2' }],
            layout: {
                shell_node_1: { x: 10, y: 20 },
                shell_node_2: { x: 30, y: 40 },
            },
        }));
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        result.current.canvasNodesRef.current = [
            { id: 'shell_node_1', type: 'flowNode', position: { x: 10, y: 20 }, data: {} },
            { id: 'shell_node_2', type: 'flowNode', position: { x: 30, y: 40 }, data: {} },
        ];
        result.current.canvasEdgesRef.current = [
            { id: 'shell_node_1->shell_node_2', source: 'shell_node_1', target: 'shell_node_2' },
        ];

        act(() => {
            result.current.addNode('SHELL', { x: 100, y: 200 });
        });

        expect(result.current.canvasNodesRef.current.map((node) => node.id)).toEqual([
            'shell_node_1',
            'shell_node_2',
            'shell_node_3',
        ]);
        expect(result.current.canvasNodesRef.current.find((node) => node.id === 'shell_node_3')?.position).toEqual({
            x: 100,
            y: 200,
        });
        expect(result.current.canvasEdgesRef.current.map((edge) => `${edge.source}->${edge.target}`)).toEqual([
            'shell_node_1->shell_node_2',
        ]);

        act(() => {
            result.current.renameNode('shell_node_1', 'renamed_node');
        });

        expect(result.current.canvasNodesRef.current.map((node) => node.id)).toEqual([
            'renamed_node',
            'shell_node_2',
            'shell_node_3',
        ]);
        expect(result.current.canvasNodesRef.current.find((node) => node.id === 'renamed_node')?.position).toEqual({
            x: 10,
            y: 20,
        });
        expect(result.current.canvasEdgesRef.current.map((edge) => `${edge.source}->${edge.target}`)).toEqual([
            'renamed_node->shell_node_2',
        ]);
    });

    it('auto-saves the dirty draft after a debounce without any manual save action', async () => {
        vi.useFakeTimers();
        try {
            vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
            vi.mocked(saveOfflineFlowDocument).mockImplementation(async (request) => makeFlowDocument({
                documentHash: 'saved-hash',
                documentUpdatedAt: 20,
                stages: request.stages.map((stage) => ({ parallel: false, ...stage })),
                edges: request.edges,
                layout: request.layout,
            }));
            const { result } = renderSessionHook();

            await act(async () => {
                await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
            });
            expect(saveOfflineFlowDocument).not.toHaveBeenCalled();

            act(() => {
                result.current.addNode('SHELL', { x: 100, y: 200 });
            });
            expect(saveOfflineFlowDocument).not.toHaveBeenCalled();

            await act(async () => {
                await vi.advanceTimersByTimeAsync(2100);
            });

            expect(saveOfflineFlowDocument).toHaveBeenCalledTimes(1);
            expect(result.current.draftSaveState).toBe('saved');
            expect(result.current.draftSavedAt).not.toBeNull();
        } finally {
            vi.useRealTimers();
        }
    });

    it('pauses auto-save while the node editor is open and resumes after it closes', async () => {
        vi.useFakeTimers();
        try {
            vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
            vi.mocked(saveOfflineFlowDocument).mockImplementation(async (request) => makeFlowDocument({
                documentHash: 'saved-hash',
                documentUpdatedAt: 20,
                stages: request.stages.map((stage) => ({ parallel: false, ...stage })),
                edges: request.edges,
                layout: request.layout,
            }));
            const { result } = renderSessionHook();

            await act(async () => {
                await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
            });

            act(() => {
                result.current.openNodeEditor('shell_node_1');
                result.current.addNode('SHELL', { x: 100, y: 200 });
            });
            await act(async () => {
                await vi.advanceTimersByTimeAsync(2100);
            });
            expect(saveOfflineFlowDocument).not.toHaveBeenCalled();

            act(() => {
                result.current.setNodeEditorOpen(false);
            });
            await act(async () => {
                await vi.advanceTimersByTimeAsync(2100);
            });
            expect(saveOfflineFlowDocument).toHaveBeenCalledTimes(1);
        } finally {
            vi.useRealTimers();
        }
    });

    it('stops auto-saving after a 409 conflict until the conflict is resolved', async () => {
        vi.useFakeTimers();
        try {
            vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
            vi.mocked(saveOfflineFlowDocument)
                .mockRejectedValueOnce(new AxiosError('conflict', undefined, undefined, undefined, {
                    data: {},
                    status: 409,
                    statusText: 'Conflict',
                    headers: {},
                    config: { headers: {} } as InternalAxiosRequestConfig,
                }))
                .mockImplementation(async (request) => makeFlowDocument({
                    documentHash: 'saved-hash',
                    documentUpdatedAt: 20,
                    stages: request.stages.map((stage) => ({ parallel: false, ...stage })),
                    edges: request.edges,
                    layout: request.layout,
                }));
            const { result } = renderSessionHook();

            await act(async () => {
                await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
            });

            await act(async () => {
                await result.current.flushDraftNow();
            });
            expect(result.current.saveConflictState).not.toBeNull();

            act(() => {
                result.current.addNode('SHELL', { x: 100, y: 200 });
            });
            await act(async () => {
                await vi.advanceTimersByTimeAsync(2100);
            });
            expect(saveOfflineFlowDocument).toHaveBeenCalledTimes(1);
        } finally {
            vi.useRealTimers();
        }
    });

    it('removes a node through canvas node changes and clears stale pending editor draft', async () => {
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument({
            stages: [
                {
                    stageId: 'main',
                    parallel: false,
                    nodes: [
                        {
                            taskId: 'shell_node_1',
                            kind: 'SHELL',
                            scriptPath: 'scripts/jack/demo/shell_node_1.sh',
                            scriptContent: 'server content',
                        },
                        {
                            taskId: 'shell_node_2',
                            kind: 'SHELL',
                            scriptPath: 'scripts/jack/demo/shell_node_2.sh',
                            scriptContent: 'second content',
                        },
                    ],
                },
            ],
            edges: [{ source: 'shell_node_1', target: 'shell_node_2' }],
            layout: {
                shell_node_1: { x: 0, y: 0 },
                shell_node_2: { x: 200, y: 0 },
            },
        }));
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        act(() => {
            result.current.openNodeEditor('shell_node_1');
            result.current.updateNodeEditorContent('edited but removed');
        });

        const remainingNodes: Node[] = [
            {
                id: 'shell_node_2',
                type: 'flowNode',
                position: { x: 200, y: 0 },
                data: {},
            },
        ];
        act(() => {
            result.current.updateCanvasNodes(remainingNodes);
        });

        expect(result.current.nodeEditorOpen).toBe(false);
        expect(result.current.nodeEditorContent).toBe('');
        expect(result.current.activeNodeId).toBe('shell_node_2');
        expect(result.current.selectedTaskIds).toEqual([]);
        expect(result.current.flowDocument?.stages[0].nodes.map((node) => node.taskId)).toEqual(['shell_node_2']);
        expect(result.current.flowDocument?.edges).toEqual([]);

        act(() => {
            result.current.leaveCurrentFlow();
        });

        expect(writeRecoverySnapshot).toHaveBeenCalledWith(
            1,
            '_flows/jack/demo/flow.yaml',
            expect.objectContaining({
                document: expect.objectContaining({
                    stages: [
                        expect.objectContaining({
                            nodes: [
                                expect.objectContaining({
                                    taskId: 'shell_node_2',
                                    scriptContent: 'second content',
                                }),
                            ],
                        }),
                    ],
                    edges: [],
                }),
            }),
            'main',
        );
    });

    it('resets draftSaveState and draftSaveError when opening or switching to another flow', async () => {
        vi.mocked(getOfflineFlowDocument).mockImplementation(async (_, path) => makeFlowDocument({ path }));
        vi.mocked(saveOfflineFlowDocument).mockRejectedValue(new Error('节点 mysql_node_1 保存前必须绑定数据源'));
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/test2/flow.yaml');
        });

        // Trigger failed save on test2
        await act(async () => {
            await result.current.persistDraft();
        });

        expect(result.current.draftSaveState).toBe('error');
        expect(result.current.draftSaveError).toBe('节点 mysql_node_1 保存前必须绑定数据源');

        // Switch to test1
        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/test1/flow.yaml');
        });

        expect(result.current.activeFlowPath).toBe('_flows/jack/test1/flow.yaml');
        expect(result.current.draftSaveState).toBe('idle');
        expect(result.current.draftSaveError).toBeNull();
    });

    it('does not allow in-flight draft save of a previous flow to pollute active flow draftSaveState', async () => {
        let rejectSave: (err: Error) => void = () => {};
        const slowSavePromise = new Promise<never>((_, reject) => {
            rejectSave = reject;
        });
        vi.mocked(getOfflineFlowDocument).mockImplementation(async (_, path) => makeFlowDocument({ path }));
        vi.mocked(saveOfflineFlowDocument).mockImplementation(() => slowSavePromise);
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/test2/flow.yaml');
        });

        // Start in-flight save on test2 (do not await)
        let savePromise: Promise<boolean> | null = null;
        act(() => {
            savePromise = result.current.persistDraft();
        });

        expect(result.current.draftSaveState).toBe('saving');

        // Switch to test1 while test2 save is in flight
        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/test1/flow.yaml');
        });

        expect(result.current.activeFlowPath).toBe('_flows/jack/test1/flow.yaml');
        expect(result.current.draftSaveState).toBe('idle');

        // Now the in-flight save for test2 fails
        await act(async () => {
            rejectSave(new Error('节点 mysql_node_1 保存前必须绑定数据源'));
            await savePromise?.catch(() => {});
        });

        // test1 draftSaveState must STILL be idle, not contaminated with test2's error
        expect(result.current.activeFlowPath).toBe('_flows/jack/test1/flow.yaml');
        expect(result.current.draftSaveState).toBe('idle');
        expect(result.current.draftSaveError).toBeNull();
    });

    it('flushPendingDraftIfDirty skips clean sessions and flushes unstaged node editor drafts even when isDirty is false', async () => {
        const doc = makeFlowDocument();
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(doc);
        vi.mocked(saveOfflineFlowDocument).mockResolvedValue(makeFlowDocument({
            documentHash: 'saved-hash',
            documentUpdatedAt: 20,
        }));
        const { result } = renderSessionHook();

        await act(async () => {
            await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
        });

        // Clean session: no save request
        await act(async () => {
            const ok = await result.current.flushPendingDraftIfDirty();
            expect(ok).toBe(true);
        });
        expect(saveOfflineFlowDocument).not.toHaveBeenCalled();

        // Pending edit inside NodeEditorDialog (isDirty still false until debounce flushes): must flush
        act(() => {
            result.current.openNodeEditor('shell_node_1');
            result.current.updateNodeEditorContent('echo updated');
        });
        expect(result.current.isDirty).toBe(false);

        await act(async () => {
            const ok = await result.current.flushPendingDraftIfDirty();
            expect(ok).toBe(true);
        });
        expect(saveOfflineFlowDocument).toHaveBeenCalledTimes(1);
    });
});
