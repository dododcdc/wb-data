import type { ReactNode } from 'react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('@xyflow/react', () => ({
    ReactFlowProvider: ({ children }: { children: ReactNode }) => <div>{children}</div>,
    ReactFlow: ({
        nodes,
        nodeTypes,
    }: {
        nodes: Array<{ id: string; type?: string; data: Record<string, unknown> }>;
        nodeTypes?: Record<string, React.ComponentType<{ data: Record<string, unknown> }>>;
    }) => (
        <div data-testid="mock-reactflow">
            {nodes.map((node) => {
                const Renderer = node.type ? nodeTypes?.[node.type] : undefined;
                return (
                    <div key={node.id} data-testid={`rf-node-${node.id}`}>
                        {Renderer ? <Renderer data={node.data} /> : node.id}
                    </div>
                );
            })}
        </div>
    ),
    Handle: () => null,
    Position: { Top: 'top', Bottom: 'bottom', Left: 'left', Right: 'right' },
    MarkerType: { ArrowClosed: 'arrowclosed' },
    BackgroundVariant: { Dots: 'dots' },
    Background: () => null,
    Controls: () => null,
    useNodesInitialized: () => true,
    useReactFlow: () => ({ fitView: vi.fn(() => Promise.resolve(true)) }),
}));

const apiMocks = vi.hoisted(() => ({
    listBackfillBatches: vi.fn(),
    listBackfillCreators: vi.fn(),
    listBackfillCandidates: vi.fn(),
    previewBackfill: vi.fn(),
    createBackfillBatch: vi.fn(),
    getBackfillBatchDetail: vi.fn(),
    pauseBackfillBatch: vi.fn(),
    resumeBackfillBatch: vi.fn(),
    cancelBackfillBatch: vi.fn(),
    retryFailedBackfillBatch: vi.fn(),
}));

vi.mock('../../api/backfill', () => apiMocks);

vi.mock('../../hooks/useOperationFeedback', () => ({
    useOperationFeedback: () => ({
        showSuccess: vi.fn(),
        showError: vi.fn(),
    }),
}));

import { TooltipProvider } from '../../components/ui/tooltip';
import { OperationsBackfillPanel } from './OperationsBackfillPanel';

function renderPanel(onOpenExecution = vi.fn()) {
    const queryClient = new QueryClient({
        defaultOptions: { queries: { retry: false } },
    });
    return render(
        <TooltipProvider>
            <QueryClientProvider client={queryClient}>
                <OperationsBackfillPanel
                    groupId={4}
                    canOperate
                    syncedBranches={['main']}
                    onOpenExecution={onOpenExecution}
                />
            </QueryClientProvider>
        </TooltipProvider>,
    );
}

beforeEach(() => {
    vi.clearAllMocks();
    apiMocks.listBackfillCreators.mockResolvedValue([]);
});

afterEach(() => {
    cleanup();
});

describe('OperationsBackfillPanel', () => {
    it('renders backfill batches and opens detail dialog with clickable execution link', async () => {
        apiMocks.listBackfillBatches.mockResolvedValue({
            records: [
                {
                    id: 10,
                    name: 'ods_orders_d 补数 (2026-12-01 ~ 2026-12-03)',
                    branch: 'main',
                    namespace: 'wb.g4',
                    rootFlowId: 'ods_orders_d',
                    rootFlowPath: '_flows/ods_orders_d/flow.yaml',
                    includeDownstream: true,
                    selectedFlowIds: ['ods_orders_d', 'dwd_orders_d'],
                    schedulePeriod: 'DAILY',
                    timezone: 'Asia/Shanghai',
                    startTime: '2026-12-01',
                    endTime: '2026-12-03',
                    periodCount: 3,
                    runOrder: 'ASC',
                    maxConcurrency: 1,
                    failurePolicy: 'STOP_ON_FAILURE',
                    bypassExternalGate: true,
                    status: 'COMPLETED',
                    totalItems: 6,
                    pendingItems: 0,
                    runningItems: 0,
                    successItems: 6,
                    failedItems: 0,
                    skippedItems: 0,
                    cancelledItems: 0,
                    createdBy: 1,
                    createdByName: 'Alice',
                    createdAt: '2026-12-26T10:00:00',
                    startedAt: '2026-12-26T10:00:01',
                    finishedAt: '2026-12-26T10:05:00',
                },
            ],
            total: 1,
            page: 1,
            pageSize: 20,
        });
        apiMocks.getBackfillBatchDetail.mockResolvedValue({
            batch: {
                id: 10,
                name: 'ods_orders_d 补数 (2026-12-01 ~ 2026-12-03)',
                branch: 'main',
                namespace: 'wb.g4',
                rootFlowId: 'ods_orders_d',
                rootFlowPath: '_flows/ods_orders_d/flow.yaml',
                includeDownstream: true,
                selectedFlowIds: ['ods_orders_d', 'dwd_orders_d'],
                schedulePeriod: 'DAILY',
                timezone: 'Asia/Shanghai',
                startTime: '2026-12-01',
                endTime: '2026-12-03',
                periodCount: 3,
                runOrder: 'ASC',
                maxConcurrency: 1,
                failurePolicy: 'STOP_ON_FAILURE',
                bypassExternalGate: true,
                status: 'COMPLETED',
                totalItems: 6,
                pendingItems: 0,
                runningItems: 0,
                successItems: 4,
                failedItems: 1,
                skippedItems: 0,
                cancelledItems: 1,
                createdBy: 1,
                createdByName: 'Alice',
                createdAt: '2026-12-26T10:00:00',
                startedAt: '2026-12-26T10:00:01',
                finishedAt: '2026-12-26T10:05:00',
            },
            items: [
                {
                    id: 101,
                    periodIndex: 0,
                    scheduleKey: '2026-12-01',
                    plannedTime: '2026-11-30T18:00:00Z',
                    topoOrder: 0,
                    flowId: 'ods_orders_d',
                    flowPath: '_flows/ods_orders_d/flow.yaml',
                    namespace: 'wb.g4',
                    upstreamFlowIds: [],
                    status: 'SUCCESS',
                    executionId: 'exec-123456',
                    errorMessage: null,
                    startedAt: '2026-12-26T10:00:01',
                    finishedAt: '2026-12-26T10:01:00',
                },
                {
                    id: 102,
                    periodIndex: 1,
                    scheduleKey: '2026-12-02',
                    plannedTime: '2026-12-01T18:00:00Z',
                    topoOrder: 0,
                    flowId: 'ods_orders_d',
                    flowPath: '_flows/ods_orders_d/flow.yaml',
                    namespace: 'wb.g4',
                    upstreamFlowIds: [],
                    status: 'CANCELLED',
                    executionId: null,
                    errorMessage: '命中失败中止策略，已取消后续业务期执行',
                    startedAt: null,
                    finishedAt: '2026-12-26T10:01:05',
                },
            ],
        });

        const onOpenExecution = vi.fn();
        renderPanel(onOpenExecution);

        const batchBtn = await screen.findByRole('button', {
            name: 'ods_orders_d 补数 (2026-12-01 ~ 2026-12-03)',
        });
        fireEvent.click(batchBtn);

        expect(await screen.findByRole('button', { name: '已取消 1' })).toBeTruthy();
        const execBtn = await screen.findByRole('button', { name: /exec-123456/ });
        fireEvent.click(execBtn);
        expect(onOpenExecution).toHaveBeenCalledWith('exec-123456');
    });

    it('previews downstream backfill plan and creates batch on submit', async () => {
        apiMocks.listBackfillBatches.mockResolvedValue({
            records: [],
            total: 0,
            page: 1,
            pageSize: 20,
        });
        apiMocks.listBackfillCandidates.mockResolvedValue([
            {
                flowId: 'ods_orders_d',
                flowPath: '_flows/ods_orders_d/flow.yaml',
                branch: 'main',
                namespace: 'wb.g4',
                hasSchedule: true,
                scheduleEnabled: true,
                schedulePeriod: 'DAILY',
                scheduleCron: '0 2 * * *',
                scheduleTimezone: 'Asia/Shanghai',
                downstreamCount: 2,
            },
            {
                flowId: 'ods_payment_d',
                flowPath: '_flows/ods_payment_d/flow.yaml',
                branch: 'main',
                namespace: 'wb.g4',
                hasSchedule: true,
                scheduleEnabled: true,
                schedulePeriod: 'DAILY',
                scheduleCron: '0 2 * * *',
                scheduleTimezone: 'Asia/Shanghai',
                downstreamCount: 1,
            },
        ]);
        apiMocks.previewBackfill.mockImplementation(async (_gid, req) => {
            const roots = req.rootFlowIds ?? [req.rootFlowId];
            const includeDown = Boolean(req.includeDownstream);
            const selectedSet = req.selectedFlowIds
                ? new Set(req.selectedFlowIds)
                : new Set([...roots, ...(includeDown ? ['dwd_orders_d', 'ads_orders_d'] : [])]);
            const flows = [
                ...roots.map((id: string, idx: number) => ({
                    flowId: id,
                    flowPath: `_flows/${id}/flow.yaml`,
                    topoOrder: idx,
                    depth: 0,
                    root: true,
                    selected: true,
                    schedulePeriod: 'DAILY',
                    scheduleCron: '0 2 * * *',
                    timezone: 'Asia/Shanghai',
                    instanceCount: 2,
                    upstreamFlowIds: [],
                })),
                ...(includeDown
                    ? [
                        {
                            flowId: 'dwd_orders_d',
                            flowPath: '_flows/dwd_orders_d/flow.yaml',
                            topoOrder: roots.length,
                            depth: 1,
                            root: false,
                            selected: selectedSet.has('dwd_orders_d'),
                            schedulePeriod: 'DAILY',
                            scheduleCron: '0 3 * * *',
                            timezone: 'Asia/Shanghai',
                            instanceCount: selectedSet.has('dwd_orders_d') ? 2 : 0,
                            upstreamFlowIds: roots,
                        },
                        {
                            flowId: 'ads_orders_d',
                            flowPath: '_flows/ads_orders_d/flow.yaml',
                            topoOrder: roots.length + 1,
                            depth: 2,
                            root: false,
                            selected: selectedSet.has('ads_orders_d'),
                            schedulePeriod: 'DAILY',
                            scheduleCron: '0 4 * * *',
                            timezone: 'Asia/Shanghai',
                            instanceCount: selectedSet.has('ads_orders_d') ? 2 : 0,
                            upstreamFlowIds: ['dwd_orders_d'],
                        },
                    ]
                    : []),
            ];
            const selectedFlows = flows.filter((f) => f.selected);
            const timePoints = [
                { periodIndex: 0, scheduleKey: '2026-12-01', plannedTime: '2026-11-30T18:00:00Z' },
                { periodIndex: 1, scheduleKey: '2026-12-02', plannedTime: '2026-12-01T18:00:00Z' },
            ];
            const instances = timePoints.flatMap((tp) =>
                selectedFlows.map((f) => ({
                    itemKey: `${f.flowId}@${tp.plannedTime}`,
                    flowId: f.flowId,
                    periodIndex: tp.periodIndex,
                    topoOrder: f.topoOrder,
                    scheduleKey: tp.scheduleKey,
                    plannedTime: tp.plannedTime,
                    upstreamItemKeys: [],
                })),
            );
            return {
                branch: 'main',
                namespace: 'wb.g4',
                rootFlowId: roots[0],
                rootFlowPath: `_flows/${roots[0]}/flow.yaml`,
                rootFlowIds: roots,
                schedulePeriod: 'DAILY',
                scheduleCron: '0 2 * * *',
                timezone: 'Asia/Shanghai',
                fallbackManualDaily: false,
                supportsIntradayFilter: false,
                dailyTimeSlots: ['02:00'],
                maxPeriods: 366,
                maxTotalInstances: 2000,
                flows,
                edges: includeDown
                    ? [
                        ...roots.map((r: string) => ({ source: r, target: 'dwd_orders_d' })),
                        { source: 'dwd_orders_d', target: 'ads_orders_d' },
                    ]
                    : [],
                timePoints,
                instances,
                totalInstances: instances.length,
                warnings: [],
            };
        });
        apiMocks.createBackfillBatch.mockResolvedValue({
            batch: {
                id: 99,
                name: 'ods_orders_d 补数',
                branch: 'main',
                namespace: 'wb.g4',
                rootFlowId: 'ods_orders_d',
                rootFlowPath: '_flows/ods_orders_d/flow.yaml',
                includeDownstream: true,
                selectedFlowIds: ['ods_orders_d', 'dwd_orders_d'],
                schedulePeriod: 'DAILY',
                timezone: 'Asia/Shanghai',
                startTime: '2026-12-01',
                endTime: '2026-12-02',
                periodCount: 2,
                runOrder: 'ASC',
                maxConcurrency: 1,
                failurePolicy: 'STOP_ON_FAILURE',
                bypassExternalGate: true,
                status: 'RUNNING',
                totalItems: 4,
                pendingItems: 3,
                runningItems: 1,
                successItems: 0,
                failedItems: 0,
                skippedItems: 0,
                cancelledItems: 0,
                createdBy: 1,
                createdByName: 'Alice',
                createdAt: '2026-12-26T10:00:00',
                startedAt: '2026-12-26T10:00:00',
                finishedAt: null,
            },
            items: [],
        });
        apiMocks.getBackfillBatchDetail.mockResolvedValue({
            batch: {
                id: 99,
                name: 'ods_orders_d 补数',
                branch: 'main',
                namespace: 'wb.g4',
                rootFlowId: 'ods_orders_d',
                rootFlowPath: '_flows/ods_orders_d/flow.yaml',
                includeDownstream: true,
                selectedFlowIds: ['ods_orders_d', 'dwd_orders_d'],
                schedulePeriod: 'DAILY',
                timezone: 'Asia/Shanghai',
                startTime: '2026-12-01',
                endTime: '2026-12-02',
                periodCount: 2,
                runOrder: 'ASC',
                maxConcurrency: 1,
                failurePolicy: 'STOP_ON_FAILURE',
                bypassExternalGate: true,
                status: 'RUNNING',
                totalItems: 4,
                pendingItems: 3,
                runningItems: 1,
                successItems: 0,
                failedItems: 0,
                skippedItems: 0,
                cancelledItems: 0,
                createdBy: 1,
                createdByName: 'Alice',
                createdAt: '2026-12-26T10:00:00',
                startedAt: '2026-12-26T10:00:00',
                finishedAt: null,
            },
            items: [],
        });

        renderPanel();

        const openBtns = await screen.findAllByRole('button', { name: /新建补数批次/ });
        fireEvent.click(openBtns[0]);

        await screen.findByText('新建批量补数批次');

        // Select a second root task
        const secondRoot = await screen.findByLabelText(/ods_payment_d/);
        fireEvent.click(secondRoot);

        // Enable downstream pull -> enters two-step flow
        const downstreamCheckbox = await screen.findByLabelText(/连带下游依赖任务一起补数/);
        fireEvent.click(downstreamCheckbox);

        fireEvent.click(screen.getByRole('button', { name: /下一步：确认下游依赖/ }));

        // Step 2 renders the interactive DAG canvas with both roots + shared downstreams
        const adsNode = await screen.findByRole('checkbox', { name: /ads_orders_d/ });
        expect(adsNode.getAttribute('aria-checked')).toBe('true');

        // Uncheck ads_orders_d in the DAG canvas
        fireEvent.click(adsNode);
        await waitFor(() => {
            expect(screen.getByRole('checkbox', { name: /ads_orders_d/ }).getAttribute('aria-checked')).toBe('false');
        });

        fireEvent.click(screen.getByRole('button', { name: '创建并启动补数' }));

        await waitFor(() => {
            expect(apiMocks.createBackfillBatch).toHaveBeenCalledWith(4, expect.objectContaining({
                branch: 'main',
                rootFlowIds: ['ods_orders_d', 'ods_payment_d'],
                includeDownstream: true,
                selectedFlowIds: ['ods_orders_d', 'ods_payment_d', 'dwd_orders_d'],
                maxConcurrency: 1,
                failurePolicy: 'STOP_ON_FAILURE',
                bypassExternalGate: true,
            }));
        });
    });

    it('supports multiple time ranges, intraday filter, and single time-point exclusion', async () => {
        apiMocks.listBackfillBatches.mockResolvedValue({
            records: [],
            total: 0,
            page: 1,
            pageSize: 20,
        });
        apiMocks.listBackfillCandidates.mockResolvedValue([
            {
                flowId: 'ods_orders_h',
                flowPath: '_flows/ods_orders_h/flow.yaml',
                branch: 'main',
                namespace: 'wb.g4',
                hasSchedule: true,
                scheduleEnabled: true,
                schedulePeriod: 'HOURLY',
                scheduleCron: '0 1,3,5 * * *',
                scheduleTimezone: 'Asia/Shanghai',
                downstreamCount: 0,
            },
        ]);
        apiMocks.previewBackfill.mockResolvedValue({
            branch: 'main',
            namespace: 'wb.g4',
            rootFlowId: 'ods_orders_h',
            rootFlowPath: '_flows/ods_orders_h/flow.yaml',
            rootFlowIds: ['ods_orders_h'],
            schedulePeriod: 'HOURLY',
            scheduleCron: '0 1,3,5 * * *',
            timezone: 'Asia/Shanghai',
            fallbackManualDaily: false,
            supportsIntradayFilter: true,
            dailyTimeSlots: ['01:00', '03:00', '05:00'],
            maxPeriods: 366,
            maxTotalInstances: 2000,
            flows: [
                {
                    flowId: 'ods_orders_h',
                    flowPath: '_flows/ods_orders_h/flow.yaml',
                    topoOrder: 0,
                    depth: 0,
                    root: true,
                    selected: true,
                    schedulePeriod: 'HOURLY',
                    scheduleCron: '0 1,3,5 * * *',
                    timezone: 'Asia/Shanghai',
                    instanceCount: 2,
                    upstreamFlowIds: [],
                },
            ],
            edges: [],
            timePoints: [
                { periodIndex: 0, scheduleKey: '2026-01-01 03:00', plannedTime: '2025-12-31T19:00:00Z' },
                { periodIndex: 1, scheduleKey: '2026-01-01 05:00', plannedTime: '2025-12-31T21:00:00Z' },
            ],
            instances: [
                { itemKey: 'ods_orders_h@2025-12-31T19:00:00Z', flowId: 'ods_orders_h', periodIndex: 0, topoOrder: 0, scheduleKey: '2026-01-01 03:00', plannedTime: '2025-12-31T19:00:00Z', upstreamItemKeys: [] },
                { itemKey: 'ods_orders_h@2025-12-31T21:00:00Z', flowId: 'ods_orders_h', periodIndex: 1, topoOrder: 0, scheduleKey: '2026-01-01 05:00', plannedTime: '2025-12-31T21:00:00Z', upstreamItemKeys: [] },
            ],
            totalInstances: 2,
            warnings: [],
        });
        apiMocks.createBackfillBatch.mockResolvedValue({
            batch: {
                id: 100,
                name: 'ods_orders_h 补数',
                branch: 'main',
                namespace: 'wb.g4',
                rootFlowId: 'ods_orders_h',
                rootFlowPath: '_flows/ods_orders_h/flow.yaml',
                includeDownstream: false,
                selectedFlowIds: ['ods_orders_h'],
                schedulePeriod: 'HOURLY',
                timezone: 'Asia/Shanghai',
                startTime: '2026-01-01 00:00:00',
                endTime: '2026-01-02 23:59:59',
                periodCount: 1,
                runOrder: 'ASC',
                maxConcurrency: 1,
                failurePolicy: 'STOP_ON_FAILURE',
                bypassExternalGate: true,
                status: 'RUNNING',
                totalItems: 1,
                pendingItems: 1,
                runningItems: 0,
                successItems: 0,
                failedItems: 0,
                skippedItems: 0,
                cancelledItems: 0,
                createdBy: 1,
                createdByName: 'Alice',
                createdAt: '2026-12-26T10:00:00',
                startedAt: '2026-12-26T10:00:00',
                finishedAt: null,
            },
            items: [],
        });
        apiMocks.getBackfillBatchDetail.mockResolvedValue({
            batch: {
                id: 100,
                name: 'ods_orders_h 补数',
                branch: 'main',
                namespace: 'wb.g4',
                rootFlowId: 'ods_orders_h',
                rootFlowPath: '_flows/ods_orders_h/flow.yaml',
                includeDownstream: false,
                selectedFlowIds: ['ods_orders_h'],
                schedulePeriod: 'HOURLY',
                timezone: 'Asia/Shanghai',
                startTime: '2026-01-01 00:00:00',
                endTime: '2026-01-02 23:59:59',
                periodCount: 1,
                runOrder: 'ASC',
                maxConcurrency: 1,
                failurePolicy: 'STOP_ON_FAILURE',
                bypassExternalGate: true,
                status: 'RUNNING',
                totalItems: 1,
                pendingItems: 1,
                runningItems: 0,
                successItems: 0,
                failedItems: 0,
                skippedItems: 0,
                cancelledItems: 0,
                createdBy: 1,
                createdByName: 'Alice',
                createdAt: '2026-12-26T10:00:00',
                startedAt: '2026-12-26T10:00:00',
                finishedAt: null,
            },
            items: [],
        });

        renderPanel();

        const openBtns = await screen.findAllByRole('button', { name: /新建补数批次/ });
        fireEvent.click(openBtns[0]);
        await screen.findByText('高频任务日内筛选');

        // Add a second time range
        fireEvent.click(screen.getByRole('button', { name: /添加时间段/ }));
        expect(screen.getByRole('button', { name: '删除第 2 段' })).toBeTruthy();

        // Switch intraday mode to LAST_N and pick 最后 2 次
        fireEvent.click(screen.getByRole('button', { name: '每日最后 N 次' }));
        fireEvent.click(screen.getByRole('button', { name: '最后 2 次' }));

        // Exclude one preview chip
        fireEvent.click(await screen.findByRole('button', { name: '移除 2026-01-01 03:00' }));
        expect(screen.getByRole('button', { name: /恢复已剔除 \(1\)/ })).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: '创建并启动补数' }));

        await waitFor(() => {
            expect(apiMocks.createBackfillBatch).toHaveBeenCalledWith(4, expect.objectContaining({
                rootFlowIds: ['ods_orders_h'],
                timeRanges: expect.arrayContaining([
                    expect.objectContaining({ startTime: expect.stringMatching(/\d{4}-\d{2}-\d{2} 00:00:00/) }),
                ]),
                intradayFilter: { mode: 'LAST_N', lastCount: 2 },
                excludedItemKeys: ['ods_orders_h@2025-12-31T19:00:00Z'],
            }));
            const callPayload = apiMocks.createBackfillBatch.mock.calls[0][1];
            expect(callPayload.timeRanges).toHaveLength(2);
        });
    });

    it('filters backfill batches by creator and created time range, and opens deep-linked batch detail', async () => {
        apiMocks.listBackfillCreators.mockResolvedValue([
            { userId: 7, displayName: '张三', count: 4 },
            { userId: 9, displayName: '李四', count: 2 },
        ]);
        apiMocks.listBackfillBatches.mockResolvedValue({
            records: [],
            total: 0,
            page: 1,
            pageSize: 20,
        });
        apiMocks.getBackfillBatchDetail.mockResolvedValue({
            batch: {
                id: 55,
                name: '深度链接测试批次',
                branch: 'main',
                namespace: 'wb.g4',
                rootFlowId: 'ods_a',
                rootFlowPath: '_flows/ods_a/flow.yaml',
                includeDownstream: false,
                selectedFlowIds: ['ods_a'],
                schedulePeriod: 'DAILY',
                timezone: 'Asia/Shanghai',
                startTime: '2026-12-20',
                endTime: '2026-12-21',
                periodCount: 2,
                runOrder: 'ASC',
                maxConcurrency: 1,
                failurePolicy: 'STOP_ON_FAILURE',
                bypassExternalGate: true,
                status: 'RUNNING',
                totalItems: 2,
                pendingItems: 1,
                runningItems: 1,
                successItems: 0,
                failedItems: 0,
                skippedItems: 0,
                cancelledItems: 0,
                createdBy: 7,
                createdByName: '张三',
                createdAt: '2026-12-26T10:00:00',
                startedAt: '2026-12-26T10:00:01',
                finishedAt: null,
            },
            items: [],
        });

        const onConsumeInitialBatch = vi.fn();
        const queryClient = new QueryClient({
            defaultOptions: { queries: { retry: false } },
        });
        render(
            <TooltipProvider>
                <QueryClientProvider client={queryClient}>
                    <OperationsBackfillPanel
                        groupId={4}
                        canOperate
                        syncedBranches={['main']}
                        initialBatchId={55}
                        onConsumeInitialBatch={onConsumeInitialBatch}
                        onOpenExecution={vi.fn()}
                    />
                </QueryClientProvider>
            </TooltipProvider>,
        );

        // Deep-linked batch detail opens automatically
        await waitFor(() => {
            expect(onConsumeInitialBatch).toHaveBeenCalledTimes(1);
            expect(screen.getByText('深度链接测试批次')).toBeTruthy();
        });

        // Close detail dialog to interact with toolbar
        fireEvent.click(screen.getAllByRole('button', { name: '关闭' })[0]);

        // Filter by creator
        const creatorSelect = screen.getByRole('combobox', { name: '按发起人筛选' });
        fireEvent.click(creatorSelect);
        fireEvent.click(await screen.findByText('张三 (4)'));

        await waitFor(() => {
            expect(apiMocks.listBackfillBatches).toHaveBeenLastCalledWith(4, expect.objectContaining({
                createdBy: 7,
            }));
        });

        // Filter by created time range using quick preset
        fireEvent.click(screen.getByRole('button', { name: /发起时间范围/ }));
        fireEvent.click(await screen.findByRole('button', { name: /最近 7 天/ }));
        fireEvent.click(screen.getByRole('button', { name: '应用' }));

        await waitFor(() => {
            const calls = apiMocks.listBackfillBatches.mock.calls;
            const lastCall = calls[calls.length - 1]?.[1];
            expect(lastCall?.createdBy).toBe(7);
            expect(lastCall?.createdFrom).toBeTruthy();
            expect(lastCall?.createdTo).toBeTruthy();
        });

        // Reset clears creator and created time range
        fireEvent.click(screen.getByRole('button', { name: '重置' }));
        await waitFor(() => {
            const calls = apiMocks.listBackfillBatches.mock.calls;
            const lastCall = calls[calls.length - 1]?.[1];
            expect(lastCall?.createdBy).toBeUndefined();
            expect(lastCall?.createdFrom).toBeUndefined();
            expect(lastCall?.createdTo).toBeUndefined();
        });
    });

    it('preserves in-progress dialog edits when syncedBranches changes and warns instead of substituting missing preset root', async () => {
        apiMocks.listBackfillBatches.mockResolvedValue({ records: [], total: 0, page: 1, pageSize: 20 });
        apiMocks.listBackfillCandidates.mockResolvedValue([
            {
                flowId: 'other_synced_d',
                flowPath: '_flows/other_synced_d/flow.yaml',
                branch: 'main',
                namespace: 'wb.g4',
                hasSchedule: true,
                scheduleEnabled: true,
                schedulePeriod: 'DAILY',
                scheduleCron: '0 2 * * *',
                scheduleTimezone: 'Asia/Shanghai',
                downstreamCount: 0,
            },
        ]);

        const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
        const { rerender } = render(
            <TooltipProvider>
                <QueryClientProvider client={queryClient}>
                    <OperationsBackfillPanel
                        groupId={4}
                        canOperate
                        syncedBranches={['main']}
                        quickCreatePreset={{ branch: 'main', rootFlowIds: ['unsynced_draft_d'] }}
                        onOpenExecution={vi.fn()}
                    />
                </QueryClientProvider>
            </TooltipProvider>,
        );

        // Missing preset root must show warning and must NOT silently select other_synced_d
        await waitFor(() => {
            expect(screen.getByRole('alert').textContent).toContain('unsynced_draft_d');
            expect(screen.getByText('已选 0 / 30')).toBeTruthy();
        });

        // Type custom batch name, then rerender with a new syncedBranches array reference (simulating 5s poll)
        const nameInput = screen.getByLabelText('批次名称（可选）') as HTMLInputElement;
        fireEvent.change(nameInput, { target: { value: '自定义不丢失' } });

        rerender(
            <TooltipProvider>
                <QueryClientProvider client={queryClient}>
                    <OperationsBackfillPanel
                        groupId={4}
                        canOperate
                        syncedBranches={['main', 'dev']}
                        onOpenExecution={vi.fn()}
                    />
                </QueryClientProvider>
            </TooltipProvider>,
        );

        expect((screen.getByLabelText('批次名称（可选）') as HTMLInputElement).value).toBe('自定义不丢失');
    });
});
