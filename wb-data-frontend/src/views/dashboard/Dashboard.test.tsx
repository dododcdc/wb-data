import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
    getWorkspaceDashboard,
    getWorkspaceSummary,
    type WorkspaceDashboardResponse,
    type WorkspaceSummaryResponse,
} from '../../api/workspace';
import { TooltipProvider } from '../../components/ui/tooltip';
import { LAST_DATASOURCE_STORAGE_KEY } from '../../constants/queryStorage';
import { useAuthStore } from '../../utils/auth';
import Dashboard from './Dashboard';

vi.mock('../../api/workspace', async (importOriginal) => {
    const actual = await importOriginal<typeof import('../../api/workspace')>();
    return {
        ...actual,
        getWorkspaceSummary: vi.fn(),
        getWorkspaceDashboard: vi.fn(),
    };
});

const getWorkspaceSummaryMock = vi.mocked(getWorkspaceSummary);
const getWorkspaceDashboardMock = vi.mocked(getWorkspaceDashboard);

function LocationProbe() {
    const location = useLocation();
    return <div data-testid="location-probe">{`${location.pathname}${location.search}`}</div>;
}

function renderDashboard() {
    const queryClient = new QueryClient({
        defaultOptions: {
            queries: {
                retry: false,
            },
        },
    });
    return render(
        <QueryClientProvider client={queryClient}>
            <TooltipProvider>
                <MemoryRouter initialEntries={['/']}>
                    <Routes>
                        <Route path="/" element={<Dashboard />} />
                        <Route path="*" element={<LocationProbe />} />
                    </Routes>
                </MemoryRouter>
            </TooltipProvider>
        </QueryClientProvider>,
    );
}

function buildFullSummary(overrides: Partial<WorkspaceSummaryResponse> = {}): WorkspaceSummaryResponse {
    return {
        groupId: 1,
        groupName: '电商核心数仓',
        role: 'GROUP_ADMIN',
        onboarding: false,
        datasources: {
            total: 4,
            enabledCount: 4,
            byType: [
                { type: 'MYSQL', count: 2 },
                { type: 'HIVE', count: 1 },
                { type: 'CLICKHOUSE', count: 1 },
            ],
            items: [
                {
                    id: 101,
                    name: 'prod_order_mysql',
                    type: 'MYSQL',
                    description: '交易核心库',
                    databaseName: 'order_db',
                    status: 'ENABLED',
                },
                {
                    id: 102,
                    name: 'dwh_hive_prod',
                    type: 'HIVE',
                    description: '数仓明晰层',
                    databaseName: 'dwd',
                    status: 'ENABLED',
                },
            ],
        },
        offline: {
            repoInitialized: true,
            branch: 'main',
            workingTreeBranch: 'main',
            availableBranches: ['main'],
            dirty: false,
            ahead: false,
            hasRemote: true,
            hasUpstream: true,
            headCommitId: 'abcdef123456',
            headCommitMessage: 'chore: sync etl',
            headCommitAt: new Date(Date.now() - 12 * 60_000).toISOString(),
            flowCount: 42,
            scheduledFlowCount: 36,
            dirtyFlowCount: 0,
            recentFlows: [],
        },
        operations: {
            available: true,
            errorMessage: null,
            selectedBranch: 'main',
            branchSynced: true,
            availableBranches: ['main'],
            counts: {
                total: 24,
                success: 20,
                failed: 2,
                active: 2,
                stopped: 0,
            },
            attentionExecutions: [],
            recentExecutions: [],
        },
        parameters: { activeCount: 6 },
        gitSync: {
            configured: true,
            enabledCount: 1,
            latestBranch: 'main',
            latestStatus: 'SUCCESS',
            latestSyncAt: new Date(Date.now() - 5 * 60_000).toISOString(),
            latestMessage: 'ok',
        },
        members: { totalCount: 5 },
        ...overrides,
    };
}

function buildFullDashboard(overrides: Partial<WorkspaceDashboardResponse> = {}): WorkspaceDashboardResponse {
    return {
        groupId: 1,
        groupName: '电商核心数仓',
        range: '14d',
        selectedBranch: 'main',
        workingTreeBranch: 'main',
        availableBranches: ['main', 'feat/q4-cohort'],
        branchSynced: true,
        operationsAvailable: true,
        operationsErrorMessage: null,
        kpi: {
            successRate: 97.4,
            successRateDelta: 1.8,
            failedCount: 33,
            totalExecutions: 1284,
            avgDailyExecutions: 91.7,
            activeCount: 2,
            p95DurationMs: 268000,
            avgDurationMs: 112000,
            p95DurationDeltaMs: -18000,
            enabledDataSourceCount: 12,
            scheduledFlowCount: 36,
            rateSparkline: [96.2, 97.0, 95.1, 98.2, 97.4],
            execSparkline: [84, 92, 95, 88, 96],
            p95Sparkline: [290000, 285000, 276000, 270000, 268000],
        },
        dailyTrend: [
            {
                date: '2026-11-24',
                label: '11-24',
                total: 90,
                success: 86,
                failed: 3,
                stopped: 1,
                successRate: 95.6,
            },
            {
                date: '2026-11-25',
                label: '11-25',
                total: 102,
                success: 100,
                failed: 2,
                stopped: 0,
                successRate: 98.0,
            },
        ],
        scheduleDistribution: {
            scheduledFlowCount: 36,
            totalFlowCount: 42,
            peakHour: 2,
            peakCount: 14,
            hourlyCounts: [
                2, 4, 14, 3, 2, 1, 2, 1, 1, 1, 0, 0,
                1, 0, 0, 0, 1, 1, 0, 0, 1, 0, 1, 0,
            ],
            periods: {
                daily: 22,
                hourly: 8,
                weekly: 4,
                other: 2,
                manual: 6,
            },
        },
        durationRanking: [
            {
                flowId: 'dwd_trade_detail_di',
                p50DurationMs: 125000,
                p95DurationMs: 312000,
                deltaPercent: 24.5,
                degraded: true,
                runCount: 14,
            },
            {
                flowId: 'ods_order_pay_sync',
                p50DurationMs: 42000,
                p95DurationMs: 95000,
                deltaPercent: -8.2,
                degraded: false,
                runCount: 14,
            },
        ],
        datasourceUsage: {
            totalCount: 14,
            enabledCount: 12,
            byType: [
                { type: 'MYSQL', count: 6 },
                { type: 'HIVE', count: 4 },
                { type: 'CLICKHOUSE', count: 2 },
            ],
            topItems: [
                {
                    id: 101,
                    name: 'prod_order_mysql',
                    type: 'MYSQL',
                    offlineRefCount: 28,
                    queryCount: 164,
                    totalUsage: 192,
                },
                {
                    id: 102,
                    name: 'dwh_hive_prod',
                    type: 'HIVE',
                    offlineRefCount: 32,
                    queryCount: 48,
                    totalUsage: 80,
                },
            ],
        },
        ...overrides,
    };
}

describe('Dashboard', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        localStorage.clear();
        useAuthStore.setState({
            token: 'test-token',
            userInfo: { id: 10, username: 'linchen', displayName: '林晨', systemRole: 'USER' },
            systemAdmin: false,
            currentGroup: { id: 1, name: '电商核心数仓', description: '', role: 'GROUP_ADMIN' },
            accessibleGroups: [{ id: 1, name: '电商核心数仓', description: '', role: 'GROUP_ADMIN' }],
            permissions: [
                'datasource.read',
                'datasource.write',
                'query.use',
                'query.export',
                'offline.read',
                'offline.write',
                'parameter.read',
                'member.read',
                'group.settings',
            ],
            contextLoaded: true,
        });
    });

    afterEach(() => {
        cleanup();
    });

    it('renders workspace dashboard KPIs, charts, and omits navbar action buttons from header', async () => {
        getWorkspaceSummaryMock.mockResolvedValue(buildFullSummary());
        getWorkspaceDashboardMock.mockResolvedValue(buildFullDashboard());

        renderDashboard();

        expect(await screen.findByRole('heading', { name: '电商核心数仓' })).toBeTruthy();

        // User decision: Header must not duplicate navbar entry buttons.
        expect(screen.queryByRole('button', { name: '新建 SQL 查询' })).toBeNull();
        expect(screen.queryByRole('button', { name: '进入离线开发' })).toBeNull();
        expect(screen.queryByRole('link', { name: '新建 SQL 查询' })).toBeNull();
        expect(screen.queryByRole('link', { name: '进入离线开发' })).toBeNull();

        // All 4 KPI cards & 4 chart panels
        expect(screen.getByText('97.4%')).toBeTruthy();
        expect(screen.getByText('1,284')).toBeTruthy();
        expect(screen.getByText('4m 28s')).toBeTruthy();
        expect(screen.getByText('12 / 36')).toBeTruthy();

        expect(screen.getByRole('heading', { name: '任务运行趋势' })).toBeTruthy();
        expect(screen.getByRole('heading', { name: '任务调度分布' })).toBeTruthy();
        expect(screen.getByRole('heading', { name: '任务耗时排行（P95）' })).toBeTruthy();
        expect(screen.getByRole('heading', { name: '数据源使用热度' })).toBeTruthy();

        expect(screen.getByText('dwd_trade_detail_di')).toBeTruthy();
        expect(screen.getByText('+24.5%')).toBeTruthy();
        expect(screen.getByText('prod_order_mysql')).toBeTruthy();
        expect(screen.getByText('192')).toBeTruthy();
    });

    it('supports range switching, branch switching with unsynced fallback, interactive bars, and chart/table toggles', async () => {
        getWorkspaceSummaryMock.mockResolvedValue(buildFullSummary());
        getWorkspaceDashboardMock.mockImplementation(async (_groupId, branch, range) => {
            if (branch === 'feat/q4-cohort') {
                return buildFullDashboard({
                    range: range ?? '14d',
                    selectedBranch: 'feat/q4-cohort',
                    branchSynced: false,
                    dailyTrend: [],
                    durationRanking: [],
                    kpi: {
                        ...buildFullDashboard().kpi,
                        successRate: null,
                        successRateDelta: null,
                        totalExecutions: 0,
                        p95DurationMs: null,
                    },
                });
            }
            return buildFullDashboard({ range: range ?? '14d' });
        });

        renderDashboard();

        expect(await screen.findByText('97.4%')).toBeTruthy();

        // Click daily bar for 11-24 to update readout
        fireEvent.click(screen.getByRole('button', { name: /11-24 执行 90 次/ }));
        expect(screen.getByText(/11-24 · 共 90 次执行/)).toBeTruthy();

        // Click 03:00 hour bar to update Cron readout
        fireEvent.click(screen.getByRole('button', { name: /03:00 计划触发 3 个任务/ }));
        expect(screen.getByText(/03:00–04:00 计划触发 3 个任务/)).toBeTruthy();

        // Toggle trend / duration / datasource panels between 图表 and 数据表
        const trendTablist = screen.getByRole('tablist', { name: '任务运行趋势视图切换' });
        fireEvent.click(within(trendTablist).getByRole('tab', { name: '数据表' }));
        expect(screen.getByRole('table', { name: '每日任务执行统计数据表' })).toBeTruthy();
        fireEvent.click(within(trendTablist).getByRole('tab', { name: '图表' }));

        const rankTablist = screen.getByRole('tablist', { name: '任务耗时视图切换' });
        fireEvent.click(within(rankTablist).getByRole('tab', { name: '数据表' }));
        expect(screen.getByRole('table', { name: '任务耗时排行数据表' })).toBeTruthy();

        const dsTablist = screen.getByRole('tablist', { name: '数据源热度视图切换' });
        fireEvent.click(within(dsTablist).getByRole('tab', { name: '数据表' }));
        expect(screen.getByRole('table', { name: '数据源使用热度数据表' })).toBeTruthy();

        // Switch range -> 30d & 7d
        fireEvent.click(screen.getByRole('button', { name: '近 30 天' }));
        await waitFor(() => {
            expect(getWorkspaceDashboardMock).toHaveBeenCalledWith(1, undefined, '30d');
        });
        fireEvent.click(screen.getByRole('button', { name: '近 7 天' }));
        await waitFor(() => {
            expect(getWorkspaceDashboardMock).toHaveBeenCalledWith(1, undefined, '7d');
        });

        // Switch branch to unsynced feat/q4-cohort and switch back to main
        fireEvent.click(screen.getByRole('button', { name: 'feat/q4-cohort' }));
        expect(await screen.findByText('feat/q4-cohort 分支尚未启用 Kestra 同步')).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: '切换到 main 分支' }));
        await waitFor(() => {
            expect(getWorkspaceDashboardMock).toHaveBeenCalledWith(1, 'main', '7d');
        });
    });

    it('renders onboarding checklist and auto-checks step 1 when datasource exists', async () => {
        getWorkspaceSummaryMock.mockResolvedValue(
            buildFullSummary({
                groupName: '新业务分析组',
                onboarding: true,
                datasources: {
                    total: 1,
                    enabledCount: 1,
                    byType: [{ type: 'MYSQL', count: 1 }],
                    items: [
                        {
                            id: 101,
                            name: 'prod_order_mysql',
                            type: 'MYSQL',
                            description: null,
                            databaseName: 'order_db',
                            status: 'ENABLED',
                        },
                    ],
                },
                offline: {
                    repoInitialized: true,
                    branch: 'main',
                    workingTreeBranch: 'main',
                    availableBranches: ['main'],
                    dirty: false,
                    ahead: false,
                    hasRemote: false,
                    hasUpstream: false,
                    headCommitId: null,
                    headCommitMessage: null,
                    headCommitAt: null,
                    flowCount: 0,
                    scheduledFlowCount: 0,
                    dirtyFlowCount: 0,
                    recentFlows: [],
                },
                operations: {
                    available: true,
                    errorMessage: null,
                    selectedBranch: 'main',
                    branchSynced: true,
                    availableBranches: ['main'],
                    counts: { total: 0, success: 0, failed: 0, active: 0, stopped: 0 },
                    attentionExecutions: [],
                    recentExecutions: [],
                },
            }),
        );

        renderDashboard();

        expect(await screen.findByText('启动工作区：3 步完成首条任务链路')).toBeTruthy();
        expect(screen.getByText('已完成 1 / 3')).toBeTruthy();
        expect(screen.getByText('当前推荐')).toBeTruthy();
        expect(screen.getByRole('button', { name: '打开自助查询' })).toBeTruthy();
    });

    it('renders query-only home with type filter chips when offline permission is absent', async () => {
        localStorage.setItem(LAST_DATASOURCE_STORAGE_KEY, '101');
        useAuthStore.setState({
            permissions: ['datasource.read', 'query.use', 'query.export'],
        });
        getWorkspaceSummaryMock.mockResolvedValue(
            buildFullSummary({
                role: 'ANALYST',
                offline: null,
                operations: null,
                parameters: null,
                gitSync: null,
                members: null,
            }),
        );

        renderDashboard();

        expect(await screen.findByRole('heading', { name: '可查数据源' })).toBeTruthy();
        expect(screen.queryByRole('heading', { name: '任务运行趋势' })).toBeNull();

        const table = screen.getByRole('table', { name: '项目组可查数据源列表' });
        expect(within(table).getByText('prod_order_mysql')).toBeTruthy();
        expect(within(table).getByText('dwh_hive_prod')).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: 'Hive' }));
        expect(within(table).queryByText('prod_order_mysql')).toBeNull();
        expect(within(table).getByText('dwh_hive_prod')).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: '进入查询' }));
        expect((await screen.findByTestId('location-probe')).textContent).toBe('/query');
        expect(localStorage.getItem(LAST_DATASOURCE_STORAGE_KEY)).toBe('102');
    });

    it('renders appropriate no-group state for regular user vs system admin', async () => {
        useAuthStore.setState({
            currentGroup: null,
            accessibleGroups: [],
            permissions: [],
            systemAdmin: false,
            contextLoaded: true,
        });
        const firstRender = renderDashboard();
        expect(await screen.findByText('尚未加入任何项目组')).toBeTruthy();
        expect(screen.queryByRole('link', { name: /数据源/ })).toBeNull();
        firstRender.unmount();

        useAuthStore.setState({
            systemAdmin: true,
            currentGroup: null,
            contextLoaded: true,
        });
        renderDashboard();
        expect(await screen.findByRole('heading', { name: '系统管理工作台' })).toBeTruthy();
        expect(screen.getByRole('link', { name: /项目组管理/ }).getAttribute('href')).toBe('/groups');
        expect(screen.getByRole('link', { name: /用户管理/ }).getAttribute('href')).toBe('/users');
    });

    it('degrades only execution metrics when Kestra is unavailable while keeping schedule & datasource stats', async () => {
        getWorkspaceSummaryMock.mockResolvedValue(buildFullSummary());
        getWorkspaceDashboardMock.mockResolvedValue(
            buildFullDashboard({
                operationsAvailable: false,
                operationsErrorMessage: '无法获取 Kestra 执行统计，请检查调度服务连接后重试',
                branchSynced: false,
                dailyTrend: [],
                durationRanking: [],
                kpi: {
                    ...buildFullDashboard().kpi,
                    successRate: null,
                    successRateDelta: null,
                    failedCount: 0,
                    totalExecutions: 0,
                    avgDailyExecutions: 0,
                    activeCount: 0,
                    p95DurationMs: null,
                    avgDurationMs: null,
                    p95DurationDeltaMs: null,
                    rateSparkline: [],
                    execSparkline: [],
                    p95Sparkline: [],
                },
            }),
        );

        renderDashboard();

        expect(await screen.findByText('无法获取任务运行趋势')).toBeTruthy();
        expect(screen.getByText('无法获取 Kestra 执行统计，请检查调度服务连接后重试')).toBeTruthy();
        expect(screen.getByText('12 / 36')).toBeTruthy();
        expect(screen.getByText('prod_order_mysql')).toBeTruthy();
        expect(screen.getByRole('heading', { name: '任务调度分布' })).toBeTruthy();
    });

    it('marks onboarding step 3 done when any branch has indexed flows (SIM-023)', async () => {
        getWorkspaceSummaryMock.mockResolvedValue(buildFullSummary({
            onboarding: true,
            offline: {
                ...buildFullSummary().offline!,
                flowCount: 0,
                anyBranchFlowCount: 1,
            },
        }));
        renderDashboard();

        expect(await screen.findByText('查看离线任务')).toBeTruthy();
        expect(screen.getByText('已完成 2 / 3')).toBeTruthy();
        expect(screen.getAllByText('已完成')).toHaveLength(2);
    });
});
