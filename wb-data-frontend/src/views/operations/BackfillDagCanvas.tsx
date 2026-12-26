import { useEffect, useMemo, useRef, useState } from 'react';
import {
    Handle,
    Position,
    type Edge,
    type Node,
    type NodeProps,
} from '@xyflow/react';
import {
    Check,
    CheckSquare,
    GitBranch,
    Info,
    List,
    Lock,
    Maximize2,
    RotateCcw,
    Search,
} from 'lucide-react';

import type { BackfillPreviewFlowEdge, BackfillPreviewFlowNode } from '../../api/backfill';
import { buildDagEdgeMarker, buildDagLayoutKey } from '../../components/dag/dagCanvasConfig';
import { ReadOnlyDagCanvas } from '../../components/dag/ReadOnlyDagCanvas';
import { autoLayout } from '../../lib/dagLayout';
import { formatSchedulePeriodBadge } from './backfillMeta';
import './BackfillDagCanvas.css';

const GRAPH_AUTO_LIST_THRESHOLD = 50;

interface BackfillDagCanvasProps {
    flows: BackfillPreviewFlowNode[];
    edges: BackfillPreviewFlowEdge[];
    disabled?: boolean;
    onToggleNode: (flowId: string) => void;
    onSelectAll: () => void;
    onSelectRootsOnly: () => void;
}

interface BackfillDagNodeData extends Record<string, unknown> {
    flowId: string;
    flowPath: string;
    root: boolean;
    selected: boolean;
    depth: number;
    schedulePeriod: string | null;
    instanceCount: number;
    disabled: boolean;
    onToggle: () => void;
}

const FIT_VIEW_OPTIONS = { padding: 0.16, maxZoom: 0.95 };

function BackfillDagNode({ data }: NodeProps<Node<BackfillDagNodeData>>) {
    const roleLabel = data.root ? '起点' : data.selected ? '本次补数' : '跳过';
    const stateClass = data.root
        ? 'is-root'
        : data.selected
            ? 'is-selected'
            : 'is-skipped';

    const handleActivate = () => {
        if (data.disabled) return;
        data.onToggle();
    };

    return (
        <div
            role="checkbox"
            aria-checked={data.selected}
            aria-disabled={data.root || data.disabled}
            aria-label={`${data.flowId}，${roleLabel}`}
            tabIndex={data.disabled ? -1 : 0}
            className={`backfill-dag-card ${stateClass}${data.disabled ? ' is-disabled' : ''}`}
            title={data.flowPath || data.flowId}
            onClick={handleActivate}
            onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                    e.preventDefault();
                    handleActivate();
                }
            }}
        >
            <Handle type="target" position={Position.Left} className="backfill-dag-handle" />
            <div className="backfill-dag-card__top">
                <span className="backfill-dag-card__check" aria-hidden="true">
                    {data.root ? (
                        <Lock size={11} />
                    ) : data.selected ? (
                        <Check size={12} strokeWidth={2.8} />
                    ) : null}
                </span>
                <span className="backfill-dag-card__title">{data.flowId}</span>
            </div>
            <div className="backfill-dag-card__bottom">
                <span className="backfill-dag-card__meta">
                    <span className="backfill-dag-period-pill">
                        {formatSchedulePeriodBadge(data.schedulePeriod)}
                    </span>
                    {data.selected && data.instanceCount > 0 ? (
                        <span className="backfill-dag-count-pill">{data.instanceCount} 次</span>
                    ) : null}
                </span>
                <span className={`backfill-dag-role-pill ${stateClass}`}>{roleLabel}</span>
            </div>
            <Handle type="source" position={Position.Right} className="backfill-dag-handle" />
        </div>
    );
}

const NODE_TYPES = { backfillNode: BackfillDagNode };

export function BackfillDagCanvas({
    flows,
    edges,
    disabled = false,
    onToggleNode,
    onSelectAll,
    onSelectRootsOnly,
}: BackfillDagCanvasProps) {
    const tooLargeForDefaultGraph = flows.length > GRAPH_AUTO_LIST_THRESHOLD;
    const [viewMode, setViewMode] = useState<'graph' | 'list'>(() =>
        tooLargeForDefaultGraph ? 'list' : 'graph',
    );
    const [listKeyword, setListKeyword] = useState('');
    const [fitTrigger, setFitTrigger] = useState(0);
    const [hint, setHint] = useState<string | null>(null);
    const onToggleNodeRef = useRef(onToggleNode);
    onToggleNodeRef.current = onToggleNode;

    useEffect(() => {
        if (tooLargeForDefaultGraph) {
            setViewMode('list');
        }
    }, [tooLargeForDefaultGraph]);

    const selectedCount = useMemo(() => flows.filter((f) => f.selected).length, [flows]);
    const rootCount = useMemo(() => flows.filter((f) => f.root).length, [flows]);
    const allSelected = selectedCount === flows.length;
    const rootsOnly = selectedCount === rootCount;

    const { layoutNodes, layoutEdges, layoutKey } = useMemo(() => {
        const selectedSet = new Set(flows.filter((f) => f.selected).map((f) => f.flowId));
        const rawNodes: Node<BackfillDagNodeData>[] = flows.map((f) => ({
            id: f.flowId,
            type: 'backfillNode',
            position: { x: 0, y: 0 },
            data: {
                flowId: f.flowId,
                flowPath: f.flowPath,
                root: f.root,
                selected: f.selected,
                depth: f.depth,
                schedulePeriod: f.schedulePeriod,
                instanceCount: f.instanceCount,
                disabled,
                onToggle: () => {
                    if (f.root) {
                        setHint(`「${f.flowId}」是起点任务，如需取消请返回上一步调整`);
                        return;
                    }
                    setHint(null);
                    onToggleNodeRef.current(f.flowId);
                },
            },
        }));

        const rawEdges: Edge[] = edges.map((e) => {
            const active = selectedSet.has(e.source) && selectedSet.has(e.target);
            const color = active ? '#b45309' : 'rgba(120, 113, 108, 0.35)';
            return {
                id: `${e.source}->${e.target}`,
                source: e.source,
                target: e.target,
                type: 'smoothstep',
                animated: false,
                style: {
                    stroke: color,
                    strokeWidth: active ? 1.8 : 1.3,
                    strokeDasharray: active ? undefined : '4 3',
                },
                markerEnd: buildDagEdgeMarker(color),
            };
        });

        const positioned = rawNodes.length > 0
            ? autoLayout(rawNodes, rawEdges, 'LR', { nodeWidth: 236, nodeHeight: 74 }) as Node<BackfillDagNodeData>[]
            : [];

        const key = buildDagLayoutKey(
            flows.map((f) => f.flowId),
            edges,
        );

        return { layoutNodes: positioned, layoutEdges: rawEdges, layoutKey: key };
    }, [flows, edges, disabled]);

    const filteredListFlows = useMemo(() => {
        const q = listKeyword.trim().toLowerCase();
        if (!q) return flows;
        return flows.filter((f) =>
            f.flowId.toLowerCase().includes(q) || (f.flowPath || '').toLowerCase().includes(q),
        );
    }, [flows, listKeyword]);

    return (
        <div className="backfill-dag-shell">
            <div className="backfill-dag-toolbar">
                <div className="backfill-dag-summary">
                    <span className="backfill-dag-count">
                        已选 {selectedCount} / {flows.length} 个任务
                    </span>
                    <span className="backfill-dag-legend" aria-hidden="true">
                        <span className="backfill-dag-legend-item">
                            <span className="backfill-dag-swatch is-root" />起点 ({rootCount})
                        </span>
                        <span className="backfill-dag-legend-item">
                            <span className="backfill-dag-swatch is-selected" />补数
                        </span>
                        <span className="backfill-dag-legend-item">
                            <span className="backfill-dag-swatch is-skipped" />跳过
                        </span>
                    </span>
                </div>

                <div className="backfill-dag-actions">
                    <div className="backfill-dag-view-switch" role="group" aria-label="依赖视图切换">
                        <button
                            type="button"
                            className={`backfill-dag-view-btn${viewMode === 'graph' ? ' is-active' : ''}`}
                            onClick={() => setViewMode('graph')}
                        >
                            <GitBranch size={12} />
                            依赖图
                        </button>
                        <button
                            type="button"
                            className={`backfill-dag-view-btn${viewMode === 'list' ? ' is-active' : ''}`}
                            onClick={() => setViewMode('list')}
                        >
                            <List size={12} />
                            列表
                        </button>
                    </div>

                    <button
                        type="button"
                        className="backfill-dag-tool-btn"
                        disabled={disabled || allSelected}
                        onClick={() => {
                            setHint(null);
                            onSelectAll();
                        }}
                    >
                        <CheckSquare size={12} />
                        全选下游
                    </button>
                    <button
                        type="button"
                        className="backfill-dag-tool-btn"
                        disabled={disabled || rootsOnly}
                        onClick={() => {
                            setHint(null);
                            onSelectRootsOnly();
                        }}
                    >
                        <RotateCcw size={12} />
                        仅留起点
                    </button>
                    {viewMode === 'graph' ? (
                        <button
                            type="button"
                            className="backfill-dag-tool-btn"
                            onClick={() => setFitTrigger((v) => v + 1)}
                        >
                            <Maximize2 size={12} />
                            居中
                        </button>
                    ) : null}
                </div>
            </div>

            {tooLargeForDefaultGraph && viewMode === 'list' ? (
                <div className="backfill-dag-notice">
                    <Info size={13} />
                    <span>
                        当前下游拓扑共 {flows.length} 个任务（超过 {GRAPH_AUTO_LIST_THRESHOLD} 个），已自动切换为高性能列表视图，您仍可随时切回依赖图查看。
                    </span>
                </div>
            ) : null}

            {hint ? (
                <div className="backfill-dag-notice">
                    <Info size={13} />
                    <span>{hint}</span>
                </div>
            ) : null}

            {viewMode === 'graph' ? (
                <ReadOnlyDagCanvas
                    wrapperClassName="backfill-dag-reactflow-wrap"
                    nodes={layoutNodes}
                    edges={layoutEdges}
                    nodeTypes={NODE_TYPES}
                    layoutKey={layoutKey}
                    fitTrigger={fitTrigger}
                    fitViewOptions={FIT_VIEW_OPTIONS}
                />
            ) : (
                <div className="backfill-dag-list-panel">
                    <div className="backfill-dag-list-search">
                        <Search size={13} />
                        <input
                            type="text"
                            aria-label="筛选下游任务"
                            placeholder="搜索任务名或目录路径…"
                            value={listKeyword}
                            onChange={(e) => setListKeyword(e.target.value)}
                        />
                    </div>
                    <div className="backfill-dag-list-scroll">
                        {filteredListFlows.map((node) => (
                            <label
                                key={node.flowId}
                                className={`backfill-dag-list-row${node.selected ? ' is-selected' : ' is-skipped'}`}
                            >
                                <input
                                    type="checkbox"
                                    checked={node.selected}
                                    disabled={node.root || disabled}
                                    onChange={() => onToggleNode(node.flowId)}
                                />
                                <span className={`backfill-dag-depth-pill${node.root ? ' is-root' : ''}`}>
                                    {node.root ? '起点' : `L${node.depth}`}
                                </span>
                                <span className="backfill-dag-list-id">{node.flowId}</span>
                                <span className="backfill-dag-period-pill">
                                    {formatSchedulePeriodBadge(node.schedulePeriod)}
                                </span>
                                {node.selected && node.instanceCount > 0 ? (
                                    <span className="backfill-dag-count-pill">{node.instanceCount} 次</span>
                                ) : null}
                                {node.upstreamFlowIds.length > 0 ? (
                                    <span className="backfill-dag-list-up" title={node.upstreamFlowIds.join(', ')}>
                                        上游: {node.upstreamFlowIds.join(', ')}
                                    </span>
                                ) : null}
                            </label>
                        ))}
                        {filteredListFlows.length === 0 ? (
                            <div className="backfill-dag-list-empty">未找到匹配的下游任务</div>
                        ) : null}
                    </div>
                </div>
            )}
        </div>
    );
}
