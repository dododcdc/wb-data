import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const apiMocks = vi.hoisted(() => ({
    listQualityCheckLogs: vi.fn(),
}));

vi.mock('../../api/quality', async () => {
    const actual = await vi.importActual<typeof import('../../api/quality')>('../../api/quality');
    return {
        ...actual,
        listQualityCheckLogs: apiMocks.listQualityCheckLogs,
    };
});

import { TooltipProvider } from '../../components/ui/tooltip';
import { OperationsQualityLogsPanel } from './OperationsQualityLogsPanel';

beforeEach(() => {
    vi.clearAllMocks();
});

afterEach(() => {
    cleanup();
});

describe('OperationsQualityLogsPanel', () => {
    it('renders quality check logs, opens rule detail dialog, and jumps to execution', async () => {
        apiMocks.listQualityCheckLogs.mockResolvedValue({
            records: [
                {
                    id: 11,
                    executionId: 'exec-dq-1',
                    flowId: 'dwd_orders_d',
                    taskId: 'dq_orders',
                    dataSourceId: 12,
                    dataSourceName: 'prod-mysql',
                    database: 'dwd_db',
                    table: 'dwd_orders',
                    whereClause: "dt = '2026-12-26'",
                    overallStatus: 'BLOCKED',
                    totalRules: 2,
                    passedRules: 1,
                    warnedRules: 0,
                    blockedRules: 1,
                    alertSent: false,
                    durationMs: 45,
                    createdAt: '2026-12-27T01:15:00',
                    results: [
                        {
                            ruleId: 'r1',
                            ruleName: '主键唯一性检查',
                            ruleType: 'UNIQUE_CHECK',
                            severity: 'BLOCK',
                            status: 'BLOCKED',
                            actualValue: 4,
                            expectedText: '= 0',
                            executedSql: 'SELECT COALESCE(SUM(cnt - 1), 0) FROM ...',
                            durationMs: 25,
                            errorMessage: '实际值 4 不满足期望条件 = 0',
                        },
                    ],
                },
            ],
            total: 1,
            page: 1,
            pageSize: 20,
        });

        const onOpenExecution = vi.fn();
        const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });

        render(
            <TooltipProvider>
                <QueryClientProvider client={queryClient}>
                    <OperationsQualityLogsPanel groupId={4} onOpenExecution={onOpenExecution} />
                </QueryClientProvider>
            </TooltipProvider>,
        );

        await waitFor(() => {
            expect(screen.getByText('dwd_orders_d')).toBeTruthy();
            expect(screen.getByText('阻断失败')).toBeTruthy();
        });

        fireEvent.click(screen.getByRole('button', { name: 'dwd_orders_d' }));
        await waitFor(() => {
            expect(screen.getByText('主键唯一性检查')).toBeTruthy();
            expect(screen.getByText('实际值 4 不满足期望条件 = 0')).toBeTruthy();
        });

        fireEvent.click(screen.getByRole('button', { name: /打开执行详情/ }));
        expect(onOpenExecution).toHaveBeenCalledWith('exec-dq-1');
    });
});
