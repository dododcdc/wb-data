import { Code2, ShieldCheck, Terminal } from 'lucide-react';
import type { OperationsExecutionGraphNode, OperationsRerunGraphEdge } from '../../api/operations';
import { getQualityStatusMeta, type QualityCheckRunResponse } from '../../api/quality';
import {
    getExecutionPresentation,
    getExecutionStatusLabel,
    getTaskStatusIcon,
    isRunningStatus,
} from '../../components/execution/executionPresentation';
import { NodeKindIcon } from '../../components/execution/NodeKindIcon';
import { isOfflineFlowNodeKind } from '../../components/execution/offlineNodeKinds';
import { StatusPill } from '../../components/ui/list/StatusPill';
import { formatBrowserDateTime, formatDurationCompact as formatDuration } from '../../lib/dateTime';
import { getNodeInspectButtonLabel, type NodeTimelineSpan } from './instancePresentation';
import { OperationsOverviewDag } from './OperationsOverviewDag';
import { QualityResultsTable } from '../../components/quality/QualityResultsTable';

interface OperationsInstanceOverviewTabProps {
    overviewMode: 'list' | 'dag';
    hasOverviewDag: boolean;
    overviewNodes: OperationsExecutionGraphNode[];
    overviewEdges: OperationsRerunGraphEdge[];
    blockedUpstreamIds: ReadonlySet<string>;
    isExecutionActive: boolean;
    dagSelectedTaskId: string | null;
    timelineSpans: Map<string, NodeTimelineSpan>;
    qualityLogs?: QualityCheckRunResponse[];
    onSelectDagTask: (taskId: string) => void;
    onInspectNode: (taskId: string) => void;
    onViewLogs: (taskId: string) => void;
}

export function OperationsInstanceOverviewTab({
    overviewMode,
    hasOverviewDag,
    overviewNodes,
    overviewEdges,
    blockedUpstreamIds,
    isExecutionActive,
    dagSelectedTaskId,
    timelineSpans,
    qualityLogs = [],
    onSelectDagTask,
    onInspectNode,
    onViewLogs,
}: OperationsInstanceOverviewTabProps) {
    return (
        <section
            className={`operations-overview-panel${overviewMode === 'dag' && hasOverviewDag ? ' is-dag' : ''}`}
            role="tabpanel"
            aria-label="运行概览"
        >
            {overviewNodes.length === 0 ? (
                <div className="operations-execution-params__empty">暂无节点执行记录。</div>
            ) : overviewMode === 'dag' && hasOverviewDag ? (
                <OperationsOverviewDag
                    nodes={overviewNodes}
                    edges={overviewEdges}
                    blockedUpstreamIds={blockedUpstreamIds}
                    isExecutionActive={isExecutionActive}
                    selectedTaskId={dagSelectedTaskId}
                    onSelectTask={onSelectDagTask}
                    onInspectNode={onInspectNode}
                    onViewLogs={onViewLogs}
                />
            ) : (
                <div className="operations-overview-table-wrap">
                    <table className="operations-overview-table" aria-label="节点运行情况">
                        <thead>
                            <tr>
                                <th>节点</th>
                                <th>状态</th>
                                <th>开始时间</th>
                                <th>结束时间</th>
                                <th className="is-right">耗时</th>
                                <th>时间分布</th>
                                <th className="is-right">操作</th>
                            </tr>
                        </thead>
                        <tbody>
                            {overviewNodes.map((task) => {
                                const tone = getExecutionPresentation(task.status).dotTone;
                                const Icon = getTaskStatusIcon(task.status);
                                const isSkipped = task.status === 'SKIPPED';
                                const isNotRun = task.status === 'NOT_RUN';
                                const span = timelineSpans.get(task.taskId);
                                const statusLabel = isNotRun
                                    ? (blockedUpstreamIds.has(task.taskId)
                                        ? '未执行（上游失败）'
                                        : isExecutionActive
                                            ? '等待执行'
                                            : '未执行')
                                    : getExecutionStatusLabel(task.status);
                                return (
                                    <tr
                                        key={task.taskId}
                                        className={`${isSkipped ? 'is-skipped ' : ''}${isNotRun ? 'is-not-run ' : ''}${tone === 'failed' ? 'is-failed' : ''}`.trim() || undefined}
                                    >
                                        <td>
                                            <span className="operations-overview-node-cell">
                                                {hasOverviewDag ? (
                                                    <NodeKindIcon
                                                        kind={isOfflineFlowNodeKind(task.kind) ? task.kind : 'SHELL'}
                                                        size={14}
                                                        decorative
                                                    />
                                                ) : null}
                                                <span className="operations-overview-node-id" title={task.taskId}>
                                                    {task.taskId}
                                                </span>
                                            </span>
                                        </td>
                                        <td>
                                            <span className={`operations-execution-status operations-execution-status--${tone}`}>
                                                <Icon size={13} className={isRunningStatus(task.status) ? 'operations-execution-spin' : undefined} />
                                                {statusLabel}
                                            </span>
                                        </td>
                                        <td className="is-mono">{formatBrowserDateTime(task.startDate)}</td>
                                        <td className="is-mono">{formatBrowserDateTime(task.endDate)}</td>
                                        <td className="is-mono is-right">{formatDuration(task.durationMs)}</td>
                                        <td>
                                            {span?.hasBar ? (
                                                <div
                                                    className="operations-timeline-track"
                                                    title={`${formatBrowserDateTime(task.startDate)} → ${formatBrowserDateTime(task.endDate)} (${formatDuration(task.durationMs)})`}
                                                >
                                                    <span
                                                        className={`operations-timeline-bar operations-timeline-bar--${tone}`}
                                                        style={{
                                                            left: `${span.leftPct}%`,
                                                            width: `${span.widthPct}%`,
                                                        }}
                                                    />
                                                </div>
                                            ) : (
                                                <span className="operations-timeline-empty">—</span>
                                            )}
                                        </td>
                                        <td className="is-right">
                                            <div className="operations-overview-actions">
                                                {task.hasCodeSnapshot ? (
                                                    <button
                                                        type="button"
                                                        className="operations-overview-log-btn"
                                                        onClick={() => onInspectNode(task.taskId)}
                                                    >
                                                        <Code2 size={13} aria-hidden="true" />
                                                        {getNodeInspectButtonLabel(task.kind)}
                                                    </button>
                                                ) : null}
                                                <button
                                                    type="button"
                                                    className="operations-overview-log-btn"
                                                    disabled={isNotRun}
                                                    title={isNotRun ? '该节点未执行，暂无日志' : undefined}
                                                    aria-label={`查看 ${task.taskId} 日志`}
                                                    onClick={() => onViewLogs(task.taskId)}
                                                >
                                                    <Terminal size={13} aria-hidden="true" />
                                                    查看日志
                                                </button>
                                            </div>
                                        </td>
                                    </tr>
                                );
                            })}
                        </tbody>
                    </table>
                </div>
            )}

            {qualityLogs.length > 0 ? (
                <div className="ops-dq-instance-section" aria-label="数据质量校验结果">
                    {qualityLogs.map((run) => {
                        const statusMeta = getQualityStatusMeta(run.overallStatus);
                        return (
                            <div key={run.id ?? run.taskId} className="ops-dq-instance-card">
                                <div className="ops-dq-instance-card__head">
                                    <div className="ops-dq-instance-card__title">
                                        <ShieldCheck size={15} style={{ color: '#15803d' }} />
                                        <span>数据质量校验 · {run.taskId}</span>
                                        <StatusPill tone={statusMeta.tone}>{statusMeta.label}</StatusPill>
                                    </div>
                                    <span className="ops-dq-sub ops-dq-mono">
                                        {run.dataSourceName || `#${run.dataSourceId}`}
                                        {run.table ? ` · ${run.database ? `${run.database}.${run.table}` : run.table}` : ''}
                                        {` · 耗时 ${run.durationMs} ms`}
                                    </span>
                                </div>
                                <QualityResultsTable run={run} />
                            </div>
                        );
                    })}
                </div>
            ) : null}
        </section>
    );
}
