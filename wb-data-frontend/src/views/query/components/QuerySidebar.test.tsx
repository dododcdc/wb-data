import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { QuerySidebar, type QuerySidebarProps } from './QuerySidebar';

vi.mock('@tanstack/react-virtual', () => ({
    useVirtualizer: ({ count }: { count: number }) => ({
        getTotalSize: () => count * 32,
        getVirtualItems: () => Array.from({ length: count }, (_, index) => ({
            index,
            start: index * 32,
        })),
        measureElement: vi.fn(),
    }),
}));

function renderSidebar(overrides: Partial<QuerySidebarProps> = {}) {
    const props: QuerySidebarProps = {
        sidebarCollapsed: false,
        selectedDsId: '1',
        selectedDb: 'crm_demo',
        tableTotal: 0,
        tableKeyword: '',
        setTableKeyword: vi.fn(),
        setTableKeywordCommitted: vi.fn(),
        loadingTables: false,
        tables: [],
        loadingMoreTables: false,
        tablesError: false,
        refetchTables: vi.fn(),
        expandedTables: new Set(),
        columnCache: new Map(),
        columnErrors: new Map(),
        loadingColumns: new Set(),
        toggleTableExpand: vi.fn(),
        retryLoadColumns: vi.fn(),
        handleTableScrollRef: vi.fn(),
        tableScrollElement: null,
        handleTableScroll: vi.fn(),
        ...overrides,
    };
    return render(<QuerySidebar {...props} />);
}

describe('QuerySidebar metadata error and retry states', () => {
    afterEach(() => {
        cleanup();
    });

    it('renders table error state with retry button separately from empty state', () => {
        const refetchTables = vi.fn();
        renderSidebar({ tablesError: true, tables: [], refetchTables });

        expect(screen.getByText('表列表加载失败')).toBeTruthy();
        expect(screen.queryByText('该数据库下没有表')).toBeNull();

        fireEvent.click(screen.getByRole('button', { name: '重试' }));
        expect(refetchTables).toHaveBeenCalledTimes(1);
    });

    it('renders inline column error and retry button when expanding a failed table', () => {
        const retryLoadColumns = vi.fn();
        renderSidebar({
            tables: [{ name: 'orders', type: 'TABLE', remarks: '' }],
            tableTotal: 1,
            expandedTables: new Set(['orders']),
            columnErrors: new Map([['orders', 'timeout']]),
            retryLoadColumns,
        });

        expect(screen.getByText('字段加载失败')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '重试' }));
        expect(retryLoadColumns).toHaveBeenCalledWith('orders');
    });

    it('switches between schema and history tabs when history panel props are provided', () => {
        const onTabChange = vi.fn();
        const historyPanelProps = {
            items: [],
            total: 12,
            keyword: '',
            setKeyword: vi.fn(),
            setKeywordCommitted: vi.fn(),
            statusFilter: 'ALL' as const,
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
            deletingIds: new Set<number>(),
            clearing: false,
            onApplyHistory: vi.fn(),
            onCopyHistorySql: vi.fn(),
            onDeleteHistory: vi.fn(),
            onRequestClearHistory: vi.fn(),
        };

        const { rerender } = renderSidebar({
            activeTab: 'schema',
            onTabChange,
            historyPanelProps,
            tableTotal: 5,
        });

        expect(screen.getByText('共 5 张表')).toBeTruthy();
        fireEvent.click(screen.getByRole('tab', { name: '历史' }));
        expect(onTabChange).toHaveBeenCalledWith('history');

        rerender(
            <QuerySidebar
                sidebarCollapsed={false}
                activeTab="history"
                onTabChange={onTabChange}
                historyPanelProps={historyPanelProps}
                selectedDsId="1"
                selectedDb="crm_demo"
                tableTotal={5}
                tableKeyword=""
                setTableKeyword={vi.fn()}
                setTableKeywordCommitted={vi.fn()}
                loadingTables={false}
                tables={[]}
                loadingMoreTables={false}
                tablesError={false}
                refetchTables={vi.fn()}
                expandedTables={new Set()}
                columnCache={new Map()}
                columnErrors={new Map()}
                loadingColumns={new Set()}
                toggleTableExpand={vi.fn()}
                retryLoadColumns={vi.fn()}
                handleTableScrollRef={vi.fn()}
                tableScrollElement={null}
                handleTableScroll={vi.fn()}
            />,
        );

        expect(screen.getByText('共 12 条')).toBeTruthy();
        expect(screen.getByText('暂无查询历史')).toBeTruthy();
    });
});
