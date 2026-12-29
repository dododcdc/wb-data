import { cleanup, render } from '@testing-library/react';
import * as React from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const actionDispose = vi.hoisted(() => vi.fn());
const completionDispose = vi.hoisted(() => vi.fn());
const registerCompletionProviderMock = vi.hoisted(() => vi.fn(() => ({ dispose: completionDispose })));
const setupQueryEditorActionsMock = vi.hoisted(() => vi.fn(() => actionDispose));

const capturedPanelSizes = vi.hoisted(() => ({} as Record<string, unknown>));

vi.mock('react-resizable-panels', async (importOriginal) => {
    const actual = await importOriginal<typeof import('react-resizable-panels')>();
    return {
        ...actual,
        Panel: ({ id, defaultSize, ...rest }: React.ComponentProps<typeof actual.Panel>) => {
            if (id) capturedPanelSizes[id] = defaultSize;
            return <actual.Panel id={id} defaultSize={defaultSize} {...rest} />;
        },
    };
});

vi.mock('../../utils/auth', () => ({
    useAuthStore: (selector: (state: {
        currentGroup: { id: string } | null;
        permissions: string[];
        systemAdmin: boolean;
    }) => unknown) => selector({
        currentGroup: { id: 'group-1' },
        permissions: [],
        systemAdmin: false,
    }),
}));

vi.mock('../../hooks/useKeyboardFocusMode', () => ({
    useKeyboardFocusMode: vi.fn(),
}));

vi.mock('../../hooks/useDelayedBusy', () => ({
    useDelayedBusy: vi.fn(() => false),
}));

vi.mock('./hooks/useKeyboardShortcuts', () => ({
    useKeyboardShortcuts: vi.fn(),
}));

vi.mock('./hooks/useQueryEditor', () => ({
    useQueryEditor: vi.fn(() => ({
        sql: 'SELECT 1',
        result: null,
        queryError: null,
        loadingQuery: false,
        setSql: vi.fn(),
        setResult: vi.fn(),
        setQueryError: vi.fn(),
        setLoadingQuery: vi.fn(),
    })),
}));

vi.mock('./hooks/useQueryExecution', () => ({
    useQueryExecution: vi.fn(() => ({
        showExportMenu: false,
        setShowExportMenu: vi.fn(),
        showExportTasksMenu: false,
        setShowExportTasksMenu: vi.fn(),
        exportMenuRef: { current: null },
        exportTasksMenuRef: { current: null },
        exportState: null,
        exportTasks: [],
        loadingExportTasks: false,
        activeExportTaskCount: 0,
        shouldShowExportTasksButton: false,
        cancellingExportTaskIds: new Set<string>(),
        resultPageSize: 100,
        loadingResultPage: false,
        savedResults: [],
        activeResultTab: 0,
        setActiveResultTab: vi.fn(),
        currentResultTabNumber: 0,
        activeSavedResult: null,
        hasCurrentResultTab: false,
        displayedResult: null,
        displayedQueryError: null,
        currentResultCanPin: false,
        handleRunQuery: vi.fn(),
        handleCancelQuery: vi.fn(),
        handleFormat: vi.fn(),
        handleResultPageChange: vi.fn(),
        handleResultPageSizeChange: vi.fn(),
        handlePinCurrentResult: vi.fn(),
        handleCloseSavedResult: vi.fn(),
        handleToggleSavedResultPin: vi.fn(),
        handleFillSavedSql: vi.fn(),
        createAsyncExportTask: vi.fn(),
        downloadExportTask: vi.fn(),
        cancelExportTask: vi.fn(),
        loadExportTasks: vi.fn(),
        pendingDangerousExecution: null,
        confirmDangerousExecution: vi.fn(),
        cancelDangerousExecution: vi.fn(),
    })),
}));

vi.mock('./hooks/useMetadata', () => ({
    useMetadata: vi.fn(() => ({
        invalidateSchemaMetadata: vi.fn(),
        dataSources: [],
        selectedDsId: null,
        defaultDsId: null,
        dsKeyword: '',
        loadingDs: false,
        loadingDsMore: false,
        dsHasMore: false,
        selectedDsOption: null,
        dataSourceOptions: [],
        setDsKeyword: vi.fn(),
        setSelectedDb: vi.fn(),
        applySelectedDataSource: vi.fn(),
        loadMoreDataSources: vi.fn(),
        toggleDefaultDataSource: vi.fn(),
        getActiveDataSource: vi.fn(),
        databases: [],
        selectedDb: null,
        dbKeyword: '',
        loadingDatabases: false,
        databasesError: false,
        refetchDatabases: vi.fn(),
        databaseOptions: [],
        selectedDbOption: null,
        setDbKeyword: vi.fn(),
        tables: [],
        tableKeyword: '',
        tableTotal: 0,
        loadingTables: false,
        loadingMoreTables: false,
        tablesError: false,
        refetchTables: vi.fn(),
        expandedTables: new Set(),
        setTableKeyword: vi.fn(),
        setTableKeywordCommitted: vi.fn(),
        handleTableScroll: vi.fn(),
        handleTableScrollRef: { current: null },
        toggleTableExpand: vi.fn(),
        tableScrollElement: null,
        columnCache: new Map(),
        columnErrors: new Map(),
        loadingColumns: false,
        loadColumns: vi.fn(),
        retryLoadColumns: vi.fn(),
        dialectMetadata: null,
        activeDsIdRef: { current: null },
        activeDbRef: { current: null },
    })),
}));

vi.mock('./hooks/useLayoutPersistence', () => ({
    useLayoutPersistence: vi.fn(() => ({
        sidebarCollapsed: false,
        sidebarExpandedWidth: 280,
        sidebarTransitioning: false,
        resultCollapsed: false,
        resultExpandedHeight: 240,
        resultAutoOpen: false,
        resultTransitioning: false,
        toggleSidebar: vi.fn(),
        setSidebarWidth: vi.fn(),
        toggleResultPanel: vi.fn(),
        setResultPanelState: vi.fn(),
        setResultExpandedHeight: vi.fn(),
    })),
    getHorizontalSizes: vi.fn(() => [280, 720]),
    getVerticalSizes: vi.fn(() => [560, 240]),
    SIDEBAR_DEFAULT_WIDTH_PX: 280,
    SIDEBAR_MIN_WIDTH_PX: 220,
    SIDEBAR_MAX_WIDTH_PX: 420,
    QUERY_MAIN_MIN_WIDTH_PX: 640,
    QUERY_MAIN_DEFAULT_WIDTH_PX: 1000,
    RESULT_PANEL_COLLAPSED_HEIGHT_PX: 40,
    RESULT_PANEL_MIN_EXPANDED_HEIGHT_PX: 160,
    RESULT_PANEL_DEFAULT_HEIGHT_PX: 240,
    QUERY_EDITOR_DEFAULT_HEIGHT_PX: 560,
}));

vi.mock('./hooks/useSqlCompletion', () => ({
    useSqlCompletion: vi.fn(() => ({
        registerCompletionProvider: registerCompletionProviderMock,
    })),
}));

vi.mock('./hooks/useQueryHistory', () => ({
    useQueryHistory: vi.fn(() => ({
        items: [],
        total: 0,
        keyword: '',
        setKeyword: vi.fn(),
        setKeywordCommitted: vi.fn(),
        statusFilter: 'ALL',
        setStatusFilter: vi.fn(),
        onlyCurrentDataSource: false,
        setOnlyCurrentDataSource: vi.fn(),
        hasActiveFilters: false,
        clearFilters: vi.fn(),
        loading: false,
        refreshing: false,
        loadingMore: false,
        hasMore: false,
        isError: false,
        loadMore: vi.fn(),
        refetchHistory: vi.fn(),
        invalidateHistory: vi.fn(),
        deletingIds: new Set<number>(),
        clearing: false,
        handleDeleteItem: vi.fn(),
        handleClearAll: vi.fn(),
    })),
}));

vi.mock('./queryEditorActions', () => ({
    setupQueryEditorActions: setupQueryEditorActionsMock,
}));

vi.mock('./components/QuerySidebar', () => ({
    QuerySidebar: () => <div data-testid="query-sidebar" />,
}));

vi.mock('./components/QueryToolbar', () => ({
    QueryToolbar: () => <div data-testid="query-toolbar" />,
}));

vi.mock('./components/QueryResultsPanel', () => ({
    QueryResultsPanel: () => <div data-testid="query-results-panel" />,
}));

vi.mock('./components/QueryEditor', () => ({
    QueryEditor: ({ handleEditorDidMount }: {
        handleEditorDidMount: (editor: {
            addAction: (action: { dispose: () => void }) => { dispose: () => void };
            getSelection: () => null;
            getModel: () => null;
            getPosition: () => null;
        }, monaco: {
            KeyMod: { CtrlCmd: number };
            KeyCode: { Enter: number };
        }) => void;
    }) => {
        React.useEffect(() => {
            handleEditorDidMount(
                {
                    addAction: vi.fn(() => ({ dispose: vi.fn() })),
                    getSelection: vi.fn(() => null),
                    getModel: vi.fn(() => null),
                    getPosition: vi.fn(() => null),
                },
                {
                    KeyMod: { CtrlCmd: 2048 },
                    KeyCode: { Enter: 3 },
                },
            );
        }, [handleEditorDidMount]);

        return <div data-testid="query-editor" />;
    },
}));

describe('Query', () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    afterEach(() => {
        cleanup();
    });

    it('disposes query actions and completion provider on unmount', async () => {
        const { default: Query } = await import('./Query');

        const { unmount } = render(<Query />);

        expect(setupQueryEditorActionsMock).toHaveBeenCalledTimes(1);
        expect(registerCompletionProviderMock).toHaveBeenCalledTimes(1);

        unmount();

        expect(actionDispose).toHaveBeenCalledTimes(1);
        expect(completionDispose).toHaveBeenCalledTimes(1);
    });

    it('re-registers query actions and completion provider across StrictMode double-effect and HMR-style re-renders', async () => {
        const { default: Query } = await import('./Query');
        const { useSqlCompletion } = await import('./hooks/useSqlCompletion');

        const { rerender, unmount } = render(
            <React.StrictMode>
                <Query />
            </React.StrictMode>,
        );

        expect(registerCompletionProviderMock.mock.calls.length).toBe(completionDispose.mock.calls.length + 1);
        expect(setupQueryEditorActionsMock.mock.calls.length).toBe(actionDispose.mock.calls.length + 1);

        const nextRegisterMock = vi.fn(() => ({ dispose: completionDispose }));
        vi.mocked(useSqlCompletion).mockReturnValue({
            registerCompletionProvider: nextRegisterMock,
            tableHoverCardProps: {
                state: null,
                onClose: vi.fn(),
                onMouseEnter: vi.fn(),
                onMouseLeave: vi.fn(),
                onInteractionLockChange: vi.fn(),
                onLoadTableDdl: vi.fn(async () => null),
            },
        });

        rerender(
            <React.StrictMode>
                <Query />
            </React.StrictMode>,
        );

        expect(nextRegisterMock).toHaveBeenCalled();
        expect(
            registerCompletionProviderMock.mock.calls.length + nextRegisterMock.mock.calls.length,
        ).toBe(completionDispose.mock.calls.length + 1);

        unmount();

        expect(
            registerCompletionProviderMock.mock.calls.length + nextRegisterMock.mock.calls.length,
        ).toBe(completionDispose.mock.calls.length);
        expect(setupQueryEditorActionsMock.mock.calls.length).toBe(actionDispose.mock.calls.length);
    });

    it('allocates more default vertical height to the results panel than the SQL editor (SIM-003)', async () => {
        const { default: Query } = await import('./Query');
        render(<Query />);

        const editorSize = Number.parseFloat(String(capturedPanelSizes.editor));
        const resultsSize = Number.parseFloat(String(capturedPanelSizes.results));
        expect(editorSize).toBeLessThanOrEqual(40);
        expect(resultsSize).toBeGreaterThanOrEqual(60);
        expect(resultsSize).toBeGreaterThan(editorSize);
    });
});
