import { useCallback, useEffect, useRef, useState } from 'react';
import type * as Monaco from 'monaco-editor';
import { usePanelRef } from 'react-resizable-panels';
import { useAuthStore } from '../../utils/auth';
import {
    ResizableHandle,
    ResizablePanel,
    ResizablePanelGroup,
} from '../../components/ui/resizable';
import { useQueryEditor } from './hooks/useQueryEditor';
import { useQueryExecution } from './hooks/useQueryExecution';
import { useKeyboardShortcuts } from './hooks/useKeyboardShortcuts';
import { isMac } from './queryConstants';
import { QuerySidebar } from './components/QuerySidebar';
import { QueryToolbar } from './components/QueryToolbar';
import { QueryEditor } from './components/QueryEditor';
import { MonacoEditorInstance } from './types';
import { QueryResultsPanel } from './components/QueryResultsPanel';
import {
    RESULT_PANEL_COLLAPSED_HEIGHT_PX,
    useLayoutPersistence,
} from './hooks/useLayoutPersistence';
import { useSqlCompletion } from './hooks/useSqlCompletion';
import { SqlTableHoverCard } from '../../components/sql-editor/hover/SqlTableHoverCard';
import { useMetadata } from './hooks/useMetadata';
import { useKeyboardFocusMode } from '../../hooks/useKeyboardFocusMode';
import { useDelayedBusy } from '../../hooks/useDelayedBusy';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';
import { ConfirmDialog } from '../../components/ui/confirm-dialog';
import { extractStatementAtCursor } from './sqlStatementGuard';
import { setupQueryEditorActions } from './queryEditorActions';
import { buildQueryFeedback } from './feedbackUtils';
import './Query.css';




export default function Query() {
    useKeyboardFocusMode();
    const { showFeedback } = useOperationFeedback();

    const currentGroup = useAuthStore((s) => s.currentGroup);
    const userId = useAuthStore((s) => s.userInfo?.id);
    const permissions = useAuthStore((s) => s.permissions);
    const systemAdmin = useAuthStore((s) => s.systemAdmin);
    const canExport = systemAdmin || permissions.includes('query.export');
    const groupId = currentGroup?.id;

    // ---- Metadata (data sources, databases, tables, columns, dialect) ----
    const metadata = useMetadata(groupId);
    const {
        selectedDsId, selectedDs, defaultDsId,
        dsKeyword, loadingDs, loadingDsMore, dsHasMore,
        selectedDsOption, dataSourceOptions,
        setDsKeyword, setSelectedDb,
        applySelectedDataSource, loadMoreDataSources, toggleDefaultDataSource, getActiveDataSource,
        databases, selectedDb, dbKeyword, loadingDatabases,
        databasesError, refetchDatabases,
        databaseOptions, selectedDbOption, setDbKeyword,
        tables, tableKeyword, tableTotal,
        loadingTables, loadingMoreTables, tablesError, refetchTables, expandedTables,
        setTableKeyword, setTableKeywordCommitted,
        handleTableScroll, handleTableScrollRef, toggleTableExpand, tableScrollElement,
        columnCache, columnErrors, loadingColumns, loadColumns, retryLoadColumns,
        dialectMetadata,
        invalidateSchemaMetadata,
    } = metadata;

    // ---- Layout state ----
    const layout = useLayoutPersistence();
    const {
        sidebarCollapsed, sidebarTransitioning,
        resultCollapsed, resultAutoOpen, resultTransitioning,
        toggleSidebar, setResultPanelState,
    } = layout;

    const sidebarPanelRef = usePanelRef();
    const resultPanelRef = usePanelRef();

    const handleToggleSidebar = useCallback(() => {
        const panel = sidebarPanelRef.current;
        if (!panel) return;
        if (panel.isCollapsed()) {
            panel.expand();
        } else {
            panel.collapse();
        }
    }, [sidebarPanelRef]);

    const handleToggleResultPanel = useCallback(() => {
        const panel = resultPanelRef.current;
        if (!panel) return;
        if (panel.isCollapsed()) {
            panel.expand();
        } else {
            panel.collapse();
        }
    }, [resultPanelRef]);

    // Sync React state when panel collapses/expands via drag
    const handleSidebarResize = useCallback(() => {
        const isCollapsed = sidebarPanelRef.current?.isCollapsed();
        if (isCollapsed && !sidebarCollapsed) {
            toggleSidebar();
        } else if (!isCollapsed && sidebarCollapsed) {
            toggleSidebar();
        }
    }, [sidebarCollapsed, sidebarPanelRef, toggleSidebar]);

    const handleResultResize = useCallback(() => {
        const isCollapsed = resultPanelRef.current?.isCollapsed();
        if (isCollapsed && !resultCollapsed) {
            setResultPanelState(true);
        } else if (!isCollapsed && resultCollapsed) {
            setResultPanelState(false);
        }
    }, [resultCollapsed, resultPanelRef, setResultPanelState]);

    const handleSetResultPanelState = useCallback((collapsed: boolean) => {
        setResultPanelState(collapsed);
        const panel = resultPanelRef.current;
        if (!panel) return;
        if (collapsed && !panel.isCollapsed()) {
            panel.collapse();
        } else if (!collapsed && panel.isCollapsed()) {
            panel.expand();
        }
    }, [resultPanelRef, setResultPanelState]);

    // ---- SQL editor state ----
    const {
        sql, result, queryError, loadingQuery,
        setSql, setResult, setQueryError, setLoadingQuery,
    } = useQueryEditor({ userId, groupId });

    const editorRef = useRef<MonacoEditorInstance | null>(null);
    const monacoRef = useRef<typeof Monaco | null>(null);


    const execution = useQueryExecution({
        groupId,
        canExport,
        sql, result, queryError, loadingQuery,
        setSql, setResult, setQueryError, setLoadingQuery,
        selectedDsId, selectedDb, getActiveDataSource,
        resultAutoOpen, resultCollapsed,
        setResultPanelState: handleSetResultPanelState,
        editorRef, monacoRef,
        showFeedback,
        onSchemaChanged: invalidateSchemaMetadata,
    });

    const {
        showExportMenu, setShowExportMenu,
        showExportTasksMenu, setShowExportTasksMenu,
        exportMenuRef, exportTasksMenuRef,
        exportState, exportTasks, loadingExportTasks,
        activeExportTaskCount, shouldShowExportTasksButton, cancellingExportTaskIds,
        resultPageSize, loadingResultPage,
        savedResults, activeResultTab, setActiveResultTab, currentResultTabNumber,
        activeSavedResult, hasCurrentResultTab,
        displayedResult, displayedQueryError, currentResultCanPin,
        pendingDangerousExecution, confirmDangerousExecution, cancelDangerousExecution,
        handleRunQuery, handleFormat,
        handleResultPageChange, handleResultPageSizeChange,
        handlePinCurrentResult,
        handleCloseSavedResult, handleToggleSavedResultPin, handleFillSavedSql,
        createAsyncExportTask, downloadExportTask, cancelExportTask, loadExportTasks,
    } = execution;

    const [mountedEditor, setMountedEditor] = useState<{
        editor: MonacoEditorInstance;
        monaco: typeof Monaco;
    } | null>(null);

    useKeyboardShortcuts({
        onToggleSidebar: handleToggleSidebar,
        onToggleResultPanel: handleToggleResultPanel,
    });






    const hasHiddenMetadataHint =
        sidebarCollapsed &&
        Boolean(selectedDsId && selectedDb) &&
        (loadingTables || loadingMoreTables || tableTotal > 0);

    /**
     * Extracts the SQL statement the cursor is currently on (quote/comment-aware).
     */
    const getStatementAtCursor = useCallback((editor: MonacoEditorInstance): string => {
        const model = editor.getModel();
        const position = editor.getPosition();
        if (!model || !position) return sql;
        return extractStatementAtCursor(model.getValue(), model.getOffsetAt(position), selectedDs?.type);
    }, [selectedDs?.type, sql]);

    const handleRunQueryRef = useRef(handleRunQuery);
    useEffect(() => {
        handleRunQueryRef.current = handleRunQuery;
    }, [handleRunQuery]);

    const getStatementAtCursorRef = useRef(getStatementAtCursor);
    useEffect(() => {
        getStatementAtCursorRef.current = getStatementAtCursor;
    }, [getStatementAtCursor]);


    const { registerCompletionProvider, tableHoverCardProps } = useSqlCompletion({
        groupId,
        tables,
        databases,
        columnCache,
        dialectMetadata,
        dataSourceType: selectedDs?.type,
        activeDsId: selectedDsId,
        activeDb: selectedDb,
        loadColumns,
    });

    const handleEditorDidMount = useCallback((editor: MonacoEditorInstance, monaco: typeof Monaco) => {
        monacoRef.current = monaco;
        editorRef.current = editor;
        setMountedEditor({ editor, monaco });
    }, []);

    useEffect(() => {
        if (!mountedEditor) return;

        // Register custom completion provider and query actions in a paired effect
        // so React StrictMode / Vite HMR cleanups always re-register cleanly.
        const completionDisposable = registerCompletionProvider(mountedEditor.monaco, mountedEditor.editor);
        const disposeActions = setupQueryEditorActions(mountedEditor.monaco, mountedEditor.editor, {
            onExecute: (sqlToRun?: string) => {
                handleRunQueryRef.current(sqlToRun);
            },
            getStatementAtCursor: (ed) => getStatementAtCursorRef.current(ed),
        });

        return () => {
            disposeActions();
            completionDisposable.dispose();
        };
    }, [mountedEditor, registerCompletionProvider]);

    const queryLoadingVisible = useDelayedBusy(loadingQuery, { delayMs: 0, minVisibleMs: 420 });
    const queryResultLoadingVisible = useDelayedBusy(loadingQuery && !result && !queryError, { delayMs: 120, minVisibleMs: 280 });
    const currentTabFeedback = buildQueryFeedback({
        result: hasCurrentResultTab ? result : null,
        queryError: hasCurrentResultTab ? queryError : '',
        loadingQuery: hasCurrentResultTab ? loadingQuery : false,
        queryLoadingVisible: hasCurrentResultTab ? queryResultLoadingVisible : false,
    });

    return (
        <div className={`query-page-container h-full w-full flex overflow-hidden ${sidebarTransitioning ? 'sidebar-transitioning' : ''}`}>
            <ResizablePanelGroup 
                direction="horizontal" 
                autoSaveId="query-main-horizontal-layout"
                className="query-splitter h-full"
            >
                {/* 左侧元数据面板 */}
                <ResizablePanel
                    id="sidebar"
                    order={1}
                    defaultSize={20}
                    maxSize={40}
                    collapsible
                    collapsedSize={0}
                    minSize={0}
                    panelRef={sidebarPanelRef}
                    onResize={handleSidebarResize}
                    className={`metadata-panel-wrapper ${sidebarCollapsed ? 'is-collapsed' : ''}`}
                >
                    <QuerySidebar
                        sidebarCollapsed={sidebarCollapsed}
                        selectedDsId={selectedDsId}
                        selectedDb={selectedDb}
                        tableTotal={tableTotal}
                        tableKeyword={tableKeyword}
                        setTableKeyword={setTableKeyword}
                        setTableKeywordCommitted={setTableKeywordCommitted}
                        loadingTables={loadingTables}
                        tables={tables}
                        loadingMoreTables={loadingMoreTables}
                        tablesError={tablesError}
                        refetchTables={refetchTables}
                        expandedTables={expandedTables}
                        columnCache={columnCache}
                        columnErrors={columnErrors}
                        loadingColumns={loadingColumns}
                        toggleTableExpand={toggleTableExpand}
                        retryLoadColumns={retryLoadColumns}
                        handleTableScrollRef={handleTableScrollRef}
                        tableScrollElement={tableScrollElement}
                        handleTableScroll={handleTableScroll}
                    />
                </ResizablePanel>

                <ResizableHandle withHandle />

                {/* 右侧主内容区 */}
                <ResizablePanel id="main" order={2} defaultSize={80} className="query-main-wrapper flex flex-col">
                    <QueryToolbar
                        sidebarCollapsed={sidebarCollapsed}
                        hasHiddenMetadataHint={hasHiddenMetadataHint}
                        toggleSidebar={handleToggleSidebar}
                        isMac={isMac}
                        selectedDsId={selectedDsId}
                        defaultDsId={defaultDsId}
                        toggleDefaultDataSource={toggleDefaultDataSource}
                        dataSourceOptions={dataSourceOptions}
                        selectedDsOption={selectedDsOption}
                        applySelectedDataSource={applySelectedDataSource}
                        setDsKeyword={setDsKeyword}
                        loadingDs={loadingDs}
                        loadingDsMore={loadingDsMore}
                        dsHasMore={dsHasMore}
                        loadMoreDataSources={loadMoreDataSources}
                        dsKeyword={dsKeyword}
                        databaseOptions={databaseOptions}
                        selectedDb={selectedDb}
                        selectedDbOption={selectedDbOption}
                        setSelectedDb={setSelectedDb}
                        setDbKeyword={setDbKeyword}
                        loadingDatabases={loadingDatabases}
                        databasesError={databasesError}
                        refetchDatabases={refetchDatabases}
                        dbKeyword={dbKeyword}
                        handleFormat={handleFormat}
                        handleRunQuery={handleRunQuery}
                        queryLoadingVisible={queryLoadingVisible}
                    />

                    <div className="flex-1 min-h-0">
                        <ResizablePanelGroup 
                            direction="vertical" 
                            autoSaveId="query-main-vertical-layout"
                            className={`query-content-splitter ${resultTransitioning ? 'result-transitioning' : ''}`}
                        >
                            <ResizablePanel id="editor" order={1} defaultSize={60} className="query-editor-wrapper relative">
                                <QueryEditor sql={sql} setSql={setSql} handleEditorDidMount={handleEditorDidMount} />
                            </ResizablePanel>

                            <ResizableHandle withHandle />

                            <ResizablePanel
                                id="results"
                                order={2}
                                defaultSize={40}
                                collapsible
                                collapsedSize={`${RESULT_PANEL_COLLAPSED_HEIGHT_PX}px`}
                                minSize="160px"
                                panelRef={resultPanelRef}
                                onResize={handleResultResize}
                                className={`query-result-wrapper ${resultCollapsed ? 'is-collapsed' : ''}`}
                            >
                                <QueryResultsPanel
                                    resultCollapsed={resultCollapsed}
                                    toggleResultPanel={handleToggleResultPanel}
                                    activeResultTab={activeResultTab}
                                    setActiveResultTab={setActiveResultTab}
                                    savedResults={savedResults}
                                    currentResultTabNumber={currentResultTabNumber}
                                    activeSavedResult={activeSavedResult}
                                    hasCurrentResultTab={hasCurrentResultTab}
                                    displayedResult={displayedResult}
                                    displayedQueryError={displayedQueryError}
                                    currentTabToneClass={currentTabFeedback.toneClass}
                                    currentResultCanPin={currentResultCanPin}
                                    loadingQuery={loadingQuery}
                                    queryResultLoadingVisible={queryResultLoadingVisible}
                                    canExport={canExport}
                                    exportState={exportState}
                                    exportTasks={exportTasks}
                                    loadingExportTasks={loadingExportTasks}
                                    activeExportTaskCount={activeExportTaskCount}
                                    shouldShowExportTasksButton={shouldShowExportTasksButton}
                                    cancellingExportTaskIds={cancellingExportTaskIds}
                                    loadingResultPage={loadingResultPage}
                                    resultPageSize={resultPageSize}
                                    onPageChange={handleResultPageChange}
                                    onPageSizeChange={handleResultPageSizeChange}
                                    onCopyFeedback={(detail) => showFeedback({ tone: 'success', title: '已复制', detail }, 1800)}
                                    showExportMenu={showExportMenu}
                                    setShowExportMenu={setShowExportMenu}
                                    showExportTasksMenu={showExportTasksMenu}
                                    setShowExportTasksMenu={setShowExportTasksMenu}
                                    exportMenuRef={exportMenuRef}
                                    exportTasksMenuRef={exportTasksMenuRef}
                                    handlePinCurrentResult={handlePinCurrentResult}
                                    handleCloseSavedResult={handleCloseSavedResult}
                                    handleToggleSavedResultPin={handleToggleSavedResultPin}
                                    handleFillSavedSql={handleFillSavedSql}
                                    createAsyncExportTask={createAsyncExportTask}
                                    downloadExportTask={downloadExportTask}
                                    cancelExportTask={cancelExportTask}
                                    loadExportTasks={loadExportTasks}
                                />
                            </ResizablePanel>
                        </ResizablePanelGroup>
                    </div>
                </ResizablePanel>
            </ResizablePanelGroup>
            {tableHoverCardProps ? <SqlTableHoverCard {...tableHoverCardProps} /> : null}
            <ConfirmDialog
                open={Boolean(pendingDangerousExecution)}
                onOpenChange={(open) => {
                    if (!open) cancelDangerousExecution();
                }}
                title="确认执行高危 SQL"
                icon="warning"
                variant="destructive"
                confirmText="确认执行"
                cancelText="取消"
                onConfirm={confirmDangerousExecution}
                description={pendingDangerousExecution ? (
                    <div className="space-y-2 text-left">
                        <p className="font-medium text-foreground">
                            {pendingDangerousExecution.risk.label}
                        </p>
                        <p className="text-xs text-muted-foreground">
                            {pendingDangerousExecution.risk.summary}
                        </p>
                        <div className="text-xs text-muted-foreground">
                            目标环境：<span className="font-medium text-foreground">{pendingDangerousExecution.dataSourceName}</span>
                            {pendingDangerousExecution.databaseName ? ` / ${pendingDangerousExecution.databaseName}` : ''}
                        </div>
                        <pre className="max-h-36 overflow-auto rounded-md border bg-muted/40 p-2 font-mono text-xs text-foreground whitespace-pre-wrap break-all">
                            {pendingDangerousExecution.sql}
                        </pre>
                    </div>
                ) : undefined}
            />
        </div>
    );
}
