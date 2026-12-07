import { useMemo, useState } from 'react';
import {
    Handle,
    Position,
    type Edge,
    type Node,
    type NodeProps,
} from '@xyflow/react';
import { Code2, RotateCcw, Terminal } from 'lucide-react';
import type { OfflineFlowNodeKind } from '../../api/offline';
import type { OperationsExecutionGraphNode, OperationsRerunGraphEdge } from '../../api/operations';
import { buildDagLayoutKey } from '../../components/dag/dagCanvasConfig';
import { buildDagEdgeMarker, ReadOnlyDagCanvas } from '../../components/dag/ReadOnlyDagCanvas';
import {
    getExecutionPresentation,
    getExecutionStatusLabel,
    getTaskStatusIcon,
    isRunningStatus,
} from '../../components/execution/executionPresentation';
import { NodeKindIcon } from '../../components/execution/NodeKindIcon';
import {
    getOfflineNodeKindClassName,
    getOfflineNodeKindLabel,
} from '../../components/execution/offlineNodeKinds';
import { formatBrowserDateTime, formatDurationCompact } from '../../lib/dateTime';
import { getNodeInspectButtonLabel } from './instancePresentation';
import {
    resolveOperationsDagNodeKind as resolveNodeKind,
    resolveOperationsDagStatusTone as resolveStatusTone,
} from './operationsDagHelpers';
import { computeRerunCanvasLayout } from './rerunSelection';
import './OperationsOverviewDag.css';

interface OperationsOverviewDagProps {
    nodes: OperationsExecutionGraphNode[];
    edges: OperationsRerunGraphEdge[];
    blockedUpstreamIds: ReadonlySet<string>;
    isExecutionActive: boolean;
    selectedTaskId: string | null;
    onSelectTask: (taskId: string) => void;
    onInspectNode: (taskId: string) => void;
    onViewLogs: (taskId: string) => void;
}

interface OverviewDagNodeData extends Record<string, unknown> {
    taskId: string;
    kind: OfflineFlowNodeKind;
    status: string;
    durationLabel: string;
    blockedByUpstream: boolean;
    isExecutionActive: boolean;
    selected: boolean;
    onSelect: () => void;
}

const OVERVIEW_FIT_VIEW_OPTIONS = { padding: 0.2, maxZoom: 1.08 };

function OverviewDagNode({ data }: NodeProps<Node<OverviewDagNodeData>>) {
    const kindClass = getOfflineNodeKindClassName(data.kind);
    const kindLabel = getOfflineNodeKindLabel(data.kind);
    const statusTone = resolveStatusTone(data.status);
    const StatusIcon = getTaskStatusIcon(data.status);
    const statusText = data.status === 'NOT_RUN'
        ? (data.blockedByUpstream ? '未执行（上游失败）' : data.isExecutionActive ? '等待执行' : '未执行')
        : getExecutionStatusLabel(data.status);
    const isNotRun = data.status === 'NOT_RUN';

    return (
        <div
            role="button"
            tabIndex={0}
            aria-pressed={data.selected}
            aria-label={`${data.taskId}，状态 ${statusText}`}
            className={`operations-overview-dag-card nodrag nopan is-${statusTone}${isNotRun ? ' is-not-run' : ''}${data.selected ? ' is-selected' : ''}`}
            onClick={(event) => {
                event.stopPropagation();
                data.onSelect();
            }}
            onKeyDown={(event) => {
                if (event.key === ' ' || event.key === 'Enter') {
                    event.preventDefault();
                    event.stopPropagation();
                    data.onSelect();
                }
            }}
        >
            <Handle
                type="target"
                position={Position.Top}
                className="operations-overview-dag-handle"
                isConnectable={false}
            />
            <div className="operations-overview-dag-card__top">
                <span
                    className={`operations-overview-dag-kind is-${kindClass}`}
                    title={kindLabel}
                    aria-label={kindLabel}
                >
                    <NodeKindIcon kind={data.kind} size={13} decorative />
                </span>
                <strong className="operations-overview-dag-card__title" title={data.taskId}>
                    {data.taskId}
                </strong>
            </div>
            <div className="operations-overview-dag-card__bottom">
                <span className={`operations-execution-status operations-execution-status--${statusTone}`}>
                    <StatusIcon size={12} className={isRunningStatus(data.status) ? 'operations-execution-spin' : undefined} />
                    {statusText}
                </span>
                <span className="operations-overview-dag-card__duration">{data.durationLabel}</span>
            </div>
            <Handle
                type="source"
                position={Position.Bottom}
                className="operations-overview-dag-handle"
                isConnectable={false}
            />
        </div>
    );
}

const OVERVIEW_NODE_TYPES = {
    overviewNode: OverviewDagNode,
};

export function OperationsOverviewDag({
    nodes,
    edges,
    blockedUpstreamIds,
    isExecutionActive,
    selectedTaskId,
    onSelectTask,
    onInspectNode,
    onViewLogs,
}: OperationsOverviewDagProps) {
    const [fitTrigger, setFitTrigger] = useState(0);

    const activeNode = useMemo(() => {
        if (nodes.length === 0) return null;
        if (selectedTaskId) {
            const match = nodes.find((node) => node.taskId === selectedTaskId);
            if (match) return match;
        }
        return nodes.find((node) => getExecutionPresentation(node.status).dotTone === 'failed')
            ?? nodes.find((node) => node.status !== 'NOT_RUN')
            ?? nodes[0];
    }, [nodes, selectedTaskId]);

    const selectedTaskIdResolved = activeNode?.taskId ?? null;

    const layoutKey = useMemo(
        () => buildDagLayoutKey(nodes.map((node) => node.taskId), edges),
        [edges, nodes],
    );

    const positions = useMemo(
        () => computeRerunCanvasLayout(nodes, edges),
        [edges, nodes],
    );

    const nodeStatusById = useMemo(
        () => new Map(nodes.map((node) => [node.taskId, node.status])),
        [nodes],
    );

    const rfNodes = useMemo<Node<OverviewDagNodeData>[]>(() => (
        nodes.map((node) => ({
            id: node.taskId,
            type: 'overviewNode',
            position: positions[node.taskId] ?? { x: 0, y: 0 },
            draggable: false,
            selectable: false,
            connectable: false,
            style: { pointerEvents: 'all' },
            data: {
                taskId: node.taskId,
                kind: resolveNodeKind(node.kind),
                status: node.status,
                durationLabel: formatDurationCompact(node.durationMs),
                blockedByUpstream: blockedUpstreamIds.has(node.taskId),
                isExecutionActive,
                selected: selectedTaskIdResolved === node.taskId,
                onSelect: () => onSelectTask(node.taskId),
            },
        }))
    ), [blockedUpstreamIds, isExecutionActive, nodes, onSelectTask, positions, selectedTaskIdResolved]);

    const rfEdges = useMemo<Edge[]>(() => (
        edges.map((edge) => {
            const sourceStatus = nodeStatusById.get(edge.source) ?? 'NOT_RUN';
            const targetStatus = nodeStatusById.get(edge.target) ?? 'NOT_RUN';
            const sourceTone = resolveStatusTone(sourceStatus);
            const targetNotRun = targetStatus === 'NOT_RUN';
            const stroke = sourceTone === 'failed'
                ? 'var(--color-error)'
                : targetNotRun
                    ? 'rgba(140, 130, 120, 0.35)'
                    : 'var(--color-brand)';
            return {
                id: `${edge.source}->${edge.target}`,
                source: edge.source,
                target: edge.target,
                type: 'default',
                markerEnd: buildDagEdgeMarker(stroke, 13),
                style: {
                    stroke,
                    strokeWidth: sourceTone === 'failed' || !targetNotRun ? 1.8 : 1.4,
                    strokeDasharray: targetNotRun ? '5 4' : undefined,
                },
            };
        })
    ), [edges, nodeStatusById]);

    const statusSummary = useMemo(() => {
        let failed = 0;
        let success = 0;
        let notRun = 0;
        for (const node of nodes) {
            if (node.status === 'NOT_RUN') notRun++;
            else if (resolveStatusTone(node.status) === 'failed') failed++;
            else if (resolveStatusTone(node.status) === 'success') success++;
        }
        const parts = [`共 ${nodes.length} 个节点`];
        if (success > 0) parts.push(`${success} 成功`);
        if (failed > 0) parts.push(`${failed} 失败`);
        if (notRun > 0) parts.push(`${notRun} 未执行`);
        return parts.join(' · ');
    }, [nodes]);

    const activeStatusLabel = activeNode
        ? (activeNode.status === 'NOT_RUN'
            ? (blockedUpstreamIds.has(activeNode.taskId) ? '未执行（上游失败）' : isExecutionActive ? '等待执行' : '未执行')
            : getExecutionStatusLabel(activeNode.status))
        : '';

    return (
        <div className="operations-overview-dag-shell">
            <div className="operations-overview-dag-toolbar">
                <span className="operations-overview-dag-summary">{statusSummary}</span>
                <button
                    type="button"
                    className="operations-rerun-tool-btn"
                    onClick={() => setFitTrigger((count) => count + 1)}
                >
                    <RotateCcw size={12} aria-hidden="true" />
                    重置视图
                </button>
            </div>

            <ReadOnlyDagCanvas
                wrapperClassName="operations-overview-dag-flow"
                nodes={rfNodes}
                edges={rfEdges}
                nodeTypes={OVERVIEW_NODE_TYPES}
                layoutKey={layoutKey}
                fitTrigger={fitTrigger}
                fitViewOptions={OVERVIEW_FIT_VIEW_OPTIONS}
            />

            {activeNode ? (
                <div className="operations-overview-dag-inspector" aria-label="选中节点摘要">
                    <div className="operations-overview-dag-inspector__info">
                        <span className="operations-overview-dag-inspector__name" title={activeNode.taskId}>
                            {activeNode.taskId}
                        </span>
                        <span className={`operations-execution-status operations-execution-status--${resolveStatusTone(activeNode.status)}`}>
                            {activeStatusLabel}
                        </span>
                        <span className="operations-overview-dag-inspector__meta">
                            开始 {formatBrowserDateTime(activeNode.startDate)}
                        </span>
                        <span className="operations-overview-dag-inspector__meta">
                            耗时 {formatDurationCompact(activeNode.durationMs)}
                        </span>
                    </div>
                    <div className="operations-overview-dag-inspector__actions">
                        {activeNode.hasCodeSnapshot ? (
                            <button
                                type="button"
                                className="operations-overview-log-btn"
                                onClick={() => onInspectNode(activeNode.taskId)}
                            >
                                <Code2 size={13} aria-hidden="true" />
                                {getNodeInspectButtonLabel(activeNode.kind)}
                            </button>
                        ) : null}
                        <button
                            type="button"
                            className="operations-overview-log-btn"
                            disabled={activeNode.status === 'NOT_RUN'}
                            title={activeNode.status === 'NOT_RUN' ? '该节点未执行，暂无日志' : undefined}
                            onClick={() => onViewLogs(activeNode.taskId)}
                        >
                            <Terminal size={13} aria-hidden="true" />
                            查看日志
                        </button>
                    </div>
                </div>
            ) : null}
        </div>
    );
}
