import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
    Loader2,
    Code2,
    Download,
    FileText,
    Sheet,
    AlertTriangle,
    CheckCircle2,
    Clock3,
    Info,
    Pin,
    X,
    ChevronDown,
    ChevronUp,
    ChevronLeft,
    ChevronRight,
    ChevronsLeft,
    ChevronsRight,
    Search,
} from 'lucide-react';
import { Tooltip, TooltipContent, TooltipTrigger } from '../../../components/ui/tooltip';
import { SimpleSelect } from '../../../components/SimpleSelect';
import {
    isMac,
    PINNED_RESULT_LIMIT,
    EXPORT_MAX_ROWS,
    RESULT_PAGE_SIZE_OPTIONS,
} from '../queryConstants';
import { formatResultTabLabel, formatTaskTimestamp, getExportTaskStatusMeta } from '../exportUtils';
import { buildQueryFeedback } from '../feedbackUtils';
import type { SavedQueryResult, ExportState } from '../types';
import type { QueryExportTask } from '../../../api/query';
import type { QueryResult } from '../../../api/query';
import { QueryResultGrid } from './QueryResultGrid';
export interface QueryResultsPanelProps {
    resultCollapsed: boolean;
    toggleResultPanel: () => void;

    activeResultTab: 'current' | string;
    setActiveResultTab: (tabId: 'current' | string) => void;
    savedResults: SavedQueryResult[];
    currentResultTabNumber: number | null;
    activeSavedResult: SavedQueryResult | null;
    hasCurrentResultTab: boolean;

    displayedResult: QueryResult | null;
    displayedQueryError: string | null;
    currentTabToneClass?: string;
    currentResultCanPin: boolean;
    loadingQuery: boolean;
    queryResultLoadingVisible: boolean;

    canExport: boolean;
    exportState: ExportState;
    exportTasks: QueryExportTask[];
    loadingExportTasks: boolean;
    activeExportTaskCount: number;
    shouldShowExportTasksButton: boolean;
    cancellingExportTaskIds?: Set<string>;

    loadingResultPage?: boolean;
    resultPageSize?: number;
    onPageChange?: (page: number) => void | Promise<void>;
    onPageSizeChange?: (pageSize: number) => void | Promise<void>;
    onCopyFeedback?: (label: string) => void;

    showExportMenu: boolean;
    setShowExportMenu: React.Dispatch<React.SetStateAction<boolean>>;
    showExportTasksMenu: boolean;
    setShowExportTasksMenu: React.Dispatch<React.SetStateAction<boolean>>;
    exportMenuRef: React.RefObject<HTMLDivElement>;
    exportTasksMenuRef: React.RefObject<HTMLDivElement>;

    handlePinCurrentResult: () => void;
    handleCloseSavedResult: (id: string) => void;
    handleToggleSavedResultPin: (id: string) => void;
    handleFillSavedSql: () => void;
    createAsyncExportTask: (format: 'csv' | 'xlsx') => Promise<void>;
    downloadExportTask: (taskId: string, preferredFileName?: string | null) => void;
    cancelExportTask?: (taskId: string) => void | Promise<void>;
    loadExportTasks: () => Promise<void>;
}

export function QueryResultsPanel({
    resultCollapsed, toggleResultPanel,
    activeResultTab, setActiveResultTab, savedResults, currentResultTabNumber, activeSavedResult, hasCurrentResultTab,
    displayedResult, displayedQueryError, currentTabToneClass, currentResultCanPin, loadingQuery, queryResultLoadingVisible,
    canExport, exportState, exportTasks, loadingExportTasks, activeExportTaskCount, shouldShowExportTasksButton,
    cancellingExportTaskIds, loadingResultPage = false, resultPageSize = 100, onPageChange, onPageSizeChange, onCopyFeedback,
    showExportMenu, setShowExportMenu, showExportTasksMenu, setShowExportTasksMenu, exportMenuRef, exportTasksMenuRef,
    handlePinCurrentResult, handleCloseSavedResult, handleToggleSavedResultPin, handleFillSavedSql,
    createAsyncExportTask, downloadExportTask, cancelExportTask, loadExportTasks,
}: QueryResultsPanelProps) {

    const resultsContainerRef = useRef<HTMLDivElement>(null);
    const filterComposingRef = useRef(false);
    const [pageInput, setPageInput] = useState('1');
    const [resultFilterKeyword, setResultFilterKeyword] = useState('');
    const [resultFilterCommitted, setResultFilterCommitted] = useState('');
    const [filteredRowCount, setFilteredRowCount] = useState(0);

    const hasHiddenResultHint =
        resultCollapsed &&
        (queryResultLoadingVisible || Boolean(displayedQueryError) || Boolean(displayedResult));

    const queryFeedback = useMemo(() => {
        return buildQueryFeedback({
            result: displayedResult,
            queryError: displayedQueryError,
            loadingQuery: activeResultTab === 'current' && hasCurrentResultTab ? loadingQuery : false,
            queryLoadingVisible: activeResultTab === 'current' && hasCurrentResultTab ? queryResultLoadingVisible : false,
        });
    }, [activeResultTab, displayedQueryError, displayedResult, hasCurrentResultTab, loadingQuery, queryResultLoadingVisible]);

    const displayedResultHasTable = Boolean(displayedResult && displayedResult.columns.length > 0);
    const displayedResultHasRows = Boolean(displayedResult && displayedResult.columns.length > 0 && displayedResult.rows.length > 0);
    const currentPage = Math.max(1, displayedResult?.page ?? 1);
    const currentPageSize = displayedResult?.pageSize ?? resultPageSize;
    const totalRows = displayedResult?.totalRows ?? displayedResult?.rows.length ?? 0;
    const totalPages = Math.max(1, displayedResult?.totalPages ?? 1);
    const hasPagedSession = Boolean(displayedResult?.resultId);
    const startRow = displayedResultHasRows ? (hasPagedSession ? (currentPage - 1) * currentPageSize + 1 : 1) : 0;
    const endRow = displayedResultHasRows ? startRow + displayedResult!.rows.length - 1 : 0;

    useEffect(() => {
        setPageInput(String(currentPage));
    }, [currentPage]);

    useEffect(() => {
        if (resultsContainerRef.current) {
            resultsContainerRef.current.scrollTop = 0;
        }
    }, [displayedResult?.page, displayedResult?.pageSize, displayedResult?.resultId]);

    const clearResultFilter = useCallback(() => {
        filterComposingRef.current = false;
        setResultFilterKeyword('');
        setResultFilterCommitted('');
    }, []);

    useEffect(() => {
        clearResultFilter();
    }, [activeResultTab, clearResultFilter, displayedResult?.resultId, displayedResult?.page]);

    const commitPageInput = () => {
        const parsed = Number.parseInt(pageInput.trim(), 10);
        if (!Number.isFinite(parsed) || parsed < 1) {
            setPageInput(String(currentPage));
            return;
        }
        const clamped = Math.min(Math.max(1, parsed), totalPages);
        setPageInput(String(clamped));
        if (clamped !== currentPage) {
            void onPageChange?.(clamped);
        }
    };

    return (
        <section className={`results-section ${resultCollapsed ? 'collapsed' : ''}`.trim()}>
            <div
                className="section-header"
                onClick={resultCollapsed ? toggleResultPanel : undefined}
            >
                <div className="section-header-left">
                    {savedResults.length > 0 || hasCurrentResultTab ? (
                        <div className="result-tabs" role="tablist" aria-label="查询结果视图">
                            {savedResults.map((item) => (
                                <div
                                    key={item.id}
                                    role="tab"
                                    tabIndex={0}
                                    aria-selected={activeResultTab === item.id}
                                    className={`result-tab result-tab-pinned is-ready ${activeResultTab === item.id ? 'is-active' : ''}`.trim()}
                                    onClick={(event) => {
                                        event.stopPropagation();
                                        setActiveResultTab(item.id);
                                        if (resultCollapsed) {
                                            toggleResultPanel();
                                        }
                                    }}
                                    onKeyDown={(event) => {
                                        if (event.key === 'Enter' || event.key === ' ') {
                                            event.preventDefault();
                                            event.stopPropagation();
                                            setActiveResultTab(item.id);
                                            if (resultCollapsed) {
                                                toggleResultPanel();
                                            }
                                        }
                                    }}
                                >
                                    <span className="result-tab-dot" aria-hidden="true" />
                                    <span className="result-tab-label">{formatResultTabLabel(item.tabNumber)}</span>
                                    <Tooltip>
                                            <TooltipTrigger asChild>
                                                <button
                                                    type="button"
                                                    className={`result-tab-pin-button ${item.isPinned ? 'is-active' : ''}`.trim()}
                                                    onClick={(event) => {
                                                        event.stopPropagation();
                                                        handleToggleSavedResultPin(item.id);
                                                    }}
                                                    aria-label={item.isPinned ? '取消钉住' : '钉住该结果'}
                                                >
                                                    <Pin size={12} className={`result-tab-pin ${item.isPinned ? 'is-active' : ''}`.trim()} />
                                                </button>
                                            </TooltipTrigger>
                                            <TooltipContent className="tooltip-content" side="top">
                                                {item.isPinned ? '取消钉住' : '钉住该结果'}
                                            </TooltipContent>
                                        </Tooltip>
                                    <button
                                        type="button"
                                        className="result-tab-close"
                                        aria-label={`关闭 ${formatResultTabLabel(item.tabNumber)}`}
                                        onClick={(event) => {
                                            event.stopPropagation();
                                            handleCloseSavedResult(item.id);
                                        }}
                                    >
                                        <X size={12} />
                                    </button>
                                </div>
                            ))}
                            {hasCurrentResultTab ? (
                                <div
                                    role="tab"
                                    tabIndex={0}
                                    aria-selected={activeResultTab === 'current'}
                                    className={`result-tab ${activeResultTab === 'current' ? 'is-active' : ''} ${currentTabToneClass ?? queryFeedback.toneClass}`.trim()}
                                    onClick={(event) => {
                                        event.stopPropagation();
                                        setActiveResultTab('current');
                                        if (resultCollapsed) {
                                            toggleResultPanel();
                                        }
                                    }}
                                    onKeyDown={(event) => {
                                        if (event.key === 'Enter' || event.key === ' ') {
                                            event.preventDefault();
                                            event.stopPropagation();
                                            setActiveResultTab('current');
                                            if (resultCollapsed) {
                                                toggleResultPanel();
                                            }
                                        }
                                    }}
                                >
                                    <span className="result-tab-dot" aria-hidden="true" />
                                    {activeResultTab === 'current' && queryFeedback.state === 'running'
                                        ? <Loader2 size={12} className="result-tab-spinner animate-spin" />
                                        : null}
                                    <span className="result-tab-label">{formatResultTabLabel(currentResultTabNumber!)}</span>
                                    <Tooltip>
                                            <TooltipTrigger asChild>
                                                <button
                                                    type="button"
                                                    className={`result-tab-pin-button ${currentResultCanPin ? '' : 'is-disabled'}`.trim()}
                                                    onClick={(event) => {
                                                        event.stopPropagation();
                                                        if (!currentResultCanPin) {
                                                            return;
                                                        }
                                                        handlePinCurrentResult();
                                                    }}
                                                    aria-label={
                                                        currentResultCanPin
                                                            ? '钉住当前结果'
                                                            : savedResults.length >= PINNED_RESULT_LIMIT
                                                                ? `最多保留 ${PINNED_RESULT_LIMIT} 个已钉住结果`
                                                                : '当前结果暂不可钉住'
                                                    }
                                                >
                                                    <Pin size={12} className="result-tab-pin" />
                                                </button>
                                            </TooltipTrigger>
                                            <TooltipContent className="tooltip-content" side="top">
                                                {currentResultCanPin
                                                    ? '钉住当前结果'
                                                    : savedResults.length >= PINNED_RESULT_LIMIT
                                                        ? `最多保留 ${PINNED_RESULT_LIMIT} 个已钉住结果（取消钉住任意标签可替换）`
                                                        : '当前结果暂不可钉住'}
                                            </TooltipContent>
                                        </Tooltip>
                                </div>
                            ) : null}
                        </div>
                    ) : (
                        <div className={`result-status-chip ${queryFeedback.toneClass}`.trim()}>
                            <span className="result-tab-dot" aria-hidden="true" />
                            <span>{queryFeedback.label}</span>
                        </div>
                    )}
                    {queryFeedback.summary ? (
                        <div className={`result-summary ${queryFeedback.toneClass}`.trim()}>
                            {queryFeedback.state === 'running' ? <Loader2 size={12} className="animate-spin" /> : null}
                            {queryFeedback.state === 'timeout' ? <Clock3 size={12} /> : null}
                            {queryFeedback.state === 'error' ? <AlertTriangle size={12} /> : null}
                            {queryFeedback.state === 'success' || queryFeedback.state === 'empty' || queryFeedback.state === 'message' ? <CheckCircle2 size={12} /> : null}
                            <span>{queryFeedback.summary}</span>
                        </div>
                    ) : null}
                </div>
                <div className="section-header-right">
                    {!resultCollapsed && activeSavedResult ? (
                        <Tooltip>
                            <TooltipTrigger asChild>
                                <button
                                    type="button"
                                    className="export-button result-secondary-action"
                                    onClick={handleFillSavedSql}
                                >
                                    <Code2 size={14} />
                                    <span>回填 SQL</span>
                                </button>
                            </TooltipTrigger>
                            <TooltipContent>回填 SQL 到编辑器</TooltipContent>
                        </Tooltip>
                    ) : null}
                    {!resultCollapsed && shouldShowExportTasksButton && canExport ? (
                        <div className="export-wrapper" ref={exportTasksMenuRef}>
                            <Tooltip>
                                <TooltipTrigger asChild>
                                    <button
                                        className={`export-button export-tasks-button ${showExportTasksMenu ? 'is-active' : ''}`.trim()}
                                        onClick={() => {
                                            setShowExportMenu(false);
                                            setShowExportTasksMenu((visible) => !visible);
                                        }}
                                        aria-haspopup="dialog"
                                        aria-expanded={showExportTasksMenu}
                                    >
                                        {loadingExportTasks && showExportTasksMenu ? <Loader2 size={14} className="animate-spin" /> : <FileText size={14} />}
                                        <span>导出任务</span>
                                        {activeExportTaskCount > 0 ? <span className="export-task-badge">{activeExportTaskCount}</span> : null}
                                    </button>
                                </TooltipTrigger>
                                <TooltipContent>查看导出任务</TooltipContent>
                            </Tooltip>
                            {showExportTasksMenu && (
                                <div className="export-menu export-tasks-menu" role="dialog" aria-label="导出任务">
                                    <div className="export-tasks-header">
                                        <span>后台导出任务</span>
                                        <button
                                            type="button"
                                            className="export-tasks-refresh"
                                            onClick={() => void loadExportTasks()}
                                            disabled={loadingExportTasks}
                                        >
                                            {loadingExportTasks ? '刷新中...' : '刷新'}
                                        </button>
                                    </div>
                                    <div className="export-task-list">
                                        {exportTasks.length === 0 ? (
                                            <div className="export-task-empty">当前没有导出任务。</div>
                                        ) : exportTasks.map((task) => {
                                            const statusMeta = getExportTaskStatusMeta(task.status);
                                            const exportedRowsSummary = task.exportedRows != null
                                                ? `${task.exportedRows.toLocaleString('zh-CN')} 条`
                                                : null;
                                            const rowLimitSummary = task.truncated && task.rowLimit
                                                ? `已触达 ${task.rowLimit.toLocaleString('zh-CN')} 条上限`
                                                : null;

                                            return (
                                                <div className="export-task-item" key={task.taskId}>
                                                    <div className="export-task-main">
                                                        <div className="export-task-topline">
                                                            <span className="export-task-name">{task.format.toUpperCase()} 导出</span>
                                                            <span className={`export-task-status ${statusMeta.toneClass}`.trim()}>
                                                                {task.status === 'RUNNING' ? <Loader2 size={12} className="animate-spin" /> : null}
                                                                {task.status === 'FAILED' ? <AlertTriangle size={12} /> : null}
                                                                {task.status === 'SUCCESS' ? <CheckCircle2 size={12} /> : null}
                                                                {task.status === 'PENDING' ? <Clock3 size={12} /> : null}
                                                                <span>{statusMeta.label}</span>
                                                            </span>
                                                        </div>
                                                        <div className="export-task-meta">
                                                            <span>{formatTaskTimestamp(task.updatedAt)}</span>
                                                            {exportedRowsSummary ? <span>{exportedRowsSummary}</span> : null}
                                                            {rowLimitSummary ? <span>{rowLimitSummary}</span> : null}
                                                        </div>
                                                        {task.status === 'FAILED' && task.errorMessage ? (
                                                            <p className="export-task-error">{task.errorMessage}</p>
                                                        ) : null}
                                                    </div>
                                                    {task.status === 'SUCCESS' ? (
                                                        <button
                                                            type="button"
                                                            className="export-task-download"
                                                            onClick={() => downloadExportTask(task.taskId, task.fileName)}
                                                        >
                                                            下载
                                                        </button>
                                                    ) : (task.status === 'PENDING' || task.status === 'RUNNING') && cancelExportTask ? (
                                                        <button
                                                            type="button"
                                                            className="export-task-cancel"
                                                            disabled={cancellingExportTaskIds?.has(task.taskId)}
                                                            onClick={() => void cancelExportTask(task.taskId)}
                                                        >
                                                            {cancellingExportTaskIds?.has(task.taskId) ? '取消中...' : '取消'}
                                                        </button>
                                                    ) : null}
                                                </div>
                                            );
                                        })}
                                    </div>
                                </div>
                            )}
                        </div>
                    ) : null}
                    {!resultCollapsed && displayedResultHasTable && canExport && (
                        <div className="export-wrapper" ref={exportMenuRef}>
                            <Tooltip open={showExportMenu ? false : undefined}>
                                <TooltipTrigger asChild>
                                    <button
                                        className="export-button"
                                        onClick={() => {
                                            setShowExportTasksMenu(false);
                                            setShowExportMenu((visible) => !visible);
                                        }}
                                        aria-haspopup="menu"
                                        aria-expanded={showExportMenu}
                                        disabled={exportState.status === 'exporting'}
                                    >
                                        {exportState.status === 'exporting' ? <Loader2 size={14} className="animate-spin" /> : <Download size={14} />}
                                        <span>{exportState.status === 'exporting' ? '导出中' : '导出'}</span>
                                    </button>
                                </TooltipTrigger>
                                <TooltipContent>
                                    {displayedResult?.truncated
                                        ? `按对应 SQL 导出完整结果（最多 ${EXPORT_MAX_ROWS.toLocaleString('zh-CN')} 条）`
                                        : `导出结果（最多 ${EXPORT_MAX_ROWS.toLocaleString('zh-CN')} 条）`}
                                </TooltipContent>
                            </Tooltip>
                            {showExportMenu && (
                                <div className="export-menu" role="menu">
                                    <button
                                        className="export-menu-item"
                                        role="menuitem"
                                        disabled={exportState.status === 'exporting'}
                                        onClick={() => void createAsyncExportTask('csv')}
                                    >
                                        <FileText size={14} />
                                        <span>导出 CSV</span>
                                    </button>
                                    <button
                                        className="export-menu-item"
                                        role="menuitem"
                                        disabled={exportState.status === 'exporting'}
                                        onClick={() => void createAsyncExportTask('xlsx')}
                                    >
                                        <Sheet size={14} />
                                        <span>导出 Excel</span>
                                    </button>
                                    {exportState.status !== 'idle' && exportState.message ? (
                                        <div className={`export-menu-feedback ${exportState.status === 'error' ? 'is-error' : ''}`.trim()}>
                                            {exportState.message}
                                        </div>
                                    ) : null}
                                </div>
                            )}
                        </div>
                    )}
                    <Tooltip>
                        <TooltipTrigger asChild>
                            <button
                                type="button"
                                className={`section-toggle-button ${hasHiddenResultHint ? 'has-notice' : ''}`.trim()}
                                onClick={(event) => {
                                    event.stopPropagation();
                                    toggleResultPanel();
                                }}
                                aria-label={resultCollapsed ? '展开查询结果' : '收起查询结果'}
                            >
                                {resultCollapsed ? <ChevronUp size={16} /> : <ChevronDown size={16} />}
                                {hasHiddenResultHint ? <span className="sidebar-toggle-notice" aria-hidden="true" /> : null}
                            </button>
                        </TooltipTrigger>
                        <TooltipContent className="tooltip-content" side="top">
                            {resultCollapsed ? '展开查询结果' : '收起查询结果'} <kbd>{isMac ? '⌘' : 'Ctrl'}+J</kbd>
                        </TooltipContent>
                    </Tooltip>
                </div>
            </div>
            {!resultCollapsed && (
                <>
                    <div className="results-container" ref={resultsContainerRef}>
                        {activeResultTab === 'current' && queryResultLoadingVisible && !displayedResultHasRows ? (
                            <div className="result-loading-placeholder" aria-live="polite" aria-busy="true">
                                <div className="result-loading-placeholder-line short" />
                                <div className="result-loading-placeholder-line medium" />
                                <div className="result-loading-placeholder-line long" />
                            </div>
                        ) : null}
                        {displayedResultHasRows ? (
                            <QueryResultGrid
                                result={displayedResult!}
                                filterKeyword={resultFilterCommitted}
                                onClearFilter={clearResultFilter}
                                onFilteredCountChange={setFilteredRowCount}
                                onCopyFeedback={onCopyFeedback}
                            />
                        ) : !(activeResultTab === 'current' && queryResultLoadingVisible) ? (
                            <div className={`result-feedback-card is-${queryFeedback.state}`.trim()}>
                                <div className="result-feedback-icon" aria-hidden="true">
                                    {queryFeedback.state === 'timeout' ? <Clock3 size={22} /> : null}
                                    {queryFeedback.state === 'error' ? <AlertTriangle size={22} /> : null}
                                    {queryFeedback.state === 'message' ? <Info size={22} /> : null}
                                    {queryFeedback.state === 'success' || queryFeedback.state === 'empty' ? <CheckCircle2 size={22} /> : null}
                                    {queryFeedback.state === 'idle' ? <Code2 size={22} /> : null}
                                </div>
                                <div className="result-feedback-copy">
                                    <span className="result-feedback-kicker">{queryFeedback.label}</span>
                                    <h3>{queryFeedback.title}</h3>
                                    {queryFeedback.description && ((queryFeedback.state !== 'error' && queryFeedback.state !== 'timeout') || queryFeedback.description !== displayedQueryError) ? (
                                        <p>{queryFeedback.description}</p>
                                    ) : null}
                                    {activeSavedResult ? (
                                        <div className="result-feedback-meta">
                                            <span>{activeSavedResult.dataSourceName || '未知数据源'}</span>
                                            {activeSavedResult.databaseName ? <span>{activeSavedResult.databaseName}</span> : null}
                                            <span>{formatTaskTimestamp(activeSavedResult.executedAt)}</span>
                                        </div>
                                    ) : null}
                                    {queryFeedback.state === 'message' && displayedResult?.message ? (
                                        <pre className="result-feedback-detail">{displayedResult.message}</pre>
                                    ) : null}
                                    {(queryFeedback.state === 'error' || queryFeedback.state === 'timeout') && displayedQueryError ? (
                                        <pre className="result-feedback-detail">{displayedQueryError}</pre>
                                    ) : null}
                                </div>
                            </div>
                        ) : null}
                    </div>
                    {displayedResultHasRows ? (
                        <div className="result-pagination-bar" role="navigation" aria-label="查询结果分页">
                            <div className="result-pagination-info">
                                <span>
                                    第 {startRow.toLocaleString('zh-CN')}–{endRow.toLocaleString('zh-CN')} 条 / 共 {totalRows.toLocaleString('zh-CN')}
                                    {displayedResult?.truncated ? '+' : ''} 条
                                </span>
                                {displayedResult?.truncated ? (
                                    <Tooltip>
                                        <TooltipTrigger asChild>
                                            <span className="result-pagination-cap-tag">
                                                仅缓存前 {displayedResult.rowLimit.toLocaleString('zh-CN')} 条
                                            </span>
                                        </TooltipTrigger>
                                        <TooltipContent className="tooltip-content" side="top">
                                            交互查询最多缓存前 {displayedResult.rowLimit.toLocaleString('zh-CN')} 条，完整数据请使用右上角「导出」或添加 LIMIT。
                                        </TooltipContent>
                                    </Tooltip>
                                ) : null}
                                {resultFilterCommitted.trim() ? (
                                    <span className="result-pagination-filter-tag">
                                        当前页匹配 {filteredRowCount} / {displayedResult!.rows.length} 条
                                    </span>
                                ) : null}
                            </div>
                            <div className="result-pagination-controls">
                                <div className="result-pagination-filter">
                                    <Search size={12} className="result-pagination-filter-icon" aria-hidden="true" />
                                    <input
                                        type="text"
                                        aria-label="筛选当前页"
                                        className="result-pagination-filter-input"
                                        placeholder="筛选当前页..."
                                        value={resultFilterKeyword}
                                        onChange={(event) => {
                                            const value = event.target.value;
                                            setResultFilterKeyword(value);
                                            if (!filterComposingRef.current) {
                                                setResultFilterCommitted(value);
                                            }
                                        }}
                                        onCompositionStart={() => {
                                            filterComposingRef.current = true;
                                        }}
                                        onCompositionEnd={(event) => {
                                            filterComposingRef.current = false;
                                            const value = (event.target as HTMLInputElement).value;
                                            setResultFilterKeyword(value);
                                            setResultFilterCommitted(value);
                                        }}
                                        onKeyDown={(event) => {
                                            if (event.key === 'Escape' && (resultFilterKeyword || resultFilterCommitted)) {
                                                event.stopPropagation();
                                                clearResultFilter();
                                            }
                                        }}
                                    />
                                    {resultFilterKeyword ? (
                                        <button
                                            type="button"
                                            className="result-pagination-filter-clear"
                                            aria-label="清空当前页筛选"
                                            onClick={clearResultFilter}
                                        >
                                            <X size={11} />
                                        </button>
                                    ) : null}
                                </div>
                                <div className="result-pagination-size">
                                    <SimpleSelect
                                        ariaLabel="每页条数"
                                        value={String(currentPageSize)}
                                        options={RESULT_PAGE_SIZE_OPTIONS.map((size) => ({
                                            label: `${size} 条/页`,
                                            value: String(size),
                                        }))}
                                        disabled={loadingResultPage || (!hasPagedSession && !onPageSizeChange)}
                                        menuPlacement="up"
                                        className="result-pagination-select"
                                        onChange={(value) => {
                                            const parsed = Number(value);
                                            if (Number.isFinite(parsed) && parsed !== currentPageSize) {
                                                void onPageSizeChange?.(parsed);
                                            }
                                        }}
                                    />
                                </div>
                                {hasPagedSession ? (
                                    <div className="result-pagination-nav">
                                        {loadingResultPage ? (
                                            <Loader2 size={12} className="animate-spin result-pagination-spinner" aria-label="加载分页中" />
                                        ) : null}
                                        <button
                                            type="button"
                                            className="result-pagination-btn"
                                            aria-label="第一页"
                                            disabled={loadingResultPage || currentPage <= 1}
                                            onClick={() => void onPageChange?.(1)}
                                        >
                                            <ChevronsLeft size={14} />
                                        </button>
                                        <button
                                            type="button"
                                            className="result-pagination-btn"
                                            aria-label="上一页"
                                            disabled={loadingResultPage || !(displayedResult?.hasPreviousPage ?? currentPage > 1)}
                                            onClick={() => void onPageChange?.(currentPage - 1)}
                                        >
                                            <ChevronLeft size={14} />
                                        </button>
                                        <span className="result-pagination-jump">
                                            第
                                            <input
                                                type="text"
                                                inputMode="numeric"
                                                aria-label="当前页码"
                                                className="result-pagination-input"
                                                value={pageInput}
                                                disabled={loadingResultPage}
                                                onChange={(event) => setPageInput(event.target.value)}
                                                onBlur={commitPageInput}
                                                onKeyDown={(event) => {
                                                    if (event.key === 'Enter') {
                                                        event.preventDefault();
                                                        commitPageInput();
                                                    } else if (event.key === 'Escape') {
                                                        setPageInput(String(currentPage));
                                                    }
                                                }}
                                            />
                                            / {totalPages.toLocaleString('zh-CN')} 页
                                        </span>
                                        <button
                                            type="button"
                                            className="result-pagination-btn"
                                            aria-label="下一页"
                                            disabled={loadingResultPage || !(displayedResult?.hasNextPage ?? currentPage < totalPages)}
                                            onClick={() => void onPageChange?.(currentPage + 1)}
                                        >
                                            <ChevronRight size={14} />
                                        </button>
                                        <button
                                            type="button"
                                            className="result-pagination-btn"
                                            aria-label="最后一页"
                                            disabled={loadingResultPage || currentPage >= totalPages}
                                            onClick={() => void onPageChange?.(totalPages)}
                                        >
                                            <ChevronsRight size={14} />
                                        </button>
                                    </div>
                                ) : null}
                            </div>
                        </div>
                    ) : null}
                </>
            )}
        </section>
    );
}
