import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const apiMocks = vi.hoisted(() => ({
    getMetadataDatabases: vi.fn(),
    getMetadataTables: vi.fn(),
    getMetadataColumns: vi.fn(),
    listAlertChannels: vi.fn(),
    testRunQualityCheck: vi.fn(),
}));

vi.mock('../../../api/query', () => ({
    getMetadataDatabases: apiMocks.getMetadataDatabases,
    getMetadataTables: apiMocks.getMetadataTables,
    getMetadataColumns: apiMocks.getMetadataColumns,
}));

vi.mock('../../../api/alert', async () => {
    const actual = await vi.importActual<typeof import('../../../api/alert')>('../../../api/alert');
    return {
        ...actual,
        listAlertChannels: apiMocks.listAlertChannels,
    };
});

vi.mock('../../../api/quality', async () => {
    const actual = await vi.importActual<typeof import('../../../api/quality')>('../../../api/quality');
    return {
        ...actual,
        testRunQualityCheck: apiMocks.testRunQualityCheck,
    };
});

import { createDefaultQualityConfig, serializeQualityConfig } from '../../../api/quality';
import { QualityNodePanel } from './QualityNodePanel';

beforeEach(() => {
    vi.clearAllMocks();
    apiMocks.getMetadataDatabases.mockResolvedValue(['dwd_db']);
    apiMocks.getMetadataTables.mockResolvedValue({ data: [{ name: 'dwd_orders', type: 'TABLE', remarks: '' }], total: 1, page: 1, size: 200 });
    apiMocks.getMetadataColumns.mockResolvedValue([
        { name: 'order_id', type: 'BIGINT', size: 20, nullable: false, remarks: '', primaryKey: true },
        { name: 'amount', type: 'DECIMAL', size: 10, nullable: true, remarks: '', primaryKey: false },
    ]);
    apiMocks.listAlertChannels.mockResolvedValue([
        {
            id: 9,
            groupId: 4,
            name: '数仓飞书群',
            channelType: 'FEISHU',
            endpointUrlMasked: 'https://open.feishu.cn/***',
            hasSecret: false,
            enabled: true,
            referencedRuleCount: 0,
            createdAt: null,
            updatedAt: null,
        },
    ]);
});

afterEach(() => {
    cleanup();
});

describe('QualityNodePanel', () => {
    it('adds rules, configures weak-rule alert channel, and displays test-run results', async () => {
        apiMocks.testRunQualityCheck.mockResolvedValue({
            id: null,
            executionId: null,
            flowId: 'test-run',
            taskId: 'quality_check',
            dataSourceId: 12,
            dataSourceName: 'prod-mysql',
            database: 'dwd_db',
            table: 'dwd_orders',
            whereClause: "dt = '2026-12-26'",
            overallStatus: 'WARNED',
            totalRules: 2,
            passedRules: 1,
            warnedRules: 1,
            blockedRules: 0,
            alertSent: false,
            durationMs: 38,
            createdAt: '2026-12-27T01:00:00',
            results: [
                {
                    ruleId: 'rule-1',
                    ruleName: '表行数非空',
                    ruleType: 'ROW_COUNT',
                    severity: 'BLOCK',
                    status: 'PASSED',
                    actualValue: 1200,
                    expectedText: '> 0',
                    executedSql: "SELECT COUNT(*) FROM `dwd_db`.`dwd_orders` WHERE dt = '2026-12-26'",
                    durationMs: 18,
                    errorMessage: null,
                },
                {
                    ruleId: 'rule-2',
                    ruleName: '自定义 SQL 断言',
                    ruleType: 'CUSTOM_SQL',
                    severity: 'WARN',
                    status: 'WARNED',
                    actualValue: 3,
                    expectedText: '= 0',
                    executedSql: 'SELECT COUNT(*) FROM dwd_orders WHERE amount < 0',
                    durationMs: 20,
                    errorMessage: '实际值 3 不满足期望条件 = 0',
                },
            ],
        });

        const initial = createDefaultQualityConfig();
        initial.database = 'dwd_db';
        initial.table = 'dwd_orders';
        initial.whereClause = "dt = '${bizdate}'";

        const onContentChange = vi.fn();
        const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });

        render(
            <QueryClientProvider client={queryClient}>
                <QualityNodePanel
                    groupId={4}
                    dataSourceId={12}
                    dataSourceType="MYSQL"
                    content={serializeQualityConfig(initial)}
                    onContentChange={onContentChange}
                />
            </QueryClientProvider>,
        );

        // Add custom SQL rule and toggle it to WARN so alert channels section appears
        fireEvent.click(screen.getByRole('button', { name: /自定义 SQL/ }));
        const warnButtons = screen.getAllByRole('button', { name: '弱规则·告警' });
        fireEvent.click(warnButtons[warnButtons.length - 1]);

        await waitFor(() => {
            expect(screen.getByText('弱规则告警渠道')).toBeTruthy();
            expect(screen.getByText('数仓飞书群')).toBeTruthy();
        });

        fireEvent.click(screen.getByRole('button', { name: /数仓飞书群/ }));

        // Fill detected ${bizdate} debug parameter and run check
        const paramInput = screen.getByPlaceholderText('输入 bizdate');
        fireEvent.change(paramInput, { target: { value: '2026-12-26' } });
        fireEvent.click(screen.getByRole('button', { name: /调试校验/ }));

        await waitFor(() => {
            expect(apiMocks.testRunQualityCheck).toHaveBeenCalledWith(4, expect.objectContaining({
                dataSourceId: 12,
                parameters: { bizdate: '2026-12-26' },
            }));
            expect(screen.getByText(/存在 1 条弱规则告警/)).toBeTruthy();
            expect(screen.getByText('1200')).toBeTruthy();
        });
    });

    it('inserts unified ^[param] at cursor without leading space and auto-prefills debug defaults', async () => {
        const initial = createDefaultQualityConfig();
        initial.database = 'dwd_db';
        initial.table = 'dwd_orders';
        initial.whereClause = '';

        const onContentChange = vi.fn();
        const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });

        render(
            <QueryClientProvider client={queryClient}>
                <QualityNodePanel
                    groupId={4}
                    dataSourceId={12}
                    dataSourceType="CLICKHOUSE"
                    content={serializeQualityConfig(initial)}
                    parameterDefinitions={[
                        {
                            key: 'biz_date',
                            valueSource: 'CONSTANT',
                            constantValue: '2026-12-31',
                            offsetDays: 0,
                            sortOrder: 0,
                        },
                    ]}
                    onContentChange={onContentChange}
                />
            </QueryClientProvider>,
        );

        const whereInput = screen.getByLabelText(/分区 \/ 过滤条件/) as HTMLInputElement;
        const paramBtn = screen.getByRole('button', { name: '^[biz_date]' });

        // Empty WHERE -> inserts dt = ^[biz_date] without manual quotes
        fireEvent.click(paramBtn);
        expect(whereInput.value).toBe('dt = ^[biz_date]');

        // Debug param input is automatically prefilled with bound constant value 2026-12-31
        await waitFor(() => {
            const debugInput = screen.getByPlaceholderText('输入 biz_date') as HTMLInputElement;
            expect(debugInput.value).toBe('2026-12-31');
        });

        // Cursor-aware insert inside existing text adds NO extra leading space
        fireEvent.change(whereInput, { target: { value: 'dt =  AND status = 1' } });
        whereInput.setSelectionRange(5, 5);
        fireEvent.click(paramBtn);
        expect(whereInput.value).toBe('dt = ^[biz_date] AND status = 1');

        // User editing the prefilled debug param is preserved (not overwritten)
        const debugInput = screen.getByPlaceholderText('输入 biz_date') as HTMLInputElement;
        fireEvent.change(debugInput, { target: { value: '2027-01-01' } });
        expect(debugInput.value).toBe('2027-01-01');
    });
});
