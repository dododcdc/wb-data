import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Popover as PopoverPrimitive } from '@base-ui/react/popover';
import { ArrowLeft, Check, ChevronDown, ExternalLink, Layers, Terminal } from 'lucide-react';

import {
    getOfflineExecutionLogs,
    type OfflineExecutionLogEntry,
    type OfflineExecutionTaskRun,
} from '../../../api/offline';
import LogViewer, { type LogViewerHandle } from '../../../components/execution/LogViewer';
import {
    getExecutionPresentation,
    getExecutionStatusLabel,
    isUserTaskId,
} from '../../../components/execution/executionPresentation';
import { useExecutionLogControls } from '../../../components/execution/useExecutionLogControls';
import { useDelayedBusy } from '../../../hooks/useDelayedBusy';
import { useAuthStore } from '../../../utils/auth';
import { getErrorMessage } from '../../../utils/error';
import { buildExecutionDetailHref } from './formatUtils';
import LogToolbar from './LogToolbar';

interface ExecutionTaskLogPanelProps {
    executionId: string;
    taskId: string | null;
    taskRuns?: OfflineExecutionTaskRun[];
    running: boolean;
    menuContainer?: HTMLElement | null;
    onBack: () => void;
    onSelectTask?: (taskId: string | null) => void;
}

export function ExecutionTaskLogPanel({
    executionId,
    taskId,
    taskRuns = [],
    running,
    menuContainer,
    onBack,
    onSelectTask,
}: ExecutionTaskLogPanelProps) {
    const groupId = useAuthStore((state) => state.currentGroup?.id ?? null);
    const [logs, setLogs] = useState<OfflineExecutionLogEntry[]>([]);
    const [logsLoading, setLogsLoading] = useState(true);
    const [logsError, setLogsError] = useState<string | null>(null);
    const [scopeOpen, setScopeOpen] = useState(false);
    const logViewerRef = useRef<LogViewerHandle>(null);
    const requestSeqRef = useRef(0);
    const inFlightRef = useRef(false);
    const prevPollStateRef = useRef({ executionId, taskId, running });
    const logsBusy = useDelayedBusy(logsLoading);

    const visibleTaskRuns = useMemo(
        () => taskRuns.filter((task) => isUserTaskId(task.taskId)),
        [taskRuns],
    );
    const selectedTask = useMemo(
        () => (taskId ? visibleTaskRuns.find((task) => task.taskId === taskId) ?? null : null),
        [taskId, visibleTaskRuns],
    );
    const selectedTaskTone = selectedTask ? getExecutionPresentation(selectedTask.status).dotTone : 'neutral';

    const {
        activeLevels,
        searchQuery,
        setSearchQuery,
        isAtBottom,
        setIsAtBottom,
        currentMatchIndex,
        displayedItems,
        matchIndices,
        currentMatchPosition,
        levelCounts,
        handleToggleLevel,
        handleNextMatch,
        handlePrevMatch,
        resetControls,
    } = useExecutionLogControls(logs, logViewerRef);

    const fetchLogs = useCallback(async (silent = false, force = false) => {
        if (!groupId) return;
        if (silent && !force && inFlightRef.current) return;
        const seq = (requestSeqRef.current += 1);
        inFlightRef.current = true;
        if (!silent) {
            setLogsLoading(true);
            setLogsError(null);
        }
        try {
            const nextLogs = await getOfflineExecutionLogs(groupId, executionId, taskId ?? undefined);
            if (seq !== requestSeqRef.current) return;
            setLogs(nextLogs);
            setLogsError(null);
        } catch (error) {
            if (seq !== requestSeqRef.current) return;
            if (!silent) {
                setLogsError(getErrorMessage(error, '暂时无法读取执行日志。'));
            }
        } finally {
            if (seq === requestSeqRef.current) {
                inFlightRef.current = false;
                setLogsLoading(false);
            }
        }
    }, [executionId, groupId, taskId]);

    useEffect(() => {
        setLogs([]);
        setLogsError(null);
        resetControls();
        setLogsLoading(true);
        void fetchLogs(false);
        return () => {
            requestSeqRef.current += 1;
            inFlightRef.current = false;
        };
    }, [fetchLogs, resetControls]);

    useEffect(() => {
        const prev = prevPollStateRef.current;
        prevPollStateRef.current = { executionId, taskId, running };

        if (prev.executionId === executionId && prev.taskId === taskId && prev.running && !running) {
            void fetchLogs(true, true);
            return;
        }

        if (!running) return;
        const timer = setInterval(() => {
            void fetchLogs(true);
        }, 3000);
        return () => clearInterval(timer);
    }, [executionId, fetchLogs, running, taskId]);

    const handleSelectScope = (nextTaskId: string | null) => {
        setScopeOpen(false);
        if (nextTaskId !== taskId) {
            onSelectTask?.(nextTaskId);
        }
    };

    const panelLabel = taskId ? `${taskId} 日志` : '全部日志';

    return (
        <section className="offline-execution-log-panel" aria-label={panelLabel}>
            <div className="offline-execution-log-header">
                <button type="button" className="offline-execution-log-back" onClick={onBack}>
                    <ArrowLeft size={14} aria-hidden="true" />
                    返回执行详情
                </button>

                <span className="offline-execution-log-divider" aria-hidden="true" />

                <PopoverPrimitive.Root open={scopeOpen} onOpenChange={setScopeOpen}>
                    <PopoverPrimitive.Trigger
                        type="button"
                        role="combobox"
                        aria-label="日志范围"
                        aria-expanded={scopeOpen}
                        className="offline-log-scope-trigger"
                        disabled={!onSelectTask}
                    >
                        {taskId === null ? (
                            <>
                                <Layers size={13} aria-hidden="true" />
                                <span className="offline-log-scope-label">全部日志（含编排层）</span>
                            </>
                        ) : (
                            <>
                                <span className={`offline-execution-dot is-${selectedTaskTone}`} aria-hidden="true" />
                                <span className="offline-log-scope-label is-mono" title={taskId}>{taskId}</span>
                            </>
                        )}
                        <ChevronDown size={13} className="offline-log-scope-caret" aria-hidden="true" />
                    </PopoverPrimitive.Trigger>
                    <PopoverPrimitive.Portal container={menuContainer}>
                        <PopoverPrimitive.Positioner
                            side="bottom"
                            sideOffset={4}
                            align="start"
                            className="pointer-events-auto isolate z-[2200]"
                        >
                            <PopoverPrimitive.Popup
                                data-slot="select-content"
                                className="offline-log-scope-popup pointer-events-auto relative isolate z-[2200]"
                            >
                                <div role="listbox" aria-label="选择日志范围" className="offline-log-scope-listbox">
                                    <button
                                        type="button"
                                        role="option"
                                        aria-selected={taskId === null}
                                        className={`offline-log-scope-option${taskId === null ? ' is-selected' : ''}`}
                                        onClick={() => handleSelectScope(null)}
                                    >
                                        <span className="offline-log-scope-option-main">
                                            <Layers size={13} aria-hidden="true" />
                                            <span>全部日志（含编排层）</span>
                                        </span>
                                        {taskId === null && <Check size={13} className="offline-log-scope-check" aria-hidden="true" />}
                                    </button>
                                    {visibleTaskRuns.length > 0 && <div className="offline-log-scope-sep" role="separator" />}
                                    {visibleTaskRuns.map((task) => {
                                        const tone = getExecutionPresentation(task.status).dotTone;
                                        const selected = taskId === task.taskId;
                                        return (
                                            <button
                                                key={task.taskId}
                                                type="button"
                                                role="option"
                                                aria-selected={selected}
                                                className={`offline-log-scope-option${selected ? ' is-selected' : ''}`}
                                                onClick={() => handleSelectScope(task.taskId)}
                                            >
                                                <span className="offline-log-scope-option-main">
                                                    <span className={`offline-execution-dot is-${tone}`} aria-hidden="true" />
                                                    <span className="offline-log-scope-option-name" title={task.taskId}>
                                                        {task.taskId}
                                                    </span>
                                                </span>
                                                <span className="offline-log-scope-option-meta">
                                                    <span className={`offline-log-scope-status is-${tone}`}>
                                                        {getExecutionStatusLabel(task.status)}
                                                    </span>
                                                    {selected && <Check size={13} className="offline-log-scope-check" aria-hidden="true" />}
                                                </span>
                                            </button>
                                        );
                                    })}
                                </div>
                            </PopoverPrimitive.Popup>
                        </PopoverPrimitive.Positioner>
                    </PopoverPrimitive.Portal>
                </PopoverPrimitive.Root>

                <a
                    className="offline-execution-ext-link offline-execution-log-ext-link"
                    href={buildExecutionDetailHref(executionId, taskId)}
                    target="_blank"
                    rel="noopener noreferrer"
                >
                    完整详情页
                    <ExternalLink size={12} aria-hidden="true" />
                </a>
            </div>

            <LogToolbar
                levelCounts={levelCounts}
                activeLevels={activeLevels}
                onToggleLevel={handleToggleLevel}
                onSearch={setSearchQuery}
                searchQuery={searchQuery}
                onScrollToBottom={() => logViewerRef.current?.scrollToBottom()}
                isAtBottom={isAtBottom}
                matchCount={matchIndices.length}
                currentMatchIndex={currentMatchIndex}
                onNextMatch={handleNextMatch}
                onPrevMatch={handlePrevMatch}
            />

            {logsBusy ? (
                <div className="log-viewer-loading" role="status">
                    <span className="sr-only">正在加载日志</span>
                    <div className="log-viewer-skeleton" aria-hidden="true">
                        {Array.from({ length: 12 }).map((_, i) => (
                            <div key={i} className="log-line-skeleton">
                                <span className="skeleton-block w-16" />
                                <span className="skeleton-block w-10" />
                                <span className="skeleton-block w-full" />
                            </div>
                        ))}
                    </div>
                </div>
            ) : logsError ? (
                <div className="log-viewer-error" role="alert">
                    <p>{logsError}</p>
                    <button type="button" onClick={() => { void fetchLogs(); }}>重试</button>
                </div>
            ) : logsLoading && logs.length === 0 ? (
                <div className="offline-execution-log-pending" aria-hidden="true" />
            ) : logs.length === 0 ? (
                <div className="log-viewer-empty-state">
                    {taskId !== null ? (
                        <>
                            <strong>当前节点暂无日志</strong>
                            <p>该节点尚未输出日志，或执行在编排阶段提前结束。</p>
                            {onSelectTask && (
                                <button
                                    type="button"
                                    className="offline-log-empty-action"
                                    onClick={() => onSelectTask(null)}
                                >
                                    <Terminal size={13} aria-hidden="true" />
                                    查看全部日志
                                </button>
                            )}
                        </>
                    ) : (
                        <>
                            <strong>暂无日志</strong>
                            <p>{running ? '执行进行中，日志生成后将自动刷新。' : '本次执行暂无可展示的日志记录。'}</p>
                        </>
                    )}
                </div>
            ) : displayedItems.length === 0 ? (
                <div className="log-viewer-empty-state">
                    <strong>当前筛选条件下暂无匹配日志</strong>
                    <p>可清空关键词或级别筛选后重新查看。</p>
                    <button
                        type="button"
                        className="offline-log-empty-action"
                        onClick={resetControls}
                    >
                        重置筛选
                    </button>
                </div>
            ) : (
                <LogViewer
                    ref={logViewerRef}
                    items={displayedItems}
                    searchQuery={searchQuery}
                    currentMatchPosition={currentMatchPosition}
                    onAtBottomChange={setIsAtBottom}
                    hideTaskColumn={taskId !== null}
                />
            )}
        </section>
    );
}
