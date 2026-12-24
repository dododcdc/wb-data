import { useCallback, useRef, useState } from 'react';
import {
    AlertTriangle,
    Clock,
    Copy,
    CornerDownLeft,
    Database,
    Loader2,
    RefreshCw,
    Search,
    Trash2,
    X,
} from 'lucide-react';
import type { QueryHistoryItem } from '../../../api/query';
import { formatTimestamp } from '../../../utils/pagination';
import type { QueryHistoryStatusFilter } from '../hooks/useQueryHistory';

export interface QueryHistoryPanelProps {
    items: QueryHistoryItem[];
    total: number;
    keyword: string;
    setKeyword: (keyword: string) => void;
    setKeywordCommitted: (keyword: string) => void;
    statusFilter: QueryHistoryStatusFilter;
    setStatusFilter: (status: QueryHistoryStatusFilter) => void;
    onlyCurrentDataSource: boolean;
    setOnlyCurrentDataSource: (value: boolean) => void;
    hasSelectedDataSource: boolean;
    hasActiveFilters: boolean;
    clearFilters: () => void;
    loading: boolean;
    refreshing: boolean;
    loadingMore: boolean;
    hasMore: boolean;
    isError: boolean;
    isLoadMoreError?: boolean;
    loadMore: () => void;
    refetchHistory: () => void;
    deletingIds: Set<number>;
    clearing: boolean;
    onApplyHistory: (item: QueryHistoryItem) => void;
    onCopyHistorySql: (item: QueryHistoryItem) => void;
    onDeleteHistory: (historyId: number) => void;
    onRequestClearHistory: () => void;
}

function formatExecutionDuration(ms: number): string {
    if (!Number.isFinite(ms) || ms < 0) return '0 ms';
    if (ms < 1000) return `${Math.round(ms)} ms`;
    return `${(ms / 1000).toFixed(ms >= 10_000 ? 1 : 2)} s`;
}

function formatCompactExecutedAt(value: string): string {
    const parsed = new Date(value);
    if (Number.isNaN(parsed.getTime())) {
        return value;
    }
    const now = new Date();
    const pad = (n: number) => String(n).padStart(2, '0');
    const timePart = `${pad(parsed.getHours())}:${pad(parsed.getMinutes())}`;
    const sameYear = parsed.getFullYear() === now.getFullYear();
    const sameDay = sameYear
        && parsed.getMonth() === now.getMonth()
        && parsed.getDate() === now.getDate();
    if (sameDay) {
        return `${timePart}:${pad(parsed.getSeconds())}`;
    }
    if (sameYear) {
        return `${pad(parsed.getMonth() + 1)}-${pad(parsed.getDate())} ${timePart}`;
    }
    return `${parsed.getFullYear()}-${pad(parsed.getMonth() + 1)}-${pad(parsed.getDate())}`;
}

export function QueryHistoryPanel({
    items,
    total,
    keyword,
    setKeyword,
    setKeywordCommitted,
    statusFilter,
    setStatusFilter,
    onlyCurrentDataSource,
    setOnlyCurrentDataSource,
    hasSelectedDataSource,
    hasActiveFilters,
    clearFilters,
    loading,
    refreshing,
    loadingMore,
    hasMore,
    isError,
    isLoadMoreError = false,
    loadMore,
    refetchHistory,
    deletingIds,
    clearing,
    onApplyHistory,
    onCopyHistorySql,
    onDeleteHistory,
    onRequestClearHistory,
}: QueryHistoryPanelProps) {
    const composingRef = useRef(false);
    const [expandedIds, setExpandedIds] = useState<Set<number>>(new Set());

    const toggleExpand = useCallback((id: number) => {
        setExpandedIds((prev) => {
            const next = new Set(prev);
            if (next.has(id)) {
                next.delete(id);
            } else {
                next.add(id);
            }
            return next;
        });
    }, []);

    const handleScroll: React.UIEventHandler<HTMLDivElement> = useCallback((event) => {
        if (!hasMore || loadingMore || loading) return;
        const el = event.currentTarget;
        if (el.scrollHeight - el.scrollTop - el.clientHeight <= 80) {
            loadMore();
        }
    }, [hasMore, loadMore, loading, loadingMore]);

    return (
        <>
            <div className="metadata-search">
                <Search size={14} className="metadata-search-icon" aria-hidden="true" />
                <input
                    type="text"
                    className="metadata-search-input"
                    aria-label="搜索查询历史"
                    placeholder="搜索 SQL、数据源或库名..."
                    value={keyword}
                    onChange={(event) => {
                        const value = event.target.value;
                        setKeyword(value);
                        if (!composingRef.current) {
                            setKeywordCommitted(value);
                        }
                    }}
                    onCompositionStart={() => { composingRef.current = true; }}
                    onCompositionEnd={(event) => {
                        composingRef.current = false;
                        const value = (event.target as HTMLInputElement).value;
                        setKeyword(value);
                        setKeywordCommitted(value);
                    }}
                />
                {keyword ? (
                    <button
                        type="button"
                        className="query-history-search-clear"
                        aria-label="清空搜索关键词"
                        onClick={() => {
                            setKeyword('');
                            setKeywordCommitted('');
                        }}
                    >
                        <X size={12} />
                    </button>
                ) : null}
            </div>

            <div className="query-history-filters">
                <div className="query-history-status-group" role="group" aria-label="按执行状态筛选">
                    {([
                        { value: 'ALL', label: '全部' },
                        { value: 'SUCCESS', label: '成功' },
                        { value: 'FAILED', label: '失败' },
                    ] as const).map((option) => (
                        <button
                            key={option.value}
                            type="button"
                            className={`query-history-filter-chip ${statusFilter === option.value ? 'is-active' : ''}`.trim()}
                            aria-pressed={statusFilter === option.value}
                            onClick={() => setStatusFilter(option.value)}
                        >
                            {option.label}
                        </button>
                    ))}
                </div>
                <div className="query-history-filter-actions">
                    {hasSelectedDataSource ? (
                        <button
                            type="button"
                            className={`query-history-filter-chip ${onlyCurrentDataSource ? 'is-active' : ''}`.trim()}
                            aria-pressed={onlyCurrentDataSource}
                            title="仅显示当前选中数据源的查询历史"
                            onClick={() => setOnlyCurrentDataSource(!onlyCurrentDataSource)}
                        >
                            当前源
                        </button>
                    ) : null}
                    <button
                        type="button"
                        className="query-history-icon-btn"
                        aria-label="刷新查询历史"
                        title="刷新"
                        disabled={loading || refreshing}
                        onClick={refetchHistory}
                    >
                        <RefreshCw size={12} className={refreshing ? 'animate-spin' : undefined} />
                    </button>
                    {(total > 0 || items.length > 0) ? (
                        <button
                            type="button"
                            className="query-history-icon-btn is-danger"
                            aria-label="清空查询历史"
                            title="清空本项目组下的查询历史"
                            disabled={clearing}
                            onClick={onRequestClearHistory}
                        >
                            <Trash2 size={12} />
                        </button>
                    ) : null}
                </div>
            </div>

            <div className="metadata-content query-history-list" onScroll={handleScroll}>
                {loading ? (
                    <div className="metadata-empty" role="status">
                        <Loader2 size={24} className="animate-spin" aria-hidden="true" />
                        <span className="sr-only">正在加载查询历史</span>
                    </div>
                ) : isError && items.length === 0 ? (
                    <div className="metadata-empty metadata-error-state" role="alert">
                        <AlertTriangle size={28} className="metadata-error-icon" />
                        <span>查询历史加载失败</span>
                        <button
                            type="button"
                            className="metadata-retry-button"
                            onClick={refetchHistory}
                        >
                            <RefreshCw size={12} />
                            <span>重试</span>
                        </button>
                    </div>
                ) : items.length === 0 ? (
                    <div className="metadata-empty">
                        <Clock size={30} className="metadata-empty-icon" />
                        <span>{hasActiveFilters ? '未找到匹配的查询历史' : '暂无查询历史'}</span>
                        {hasActiveFilters ? (
                            <button
                                type="button"
                                className="metadata-retry-button"
                                onClick={clearFilters}
                            >
                                清空筛选
                            </button>
                        ) : (
                            <span className="query-history-empty-hint">执行 SQL 后会自动记录在这里</span>
                        )}
                    </div>
                ) : (
                    <>
                        {items.map((item) => {
                            const isFailed = item.status === 'FAILED';
                            const isExpanded = expandedIds.has(item.id);
                            const isDeleting = deletingIds.has(item.id);
                            const contextLabel = item.databaseName
                                ? `${item.dataSourceName} / ${item.databaseName}`
                                : item.dataSourceName;

                            return (
                                <article
                                    key={item.id}
                                    className={`query-history-card ${isFailed ? 'is-failed' : 'is-success'} ${isExpanded ? 'is-expanded' : ''}`.trim()}
                                >
                                    <div className="query-history-card-top">
                                        <span
                                            className={`query-history-status-dot ${isFailed ? 'is-failed' : 'is-success'}`.trim()}
                                            aria-label={isFailed ? '执行失败' : '执行成功'}
                                        />
                                        <span className="query-history-context" title={contextLabel}>
                                            <Database size={11} className="query-history-ds-icon" aria-hidden="true" />
                                            <span className="query-history-context-text">{contextLabel}</span>
                                        </span>
                                        <time
                                            className="query-history-time"
                                            dateTime={item.executedAt}
                                            title={formatTimestamp(item.executedAt)}
                                        >
                                            {formatCompactExecutedAt(item.executedAt)}
                                        </time>
                                    </div>

                                    <button
                                        type="button"
                                        className="query-history-sql-trigger"
                                        aria-expanded={isExpanded}
                                        onClick={() => toggleExpand(item.id)}
                                    >
                                        <pre className={`query-history-sql ${isExpanded ? 'is-expanded' : ''}`.trim()}>
                                            {item.sql}
                                        </pre>
                                    </button>

                                    {isFailed && item.errorMessage ? (
                                        <div
                                            className={`query-history-error ${isExpanded ? 'is-expanded' : ''}`.trim()}
                                            title={item.errorMessage}
                                        >
                                            {item.errorMessage}
                                        </div>
                                    ) : null}

                                    <div className="query-history-card-footer">
                                        <div className="query-history-metrics">
                                            <span>{formatExecutionDuration(item.executionTimeMs)}</span>
                                            {!isFailed && item.rowCount !== null ? (
                                                <span>{item.rowCount.toLocaleString('zh-CN')} 行</span>
                                            ) : null}
                                            {isFailed ? (
                                                <span className="query-history-metric-failed">失败</span>
                                            ) : null}
                                        </div>
                                        <div className="query-history-actions">
                                            <button
                                                type="button"
                                                className="query-history-action-btn is-primary"
                                                aria-label="填入编辑器"
                                                title="填入编辑器并恢复数据源上下文"
                                                onClick={() => onApplyHistory(item)}
                                            >
                                                <CornerDownLeft size={12} />
                                                <span>填入</span>
                                            </button>
                                            <button
                                                type="button"
                                                className="query-history-action-btn"
                                                aria-label="复制 SQL"
                                                title="复制 SQL"
                                                onClick={() => onCopyHistorySql(item)}
                                            >
                                                <Copy size={12} />
                                            </button>
                                            <button
                                                type="button"
                                                className="query-history-action-btn is-danger"
                                                aria-label="删除该条历史"
                                                title="删除"
                                                disabled={isDeleting}
                                                onClick={() => onDeleteHistory(item.id)}
                                            >
                                                {isDeleting ? <Loader2 size={12} className="animate-spin" /> : <Trash2 size={12} />}
                                            </button>
                                        </div>
                                    </div>
                                </article>
                            );
                        })}
                        {loadingMore ? (
                            <div className="metadata-loading-more">
                                <Loader2 size={14} className="animate-spin" />
                                <span>加载更多...</span>
                            </div>
                        ) : isLoadMoreError ? (
                            <div className="query-history-load-more" role="alert">
                                <button
                                    type="button"
                                    className="metadata-retry-button"
                                    onClick={loadMore}
                                >
                                    <RefreshCw size={12} />
                                    <span>加载更多失败，点击重试</span>
                                </button>
                            </div>
                        ) : hasMore ? (
                            <div className="query-history-load-more">
                                <button
                                    type="button"
                                    className="metadata-retry-button"
                                    onClick={loadMore}
                                >
                                    加载更多
                                </button>
                            </div>
                        ) : null}
                    </>
                )}
            </div>
        </>
    );
}
