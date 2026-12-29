
import { Play, Square, Loader2, PanelLeftClose, PanelLeft, Star, Wand2, RefreshCw, Lock } from 'lucide-react';
import { Tooltip, TooltipContent, TooltipTrigger } from '../../../components/ui/tooltip';
import { DataSourceSelect, type DataSourceOption } from '../../../components/DataSourceSelect';
import type { DataSource } from '../../../api/datasource';

export interface QueryToolbarProps {
    // Toolbar - Sidebar toggle
    sidebarCollapsed: boolean;
    hasHiddenMetadataHint: boolean;
    toggleSidebar: () => void;
    isMac: boolean;

    // Toolbar - Data Source
    selectedDsId: string | null;
    selectedDsQueryReadOnly?: boolean;
    defaultDsId: string | null;
    toggleDefaultDataSource: () => void;
    dataSourceOptions: DataSourceOption[];
    selectedDsOption: DataSourceOption | null;
    applySelectedDataSource: (val: string, ds: DataSource | null) => void;
    setDsKeyword: (val: string) => void;
    loadingDs: boolean;
    loadingDsMore: boolean;
    dsHasMore: boolean;
    loadMoreDataSources: () => void;
    dsKeyword: string;

    // Toolbar - Database
    databaseOptions: DataSourceOption[];
    selectedDb: string | null;
    selectedDbOption: DataSourceOption | null;
    setSelectedDb: (val: string) => void;
    setDbKeyword: (val: string) => void;
    loadingDatabases: boolean;
    databasesError?: boolean;
    refetchDatabases?: () => void;
    dbKeyword: string;

    // Toolbar - Actions
    handleFormat: () => void;
    handleRunQuery: () => void;
    handleCancelQuery?: () => void;
    loadingQuery?: boolean;
    queryLoadingVisible: boolean;

}

export function QueryToolbar({
    sidebarCollapsed,
    hasHiddenMetadataHint,
    toggleSidebar,
    isMac,
    selectedDsId,
    selectedDsQueryReadOnly = false,
    defaultDsId,
    toggleDefaultDataSource,
    dataSourceOptions,
    selectedDsOption,
    applySelectedDataSource,
    setDsKeyword,
    loadingDs,
    loadingDsMore,
    dsHasMore,
    loadMoreDataSources,
    dsKeyword,
    databaseOptions,
    selectedDb,
    selectedDbOption,
    setSelectedDb,
    setDbKeyword,
    loadingDatabases,
    databasesError = false,
    refetchDatabases,
    dbKeyword,
    handleFormat,
    handleRunQuery,
    handleCancelQuery,
    loadingQuery = false,
    queryLoadingVisible,
}: QueryToolbarProps) {
    return (
        <header className={`query-toolbar ${sidebarCollapsed ? '' : 'has-left-separator'}`.trim()}>
                <div className="toolbar-left">
                    <Tooltip>
                            <TooltipTrigger asChild>
                                <button
                                    className={`sidebar-toggle-button toolbar-sidebar-toggle ${hasHiddenMetadataHint ? 'has-notice' : ''}`}
                                    onClick={toggleSidebar}
                                    aria-label={sidebarCollapsed ? '展开侧栏' : '收起侧栏'}
                                >
                                    {sidebarCollapsed ? <PanelLeft size={16} /> : <PanelLeftClose size={16} />}
                                    {hasHiddenMetadataHint ? <span className="sidebar-toggle-notice" aria-hidden="true" /> : null}
                                </button>
                            </TooltipTrigger>
                            <TooltipContent className="tooltip-content" side="bottom">
                                {sidebarCollapsed ? '展开侧栏' : '收起侧栏'} <kbd>{isMac ? '⌘' : 'Ctrl'}+B</kbd>
                            </TooltipContent>
                        </Tooltip>
                    <span className="toolbar-divider" />
                    <div className="toolbar-ds-group">
                        {selectedDsId ? (
                                <Tooltip>
                                    <TooltipTrigger asChild>
                                        <button
                                            type="button"
                                            className={`default-ds-button ${defaultDsId === selectedDsId ? 'is-active' : ''}`.trim()}
                                            onClick={toggleDefaultDataSource}
                                            aria-label={defaultDsId === selectedDsId ? '取消默认数据源' : '设为默认数据源'}
                                        >
                                            <Star size={15} />
                                        </button>
                                    </TooltipTrigger>
                                    <TooltipContent className="tooltip-content" side="bottom">
                                        {defaultDsId === selectedDsId ? '取消默认数据源' : '设为默认数据源'}
                                    </TooltipContent>
                                </Tooltip>
                        ) : null}
                        <DataSourceSelect
                            options={dataSourceOptions}
                            value={String(selectedDsId)}
                            selectedOption={selectedDsOption}
                            onChange={(val, option) => {
                                // Combobox may drop custom fields like `raw`; fall back to options list.
                                const raw =
                                    (option?.raw as DataSource | undefined)
                                    ?? (dataSourceOptions.find(o => o.value === val)?.raw as DataSource | undefined)
                                    ?? null;
                                applySelectedDataSource(val, raw);
                            }}
                            onInputChange={(val) => setDsKeyword(val)}
                            loading={loadingDs}
                            loadingMore={loadingDsMore}
                            hasMore={dsHasMore}
                            onLoadMore={loadMoreDataSources}
                            placeholder="搜索并选择数据源..."
                            theme="light"
                            size="compact"
                            className="query-toolbar-select query-toolbar-ds-select h-8 w-[184px]"
                            triggerClassName="text-sm font-medium text-foreground"
                            contentClassName="min-w-[240px]"
                            disableClientFilter
                            virtualize
                            virtualItemSize={32}
                            ariaLabel="数据源选择"
                            emptyText={dsKeyword ? '未找到匹配的数据源' : '暂无数据源'}
                        />
                    </div>
                    {selectedDsId && (
                        <>
                            <span className="breadcrumb-divider">/</span>
                            <DataSourceSelect
                                key={selectedDsId ?? 'no-ds'}
                                options={databaseOptions}
                                value={selectedDb ?? undefined}
                                selectedOption={selectedDbOption}
                                onChange={(val) => setSelectedDb(val)}
                                onInputChange={(val) => setDbKeyword(val)}
                                loading={loadingDatabases}
                                placeholder="选择数据库"
                                theme="light"
                                size="compact"
                                className="query-toolbar-select query-toolbar-db-select h-8 w-[168px]"
                                triggerClassName="text-sm font-medium text-foreground"
                                contentClassName="min-w-[200px]"
                                disableClientFilter
                                ariaLabel="数据库选择"
                                emptyText={databasesError ? '加载数据库失败' : (dbKeyword ? '未找到匹配数据库' : '暂无数据库')}
                            />
                            {databasesError && refetchDatabases ? (
                                <Tooltip>
                                    <TooltipTrigger asChild>
                                        <button
                                            type="button"
                                            className="toolbar-retry-button"
                                            onClick={refetchDatabases}
                                            aria-label="重新加载数据库"
                                        >
                                            <RefreshCw size={13} />
                                        </button>
                                    </TooltipTrigger>
                                    <TooltipContent className="tooltip-content" side="bottom">
                                        数据库加载失败，点击重试
                                    </TooltipContent>
                                </Tooltip>
                            ) : null}
                            {selectedDsQueryReadOnly ? (
                                <Tooltip>
                                    <TooltipTrigger asChild>
                                        <span
                                            className="inline-flex items-center gap-1 rounded border border-amber-500/30 bg-amber-500/10 px-2 py-0.5 text-xs font-medium text-amber-700 dark:text-amber-300 shrink-0"
                                            data-testid="query-readonly-badge"
                                        >
                                            <Lock size={11} aria-hidden="true" />
                                            仅只读
                                        </span>
                                    </TooltipTrigger>
                                    <TooltipContent className="tooltip-content" side="bottom">
                                        该数据源已开启自助查询只读保护，仅允许只读查询；离线开发任务写入不受影响
                                    </TooltipContent>
                                </Tooltip>
                            ) : null}
                        </>
                    )}
                </div>
                <div className="toolbar-right">
                    <Tooltip>
                            <TooltipTrigger asChild>
                                <button
                                    className="format-button-inline"
                                    onClick={handleFormat}
                                    aria-label="格式化 SQL"
                                >
                                    <Wand2 size={16} />
                                </button>
                            </TooltipTrigger>
                            <TooltipContent className="tooltip-content" side="bottom">
                                格式化 <kbd>{isMac ? '⌘' : 'Ctrl'}+⇧+F</kbd>
                            </TooltipContent>
                        </Tooltip>
                        {loadingQuery && handleCancelQuery ? (
                            <Tooltip>
                                <TooltipTrigger asChild>
                                    <button
                                        type="button"
                                        className="stop-query-button"
                                        onClick={handleCancelQuery}
                                        aria-label="停止执行"
                                    >
                                        <Square size={12} fill="currentColor" aria-hidden="true" />
                                        <span>停止</span>
                                    </button>
                                </TooltipTrigger>
                                <TooltipContent className="tooltip-content" side="bottom">
                                    停止当前 SQL 执行
                                </TooltipContent>
                            </Tooltip>
                        ) : null}
                        <Tooltip>
                            <TooltipTrigger asChild>
                                <button
                                    className="run-button"
                                    onClick={() => handleRunQuery()}
                                    disabled={queryLoadingVisible}
                                    aria-label="执行 SQL"
                                >
                                    {queryLoadingVisible ? <Loader2 className="animate-spin" size={16} /> : <Play size={16} fill="white" />}
                                </button>
                            </TooltipTrigger>
                            <TooltipContent className="tooltip-content" side="bottom">
                                执行 <kbd>{isMac ? '⌘' : 'Ctrl'}+↵</kbd>
                            </TooltipContent>
                        </Tooltip>
                </div>
            </header>
    );
}
