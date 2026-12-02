import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { QueryExportTask, QueryResult } from '../../../api/query';
import { TooltipProvider } from '../../../components/ui/tooltip';
import { QueryResultsPanel, type QueryResultsPanelProps } from './QueryResultsPanel';

function renderPanel(overrides: Partial<QueryResultsPanelProps> = {}) {
    const props: QueryResultsPanelProps = {
        resultCollapsed: false,
        toggleResultPanel: vi.fn(),
        activeResultTab: 'current',
        setActiveResultTab: vi.fn(),
        savedResults: [],
        currentResultTabNumber: 1,
        activeSavedResult: null,
        hasCurrentResultTab: true,
        displayedResult: null,
        displayedQueryError: null,
        currentResultCanPin: false,
        loadingQuery: false,
        queryResultLoadingVisible: false,
        canExport: true,
        exportState: { status: 'idle' },
        exportTasks: [],
        loadingExportTasks: false,
        activeExportTaskCount: 0,
        shouldShowExportTasksButton: false,
        cancellingExportTaskIds: new Set(),
        loadingResultPage: false,
        resultPageSize: 100,
        onPageChange: vi.fn(),
        onPageSizeChange: vi.fn(),
        showExportMenu: false,
        setShowExportMenu: vi.fn(),
        showExportTasksMenu: false,
        setShowExportTasksMenu: vi.fn(),
        exportMenuRef: { current: null },
        exportTasksMenuRef: { current: null },
        handlePinCurrentResult: vi.fn(),
        handleCloseSavedResult: vi.fn(),
        handleToggleSavedResultPin: vi.fn(),
        handleFillSavedSql: vi.fn(),
        createAsyncExportTask: vi.fn(),
        downloadExportTask: vi.fn(),
        cancelExportTask: vi.fn(),
        loadExportTasks: vi.fn(),
        ...overrides,
    };

    return render(
        <TooltipProvider>
            <QueryResultsPanel {...props} />
        </TooltipProvider>,
    );
}

describe('QueryResultsPanel pagination & export cancellation', () => {
    afterEach(() => {
        cleanup();
    });

    it('renders DataGrip-style pagination footer and triggers page & pageSize changes', () => {
        const onPageChange = vi.fn();
        const onPageSizeChange = vi.fn();
        const displayedResult: QueryResult = {
            resultId: 'session-9',
            columns: [{ name: 'id', type: 'BIGINT', size: 20, nullable: false, remarks: '', primaryKey: true }],
            rows: [{ id: 101 }, { id: 102 }],
            executionTimeMs: 18,
            message: 'Success',
            truncated: true,
            rowLimit: 5000,
            page: 2,
            pageSize: 100,
            totalRows: 5000,
            totalPages: 50,
            hasNextPage: true,
            hasPreviousPage: true,
        };

        renderPanel({ displayedResult, onPageChange, onPageSizeChange });

        expect(screen.getByText('第 101–102 条 / 共 5,000+ 条')).toBeTruthy();
        expect(screen.getByText('仅缓存前 5,000 条')).toBeTruthy();

        fireEvent.click(screen.getByLabelText('下一页'));
        expect(onPageChange).toHaveBeenCalledWith(3);

        fireEvent.click(screen.getByLabelText('第一页'));
        expect(onPageChange).toHaveBeenCalledWith(1);

        const pageInput = screen.getByLabelText('当前页码') as HTMLInputElement;
        fireEvent.change(pageInput, { target: { value: '12' } });
        fireEvent.keyDown(pageInput, { key: 'Enter' });
        expect(onPageChange).toHaveBeenCalledWith(12);

        fireEvent.click(screen.getByRole('combobox', { name: '每页条数' }));
        fireEvent.click(screen.getByRole('option', { name: '200 条/页' }));
        expect(onPageSizeChange).toHaveBeenCalledWith(200);
    });

    it('shows cancel button for pending/running export tasks and triggers cancelExportTask', () => {
        const cancelExportTask = vi.fn();
        const tasks: QueryExportTask[] = [
            {
                taskId: 't-running',
                format: 'csv',
                status: 'RUNNING',
                fileName: null,
                exportedRows: null,
                rowLimit: 100000,
                truncated: false,
                errorMessage: null,
                createdAt: '2026-12-01T00:00:00Z',
                updatedAt: '2026-12-01T00:00:00Z',
            },
        ];

        renderPanel({
            shouldShowExportTasksButton: true,
            showExportTasksMenu: true,
            exportTasks: tasks,
            activeExportTaskCount: 1,
            cancelExportTask,
        });

        fireEvent.click(screen.getByRole('button', { name: '取消' }));
        expect(cancelExportTask).toHaveBeenCalledWith('t-running');
    });

    it('filters visible rows in the current page via 筛选当前页 input', () => {
        const displayedResult: QueryResult = {
            resultId: 'session-filter',
            columns: [{ name: 'name', type: 'VARCHAR', size: 64, nullable: false, remarks: '', primaryKey: false }],
            rows: [{ name: 'orders_daily' }, { name: 'users_profile' }, { name: 'orders_archive' }],
            executionTimeMs: 6,
            message: 'Success',
            truncated: false,
            rowLimit: 5000,
            page: 1,
            pageSize: 100,
            totalRows: 3,
            totalPages: 1,
            hasNextPage: false,
            hasPreviousPage: false,
        };

        renderPanel({ displayedResult });

        const filterInput = screen.getByLabelText('筛选当前页');
        fireEvent.change(filterInput, { target: { value: 'orders' } });

        expect(screen.getByText('当前页匹配 2 / 3 条')).toBeTruthy();
        expect(screen.getByTitle('orders_daily')).toBeTruthy();
        expect(screen.queryByTitle('users_profile')).toBeNull();

        fireEvent.click(screen.getByLabelText('清空当前页筛选'));
        expect(screen.getByTitle('users_profile')).toBeTruthy();
    });

    it('keeps header tabs and expand button accessible when collapsed and expands on click or tab click', () => {
        const toggleResultPanel = vi.fn();
        const setActiveResultTab = vi.fn();
        renderPanel({
            resultCollapsed: true,
            toggleResultPanel,
            setActiveResultTab,
            hasCurrentResultTab: true,
            currentResultTabNumber: 1,
        });

        const expandButton = screen.getByRole('button', { name: '展开查询结果' });
        fireEvent.click(expandButton);
        expect(toggleResultPanel).toHaveBeenCalledTimes(1);

        fireEvent.click(screen.getByRole('tab', { name: /结果 1/ }));
        expect(setActiveResultTab).toHaveBeenCalledWith('current');
        expect(toggleResultPanel).toHaveBeenCalledTimes(2);
    });

    it('renders export format menu cleanly without embedded limit note block even when result is truncated', () => {
        const displayedResult: QueryResult = {
            resultId: 'session-export',
            columns: [{ name: 'id', type: 'BIGINT', size: 20, nullable: false, remarks: '', primaryKey: true }],
            rows: [{ id: 1 }],
            executionTimeMs: 12,
            message: 'Success',
            truncated: true,
            rowLimit: 5000,
            page: 1,
            pageSize: 100,
            totalRows: 5000,
            totalPages: 50,
            hasNextPage: true,
            hasPreviousPage: false,
        };

        const { container } = renderPanel({
            displayedResult,
            showExportMenu: true,
        });

        expect(screen.getByRole('menuitem', { name: '导出 CSV' })).toBeTruthy();
        expect(screen.getByRole('menuitem', { name: '导出 Excel' })).toBeTruthy();
        expect(container.querySelector('.export-menu-note')).toBeNull();
    });

    it('defers result filtering during IME composition until compositionEnd', () => {
        const displayedResult: QueryResult = {
            resultId: 'session-ime',
            columns: [{ name: 'coupon_name', type: 'VARCHAR', size: 64, nullable: false, remarks: '', primaryKey: false }],
            rows: [{ coupon_name: '满200减30' }, { coupon_name: '新人专享8折' }],
            executionTimeMs: 6,
            message: 'Success',
            truncated: false,
            rowLimit: 5000,
            page: 1,
            pageSize: 100,
            totalRows: 2,
            totalPages: 1,
            hasNextPage: false,
            hasPreviousPage: false,
        };

        renderPanel({ displayedResult });

        const filterInput = screen.getByLabelText('筛选当前页') as HTMLInputElement;
        fireEvent.compositionStart(filterInput);
        fireEvent.change(filterInput, { target: { value: 'man' } });

        expect(filterInput.value).toBe('man');
        expect(screen.getByTitle('满200减30')).toBeTruthy();
        expect(screen.getByTitle('新人专享8折')).toBeTruthy();
        expect(screen.queryByText(/当前页匹配/)).toBeNull();

        fireEvent.change(filterInput, { target: { value: '满200' } });
        fireEvent.compositionEnd(filterInput);

        expect(screen.getByText('当前页匹配 1 / 2 条')).toBeTruthy();
        expect(screen.getByTitle('满200减30')).toBeTruthy();
        expect(screen.queryByTitle('新人专享8折')).toBeNull();
    });
});
