import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import type { ReactNode } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const apiMocks = vi.hoisted(() => ({
    listCatalogTables: vi.fn(),
    getCatalogTableDetail: vi.fn(),
    getDataSourcePage: vi.fn(),
    getGitSyncConfigs: vi.fn(),
    createBackfillBatch: vi.fn(),
}));

vi.mock('../../api/catalog', async () => {
    const actual = await vi.importActual<typeof import('../../api/catalog')>('../../api/catalog');
    return {
        ...actual,
        listCatalogTables: apiMocks.listCatalogTables,
        getCatalogTableDetail: apiMocks.getCatalogTableDetail,
    };
});

vi.mock('../../api/datasource', () => ({
    getDataSourcePage: apiMocks.getDataSourcePage,
}));

vi.mock('../../api/gitSettings', () => ({
    getGitSyncConfigs: apiMocks.getGitSyncConfigs,
}));

vi.mock('../../api/backfill', () => ({
    createBackfillBatch: apiMocks.createBackfillBatch,
    listBackfillCandidates: vi.fn().mockResolvedValue([]),
    previewBackfill: vi.fn().mockResolvedValue({
        items: [],
        nodes: [],
        edges: [],
        warnings: [],
        timezone: 'Asia/Shanghai',
    }),
}));

vi.mock('@xyflow/react', () => ({
    ReactFlowProvider: ({ children }: { children: ReactNode }) => <div>{children}</div>,
    ReactFlow: ({
        nodes,
        nodeTypes,
    }: {
        nodes: Array<{ id: string; type?: string; data: Record<string, unknown> }>;
        nodeTypes?: Record<string, React.ComponentType<{ data: Record<string, unknown> }>>;
    }) => (
        <div data-testid="catalog-lineage-rf">
            {nodes.map((node) => {
                const Renderer = node.type ? nodeTypes?.[node.type] : undefined;
                return <div key={node.id}>{Renderer ? <Renderer data={node.data} /> : node.id}</div>;
            })}
        </div>
    ),
    Handle: () => null,
    Position: { Left: 'left', Right: 'right', Top: 'top', Bottom: 'bottom' },
    MarkerType: { ArrowClosed: 'arrowclosed' },
    BackgroundVariant: { Dots: 'dots' },
    Background: () => null,
    Controls: () => null,
    useNodesInitialized: () => true,
    useReactFlow: () => ({ fitView: vi.fn(() => Promise.resolve(true)) }),
}));

import { TooltipProvider } from '../../components/ui/tooltip';
import { useAuthStore } from '../../utils/auth';
import DataCatalogPage from './DataCatalogPage';

beforeEach(() => {
    vi.clearAllMocks();
    useAuthStore.setState({
        currentGroup: { id: 4, name: 'policy', code: 'policy', role: 'GROUP_ADMIN' },
        permissions: ['offline.read', 'offline.execute'],
        systemAdmin: true,
    } as never);

    apiMocks.getDataSourcePage.mockResolvedValue({
        records: [{ id: 20, name: 'dw-hive', type: 'HIVE' }],
        total: 1,
        current: 1,
        pages: 1,
    });

    apiMocks.listCatalogTables.mockResolvedValue({
        branch: 'main',
        scannedAt: '2026-12-27T15:00:00',
        scannedFlowCount: 4,
        allTableCount: 1,
        totalTables: 1,
        producedTables: 1,
        consumedTables: 1,
        qualityCoveredTables: 1,
        alertTables: 1,
        page: 1,
        pageSize: 20,
        records: [
            {
                tableKey: '20:dw:dwd_orders_d',
                dataSourceId: 20,
                dataSourceName: 'dw-hive',
                dataSourceType: 'HIVE',
                database: 'dw',
                table: 'dwd_orders_d',
                producerCount: 1,
                consumerCount: 2,
                qualityRuleTaskCount: 1,
                upstreamTableCount: 1,
                downstreamTableCount: 1,
                latestQualityStatus: 'WARNED',
                latestQualityAt: '2026-12-27T08:00:00',
                latestQualityExecutionId: 'exec-55',
                ownerName: 'Bob',
            },
        ],
    });

    apiMocks.getCatalogTableDetail.mockResolvedValue({
        summary: {
            tableKey: '20:dw:dwd_orders_d',
            dataSourceId: 20,
            dataSourceName: 'dw-hive',
            dataSourceType: 'HIVE',
            database: 'dw',
            table: 'dwd_orders_d',
            producerCount: 1,
            consumerCount: 1,
            qualityRuleTaskCount: 1,
            upstreamTableCount: 1,
            downstreamTableCount: 1,
            latestQualityStatus: 'WARNED',
            latestQualityAt: '2026-12-27T08:00:00',
            latestQualityExecutionId: 'exec-55',
            ownerName: 'Bob',
        },
        branch: 'main',
        producers: [
            {
                flowId: 'dwd_orders_build',
                flowPath: '_flows/dwd_orders_build/flow.yaml',
                taskId: 'sql_1',
                nodeKind: 'HIVE_SQL',
                relation: 'PRODUCER',
                hasSchedule: true,
                scheduleEnabled: true,
                schedulePeriod: 'DAILY',
                ownerName: 'Bob',
            },
        ],
        consumers: [
            {
                flowId: 'ads_sales_report',
                flowPath: '_flows/ads_sales_report/flow.yaml',
                taskId: 'sql_2',
                nodeKind: 'HIVE_SQL',
                relation: 'CONSUMER',
                hasSchedule: true,
                scheduleEnabled: true,
                schedulePeriod: 'DAILY',
                ownerName: 'Carol',
            },
        ],
        qualityTasks: [],
        lineageNodes: [
            {
                tableKey: '20:dw:ods_orders',
                dataSourceId: 20,
                dataSourceName: 'dw-hive',
                dataSourceType: 'HIVE',
                database: 'dw',
                table: 'ods_orders',
                depth: -1,
                center: false,
                latestQualityStatus: 'PASSED',
                producerCount: 1,
                consumerCount: 1,
            },
            {
                tableKey: '20:dw:dwd_orders_d',
                dataSourceId: 20,
                dataSourceName: 'dw-hive',
                dataSourceType: 'HIVE',
                database: 'dw',
                table: 'dwd_orders_d',
                depth: 0,
                center: true,
                latestQualityStatus: 'WARNED',
                producerCount: 1,
                consumerCount: 1,
            },
        ],
        lineageEdges: [
            {
                sourceKey: '20:dw:ods_orders',
                targetKey: '20:dw:dwd_orders_d',
                flowIds: ['dwd_orders_build'],
                edgeKind: 'SQL',
            },
        ],
        columns: [
            { name: 'order_id', type: 'BIGINT', size: 20, nullable: false, remarks: '订单主键', primaryKey: true },
        ],
        ddl: 'CREATE TABLE dw.dwd_orders_d (order_id BIGINT)',
        metadataError: null,
        recentQualityLogs: [],
    });
});

afterEach(() => {
    cleanup();
});

describe('DataCatalogPage', () => {
    it('lists table assets, opens detail dialog with lineage graph, tasks, and schema/DDL', async () => {
        const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });

        render(
            <QueryClientProvider client={queryClient}>
                <TooltipProvider>
                    <MemoryRouter>
                        <DataCatalogPage />
                    </MemoryRouter>
                </TooltipProvider>
            </QueryClientProvider>,
        );

        await waitFor(() => {
            expect(screen.getByText('dw.dwd_orders_d')).toBeTruthy();
        });
        expect(screen.getByText('告警放行')).toBeTruthy();

        // Open detail dialog
        fireEvent.click(screen.getByRole('button', { name: 'dw.dwd_orders_d' }));

        await waitFor(() => {
            expect(screen.getByTestId('catalog-lineage-rf')).toBeTruthy();
            expect(screen.getByText('ods_orders')).toBeTruthy();
            expect(screen.getByRole('button', { name: /发起影响面补数/ })).toBeTruthy();
        });

        // Switch to 关联节点 tab
        fireEvent.click(screen.getByRole('tab', { name: /关联节点/ }));
        expect(screen.getByText('dwd_orders_build')).toBeTruthy();
        expect(screen.getByText('ads_sales_report')).toBeTruthy();

        // Switch to 表结构与 DDL tab
        fireEvent.click(screen.getByRole('tab', { name: /表结构与 DDL/ }));
        expect(screen.getByText('order_id')).toBeTruthy();
        expect(screen.getByText('订单主键')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: /查看建表 DDL/ }));
        expect(screen.getByText(/CREATE TABLE dw\.dwd_orders_d/)).toBeTruthy();
    });

    it('shows direct lineage wording, excludes self node from tab badge, and suggests other branches with assets (SIM-008/036)', async () => {
        apiMocks.listCatalogTables.mockResolvedValueOnce({
            branch: 'main',
            availableBranches: ['main', 'feature/daily-user-stats'],
            otherBranchesWithAssets: [{ branch: 'feature/daily-user-stats', flowCount: 1 }],
            scannedAt: '2026-12-27T15:00:00',
            scannedFlowCount: 0,
            allTableCount: 0,
            totalTables: 0,
            producedTables: 0,
            consumedTables: 0,
            qualityCoveredTables: 0,
            alertTables: 0,
            page: 1,
            pageSize: 20,
            records: [],
        });
        const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
        render(
            <QueryClientProvider client={queryClient}>
                <TooltipProvider>
                    <MemoryRouter>
                        <DataCatalogPage />
                    </MemoryRouter>
                </TooltipProvider>
            </QueryClientProvider>,
        );

        expect(await screen.findByText(/feature\/daily-user-stats: 1 个任务/)).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '切换到 feature/daily-user-stats' }));

        await waitFor(() => {
            expect(apiMocks.listCatalogTables).toHaveBeenLastCalledWith(
                4,
                expect.objectContaining({ branch: 'feature/daily-user-stats' }),
            );
        });
        expect(await screen.findByText(/直接上游/)).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: 'dw.dwd_orders_d' }));
        await waitFor(() => {
            const tab = screen.getByRole('tab', { name: /表级血缘/ });
            expect(tab.textContent).toContain('1');
        });
    });
});
