import { act, fireEvent, render, renderHook, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import type { DataSource } from '../../../api/datasource';
import type { OfflineFlowDocument } from '../../../api/offline';
import {
    getOfflineFlowCommitStatus,
    getOfflineFlowDocument,
    saveOfflineFlowDocument,
} from '../../../api/offline';
import type { TransferTableMetadataResponse } from '../../../api/transfer';
import { hasFlowDraftChanges } from '../draft/flowDraftController';
import { buildSaveFlowDocumentRequest } from '../draft/flowSaveTransaction';
import { useFlowEditingSession } from '../draft/useFlowEditingSession';
import { TransferNodeDialog } from './TransferNodeDialog';
import type { TransferAsyncResource, TransferPagedResource } from './useTransferMetadata';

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

vi.mock('../draft/recoverySnapshotStore', () => ({
    readRecoverySnapshot: vi.fn(),
    writeRecoverySnapshot: vi.fn(),
    removeRecoverySnapshot: vi.fn(),
}));

vi.mock('./useTransferMetadata', () => ({
    useTransferMetadata: () => transferMetadata,
}));

const dataSources: DataSource[] = [
    {
        id: 1,
        name: 'mysql_source',
        type: 'MYSQL',
        description: '',
        databaseName: 'transfer_demo',
        connectionParams: {},
        status: 'ENABLED',
        owner: 'admin',
        createdAt: '',
        updatedAt: '',
    },
];

const tableMetadata: TransferTableMetadataResponse = {
    columns: [{ name: 'id', type: 'BIGINT', size: 0, nullable: false, remarks: '订单编号', primaryKey: true }],
    partitionColumns: [],
    partitioned: false,
    writeModes: [{ value: 'append', label: 'Append' }],
};

function resource<T>(data: T): TransferAsyncResource<T> {
    return { data, loading: false, error: null, retry: vi.fn() };
}

function pagedResource<T>(data: T[]): TransferPagedResource<T> {
    return {
        data,
        loading: false,
        loadingMore: false,
        hasMore: false,
        error: null,
        retry: vi.fn(),
        search: vi.fn(),
        loadMore: vi.fn(),
    };
}

const transferMetadata = {
    dataSources,
    dataSourceSearch: pagedResource(dataSources),
    source: {
        databases: resource(['transfer_demo']),
        tables: pagedResource(['orders']),
        metadata: resource(tableMetadata),
    },
    target: {
        databases: resource(['transfer_demo']),
        tables: pagedResource(['orders_target']),
        metadata: resource(tableMetadata),
    },
};

function makeFlowDocument(): OfflineFlowDocument {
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
                        taskId: 'transfer_node_1',
                        kind: 'TRANSFER',
                        scriptPath: 'scripts/jack/demo/transfer_node_1.sh',
                        scriptContent: '',
                        dataSourceId: 1,
                        dataSourceType: 'MYSQL',
                        transfer: {
                            source: {
                                dataSourceId: 1,
                                dataSourceType: 'MYSQL',
                                database: 'transfer_demo',
                                table: 'orders',
                            },
                            target: {
                                dataSourceId: 1,
                                dataSourceType: 'MYSQL',
                                database: 'transfer_demo',
                                table: 'orders_target',
                                writeMode: 'append',
                                preSql: null as unknown as string[],
                                postSql: null as unknown as string[],
                            },
                            fieldMappings: [{ target: 'id', kind: 'source_field', source: 'id' }],
                            partitions: [],
                        },
                    },
                ],
            },
        ],
        edges: [],
        layout: { transfer_node_1: { x: 0, y: 0 } },
    };
}

function renderSessionHook() {
    return renderHook(() => useFlowEditingSession({
        groupId: 1,
        loadScheduleSnapshot: vi.fn().mockResolvedValue(undefined),
        showFeedback: vi.fn(),
        refreshRepoStatus: vi.fn().mockResolvedValue(undefined),
    }));
}

describe('transfer node draft with null SQL lists', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        vi.mocked(getOfflineFlowCommitStatus).mockResolvedValue({
            groupId: 1,
            flowPath: '_flows/jack/demo/flow.yaml',
            dirty: false,
        });
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeFlowDocument());
        vi.mocked(saveOfflineFlowDocument).mockImplementation(async (request) => {
            const document = makeFlowDocument();
            return {
                ...document,
                documentHash: 'saved-hash',
                documentUpdatedAt: 20,
                stages: request.stages.map((stage) => ({
                    stageId: stage.stageId,
                    parallel: false,
                    nodes: stage.nodes.map((node) => ({
                        taskId: node.taskId,
                        kind: node.kind,
                        scriptPath: node.scriptPath,
                        scriptContent: node.scriptContent,
                        dataSourceId: node.dataSourceId,
                        dataSourceType: node.dataSourceType,
                        ...(node.transfer !== undefined ? { transfer: node.transfer } : {}),
                    })),
                })),
                layout: request.layout ?? document.layout,
            };
        });
    });

    it('opens a transfer node with null SQL lists without dirtying the draft or auto-saving', async () => {
        vi.useFakeTimers();
        try {
            const { result } = renderSessionHook();
            await act(async () => {
                await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
            });
            expect(result.current.isDirty).toBe(false);

            act(() => {
                result.current.openNodeEditor('transfer_node_1');
            });

            const onChange = vi.fn();
            const onDraftChange = vi.fn();
            const view = render(
                <TransferNodeDialog
                    groupId={1}
                    value={result.current.activeNode?.transfer}
                    onChange={onChange}
                    onDraftChange={(draft, state) => {
                        onDraftChange(draft, state);
                        result.current.stageNodeEditorDraft(
                            result.current.nodeEditorContent,
                            undefined,
                            undefined,
                            state.valid ? draft : undefined,
                            draft,
                            state.valid,
                        );
                    }}
                />,
            );

            expect(screen.getByRole('button', { name: '前置 SQL 0/5' })).toBeTruthy();
            expect(screen.getByRole('button', { name: '后置 SQL 0/5' })).toBeTruthy();

            await act(async () => {
                await vi.advanceTimersByTimeAsync(2100);
            });
            expect(saveOfflineFlowDocument).not.toHaveBeenCalled();
            expect(result.current.isDirty).toBe(false);
            expect(hasFlowDraftChanges(result.current.draftSession!)).toBe(false);

            // 父层用新引用回传同一份配置时不得产生新的上报
            const changeCalls = onChange.mock.calls.length;
            const draftCalls = onDraftChange.mock.calls.length;
            const transfer = result.current.activeNode!.transfer!;
            view.rerender(
                <TransferNodeDialog
                    groupId={1}
                    value={{ ...transfer, target: { ...transfer.target } }}
                    onChange={onChange}
                    onDraftChange={(draft, state) => {
                        onDraftChange(draft, state);
                        result.current.stageNodeEditorDraft(
                            result.current.nodeEditorContent,
                            undefined,
                            undefined,
                            state.valid ? draft : undefined,
                            draft,
                            state.valid,
                        );
                    }}
                />,
            );
            expect(onChange).toHaveBeenCalledTimes(changeCalls);
            expect(onDraftChange).toHaveBeenCalledTimes(draftCalls);

            // 关闭节点编辑器会把待保存草稿写回工作草稿，此时依然不应触发自动保存
            act(() => {
                result.current.setNodeEditorOpen(false);
            });
            await act(async () => {
                await vi.advanceTimersByTimeAsync(2100);
            });
            expect(saveOfflineFlowDocument).not.toHaveBeenCalled();
            expect(result.current.isDirty).toBe(false);
            expect(hasFlowDraftChanges(result.current.draftSession!)).toBe(false);
        } finally {
            vi.useRealTimers();
        }
    });

    it('backend scriptContent 为 null 时仅打开并关闭传输节点不判为草稿修改、不改写 workingDraft 且不触发 PUT', async () => {
        vi.useFakeTimers();
        try {
            const serverDoc = makeFlowDocument();
            serverDoc.stages[0].nodes[0].scriptContent = null as unknown as string;
            vi.mocked(getOfflineFlowDocument).mockResolvedValue(serverDoc);
            vi.mocked(saveOfflineFlowDocument).mockImplementation(async () => serverDoc);

            const { result } = renderSessionHook();
            await act(async () => {
                await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
            });
            expect(result.current.isDirty).toBe(false);

            act(() => {
                result.current.openNodeEditor('transfer_node_1');
            });
            render(
                <TransferNodeDialog
                    groupId={1}
                    value={result.current.activeNode?.transfer}
                    onChange={vi.fn()}
                    onDraftChange={(draft, state) => {
                        result.current.stageNodeEditorDraft(
                            result.current.nodeEditorContent,
                            undefined,
                            undefined,
                            state.valid ? draft : undefined,
                            draft,
                            state.valid,
                        );
                    }}
                />,
            );

            // 仅打开节点编辑器（未改 SQL）时，pending 草稿不应被视为有未保存改动，flush 不发请求
            await act(async () => {
                await result.current.flushPendingDraftIfDirty();
            });
            expect(saveOfflineFlowDocument).not.toHaveBeenCalled();

            // 关闭节点编辑器并把时间推进超过 2 秒自动保存窗口
            act(() => {
                result.current.setNodeEditorOpen(false);
            });
            await act(async () => {
                await vi.advanceTimersByTimeAsync(2300);
            });

            expect(result.current.draftSession!.workingDraft.stages[0].nodes[0].scriptContent).toBeNull();
            expect(result.current.isDirty).toBe(false);
            expect(hasFlowDraftChanges(result.current.draftSession!)).toBe(false);
            expect(saveOfflineFlowDocument).not.toHaveBeenCalled();
        } finally {
            vi.useRealTimers();
        }
    });

    it('saves a clean SQL array once the user adds a statement to a null list', async () => {
        vi.useFakeTimers();
        try {
            const { result } = renderSessionHook();
            await act(async () => {
                await result.current.openFlowDocument('_flows/jack/demo/flow.yaml');
            });

            act(() => {
                result.current.openNodeEditor('transfer_node_1');
            });

            render(
                <TransferNodeDialog
                    groupId={1}
                    value={result.current.activeNode?.transfer}
                    onChange={vi.fn()}
                    onDraftChange={(draft, state) => {
                        result.current.stageNodeEditorDraft(
                            result.current.nodeEditorContent,
                            undefined,
                            undefined,
                            state.valid ? draft : undefined,
                            draft,
                            state.valid,
                        );
                    }}
                />,
            );

            fireEvent.click(screen.getByRole('button', { name: '前置 SQL 0/5' }));
            fireEvent.click(screen.getByRole('button', { name: '添加前置 SQL' }));
            fireEvent.change(screen.getByRole('textbox', { name: '前置 SQL 第 1 条' }), {
                target: { value: 'SELECT 1' },
            });

            const request = buildSaveFlowDocumentRequest(1, result.current.draftSession!);
            const savedTransfer = request.stages[0].nodes[0].transfer!;
            expect(Array.isArray(savedTransfer.target.preSql)).toBe(true);
            expect(savedTransfer.target.preSql).toEqual(['SELECT 1']);
        } finally {
            vi.useRealTimers();
        }
    });
});
