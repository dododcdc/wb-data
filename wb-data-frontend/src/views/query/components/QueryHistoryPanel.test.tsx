import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { QueryHistoryItem } from '../../../api/query';
import { QueryHistoryPanel, type QueryHistoryPanelProps } from './QueryHistoryPanel';

function makeItem(overrides: Partial<QueryHistoryItem> = {}): QueryHistoryItem {
    return {
        id: 1,
        dataSourceId: 10,
        dataSourceName: 'analytics-mysql',
        dataSourceType: 'MYSQL',
        databaseName: 'crm_demo',
        sql: 'SELECT id, name FROM orders ORDER BY id DESC LIMIT 20',
        status: 'SUCCESS',
        executionTimeMs: 42,
        rowCount: 20,
        errorMessage: null,
        executedAt: '2026-12-13T10:15:30',
        ...overrides,
    };
}

function renderPanel(overrides: Partial<QueryHistoryPanelProps> = {}) {
    const props: QueryHistoryPanelProps = {
        items: [],
        total: 0,
        keyword: '',
        setKeyword: vi.fn(),
        setKeywordCommitted: vi.fn(),
        statusFilter: 'ALL',
        setStatusFilter: vi.fn(),
        onlyCurrentDataSource: false,
        setOnlyCurrentDataSource: vi.fn(),
        hasSelectedDataSource: true,
        hasActiveFilters: false,
        clearFilters: vi.fn(),
        loading: false,
        refreshing: false,
        loadingMore: false,
        hasMore: false,
        isError: false,
        loadMore: vi.fn(),
        refetchHistory: vi.fn(),
        deletingIds: new Set(),
        clearing: false,
        onApplyHistory: vi.fn(),
        onCopyHistorySql: vi.fn(),
        onDeleteHistory: vi.fn(),
        onRequestClearHistory: vi.fn(),
        ...overrides,
    };
    return { props, ...render(<QueryHistoryPanel {...props} />) };
}

describe('QueryHistoryPanel', () => {
    afterEach(() => {
        cleanup();
    });

    it('renders history cards and wires apply, copy, delete, expand, and clear actions', () => {
        const successItem = makeItem({ id: 1 });
        const failedItem = makeItem({
            id: 2,
            sql: 'SELECT * FROM missing_table',
            status: 'FAILED',
            executionTimeMs: 1250,
            rowCount: null,
            errorMessage: "Table 'crm_demo.missing_table' doesn't exist",
        });

        const { props } = renderPanel({
            items: [successItem, failedItem],
            total: 2,
        });

        expect(screen.getByText('42 ms')).toBeTruthy();
        expect(screen.getByText('20 行')).toBeTruthy();
        expect(screen.getByText('1.25 s')).toBeTruthy();
        expect(screen.getByText("Table 'crm_demo.missing_table' doesn't exist")).toBeTruthy();

        const sqlTrigger = screen.getByRole('button', { name: /SELECT id, name FROM orders/ });
        expect(sqlTrigger.getAttribute('aria-expanded')).toBe('false');
        fireEvent.click(sqlTrigger);
        expect(sqlTrigger.getAttribute('aria-expanded')).toBe('true');

        fireEvent.click(screen.getAllByRole('button', { name: '填入编辑器' })[0]);
        expect(props.onApplyHistory).toHaveBeenCalledWith(successItem);

        fireEvent.click(screen.getAllByRole('button', { name: '复制 SQL' })[1]);
        expect(props.onCopyHistorySql).toHaveBeenCalledWith(failedItem);

        fireEvent.click(screen.getAllByRole('button', { name: '删除该条历史' })[0]);
        expect(props.onDeleteHistory).toHaveBeenCalledWith(1);

        fireEvent.click(screen.getByRole('button', { name: '清空查询历史' }));
        expect(props.onRequestClearHistory).toHaveBeenCalledTimes(1);
    });

    it('supports status, current-datasource, and keyword filters', () => {
        const { props } = renderPanel({ items: [makeItem()], total: 1 });

        fireEvent.change(screen.getByRole('textbox', { name: '搜索查询历史' }), {
            target: { value: 'orders' },
        });
        expect(props.setKeyword).toHaveBeenCalledWith('orders');
        expect(props.setKeywordCommitted).toHaveBeenCalledWith('orders');

        fireEvent.click(screen.getByRole('button', { name: '失败' }));
        expect(props.setStatusFilter).toHaveBeenCalledWith('FAILED');

        fireEvent.click(screen.getByRole('button', { name: '当前源' }));
        expect(props.setOnlyCurrentDataSource).toHaveBeenCalledWith(true);
    });

    it('renders filtered empty state and error retry state clearly', () => {
        const clearFilters = vi.fn();
        renderPanel({ items: [], hasActiveFilters: true, clearFilters });

        expect(screen.getByText('未找到匹配的查询历史')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '清空筛选' }));
        expect(clearFilters).toHaveBeenCalledTimes(1);

        cleanup();

        const refetchHistory = vi.fn();
        renderPanel({ items: [], isError: true, refetchHistory });
        expect(screen.getByText('查询历史加载失败')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '重试' }));
        expect(refetchHistory).toHaveBeenCalledTimes(1);
    });

    it('renders inline retry button when loading next page fails', () => {
        const loadMore = vi.fn();
        renderPanel({
            items: [makeItem()],
            total: 40,
            hasMore: true,
            isLoadMoreError: true,
            loadMore,
        });

        fireEvent.click(screen.getByRole('button', { name: /加载更多失败/ }));
        expect(loadMore).toHaveBeenCalledTimes(1);
    });
});
