import { useCallback, useEffect, useRef, useState } from 'react';
import { ArrowLeft } from 'lucide-react';

import { getOfflineExecutionLogs, type OfflineExecutionLogEntry, type OfflineExecutionTaskRun } from '../../../api/offline';
import LogViewer, { type LogViewerHandle } from '../../../components/execution/LogViewer';
import { getExecutionStatusLabel } from '../../../components/execution/executionPresentation';
import { useExecutionLogControls } from '../../../components/execution/useExecutionLogControls';
import { useDelayedBusy } from '../../../hooks/useDelayedBusy';
import { SimpleSelect } from '../../../components/SimpleSelect';
import { useAuthStore } from '../../../utils/auth';
import { getErrorMessage } from '../../../utils/error';
import LogToolbar from './LogToolbar';

interface ExecutionTaskLogPanelProps {
    executionId: string;
    taskId: string;
    running: boolean;
    tasks: OfflineExecutionTaskRun[];
    menuContainer?: HTMLElement | null;
    onSelectTask: (taskId: string) => void;
    onBack: () => void;
}

export function ExecutionTaskLogPanel({
    executionId,
    taskId,
    running,
    tasks,
    menuContainer,
    onSelectTask,
    onBack,
}: ExecutionTaskLogPanelProps) {
    const groupId = useAuthStore((state) => state.currentGroup?.id ?? null);
    const [logs, setLogs] = useState<OfflineExecutionLogEntry[]>([]);
    const [logsLoading, setLogsLoading] = useState(true);
    const [logsError, setLogsError] = useState<string | null>(null);
    const logViewerRef = useRef<LogViewerHandle>(null);
    const logsBusy = useDelayedBusy(logsLoading);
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

    const fetchLogs = useCallback(async (silent = false) => {
        if (!groupId) return;
        if (!silent) {
            setLogsLoading(true);
            setLogsError(null);
        }
        try {
            const nextLogs = await getOfflineExecutionLogs(groupId, executionId, taskId);
            setLogs(nextLogs);
            setLogsError(null);
        } catch (error) {
            setLogsError(getErrorMessage(error, '暂时无法读取执行日志。'));
        } finally {
            if (!silent) setLogsLoading(false);
        }
    }, [executionId, groupId, taskId]);

    useEffect(() => {
        setLogs([]);
        setLogsError(null);
        resetControls();
        setLogsLoading(true);
        void fetchLogs();
    }, [fetchLogs, resetControls]);

    useEffect(() => {
        if (!running) return;
        const timer = setInterval(() => { void fetchLogs(true); }, 3000);
        return () => clearInterval(timer);
    }, [fetchLogs, running]);

    return (
        <section className="offline-execution-log-panel" aria-label={`${taskId} 日志`}>
            <div className="offline-execution-log-header">
                <button type="button" className="offline-execution-log-back" onClick={onBack}>
                    <ArrowLeft size={14} />
                    返回执行详情
                </button>
                <SimpleSelect
                    size="sm"
                    ariaLabel="切换日志节点"
                    className="offline-execution-log-task-select"
                    options={tasks.length > 0
                        ? tasks.map((task) => ({
                            label: `${task.taskId} · ${getExecutionStatusLabel(task.status)}`,
                            value: task.taskId,
                        }))
                        : [{ label: taskId, value: taskId }]}
                    value={taskId}
                    menuPlacement="down"
                    menuContainer={menuContainer}
                    onChange={onSelectTask}
                />
            </div>
            <LogToolbar
                levelCounts={levelCounts}
                activeLevels={activeLevels}
                onToggleLevel={handleToggleLevel}
                onSearch={setSearchQuery}
                onScrollToBottom={() => logViewerRef.current?.scrollToBottom()}
                isAtBottom={isAtBottom}
                matchCount={matchIndices.length}
                currentMatchIndex={currentMatchIndex}
                onNextMatch={handleNextMatch}
                onPrevMatch={handlePrevMatch}
            />
            {logsBusy ? (
                <div className="log-viewer-loading">
                    <div className="log-viewer-skeleton">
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
                <div className="log-viewer-error">
                    <p>{logsError}</p>
                    <button type="button" onClick={() => { void fetchLogs(); }}>重试</button>
                </div>
            ) : logsLoading && logs.length === 0 ? (
                <div className="offline-execution-log-pending" aria-hidden="true" />
            ) : (
                <LogViewer
                    ref={logViewerRef}
                    items={displayedItems}
                    searchQuery={searchQuery}
                    currentMatchPosition={currentMatchPosition}
                    onAtBottomChange={setIsAtBottom}
                    hideTaskColumn
                />
            )}
        </section>
    );
}
