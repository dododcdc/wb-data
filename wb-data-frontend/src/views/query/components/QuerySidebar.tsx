import { useRef, useCallback } from 'react';
import { Search, Loader2, Database, Table, ChevronDown, ChevronRight, AlertTriangle, RefreshCw, History } from 'lucide-react';
import { useVirtualizer } from '@tanstack/react-virtual';
import type { TableSummary, ColumnMetadata } from '../../../api/query';
import { QueryHistoryPanel, type QueryHistoryPanelProps } from './QueryHistoryPanel';

export type QuerySidebarTab = 'schema' | 'history';

export interface QuerySidebarProps {
    sidebarCollapsed: boolean;
    activeTab?: QuerySidebarTab;
    onTabChange?: (tab: QuerySidebarTab) => void;
    historyPanelProps?: QueryHistoryPanelProps;
    selectedDsId: string | null;
    selectedDb: string | null;
    
    // Table search
    tableTotal: number;
    tableKeyword: string;
    setTableKeyword: (keyword: string) => void;
    setTableKeywordCommitted: (keyword: string) => void;

    // Table loading & state
    loadingTables: boolean;
    tables: TableSummary[];
    loadingMoreTables: boolean;
    tablesError?: boolean;
    refetchTables?: () => void;
    
    // Table interaction
    expandedTables: Set<string>;
    columnCache: Map<string, ColumnMetadata[]>;
    columnErrors?: Map<string, string>;
    loadingColumns: Set<string>;
    toggleTableExpand: (tableName: string) => void;
    retryLoadColumns?: (tableName: string) => void;
    
    // Scroll handling for infinite loading
    handleTableScrollRef: (node: HTMLDivElement | null) => void;
    tableScrollElement: HTMLDivElement | null;
    handleTableScroll: React.UIEventHandler<HTMLDivElement>;
}

export function QuerySidebar({
    sidebarCollapsed,
    activeTab = 'schema',
    onTabChange,
    historyPanelProps,
    selectedDsId,
    selectedDb,
    tableTotal,
    tableKeyword,
    setTableKeyword,
    setTableKeywordCommitted,
    loadingTables,
    tables,
    loadingMoreTables,
    tablesError = false,
    refetchTables,
    expandedTables,
    columnCache,
    columnErrors,
    loadingColumns,
    toggleTableExpand,
    retryLoadColumns,
    handleTableScrollRef,
    tableScrollElement,
    handleTableScroll,
}: QuerySidebarProps) {
    const composingRef = useRef(false);

    const virtualizer = useVirtualizer({
        count: tables.length,
        getScrollElement: () => tableScrollElement,
        estimateSize: useCallback((index: number) => {
            const table = tables[index];
            if (!table) return 32;
            if (expandedTables.has(table.name)) {
                if (loadingColumns.has(table.name)) return 32 + 24;
                if (columnErrors?.has(table.name)) return 32 + 30;
                const cols = columnCache.get(table.name);
                if (cols) return 32 + Math.min(cols.length, 50) * 24 + (cols.length > 50 ? 24 : 0);
            }
            return 32;
        }, [tables, expandedTables, columnCache, columnErrors, loadingColumns]),
        overscan: 5,
    });

    const showTabs = Boolean(historyPanelProps && onTabChange);
    const currentTab: QuerySidebarTab = showTabs ? activeTab : 'schema';

    return (
        <aside className={`metadata-panel ${sidebarCollapsed ? 'sidebar-hidden' : 'sidebar-visible'}`}>
            <div className="metadata-header">
                {showTabs ? (
                    <div className="sidebar-tabs" role="tablist" aria-label="侧栏视图">
                        <button
                            type="button"
                            role="tab"
                            aria-selected={currentTab === 'schema'}
                            className={`sidebar-tab-btn ${currentTab === 'schema' ? 'is-active' : ''}`.trim()}
                            onClick={() => onTabChange!('schema')}
                        >
                            <Table size={13} aria-hidden="true" />
                            <span>表结构</span>
                        </button>
                        <button
                            type="button"
                            role="tab"
                            aria-selected={currentTab === 'history'}
                            className={`sidebar-tab-btn ${currentTab === 'history' ? 'is-active' : ''}`.trim()}
                            onClick={() => onTabChange!('history')}
                        >
                            <History size={13} aria-hidden="true" />
                            <span>历史</span>
                        </button>
                    </div>
                ) : (
                    <span className="metadata-title">表结构</span>
                )}
                {currentTab === 'schema' && selectedDsId && selectedDb && tableTotal > 0 ? (
                    <span className="metadata-total-count">共 {tableTotal} 张表</span>
                ) : null}
                {currentTab === 'history' && historyPanelProps && historyPanelProps.total > 0 ? (
                    <span className="metadata-total-count">共 {historyPanelProps.total} 条</span>
                ) : null}
            </div>
            {currentTab === 'history' && historyPanelProps ? (
                <QueryHistoryPanel {...historyPanelProps} />
            ) : (
            <>
            {selectedDsId && selectedDb && (
                <div className="metadata-search">
                    <Search size={14} className="metadata-search-icon" />
                    <input
                        type="text"
                        className="metadata-search-input"
                        aria-label="搜索表名"
                        placeholder="搜索表名..."
                        value={tableKeyword}
                        onChange={(e) => {
                            setTableKeyword(e.target.value);
                            if (!composingRef.current) {
                                setTableKeywordCommitted(e.target.value);
                            }
                        }}
                        onCompositionStart={() => { composingRef.current = true; }}
                        onCompositionEnd={(e) => {
                            composingRef.current = false;
                            const val = (e.target as HTMLInputElement).value;
                            setTableKeyword(val);
                            setTableKeywordCommitted(val);
                        }}
                    />
                </div>
            )}
            <div
                className="metadata-content"
                ref={handleTableScrollRef}
                onScroll={handleTableScroll}
            >
                {loadingTables ? (
                    <div className="metadata-empty" role="status">
                        <Loader2 size={24} className="animate-spin" aria-hidden="true" />
                        <span className="sr-only">正在加载表列表</span>
                    </div>
                ) : tablesError && tables.length === 0 ? (
                    <div className="metadata-empty metadata-error-state" role="alert">
                        <AlertTriangle size={28} className="metadata-error-icon" />
                        <span>表列表加载失败</span>
                        {refetchTables ? (
                            <button
                                type="button"
                                className="metadata-retry-button"
                                onClick={refetchTables}
                            >
                                <RefreshCw size={12} />
                                <span>重试</span>
                            </button>
                        ) : null}
                    </div>
                ) : tables.length === 0 ? (
                    <div className="metadata-empty">
                        <Database size={32} className="metadata-empty-icon" />
                        <span>{selectedDsId && selectedDb ? (tableKeyword ? '未找到匹配的表' : '该数据库下没有表') : '请先选择数据源和数据库'}</span>
                    </div>
                ) : (
                    <div
                        style={{
                            height: `${virtualizer.getTotalSize()}px`,
                            width: '100%',
                            position: 'relative',
                        }}
                    >
                        {virtualizer.getVirtualItems().map(virtualRow => {
                            const table = tables[virtualRow.index];
                            if (!table) return null;
                            const isExpanded = expandedTables.has(table.name);
                            const cols = columnCache.get(table.name);
                            const isLoadingCols = loadingColumns.has(table.name);

                            return (
                                <div
                                    key={table.name}
                                    data-index={virtualRow.index}
                                    ref={virtualizer.measureElement}
                                    style={{
                                        position: 'absolute',
                                        top: 0,
                                        left: 0,
                                        width: '100%',
                                        transform: `translateY(${virtualRow.start}px)`,
                                    }}
                                >
                                    <div className="metadata-item">
                                        <button
                                            type="button"
                                            className="metadata-item-header"
                                            onClick={() => toggleTableExpand(table.name)}
                                            aria-expanded={isExpanded}
                                            aria-label={`${isExpanded ? '收起' : '展开'} ${table.name} 字段`}
                                        >
                                            {isExpanded
                                                ? <ChevronDown size={14} className="metadata-chevron" />
                                                : <ChevronRight size={14} className="metadata-chevron" />
                                            }
                                            <Table size={14} className="metadata-icon" />
                                            <span className="metadata-item-name">{table.name}</span>
                                        </button>
                                        {isExpanded && (
                                            <ul className="metadata-columns">
                                                {isLoadingCols ? (
                                                    <li className="metadata-column-loading">
                                                        <Loader2 size={12} className="animate-spin" />
                                                        <span>加载字段...</span>
                                                    </li>
                                                ) : columnErrors?.has(table.name) ? (
                                                    <li className="metadata-column-error">
                                                        <span>字段加载失败</span>
                                                        {retryLoadColumns ? (
                                                            <button
                                                                type="button"
                                                                className="metadata-retry-button is-inline"
                                                                onClick={() => retryLoadColumns(table.name)}
                                                            >
                                                                <RefreshCw size={11} />
                                                                <span>重试</span>
                                                            </button>
                                                        ) : null}
                                                    </li>
                                                ) : cols ? (
                                                    <>
                                                        {cols.slice(0, 50).map(col => (
                                                            <li key={col.name} className="metadata-column">
                                                                <span className="column-name">{col.name}</span>
                                                                <span className="column-type">{col.type}</span>
                                                            </li>
                                                        ))}
                                                        {cols.length > 50 && (
                                                            <li className="metadata-more">
                                                                还有 {cols.length - 50} 个字段...
                                                            </li>
                                                        )}
                                                    </>
                                                ) : null}
                                            </ul>
                                        )}
                                    </div>
                                </div>
                            );
                        })}
                    </div>
                )}
                {loadingMoreTables && (
                    <div className="metadata-loading-more">
                        <Loader2 size={14} className="animate-spin" />
                        <span>加载更多...</span>
                    </div>
                )}
            </div>
            </>
            )}
        </aside>
    );
}
