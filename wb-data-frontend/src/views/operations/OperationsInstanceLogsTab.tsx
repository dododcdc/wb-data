import type { OperationsExecutionTaskRun } from '../../api/operations';
import {
    getExecutionPresentation,
    getExecutionStatusLabel,
    getTaskStatusIcon,
    isRunningStatus,
} from '../../components/execution/executionPresentation';
import LogViewer, { type LogViewerItem } from '../../components/execution/LogViewer';
import { ListShell } from '../../components/ui/list/ListShell';
import { formatBrowserDateTime, formatDurationCompact as formatDuration } from '../../lib/dateTime';

interface OperationsInstanceLogsTabProps {
    visibleTaskRuns: OperationsExecutionTaskRun[];
    selectedTaskId: string | undefined;
    logsLoading: boolean;
    logsError: boolean;
    logItems: LogViewerItem[];
    logsTotal?: number;
    searchText: string;
    onSelectTask: (taskId: string) => void;
    onRetryLogs: () => void;
}

export function OperationsInstanceLogsTab({
    visibleTaskRuns,
    selectedTaskId,
    logsLoading,
    logsError,
    logItems,
    logsTotal = logItems.length,
    searchText,
    onSelectTask,
    onRetryLogs,
}: OperationsInstanceLogsTabProps) {
    return (
        <div className="operations-execution-logs-split" role="tabpanel" aria-label="执行日志">
            <aside className="operations-execution-tasks" aria-label="节点列表">
                <div className="operations-execution-tasks-header">
                    <span>执行节点</span>
                    <span className="operations-execution-tasks-count">{visibleTaskRuns.length}</span>
                </div>
                <ListShell
                    state={visibleTaskRuns.length === 0 ? 'empty' : 'ready'}
                    className="operations-instance-list-shell"
                    emptyTitle="暂无节点"
                >
                    <div className="operations-execution-task-list">
                        {visibleTaskRuns.map((task) => {
                            const tone = getExecutionPresentation(task.status).dotTone;
                            const Icon = getTaskStatusIcon(task.status);
                            const isSkipped = task.status === 'SKIPPED';
                            return (
                                <button
                                    key={task.taskId}
                                    type="button"
                                    className={`operations-execution-task${selectedTaskId === task.taskId ? ' is-active' : ''}${isSkipped ? ' is-skipped' : ''}`}
                                    onClick={() => onSelectTask(task.taskId)}
                                    aria-label={`查看 ${task.taskId} 日志`}
                                >
                                    <span className="operations-execution-task__main">
                                        <span className="operations-execution-task__name" title={task.taskId}>{task.taskId}</span>
                                        <span className={`operations-execution-status operations-execution-status--${tone}`}>
                                            <Icon size={13} className={isRunningStatus(task.status) ? 'operations-execution-spin' : undefined} />
                                            {getExecutionStatusLabel(task.status)}
                                        </span>
                                    </span>
                                    <span className="operations-execution-task__meta">
                                        <span>{formatBrowserDateTime(task.startDate)}</span>
                                        <span>{formatDuration(task.durationMs)}</span>
                                    </span>
                                </button>
                            );
                        })}
                    </div>
                </ListShell>
            </aside>

            <div className="operations-execution-logs">
                <div className="operations-execution-log-frame">
                    <div className="operations-execution-log-surface">
                        {logsLoading || selectedTaskId === undefined ? (
                            <div className="operations-execution-log-loading" role="status">
                                {Array.from({ length: 8 }).map((_, index) => (
                                    <span key={index} />
                                ))}
                            </div>
                        ) : logsError ? (
                            <div className="operations-execution-log-error" role="alert">
                                <span>日志加载失败。</span>
                                <button type="button" onClick={onRetryLogs}>重试</button>
                            </div>
                        ) : (
                            <LogViewer
                                items={logItems}
                                searchQuery={searchText}
                                currentMatchPosition={-1}
                                hideTaskColumn
                                emptyText={logsTotal > 0 ? '当前级别筛选下暂无日志，可勾选 DEBUG / TRACE 或点击上方级别按钮查看。' : '暂无日志'}
                            />
                        )}
                    </div>
                </div>
            </div>
        </div>
    );
}
