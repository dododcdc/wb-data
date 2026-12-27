import type { ComponentProps } from 'react';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { getOfflineExecutionLogs } from '../../../api/offline';
import { TooltipProvider } from '../../../components/ui/tooltip';
import { useAuthStore } from '../../../utils/auth';
import { OfflineExecutionDialog } from './OfflineExecutionDialog';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        getOfflineExecutionLogs: vi.fn(),
    };
});

vi.mock('react-virtuoso', () => ({
    Virtuoso: ({ data, itemContent }: {
        data: unknown[];
        itemContent: (index: number, item: unknown) => React.ReactNode;
    }) => (
        <div>{data.map((item, index) => <div key={index}>{itemContent(index, item)}</div>)}</div>
    ),
}));

const getOfflineExecutionLogsMock = vi.mocked(getOfflineExecutionLogs);

const execution = {
    executionId: 'exec-1',
    flowPath: '_flows/example/flow.yaml',
    displayName: 'debug-1',
    requestedBy: 1,
    mode: 'DEBUG',
    status: 'SUCCESS',
    triggerType: 'MANUAL',
    startDate: '2026-09-13T04:48:06Z',
    endDate: '2026-09-13T04:48:06.109Z',
    durationMs: 109,
    sourceRevision: 'abc',
};

const detail = {
    executionId: 'exec-1',
    mode: 'DEBUG',
    flowPath: '_flows/example/flow.yaml',
    requestedBy: 1,
    branch: 'feature/policy-review',
    sourceRevision: 'abc',
    status: 'SUCCESS',
    createdAt: '2026-09-13T04:48:06Z',
    startDate: '2026-09-13T04:48:06Z',
    endDate: '2026-09-13T04:48:06.109Z',
    taskRuns: [
        {
            taskId: 'flow_dag',
            status: 'SUCCESS',
            startDate: '2026-09-13T04:48:06Z',
            endDate: '2026-09-13T04:48:06.109Z',
            durationMs: 109,
        },
        {
            taskId: 'sql_node_1',
            status: 'SUCCESS',
            startDate: '2026-09-13T04:48:06Z',
            endDate: '2026-09-13T04:48:06.109Z',
            durationMs: 109,
        },
        {
            taskId: 'transfer_node_2',
            status: 'SUCCESS',
            startDate: '2026-09-13T04:48:06Z',
            endDate: '2026-09-13T04:48:06.109Z',
            durationMs: 88,
        },
    ],
    parameterResolutionStatus: 'NONE' as const,
    parameters: [],
};

function renderDialog(
    overrides: Partial<ComponentProps<typeof OfflineExecutionDialog>> = {},
) {
    return render(
        <TooltipProvider>
            <OfflineExecutionDialog
                open
                executions={[execution]}
                loading={false}
                detail={detail}
                detailLoading={false}
                activeExecutionId="exec-1"
                actionPending={null}
                requestedByFilter={null}
                currentUserId={1}
                onOpenChange={vi.fn()}
                onRefresh={vi.fn()}
                onSelectExecution={vi.fn()}
                onStopAll={vi.fn()}
                onRequestedByFilterChange={vi.fn()}
                {...overrides}
            />
        </TooltipProvider>,
    );
}

describe('OfflineExecutionDialog', () => {
    const originalInnerWidth = window.innerWidth;

    beforeEach(() => {
        Object.defineProperty(window, 'innerWidth', {
            configurable: true,
            writable: true,
            value: 1440,
        });
        useAuthStore.setState({
            token: 'token',
            userInfo: { id: 1, username: 'alice', displayName: 'Alice', systemRole: 'USER' },
            systemAdmin: false,
            currentGroup: { id: 4, name: 'policy', description: '', role: 'DEVELOPER' },
            accessibleGroups: [{ id: 4, name: 'policy', description: '', role: 'DEVELOPER' }],
            permissions: ['offline.read'],
            contextLoaded: true,
        });
        getOfflineExecutionLogsMock.mockResolvedValue([
            {
                timestamp: '2026-09-13T04:48:06Z',
                taskId: 'sql_node_1',
                level: 'INFO',
                message: 'select 1 done',
            },
        ]);
    });

    afterEach(() => {
        Object.defineProperty(window, 'innerWidth', {
            configurable: true,
            writable: true,
            value: originalInnerWidth,
        });
        cleanup();
        vi.clearAllMocks();
    });

    it('renders history controls in left sidebar and supports manual collapse and expand', () => {
        renderDialog();

        expect(screen.getByText('共 1 条')).toBeTruthy();
        expect(screen.getByLabelText('按用户筛选')).toBeTruthy();
        expect(screen.queryByRole('button', { name: '展开执行历史' })).toBeNull();

        fireEvent.click(screen.getByRole('button', { name: '收起执行历史' }));
        expect(screen.queryByText('共 1 条')).toBeNull();
        expect(screen.getByRole('button', { name: '展开执行历史' }).textContent).toContain('历史(1)');

        fireEvent.click(screen.getByRole('button', { name: '展开执行历史' }));
        expect(screen.getByText('共 1 条')).toBeTruthy();
    });

    it('collapses sidebar by default on narrow viewports and opens it as a drawer', () => {
        Object.defineProperty(window, 'innerWidth', {
            configurable: true,
            writable: true,
            value: 800,
        });
        renderDialog();

        expect(screen.queryByText('共 1 条')).toBeNull();
        fireEvent.click(screen.getByRole('button', { name: '展开执行历史' }));
        expect(screen.getByText('共 1 条')).toBeTruthy();
    });

    it('auto-collapses sidebar when opening task logs and restores previous open state on back', async () => {
        renderDialog();

        expect(screen.getByText('共 1 条')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '查看 sql_node_1 日志' }));

        expect(screen.queryByText('共 1 条')).toBeNull();
        expect(screen.getByRole('button', { name: '展开执行历史' })).toBeTruthy();
        expect(screen.getByRole('button', { name: '返回执行详情' })).toBeTruthy();

        await waitFor(() => expect(screen.getByText('select 1 done')).toBeTruthy());
        expect(getOfflineExecutionLogsMock).toHaveBeenCalledWith(4, 'exec-1', 'sql_node_1');
        expect(document.querySelector('.log-viewer--no-task')).toBeTruthy();

        const extLink = screen.getByRole('link', { name: '完整详情页' });
        expect(extLink.getAttribute('href')).toBe('/offline/executions/exec-1?taskId=sql_node_1');
        expect(extLink.getAttribute('target')).toBe('_blank');
        expect(extLink.getAttribute('rel')).toBe('noopener noreferrer');

        fireEvent.click(screen.getByRole('button', { name: '返回执行详情' }));
        expect(screen.getByText('节点执行详情')).toBeTruthy();
        expect(screen.getByText('共 1 条')).toBeTruthy();
    });

    it('keeps sidebar collapsed on back if it was manually collapsed before entering logs', async () => {
        renderDialog();

        fireEvent.click(screen.getByRole('button', { name: '收起执行历史' }));
        expect(screen.queryByText('共 1 条')).toBeNull();

        fireEvent.click(screen.getByRole('button', { name: '查看 sql_node_1 日志' }));
        await waitFor(() => expect(screen.getByText('select 1 done')).toBeTruthy());

        fireEvent.click(screen.getByRole('button', { name: '返回执行详情' }));
        expect(screen.getByText('节点执行详情')).toBeTruthy();
        expect(screen.queryByText('共 1 条')).toBeNull();
    });

    it('opens all logs with undefined taskId and shows task column with orchestration label', async () => {
        getOfflineExecutionLogsMock.mockResolvedValue([
            {
                timestamp: '2026-09-13T04:48:06Z',
                taskId: null,
                level: 'ERROR',
                message: 'transfer callback missing',
            },
            {
                timestamp: '2026-09-13T04:48:07Z',
                taskId: 'flow_dag',
                level: 'INFO',
                message: 'dag finished',
            },
            {
                timestamp: '2026-09-13T04:48:08Z',
                taskId: 'parallel_1',
                level: 'INFO',
                message: 'parallel finished',
            },
        ]);
        renderDialog();

        const detailExtLink = screen.getByRole('link', { name: '完整详情页' });
        expect(detailExtLink.getAttribute('href')).toBe('/offline/executions/exec-1');
        expect(detailExtLink.getAttribute('target')).toBe('_blank');
        expect(detailExtLink.getAttribute('rel')).toBe('noopener noreferrer');

        fireEvent.click(screen.getByRole('button', { name: '查看全部日志' }));
        await waitFor(() => expect(screen.getByText('transfer callback missing')).toBeTruthy());

        expect(getOfflineExecutionLogsMock).toHaveBeenCalledWith(4, 'exec-1', undefined);
        expect(document.querySelector('.log-viewer--no-task')).toBeNull();
        expect(screen.getAllByText('编排层')).toHaveLength(3);
        expect(screen.queryByText('flow_dag')).toBeNull();
        expect(screen.queryByText('parallel_1')).toBeNull();
        expect(screen.getByRole('link', { name: '完整详情页' }).getAttribute('href')).toBe('/offline/executions/exec-1');
        expect(screen.getByRole('link', { name: '完整详情页' }).getAttribute('rel')).toBe('noopener noreferrer');
    });

    it('switches scope inside log panel dropdown between all logs and business nodes', async () => {
        renderDialog();

        fireEvent.click(screen.getByRole('button', { name: '查看 sql_node_1 日志' }));
        await waitFor(() => expect(screen.getByText('select 1 done')).toBeTruthy());

        fireEvent.click(screen.getByRole('combobox', { name: '日志范围' }));
        expect(screen.queryByRole('option', { name: /flow_dag/ })).toBeNull();
        fireEvent.click(screen.getByRole('option', { name: '全部日志（含编排层）' }));

        await waitFor(() => expect(getOfflineExecutionLogsMock).toHaveBeenLastCalledWith(4, 'exec-1', undefined));
        expect(document.querySelector('.log-viewer--no-task')).toBeNull();
        expect(screen.getByRole('link', { name: '完整详情页' }).getAttribute('href')).toBe('/offline/executions/exec-1');
    });

    it('guides user to all logs when a single node has no logs', async () => {
        getOfflineExecutionLogsMock
            .mockResolvedValueOnce([])
            .mockResolvedValueOnce([
                { timestamp: '2026-09-13T04:48:06Z', taskId: null, level: 'ERROR', message: 'boot failed' },
            ]);
        renderDialog();

        fireEvent.click(screen.getByRole('button', { name: '查看 sql_node_1 日志' }));
        await waitFor(() => expect(screen.getByText('当前节点暂无日志')).toBeTruthy());

        fireEvent.click(screen.getByRole('button', { name: '查看全部日志' }));
        await waitFor(() => expect(screen.getByText('boot failed')).toBeTruthy());
        expect(getOfflineExecutionLogsMock).toHaveBeenLastCalledWith(4, 'exec-1', undefined);
    });

    it('shows filtered-empty log state and resets filters', async () => {
        renderDialog();

        fireEvent.click(screen.getByRole('button', { name: '查看 sql_node_1 日志' }));
        await waitFor(() => expect(screen.getByText('select 1 done')).toBeTruthy());

        fireEvent.click(screen.getByRole('button', { name: 'ERROR 0' }));
        expect(screen.getByText('当前筛选条件下暂无匹配日志')).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: '重置筛选' }));
        expect(screen.getByText('select 1 done')).toBeTruthy();
    });

    it('renders failure banner with backend errorSummary, exitCode, and jumps to failed node logs', async () => {
        const failedDetail = {
            ...detail,
            status: 'FAILED',
            errorSummary: 'Missing internal base URL',
            taskRuns: [
                {
                    taskId: 'transfer_node_2',
                    status: 'FAILED',
                    startDate: '2026-09-13T04:48:06Z',
                    endDate: '2026-09-13T04:48:07Z',
                    durationMs: 911,
                    exitCode: 2,
                    errorMessage: 'callback parameter not set',
                },
            ],
        };
        renderDialog({ detail: failedDetail });

        expect(screen.getByText('任务执行失败：节点「transfer_node_2」执行失败')).toBeTruthy();
        expect(screen.getByText('退出码 2')).toBeTruthy();
        expect(screen.getByText('Missing internal base URL')).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: '查看失败日志' }));
        await waitFor(() => expect(getOfflineExecutionLogsMock).toHaveBeenCalledWith(4, 'exec-1', 'transfer_node_2'));
    });

    it('falls back cleanly when new failure fields are null or omitted', () => {
        const failedDetail = {
            ...detail,
            status: 'FAILED',
            errorSummary: null,
            taskRuns: [
                {
                    taskId: 'sql_node_1',
                    status: 'FAILED',
                    startDate: '2026-09-13T04:48:06Z',
                    endDate: '2026-09-13T04:48:07Z',
                },
                {
                    taskId: 'transfer_node_2',
                    status: 'FAILED',
                    startDate: '2026-09-13T04:48:06Z',
                    endDate: '2026-09-13T04:48:07Z',
                },
            ],
        };
        renderDialog({ detail: failedDetail });

        expect(screen.getByText('任务执行失败：节点「sql_node_1」等共 2 个节点失败')).toBeTruthy();
        expect(screen.queryByText(/退出码/)).toBeNull();
        expect(screen.getByRole('button', { name: '查看失败日志' })).toBeTruthy();
    });

    it('guides failed execution with zero business nodes directly to all logs', async () => {
        const failedEmptyDetail = {
            ...detail,
            status: 'FAILED',
            taskRuns: [
                {
                    taskId: 'flow_dag',
                    status: 'FAILED',
                    startDate: '2026-09-13T04:48:06Z',
                    endDate: '2026-09-13T04:48:07Z',
                },
            ],
        };
        renderDialog({ detail: failedEmptyDetail });

        expect(screen.getByText('任务执行失败')).toBeTruthy();
        expect(screen.getByText('暂无业务节点执行记录')).toBeTruthy();

        const allLogButtons = screen.getAllByRole('button', { name: '查看全部日志' });
        fireEvent.click(allLogButtons[allLogButtons.length - 1]);
        await waitFor(() => expect(getOfflineExecutionLogsMock).toHaveBeenCalledWith(4, 'exec-1', undefined));
    });

    it('renders node details before collapsed parameters with manual override count', () => {
        const detailWithParams = {
            ...detail,
            parameters: [
                { key: 'bizDate', dataType: 'STRING' as const, value: '20260913', source: 'MANUAL_OVERRIDE' as const },
                { key: 'env', dataType: 'STRING' as const, value: 'dev', source: 'CONSTANT' as const },
            ],
        };
        renderDialog({ detail: detailWithParams });

        const nodesHeading = screen.getByText('节点执行详情');
        const paramsToggle = screen.getByRole('button', { name: /执行参数（2 个）/ });
        expect(nodesHeading.compareDocumentPosition(paramsToggle) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
        expect(paramsToggle.getAttribute('aria-expanded')).toBe('false');
        expect(screen.getByText('含 1 个手动覆盖')).toBeTruthy();
        expect(screen.queryByRole('table', { name: '执行参数快照' })).toBeNull();

        fireEvent.click(paramsToggle);
        expect(paramsToggle.getAttribute('aria-expanded')).toBe('true');
        expect(screen.getByRole('table', { name: '执行参数快照' })).toBeTruthy();
    });

    it('does not render parameters section when parameters are empty', () => {
        renderDialog({ detail: { ...detail, parameters: [] } });
        expect(screen.queryByText(/执行参数/)).toBeNull();
    });

    it('keeps user filter accessible when filtered execution list is empty', () => {
        const onRequestedByFilterChange = vi.fn();
        renderDialog({
            executions: [],
            detail: null,
            activeExecutionId: null,
            requestedByFilter: 1,
            onRequestedByFilterChange,
        });

        expect(screen.getByLabelText('按用户筛选')).toBeTruthy();
        const resetButtons = screen.getAllByRole('button', { name: '查看全部用户' });
        fireEvent.click(resetButtons[0]);
        expect(onRequestedByFilterChange).toHaveBeenCalledWith(null);
    });

    it('renders inline retry for detail error and log error', async () => {
        const onRetryDetail = vi.fn();
        const { unmount } = renderDialog({
            detail: null,
            detailError: '详情接口异常',
            onRetryDetail,
        });

        expect(screen.getByText('详情接口异常')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '重试' }));
        expect(onRetryDetail).toHaveBeenCalledTimes(1);
        unmount();

        getOfflineExecutionLogsMock
            .mockRejectedValueOnce(new Error('日志服务超时'))
            .mockResolvedValueOnce([
                { timestamp: '2026-09-13T04:48:06Z', taskId: 'sql_node_1', level: 'INFO', message: 'recovered' },
            ]);
        renderDialog();
        fireEvent.click(screen.getByRole('button', { name: '查看 sql_node_1 日志' }));
        await waitFor(() => expect(screen.getByText('日志服务超时')).toBeTruthy());

        fireEvent.click(screen.getByRole('button', { name: '重试' }));
        await waitFor(() => expect(screen.getByText('recovered')).toBeTruthy());
    });

    it('treats CREATED and QUEUED executions as active and fetches terminal logs when transitioning to FAILED', async () => {
        for (const initialStatus of ['CREATED', 'QUEUED'] as const) {
            getOfflineExecutionLogsMock
                .mockResolvedValueOnce([])
                .mockResolvedValueOnce([
                    { timestamp: '2026-09-13T04:48:07Z', taskId: null, level: 'ERROR', message: `${initialStatus} fast fail` },
                ]);

            const { rerender, unmount } = renderDialog({
                detail: { ...detail, status: initialStatus },
            });

            fireEvent.click(screen.getByRole('button', { name: '查看全部日志' }));
            await waitFor(() => expect(screen.getByText('执行进行中，日志生成后将自动刷新。')).toBeTruthy());

            rerender(
                <TooltipProvider>
                    <OfflineExecutionDialog
                        open
                        executions={[execution]}
                        loading={false}
                        detail={{ ...detail, status: 'FAILED' }}
                        detailLoading={false}
                        activeExecutionId="exec-1"
                        actionPending={null}
                        requestedByFilter={null}
                        currentUserId={1}
                        onOpenChange={vi.fn()}
                        onRefresh={vi.fn()}
                        onSelectExecution={vi.fn()}
                        onStopAll={vi.fn()}
                        onRequestedByFilterChange={vi.fn()}
                    />
                </TooltipProvider>,
            );

            await waitFor(() => expect(screen.getByText(`${initialStatus} fast fail`)).toBeTruthy());
            expect(getOfflineExecutionLogsMock).toHaveBeenCalledTimes(2);
            unmount();
            vi.clearAllMocks();
        }
    });

    it('keeps user filter accessible and shows sidebar retry for filtered list error and inline refresh error', () => {
        const onRefresh = vi.fn();
        const { unmount } = renderDialog({
            executions: [],
            detail: null,
            activeExecutionId: null,
            requestedByFilter: 1,
            listError: '筛选报错',
            onRefresh,
        });

        expect(screen.getByLabelText('按用户筛选')).toBeTruthy();
        expect(screen.getByText('列表加载失败')).toBeTruthy();
        expect(screen.getByText('筛选报错')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '重试' }));
        expect(onRefresh).toHaveBeenCalledTimes(1);
        unmount();

        const onRefreshInline = vi.fn();
        renderDialog({
            listError: '刷新报错',
            onRefresh: onRefreshInline,
        });

        expect(screen.getByText('debug-1')).toBeTruthy();
        expect(screen.getByText('最新一次刷新失败')).toBeTruthy();
        expect(screen.getByText('刷新报错')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '重试' }));
        expect(onRefreshInline).toHaveBeenCalledTimes(1);
    });

    it('restores sidebar state on external activeExecutionId change according to prior state and viewport', async () => {
        const makeProps = (overrides: Partial<ComponentProps<typeof OfflineExecutionDialog>> = {}) => (
            <TooltipProvider>
                <OfflineExecutionDialog
                    open
                    executions={[execution, { ...execution, executionId: 'exec-2', displayName: 'debug-2' }]}
                    loading={false}
                    detail={detail}
                    detailLoading={false}
                    activeExecutionId="exec-1"
                    actionPending={null}
                    requestedByFilter={null}
                    currentUserId={1}
                    onOpenChange={vi.fn()}
                    onRefresh={vi.fn()}
                    onSelectExecution={vi.fn()}
                    onStopAll={vi.fn()}
                    onRequestedByFilterChange={vi.fn()}
                    {...overrides}
                />
            </TooltipProvider>
        );

        // Case 1: desktop, sidebar open before entering logs -> restored on external switch
        const { rerender, unmount } = render(makeProps());
        fireEvent.click(screen.getByRole('button', { name: '查看 sql_node_1 日志' }));
        await waitFor(() => expect(screen.getByText('select 1 done')).toBeTruthy());
        expect(screen.queryByText('共 2 条')).toBeNull();

        rerender(makeProps({ activeExecutionId: 'exec-2', detail: { ...detail, executionId: 'exec-2' } }));
        expect(screen.getByText('节点执行详情')).toBeTruthy();
        expect(screen.getByText('共 2 条')).toBeTruthy();
        unmount();

        // Case 2: desktop, sidebar manually collapsed before entering logs -> remains collapsed
        const collapsedView = render(makeProps());
        fireEvent.click(screen.getByRole('button', { name: '收起执行历史' }));
        fireEvent.click(screen.getByRole('button', { name: '查看 sql_node_1 日志' }));
        await waitFor(() => expect(screen.getByText('select 1 done')).toBeTruthy());
        collapsedView.rerender(makeProps({ activeExecutionId: 'exec-2', detail: { ...detail, executionId: 'exec-2' } }));
        expect(screen.getByText('节点执行详情')).toBeTruthy();
        expect(screen.queryByText('共 2 条')).toBeNull();
        collapsedView.unmount();

        // Case 3: narrow viewport -> remains collapsed
        Object.defineProperty(window, 'innerWidth', {
            configurable: true,
            writable: true,
            value: 900,
        });
        const narrowView = render(makeProps());
        fireEvent.click(screen.getByRole('button', { name: '查看 sql_node_1 日志' }));
        await waitFor(() => expect(screen.getByText('select 1 done')).toBeTruthy());
        narrowView.rerender(makeProps({ activeExecutionId: 'exec-2', detail: { ...detail, executionId: 'exec-2' } }));
        expect(screen.getByText('节点执行详情')).toBeTruthy();
        expect(screen.queryByText('共 2 条')).toBeNull();
    });

    it('auto-collapses sidebar only when crossing below 1024px breakpoint', () => {
        renderDialog();
        expect(screen.getByText('共 1 条')).toBeTruthy();

        // Cross from desktop (1440px) to narrow (900px) -> auto-collapses
        Object.defineProperty(window, 'innerWidth', {
            configurable: true,
            writable: true,
            value: 900,
        });
        fireEvent(window, new Event('resize'));
        expect(screen.queryByText('共 1 条')).toBeNull();

        // Open drawer while narrow, then resize inside narrow band (900px -> 760px) -> stays open
        fireEvent.click(screen.getByRole('button', { name: '展开执行历史' }));
        expect(screen.getByText('共 1 条')).toBeTruthy();

        Object.defineProperty(window, 'innerWidth', {
            configurable: true,
            writable: true,
            value: 760,
        });
        fireEvent(window, new Event('resize'));
        expect(screen.getByText('共 1 条')).toBeTruthy();
    });

    it('shows taskName in the dialog title with single-line truncation and full title tooltip', () => {
        const { unmount } = renderDialog({ taskName: 'xiong_dev/xxxx' });

        const heading = screen.getByRole('heading', { name: '执行记录 · xiong_dev/xxxx' });
        expect(screen.getByText('执行记录 · xiong_dev/xxxx')).toBeTruthy();
        expect(heading.getAttribute('title')).toBe('执行记录 · xiong_dev/xxxx');
        expect(heading.classList.contains('offline-execution-dialog-title')).toBe(true);
        expect(heading.classList.contains('min-w-0')).toBe(true);
        expect(heading.classList.contains('truncate')).toBe(true);
        unmount();

        renderDialog({ taskName: '  xiong_dev/xxxx  ' });
        const trimmedHeading = screen.getByRole('heading', { name: '执行记录 · xiong_dev/xxxx' });
        expect(trimmedHeading.getAttribute('title')).toBe('执行记录 · xiong_dev/xxxx');
    });

    it('falls back to plain dialog title when taskName is omitted, null, empty, or whitespace', () => {
        for (const taskName of [undefined, null, '', '   ']) {
            const { unmount } = renderDialog({ taskName });
            const heading = screen.getByRole('heading', { name: '执行记录' });
            expect(heading.textContent).toBe('执行记录');
            expect(heading.getAttribute('title')).toBeNull();
            unmount();
        }
    });

    it('preserves history pill and right-side toolbar actions alongside a long taskName', () => {
        const longTaskName = 'analytics/warehouse/dwd/very_long_business_domain/daily_order_aggregation_flow';
        renderDialog({ taskName: longTaskName });

        fireEvent.click(screen.getByRole('button', { name: '收起执行历史' }));

        const expectedTitle = `执行记录 · ${longTaskName}`;
        const heading = screen.getByRole('heading', { name: expectedTitle });
        expect(heading.textContent).toBe(expectedTitle);
        expect(heading.getAttribute('title')).toBe(expectedTitle);
        expect(heading.classList.contains('min-w-0')).toBe(true);
        expect(heading.classList.contains('truncate')).toBe(true);
        expect(screen.getByRole('button', { name: '展开执行历史' })).toBeTruthy();
        expect(screen.getByRole('button', { name: '刷新' })).toBeTruthy();
        expect(screen.getByRole('button', { name: '关闭' })).toBeTruthy();
    });
});
