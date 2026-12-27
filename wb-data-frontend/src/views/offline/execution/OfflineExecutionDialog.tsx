import { useEffect, useMemo, useRef, useState } from 'react';
import {
    AlertCircle,
    Check,
    ChevronRight,
    ChevronsLeft,
    ChevronsRight,
    Copy,
    ExternalLink,
    History,
    LoaderCircle,
    RefreshCcw,
    Square,
    Terminal,
    X,
} from 'lucide-react';

import type {
    OfflineExecutionDetail,
    OfflineExecutionListItem,
} from '../../../api/offline';
import { Button } from '../../../components/ui/button';
import { ListShell } from '../../../components/ui/list/ListShell';
import { DataList, type DataListColumn } from '../../../components/ui/list/DataList';
import { StatusPill } from '../../../components/ui/list/StatusPill';
import {
    Dialog,
    DialogContent,
    DialogTitle,
} from '../../../components/ui/dialog';
import { SimpleSelect } from '../../../components/SimpleSelect';
import { Tooltip, TooltipContent, TooltipProvider, TooltipTrigger } from '../../../components/ui/tooltip';
import { useDelayedBusy } from '../../../hooks/useDelayedBusy';
import {
    getExecutionPresentation,
    getExecutionStatusLabel,
    isActiveStatus,
    isRunningStatus,
    isStoppable,
    isUserTaskId,
} from '../../../components/execution/executionPresentation';
import { ExecutionTaskLogPanel } from './ExecutionTaskLogPanel';
import {
    buildExecutionDetailHref,
    formatCompactDateTime,
    formatDurationMs,
    formatFullDateTime,
    formatTaskExecutionTime,
    getExecutionFailureBannerModel,
} from './formatUtils';
import './OfflineExecutionDialog.css';

const NARROW_VIEWPORT_BREAKPOINT = 1024;

function toStatusPillTone(dotTone: ReturnType<typeof getExecutionPresentation>['dotTone']) {
    if (dotTone === 'success') return 'success';
    if (dotTone === 'failed') return 'danger';
    if (dotTone === 'running') return 'info';
    return 'neutral';
}

interface OfflineExecutionDialogProps {
    open: boolean;
    taskName?: string | null;
    executions: OfflineExecutionListItem[];
    loading: boolean;
    listError?: string | null;
    detail: OfflineExecutionDetail | null;
    detailLoading: boolean;
    detailError?: string | null;
    activeExecutionId: string | null;
    actionPending: string | null;
    requestedByFilter: number | null;
    currentUserId: number | null;
    onOpenChange: (open: boolean) => void;
    onRefresh: () => void;
    onSelectExecution: (executionId: string) => void;
    onRetryDetail?: () => void;
    onStopAll: () => void;
    onRequestedByFilterChange: (requestedBy: number | null) => void;
}

interface OfflineExecutionListProps {
    executions: OfflineExecutionListItem[];
    listBusy: boolean;
    listError?: string | null;
    activeExecutionId: string | null;
    onSelectExecution: (executionId: string) => void;
    onRefresh?: () => void;
    filteredEmpty?: boolean;
    onClearFilter?: () => void;
}

export function OfflineExecutionList({
    executions,
    listBusy,
    listError = null,
    activeExecutionId,
    onSelectExecution,
    onRefresh,
    filteredEmpty = false,
    onClearFilter,
}: OfflineExecutionListProps) {
    const shellState = listBusy && executions.length === 0
        ? 'loading'
        : Boolean(listError) && executions.length === 0
            ? 'error'
            : filteredEmpty && executions.length === 0
                ? 'filtered-empty'
                : 'ready';

    return (
        <TooltipProvider delayDuration={150}>
            <ListShell
                state={shellState}
                isRefreshing={listBusy && executions.length > 0}
                errorMessage={listError ?? undefined}
                errorAction={onRefresh ? (
                    <Button type="button" variant="outline" size="sm" onClick={onRefresh}>
                        重试
                    </Button>
                ) : undefined}
                className="offline-execution-list-shell"
                filteredEmptyTitle="暂无匹配记录"
                filteredEmptyDescription="当前用户筛选下没有执行记录。"
                filteredEmptyAction={onClearFilter ? (
                    <Button type="button" variant="outline" size="sm" onClick={onClearFilter}>
                        查看全部用户
                    </Button>
                ) : undefined}
            >
                {listBusy && executions.length === 0 ? (
                    <div className="offline-execution-skeleton" role="status">
                        <span className="sr-only">正在加载执行记录</span>
                        {Array.from({ length: 5 }).map((_, index) => (
                            <div className="offline-execution-skeleton-row" key={index} aria-hidden="true">
                                <span className="skeleton-line offline-execution-skeleton-dot" />
                                <span className="skeleton-line offline-execution-skeleton-title" />
                            </div>
                        ))}
                    </div>
                ) : executions.map((item) => {
                    const presentation = getExecutionPresentation(item.status);
                    const label = item.displayName || item.executionId.slice(-8);
                    const fullStart = formatFullDateTime(item.startDate);
                    const compactStart = formatCompactDateTime(item.startDate);
                    const durationMs = item.durationMs != null
                        ? item.durationMs
                        : item.startDate && item.endDate
                            ? new Date(item.endDate).getTime() - new Date(item.startDate).getTime()
                            : null;
                    const active = item.executionId === activeExecutionId;

                    return (
                        <button
                            key={item.executionId}
                            type="button"
                            className={`offline-execution-row is-${presentation.dotTone}${active ? ' is-active' : ''}`}
                            aria-pressed={active}
                            onClick={() => onSelectExecution(item.executionId)}
                        >
                            <div className="offline-execution-row-main">
                                <div className="offline-execution-row-line1">
                                    <span className={`offline-execution-dot is-${presentation.dotTone}`} aria-hidden="true" />
                                    <strong className="offline-execution-row-name" title={label}>{label}</strong>
                                    <span className={`offline-execution-row-status is-${presentation.dotTone}`}>
                                        {getExecutionStatusLabel(item.status)}
                                    </span>
                                </div>
                                <div className="offline-execution-row-line2">
                                    <Tooltip>
                                        <TooltipTrigger asChild>
                                            <span className="offline-execution-row-time" title={fullStart}>
                                                {compactStart}
                                            </span>
                                        </TooltipTrigger>
                                        <TooltipContent className="tooltip-content z-[2400]" side="right">{fullStart}</TooltipContent>
                                    </Tooltip>
                                    <span className="offline-execution-row-duration">
                                        {formatDurationMs(durationMs)}
                                    </span>
                                </div>
                            </div>
                        </button>
                    );
                })}
            </ListShell>
        </TooltipProvider>
    );
}

interface OfflineExecutionParametersProps {
    parameters: OfflineExecutionDetail['parameters'];
}

export function OfflineExecutionParameters({ parameters }: OfflineExecutionParametersProps) {
    const columns: DataListColumn<OfflineExecutionDetail['parameters'][number]>[] = [
        {
            key: 'key',
            header: '参数',
            primary: true,
            mono: true,
            width: '30%',
            cell: (param) => <span className="offline-param-key">:{param.key}</span>,
        },
        {
            key: 'value',
            header: '值',
            truncate: true,
            width: '48%',
            cell: (param) => {
                const value = param.value === null ? '—' : param.value === '' ? '""' : param.value;
                return <span className="offline-param-val" title={param.value ?? '""'}>{value}</span>;
            },
        },
        {
            key: 'source',
            header: '来源',
            width: '22%',
            cell: (param) => (
                <StatusPill
                    tone={param.source === 'MANUAL_OVERRIDE' ? 'warning' : param.source === 'SYSTEM_TIME' ? 'info' : 'neutral'}
                    dot={false}
                >
                    {param.source === 'MANUAL_OVERRIDE' ? '手动覆盖' : param.source === 'SYSTEM_TIME' ? '时间' : '固定值'}
                </StatusPill>
            ),
        },
    ];

    return (
        <DataList
            rows={parameters}
            columns={columns}
            rowKey={(param) => param.key}
            ariaLabel="执行参数快照"
            className="wb-offline-params-grid wb-list-compact"
        />
    );
}

interface OfflineExecutionTaskTableProps {
    tasks: OfflineExecutionDetail['taskRuns'];
    onOpenLogs: (taskId: string) => void;
}

export function OfflineExecutionTaskTable({ tasks, onOpenLogs }: OfflineExecutionTaskTableProps) {
    const columns: DataListColumn<OfflineExecutionDetail['taskRuns'][number]>[] = [
        {
            key: 'node',
            header: '节点',
            primary: true,
            truncate: true,
            cell: (task) => (
                <Tooltip>
                    <TooltipTrigger asChild>
                        <strong className="offline-task-name" title={task.taskId}>{task.taskId}</strong>
                    </TooltipTrigger>
                    <TooltipContent className="tooltip-content z-[2400]">{task.taskId}</TooltipContent>
                </Tooltip>
            ),
        },
        {
            key: 'status',
            header: '状态',
            width: 96,
            cell: (task) => {
                const tone = getExecutionPresentation(task.status).dotTone;
                return (
                    <StatusPill tone={toStatusPillTone(tone)}>
                        {getExecutionStatusLabel(task.status)}
                    </StatusPill>
                );
            },
        },
        {
            key: 'executionTime',
            header: '执行时间',
            mono: true,
            width: 176,
            cell: (task) => {
                const timeInfo = formatTaskExecutionTime(task.startDate, task.endDate, task.status);
                return (
                    <Tooltip>
                        <TooltipTrigger asChild>
                            <span className="offline-task-time" title={timeInfo.tooltip}>{timeInfo.display}</span>
                        </TooltipTrigger>
                        <TooltipContent className="tooltip-content z-[2400]">{timeInfo.tooltip}</TooltipContent>
                    </Tooltip>
                );
            },
        },
        {
            key: 'duration',
            header: '耗时',
            mono: true,
            align: 'right',
            width: 76,
            cell: (task) => {
                const running = isRunningStatus(task.status);
                const duration = task.durationMs != null
                    ? task.durationMs
                    : task.startDate && task.endDate
                        ? new Date(task.endDate).getTime() - new Date(task.startDate).getTime()
                        : task.startDate && running
                            ? Date.now() - new Date(task.startDate).getTime()
                            : null;
                return formatDurationMs(duration);
            },
        },
        {
            key: 'actions',
            header: '操作',
            align: 'right',
            width: 110,
            cell: (task) => {
                const isFailed = getExecutionPresentation(task.status).dotTone === 'failed';
                return (
                    <button
                        type="button"
                        className={`offline-task-log-btn${isFailed ? ' is-failed' : ''}`}
                        aria-label={`查看 ${task.taskId} 日志`}
                        onClick={(event) => {
                            event.stopPropagation();
                            onOpenLogs(task.taskId);
                        }}
                    >
                        <Terminal size={13} aria-hidden="true" />
                        <span>查看日志</span>
                    </button>
                );
            },
        },
    ];

    return (
        <DataList
            rows={tasks}
            columns={columns}
            rowKey={(task) => task.taskId}
            ariaLabel="节点执行表"
            minWidth="600px"
            onRowClick={(task) => onOpenLogs(task.taskId)}
            rowAriaLabel={(task) => `查看节点 ${task.taskId} 日志`}
            rowClassName={(task) => (getExecutionPresentation(task.status).dotTone === 'failed' ? 'is-failed' : undefined)}
            className="wb-offline-task-grid wb-list-compact"
        />
    );
}

export function OfflineExecutionDialog({
    open,
    taskName,
    executions,
    loading,
    listError = null,
    detail,
    detailLoading,
    detailError = null,
    activeExecutionId,
    actionPending,
    requestedByFilter,
    currentUserId,
    onOpenChange,
    onRefresh,
    onSelectExecution,
    onRetryDetail,
    onStopAll,
    onRequestedByFilterChange,
}: OfflineExecutionDialogProps) {
    const [dialogEl, setDialogEl] = useState<HTMLDivElement | null>(null);
    const [isNarrowViewport, setIsNarrowViewport] = useState(() => (
        typeof window !== 'undefined' ? window.innerWidth < NARROW_VIEWPORT_BREAKPOINT : false
    ));
    const [sidebarOpen, setSidebarOpen] = useState(() => (
        typeof window !== 'undefined' ? window.innerWidth >= NARROW_VIEWPORT_BREAKPOINT : true
    ));
    const [logView, setLogView] = useState<{ taskId: string | null } | null>(null);
    const [paramsExpanded, setParamsExpanded] = useState(false);
    const [copiedId, setCopiedId] = useState(false);
    const sidebarBeforeLogRef = useRef<boolean | null>(null);
    const wasNarrowRef = useRef(typeof window !== 'undefined' ? window.innerWidth < NARROW_VIEWPORT_BREAKPOINT : false);
    const copyTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

    const listBusy = useDelayedBusy(loading);
    const detailBusy = useDelayedBusy(detailLoading);
    const requestedByOptions = currentUserId == null
        ? [{ label: '全部用户', value: 'ALL' }]
        : [
            { label: '全部用户', value: 'ALL' },
            { label: '仅我', value: 'ME' },
        ];

    const visibleTaskRuns = useMemo(
        () => detail?.taskRuns?.filter((task) => isUserTaskId(task.taskId)) ?? [],
        [detail],
    );
    const failureBanner = useMemo(
        () => (detail ? getExecutionFailureBannerModel(detail, visibleTaskRuns) : null),
        [detail, visibleTaskRuns],
    );
    const manualOverrideCount = useMemo(
        () => detail?.parameters?.filter((param) => param.source === 'MANUAL_OVERRIDE').length ?? 0,
        [detail],
    );
    const isFilteredEmpty = !loading && !listBusy && executions.length === 0 && requestedByFilter != null && !listError;
    const showFullDialogEmpty = !loading && !listBusy && executions.length === 0 && requestedByFilter == null && !listError;
    const showFullDialogError = !loading && !listBusy && executions.length === 0 && requestedByFilter == null && Boolean(listError);

    useEffect(() => {
        if (typeof window === 'undefined') return;
        wasNarrowRef.current = window.innerWidth < NARROW_VIEWPORT_BREAKPOINT;
        const handleResize = () => {
            const narrow = window.innerWidth < NARROW_VIEWPORT_BREAKPOINT;
            const crossedToNarrow = !wasNarrowRef.current && narrow;
            wasNarrowRef.current = narrow;
            setIsNarrowViewport(narrow);
            if (crossedToNarrow) {
                setSidebarOpen(false);
            }
        };
        window.addEventListener('resize', handleResize);
        return () => window.removeEventListener('resize', handleResize);
    }, []);

    useEffect(() => {
        if (!open) {
            setLogView(null);
            sidebarBeforeLogRef.current = null;
            setParamsExpanded(false);
            setCopiedId(false);
            return;
        }
        const narrow = typeof window !== 'undefined' && window.innerWidth < NARROW_VIEWPORT_BREAKPOINT;
        wasNarrowRef.current = narrow;
        setIsNarrowViewport(narrow);
        setSidebarOpen(!narrow);
    }, [open]);

    useEffect(() => {
        setLogView(null);
        if (sidebarBeforeLogRef.current !== null) {
            const restore = sidebarBeforeLogRef.current;
            sidebarBeforeLogRef.current = null;
            const narrow = typeof window !== 'undefined' && window.innerWidth < NARROW_VIEWPORT_BREAKPOINT;
            setSidebarOpen(narrow ? false : restore);
        }
        setParamsExpanded(false);
        setCopiedId(false);
    }, [activeExecutionId]);

    useEffect(() => () => {
        if (copyTimerRef.current) clearTimeout(copyTimerRef.current);
    }, []);

    const openLogs = (taskId: string | null) => {
        if (logView === null) {
            sidebarBeforeLogRef.current = sidebarOpen;
            setSidebarOpen(false);
        }
        setLogView({ taskId });
    };

    const closeLogs = () => {
        setLogView(null);
        if (sidebarBeforeLogRef.current !== null) {
            const restore = sidebarBeforeLogRef.current;
            sidebarBeforeLogRef.current = null;
            setSidebarOpen(isNarrowViewport ? false : restore);
        }
    };

    const handleSelectExecution = (executionId: string) => {
        setLogView(null);
        const restore = sidebarBeforeLogRef.current;
        sidebarBeforeLogRef.current = null;
        if (isNarrowViewport) {
            setSidebarOpen(false);
        } else if (restore !== null) {
            setSidebarOpen(restore);
        }
        onSelectExecution(executionId);
    };

    const handleCopyExecutionId = (executionId: string) => {
        void navigator.clipboard?.writeText(executionId);
        setCopiedId(true);
        if (copyTimerRef.current) clearTimeout(copyTimerRef.current);
        copyTimerRef.current = setTimeout(() => setCopiedId(false), 1500);
    };

    const detailTimeInfo = detail
        ? formatTaskExecutionTime(detail.startDate ?? detail.createdAt, detail.endDate, detail.status)
        : null;
    const detailTone = detail ? getExecutionPresentation(detail.status).dotTone : 'neutral';
    const normalizedTaskName = taskName?.trim() || null;
    const dialogTitleText = normalizedTaskName ? `执行记录 · ${normalizedTaskName}` : '执行记录';

    return (
        <Dialog open={open} onOpenChange={onOpenChange}>
            <DialogContent
                ref={setDialogEl}
                className="offline-execution-dialog"
                hideClose
                aria-describedby={undefined}
            >
                <TooltipProvider delayDuration={150}>
                    <div className="dialog-toolbar offline-dialog-toolbar">
                        <div className="offline-execution-toolbar-left">
                            {!sidebarOpen && !showFullDialogEmpty && !showFullDialogError && (
                                <button
                                    type="button"
                                    className="offline-history-pill-btn"
                                    aria-label="展开执行历史"
                                    aria-expanded={false}
                                    onClick={() => setSidebarOpen(true)}
                                >
                                    <ChevronsRight size={14} aria-hidden="true" />
                                    <span>历史({executions.length})</span>
                                </button>
                            )}
                            <DialogTitle
                                className="offline-execution-dialog-title min-w-0 truncate"
                                title={normalizedTaskName ? dialogTitleText : undefined}
                            >
                                {dialogTitleText}
                            </DialogTitle>
                        </div>
                        <div className="offline-execution-toolbar-right">
                            <Button type="button" variant="outline" size="sm" onClick={onRefresh}>
                                <RefreshCcw size={14} />
                                刷新
                            </Button>

                            {(executions.some((item) => isStoppable(item.status)) || actionPending === 'ALL') && (
                                <Button
                                    type="button"
                                    variant="outline"
                                    size="sm"
                                    className="offline-button-stop"
                                    onClick={onStopAll}
                                    disabled={actionPending === 'ALL'}
                                >
                                    {actionPending === 'ALL'
                                        ? <LoaderCircle size={14} className="offline-spin" />
                                        : <Square size={12} />}
                                    停止
                                </Button>
                            )}
                            <button
                                type="button"
                                aria-label="关闭"
                                data-slot="dialog-close"
                                className="dialog-close-button"
                                onClick={() => onOpenChange(false)}
                            >
                                <X size={16} />
                            </button>
                        </div>
                    </div>

                    {showFullDialogError ? (
                        <ListShell
                            state="error"
                            className="offline-execution-empty-shell"
                            errorMessage={listError ?? '暂时无法读取执行记录。'}
                            errorAction={(
                                <Button type="button" variant="outline" size="sm" onClick={onRefresh}>
                                    重试
                                </Button>
                            )}
                        />
                    ) : showFullDialogEmpty ? (
                        <ListShell
                            state="empty"
                            className="offline-execution-empty-shell"
                            emptyIcon={<History size={36} strokeWidth={1.2} aria-hidden="true" />}
                            emptyTitle="还没有执行记录"
                            emptyDescription="点击画布工具栏的「执行」运行当前任务"
                        />
                    ) : (
                        <div className={`offline-execution-layout${isNarrowViewport ? ' is-narrow' : ''}${sidebarOpen ? ' is-sidebar-open' : ' is-sidebar-collapsed'}`}>
                            {sidebarOpen && isNarrowViewport && (
                                <div
                                    className="offline-execution-sidebar-backdrop"
                                    aria-hidden="true"
                                    onClick={() => setSidebarOpen(false)}
                                />
                            )}

                            {sidebarOpen && (
                                <aside className="offline-execution-sidebar" aria-label="执行历史列表">
                                    <div className="offline-execution-sidebar-header">
                                        <div className="offline-execution-sidebar-top">
                                            <span className="offline-execution-sidebar-count">共 {executions.length} 条</span>
                                            <button
                                                type="button"
                                                className="offline-sidebar-collapse-btn"
                                                aria-label="收起执行历史"
                                                title="收起执行历史"
                                                onClick={() => setSidebarOpen(false)}
                                            >
                                                <ChevronsLeft size={14} aria-hidden="true" />
                                            </button>
                                        </div>
                                        <label className="offline-execution-filter">
                                            <span>用户</span>
                                            <div className="offline-execution-filter-control">
                                                <SimpleSelect
                                                    size="sm"
                                                    ariaLabel="按用户筛选"
                                                    options={requestedByOptions}
                                                    value={requestedByFilter == null ? 'ALL' : 'ME'}
                                                    menuPlacement="down"
                                                    menuContainer={dialogEl}
                                                    onChange={(value) => onRequestedByFilterChange(value === 'ME' ? currentUserId : null)}
                                                />
                                            </div>
                                        </label>
                                    </div>
                                    <div className="offline-execution-list">
                                        <OfflineExecutionList
                                            executions={executions}
                                            listBusy={listBusy}
                                            listError={listError}
                                            activeExecutionId={activeExecutionId}
                                            filteredEmpty={isFilteredEmpty}
                                            onRefresh={onRefresh}
                                            onClearFilter={() => onRequestedByFilterChange(null)}
                                            onSelectExecution={handleSelectExecution}
                                        />
                                    </div>
                                </aside>
                            )}

                            <section className="offline-execution-detail">
                                {logView !== null && detail ? (
                                    <ExecutionTaskLogPanel
                                        executionId={detail.executionId}
                                        taskId={logView.taskId}
                                        taskRuns={visibleTaskRuns}
                                        running={isActiveStatus(detail.status)}
                                        menuContainer={dialogEl}
                                        onBack={closeLogs}
                                        onSelectTask={(nextTaskId) => setLogView({ taskId: nextTaskId })}
                                    />
                                ) : detailBusy ? (
                                    <div className="offline-execution-detail-skeleton" role="status">
                                        <span className="sr-only">正在加载执行详情</span>
                                        <span className="skeleton-line offline-execution-detail-skeleton-title" aria-hidden="true" />
                                        <span className="skeleton-line offline-execution-detail-skeleton-line" aria-hidden="true" />
                                        <span className="skeleton-line offline-execution-detail-skeleton-line is-short" aria-hidden="true" />
                                        <span className="skeleton-line offline-execution-detail-skeleton-block" aria-hidden="true" />
                                    </div>
                                ) : detailError && !detail ? (
                                    <div className="offline-detail-error" role="alert">
                                        <strong>执行详情加载失败</strong>
                                        <p>{detailError}</p>
                                        <Button
                                            type="button"
                                            variant="outline"
                                            size="sm"
                                            onClick={onRetryDetail ?? onRefresh}
                                        >
                                            重试
                                        </Button>
                                    </div>
                                ) : detailLoading && !detail ? (
                                    <div className="offline-list-placeholder" aria-hidden="true" />
                                ) : !detail ? (
                                    isFilteredEmpty ? (
                                        <div className="offline-list-placeholder offline-list-placeholder-centered is-column">
                                            <span>当前用户筛选下没有执行记录</span>
                                            <Button
                                                type="button"
                                                variant="outline"
                                                size="sm"
                                                onClick={() => onRequestedByFilterChange(null)}
                                            >
                                                查看全部用户
                                            </Button>
                                        </div>
                                    ) : (
                                        <div className="offline-list-placeholder offline-list-placeholder-centered">
                                            选择左侧记录查看详情
                                        </div>
                                    )
                                ) : (
                                    <div className="offline-detail-body">
                                        <div className="offline-detail-summary-bar">
                                            <div className="offline-detail-meta-minimal">
                                                <StatusPill tone={toStatusPillTone(detailTone)}>
                                                    {getExecutionStatusLabel(detail.status)}
                                                </StatusPill>
                                                <Tooltip>
                                                    <TooltipTrigger asChild>
                                                        <span className="offline-detail-meta-time" title={detailTimeInfo?.tooltip}>
                                                            {detailTimeInfo?.display}
                                                        </span>
                                                    </TooltipTrigger>
                                                    <TooltipContent className="tooltip-content z-[2400]">{detailTimeInfo?.tooltip}</TooltipContent>
                                                </Tooltip>
                                                <span className="meta-divider">|</span>
                                                <span className="offline-branch-badge-tiny">{detail.branch ?? '—'}</span>
                                                <span className="meta-divider">|</span>
                                                <code className="meta-id-tiny" title={detail.executionId}>
                                                    {detail.executionId}
                                                </code>
                                                <Button
                                                    type="button"
                                                    variant="ghost"
                                                    size="icon-xs"
                                                    className="offline-copy-id-btn"
                                                    aria-label="复制执行 ID"
                                                    title="复制执行 ID"
                                                    onClick={() => handleCopyExecutionId(detail.executionId)}
                                                >
                                                    {copiedId ? <Check size={11} /> : <Copy size={11} />}
                                                </Button>
                                            </div>
                                            <div className="offline-detail-summary-actions">
                                                <Button
                                                    type="button"
                                                    variant="outline"
                                                    size="sm"
                                                    onClick={() => openLogs(null)}
                                                >
                                                    <Terminal size={13} aria-hidden="true" />
                                                    查看全部日志
                                                </Button>
                                                <a
                                                    className="offline-execution-ext-link"
                                                    href={buildExecutionDetailHref(detail.executionId)}
                                                    target="_blank"
                                                    rel="noopener noreferrer"
                                                >
                                                    完整详情页
                                                    <ExternalLink size={12} aria-hidden="true" />
                                                </a>
                                            </div>
                                        </div>

                                        {failureBanner && (
                                            <div className="offline-detail-failure-banner" role="alert">
                                                <AlertCircle size={15} className="offline-failure-banner-icon" aria-hidden="true" />
                                                <div className="offline-failure-banner-body">
                                                    <div className="offline-failure-banner-title-row">
                                                        <strong>{failureBanner.title}</strong>
                                                        {failureBanner.exitCode != null && (
                                                            <span className="offline-failure-exit-code">
                                                                退出码 {failureBanner.exitCode}
                                                            </span>
                                                        )}
                                                    </div>
                                                    {failureBanner.summary && (
                                                        <p className="offline-failure-banner-summary" title={failureBanner.summary}>
                                                            {failureBanner.summary}
                                                        </p>
                                                    )}
                                                </div>
                                                <button
                                                    type="button"
                                                    className="offline-failure-banner-action"
                                                    onClick={() => openLogs(failureBanner.targetTaskId)}
                                                >
                                                    <Terminal size={13} aria-hidden="true" />
                                                    {failureBanner.actionLabel}
                                                </button>
                                            </div>
                                        )}

                                        <div className="offline-detail-tasks">
                                            <div className="offline-detail-tasks-header">
                                                <span>节点执行详情</span>
                                                <em>{visibleTaskRuns.length} 个节点</em>
                                            </div>
                                            {visibleTaskRuns.length > 0 ? (
                                                <OfflineExecutionTaskTable
                                                    tasks={visibleTaskRuns}
                                                    onOpenLogs={(taskId) => openLogs(taskId)}
                                                />
                                            ) : (
                                                <div className="offline-detail-tasks-empty">
                                                    <span>暂无业务节点执行记录</span>
                                                    <Button
                                                        type="button"
                                                        variant="outline"
                                                        size="sm"
                                                        onClick={() => openLogs(null)}
                                                    >
                                                        <Terminal size={13} aria-hidden="true" />
                                                        查看全部日志
                                                    </Button>
                                                </div>
                                            )}
                                        </div>

                                        {detail.parameters && detail.parameters.length > 0 && (
                                            <div className="offline-detail-params-section">
                                                <button
                                                    type="button"
                                                    className="offline-params-toggle"
                                                    aria-expanded={paramsExpanded}
                                                    onClick={() => setParamsExpanded((prev) => !prev)}
                                                >
                                                    <ChevronRight
                                                        size={14}
                                                        className={`offline-params-toggle-icon${paramsExpanded ? ' is-expanded' : ''}`}
                                                        aria-hidden="true"
                                                    />
                                                    <span>执行参数（{detail.parameters.length} 个）</span>
                                                    {manualOverrideCount > 0 && (
                                                        <span className="offline-params-override-tag">
                                                            含 {manualOverrideCount} 个手动覆盖
                                                        </span>
                                                    )}
                                                </button>
                                                {paramsExpanded && (
                                                    <div className="offline-params-content">
                                                        <OfflineExecutionParameters parameters={detail.parameters} />
                                                    </div>
                                                )}
                                            </div>
                                        )}
                                    </div>
                                )}
                            </section>
                        </div>
                    )}
                </TooltipProvider>
            </DialogContent>
        </Dialog>
    );
}
