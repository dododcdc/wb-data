import type { ReactNode } from 'react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const apiMocks = vi.hoisted(() => ({
    getOperationsTopology: vi.fn(),
}));

vi.mock('../../api/topology', () => apiMocks);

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

import { OperationsTopologyPanel } from './OperationsTopologyPanel';

function renderPanel(props?: Partial<Parameters<typeof OperationsTopologyPanel>[0]>) {
    const queryClient = new QueryClient({
        defaultOptions: { queries: { retry: false } },
    });
    return render(
        <QueryClientProvider client={queryClient}>
            <OperationsTopologyPanel
                groupId={4}
                canOperate
                defaultBranch="main"
                onOpenExecution={vi.fn()}
                onViewFlowExecutions={vi.fn()}
                onTriggerBackfill={vi.fn()}
                {...props}
            />
        </QueryClientProvider>,
    );
}

beforeEach(() => {
    vi.clearAllMocks();
});

afterEach(() => {
    cleanup();
});

describe('OperationsTopologyPanel', () => {
    it('renders topology status cards, locates root-cause failure, and triggers downstream backfill', async () => {
        const onTriggerBackfill = vi.fn();
        const onOpenExecution = vi.fn();

        apiMocks.getOperationsTopology.mockResolvedValue({
            branch: 'main',
            syncedBranches: ['main'],
            namespace: 'wb.g4',
            date: '2026-12-26',
            timezone: 'Asia/Shanghai',
            summary: { totalFlows: 3, success: 1, failed: 2, running: 0, stopped: 0, notRun: 0 },
            flows: [
                {
                    flowId: 'ods_orders_d',
                    flowPath: '_flows/ods_orders_d/flow.yaml',
                    schedulePeriod: 'DAILY',
                    scheduleCron: '0 2 * * *',
                    scheduleEnabled: true,
                    ownerUserId: 1,
                    ownerName: 'Alice',
                    ownerUsername: 'alice',
                    upstreamCount: 0,
                    externalUpstreamCount: 0,
                    downstreamCount: 2,
                    latestStatus: 'SUCCESS',
                    latestExecutionId: 'exec-1',
                    latestStartDate: '2026-12-26T02:00:00Z',
                    latestEndDate: '2026-12-26T02:01:00Z',
                    latestDurationMs: 60000,
                    runCountOnDate: 1,
                    failedCountOnDate: 0,
                },
                {
                    flowId: 'dwd_orders_d',
                    flowPath: '_flows/dwd_orders_d/flow.yaml',
                    schedulePeriod: 'DAILY',
                    scheduleCron: '0 3 * * *',
                    scheduleEnabled: true,
                    ownerUserId: 1,
                    ownerName: 'Alice',
                    ownerUsername: 'alice',
                    upstreamCount: 1,
                    externalUpstreamCount: 0,
                    downstreamCount: 1,
                    latestStatus: 'FAILED',
                    latestExecutionId: 'exec-2',
                    latestStartDate: '2026-12-26T03:00:00Z',
                    latestEndDate: '2026-12-26T03:00:30Z',
                    latestDurationMs: 30000,
                    runCountOnDate: 1,
                    failedCountOnDate: 1,
                },
                {
                    flowId: 'ads_revenue_d',
                    flowPath: '_flows/ads_revenue_d/flow.yaml',
                    schedulePeriod: 'DAILY',
                    scheduleCron: '0 4 * * *',
                    scheduleEnabled: true,
                    ownerUserId: 2,
                    ownerName: 'Bob',
                    ownerUsername: 'bob',
                    upstreamCount: 1,
                    externalUpstreamCount: 0,
                    downstreamCount: 0,
                    latestStatus: 'FAILED',
                    latestExecutionId: 'exec-3',
                    latestStartDate: '2026-12-26T04:00:00Z',
                    latestEndDate: '2026-12-26T04:00:10Z',
                    latestDurationMs: 10000,
                    runCountOnDate: 1,
                    failedCountOnDate: 1,
                },
            ],
            edges: [
                { source: 'ods_orders_d', target: 'dwd_orders_d' },
                { source: 'dwd_orders_d', target: 'ads_revenue_d' },
            ],
        });

        renderPanel({ onTriggerBackfill, onOpenExecution });

        // Only dwd_orders_d is a root-cause failure (ads_revenue_d has failed upstream dwd_orders_d)
        const locateBtn = await screen.findByRole('button', { name: /定位失败根因 \(1\)/ });
        fireEvent.click(locateBtn);

        // Inspector bar opens for dwd_orders_d with quick actions
        fireEvent.click(await screen.findByRole('button', { name: /查看执行详情/ }));
        expect(onOpenExecution).toHaveBeenCalledWith('exec-2');

        fireEvent.click(screen.getByRole('button', { name: /从此处向后补数/ }));
        expect(onTriggerBackfill).toHaveBeenCalledWith(expect.objectContaining({
            branch: 'main',
            rootFlowIds: ['dwd_orders_d'],
            includeDownstream: true,
        }));
    });
});
