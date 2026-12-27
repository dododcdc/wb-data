import { useEffect, useMemo, useRef, useState } from 'react';
import { Handle, Position, type Edge, type Node, type NodeProps, type NodeTypes } from '@xyflow/react';
import { GitFork, List, Maximize2 } from 'lucide-react';

import {
    getCatalogLayerLabel,
    type CatalogLineageEdge,
    type CatalogLineageNode,
} from '../../api/catalog';
import { getQualityStatusMeta } from '../../api/quality';
import { buildDagEdgeMarker, buildDagLayoutKey } from '../../components/dag/dagCanvasConfig';
import { ReadOnlyDagCanvas } from '../../components/dag/ReadOnlyDagCanvas';
import { autoLayout } from '../../lib/dagLayout';

interface CatalogLineageGraphProps {
    nodes: CatalogLineageNode[];
    edges: CatalogLineageEdge[];
    onSelectTable: (node: CatalogLineageNode) => void;
}

interface LineageNodeData extends Record<string, unknown> {
    item: CatalogLineageNode;
    onSelect: (node: CatalogLineageNode) => void;
}

const NODE_WIDTH = 228;
const NODE_HEIGHT = 82;

function LineageTableNode({ data }: NodeProps<Node<LineageNodeData>>) {
    const { item, onSelect } = data;
    const layerClass = `is-${String(item.layer || 'other').toLowerCase()}`;
    const qStatus = item.latestQualityStatus;

    return (
        <div
            className={`cat-lineage-node ${item.center ? 'is-center' : 'is-clickable'}`}
            onClick={() => {
                if (!item.center) {
                    onSelect(item);
                }
            }}
            role={item.center ? undefined : 'button'}
            tabIndex={item.center ? -1 : 0}
            onKeyDown={(e) => {
                if (!item.center && (e.key === 'Enter' || e.key === ' ')) {
                    e.preventDefault();
                    onSelect(item);
                }
            }}
        >
            <Handle type="target" position={Position.Left} className="cat-lineage-handle" />
            <div className="cat-lineage-node__top">
                <span className={`cat-layer-pill ${layerClass}`}>{getCatalogLayerLabel(item.layer)}</span>
                <span className="cat-lineage-node__ds">{item.dataSourceType}</span>
                {qStatus ? (
                    <span
                        className={`cat-lineage-qdot is-${qStatus.toLowerCase()}`}
                        title={`最近质量校验：${getQualityStatusMeta(qStatus).label}`}
                    />
                ) : null}
                {item.center ? <span className="cat-lineage-node__center-tag">当前表</span> : null}
            </div>
            <div className="cat-lineage-node__title" title={item.database ? `${item.database}.${item.table}` : item.table}>
                {item.table}
            </div>
            <div className="cat-lineage-node__meta">
                <span className="cat-lineage-node__db">{item.database || item.dataSourceName}</span>
                <span>产 {item.producerCount} · 消 {item.consumerCount}</span>
            </div>
            <Handle type="source" position={Position.Right} className="cat-lineage-handle" />
        </div>
    );
}

const NODE_TYPES: NodeTypes = {
    catalogTable: LineageTableNode,
};

export function CatalogLineageGraph({ nodes, edges, onSelectTable }: CatalogLineageGraphProps) {
    const [viewMode, setViewMode] = useState<'dag' | 'list'>('dag');
    const [fitTrigger, setFitTrigger] = useState(0);
    const onSelectRef = useRef(onSelectTable);
    onSelectRef.current = onSelectTable;

    const centerKey = useMemo(() => nodes.find((n) => n.center)?.tableKey ?? '', [nodes]);
    useEffect(() => {
        setViewMode('dag');
    }, [centerKey]);

    const { rfNodes, rfEdges, layoutKey } = useMemo(() => {
        const handleSelect = (node: CatalogLineageNode) => onSelectRef.current(node);
        const rawNodes: Node<LineageNodeData>[] = nodes.map((item) => ({
            id: item.tableKey,
            type: 'catalogTable',
            position: { x: 0, y: 0 },
            data: { item, onSelect: handleSelect },
        }));

        const rawEdges: Edge[] = edges.map((edge) => {
            const firstFlow = edge.flowIds[0] ?? '';
            const shortFirst = firstFlow.length > 20 ? `${firstFlow.slice(0, 19)}…` : firstFlow;
            const label = edge.flowIds.length === 1
                ? shortFirst
                : edge.flowIds.length > 1
                    ? `${shortFirst} +${edge.flowIds.length - 1}`
                    : '';
            const stroke = edge.edgeKind === 'TRANSFER' ? '#0f766e' : 'var(--color-text-muted)';
            return {
                id: `${edge.sourceKey}->${edge.targetKey}`,
                source: edge.sourceKey,
                target: edge.targetKey,
                type: 'smoothstep',
                label,
                labelStyle: { fontSize: 10, fill: 'var(--color-text-secondary)', fontWeight: 500 },
                labelBgStyle: { fill: 'var(--color-bg-primary)', fillOpacity: 0.94 },
                labelBgPadding: [5, 2] as [number, number],
                style: {
                    stroke,
                    strokeWidth: 1.5,
                    strokeDasharray: edge.edgeKind === 'TRANSFER' ? '4 2' : undefined,
                },
                markerEnd: buildDagEdgeMarker(edge.edgeKind === 'TRANSFER' ? '#0f766e' : '#a8a29e', 14),
            };
        });

        const laidOut = autoLayout(rawNodes, rawEdges, 'LR', {
            nodeWidth: NODE_WIDTH,
            nodeHeight: NODE_HEIGHT,
            ranksep: 170,
            nodesep: 48,
        }) as Node<LineageNodeData>[];

        return {
            rfNodes: laidOut,
            rfEdges: rawEdges,
            layoutKey: buildDagLayoutKey(laidOut.map((n) => n.id), rawEdges),
        };
    }, [edges, nodes]);

    const upstreamNodes = useMemo(() => nodes.filter((n) => n.depth < 0).sort((a, b) => b.depth - a.depth), [nodes]);
    const downstreamNodes = useMemo(() => nodes.filter((n) => n.depth > 0).sort((a, b) => a.depth - b.depth), [nodes]);

    if (nodes.length <= 1) {
        return (
            <div className="cat-empty-box">
                当前表尚未与其他表形成跨表血缘连线（仅被单表读取、写入或质量校验）。
            </div>
        );
    }

    return (
        <div className="cat-lineage-box">
            <div className="cat-lineage-toolbar">
                <div className="cat-lineage-stats">
                    <span>上游表 <strong>{upstreamNodes.length}</strong> 张</span>
                    <span className="cat-dot-sep">·</span>
                    <span>下游表 <strong>{downstreamNodes.length}</strong> 张</span>
                    <span className="cat-dot-sep">·</span>
                    <span className="cat-lineage-hint">点击上下游表节点可切换查看其血缘</span>
                </div>
                <div className="cat-lineage-actions">
                    <div className="cat-seg">
                        <button
                            type="button"
                            className={`cat-seg__btn ${viewMode === 'dag' ? 'is-active' : ''}`}
                            onClick={() => setViewMode('dag')}
                        >
                            <GitFork size={12} />
                            血缘图
                        </button>
                        <button
                            type="button"
                            className={`cat-seg__btn ${viewMode === 'list' ? 'is-active' : ''}`}
                            onClick={() => setViewMode('list')}
                        >
                            <List size={12} />
                            列表
                        </button>
                    </div>
                    {viewMode === 'dag' ? (
                        <button
                            type="button"
                            className="cat-icon-btn"
                            onClick={() => setFitTrigger((v) => v + 1)}
                            title="居中自适应"
                        >
                            <Maximize2 size={13} />
                            居中
                        </button>
                    ) : null}
                </div>
            </div>

            {viewMode === 'dag' ? (
                <ReadOnlyDagCanvas
                    wrapperClassName="cat-lineage-canvas"
                    nodes={rfNodes}
                    edges={rfEdges}
                    nodeTypes={NODE_TYPES}
                    layoutKey={layoutKey}
                    fitTrigger={fitTrigger}
                    fitViewOptions={{ padding: 0.22, minZoom: 0.45, maxZoom: 1.05 }}
                />
            ) : (
                <div className="cat-lineage-list-grid">
                    <div className="cat-lineage-list-col">
                        <div className="cat-lineage-list-col__head">上游来源表（{upstreamNodes.length}）</div>
                        {upstreamNodes.length === 0 ? (
                            <div className="cat-muted-empty">无上游表</div>
                        ) : upstreamNodes.map((n) => (
                            <button
                                key={n.tableKey}
                                type="button"
                                className="cat-lineage-list-item"
                                onClick={() => onSelectTable(n)}
                            >
                                <span className={`cat-layer-pill is-${String(n.layer).toLowerCase()}`}>
                                    {getCatalogLayerLabel(n.layer)}
                                </span>
                                <span className="cat-lineage-list-item__name">
                                    {n.database ? `${n.database}.${n.table}` : n.table}
                                </span>
                                <span className="cat-lineage-list-item__hop">上游 {Math.abs(n.depth)} 层</span>
                            </button>
                        ))}
                    </div>
                    <div className="cat-lineage-list-col">
                        <div className="cat-lineage-list-col__head">下游影响表（{downstreamNodes.length}）</div>
                        {downstreamNodes.length === 0 ? (
                            <div className="cat-muted-empty">无下游表</div>
                        ) : downstreamNodes.map((n) => (
                            <button
                                key={n.tableKey}
                                type="button"
                                className="cat-lineage-list-item"
                                onClick={() => onSelectTable(n)}
                            >
                                <span className={`cat-layer-pill is-${String(n.layer).toLowerCase()}`}>
                                    {getCatalogLayerLabel(n.layer)}
                                </span>
                                <span className="cat-lineage-list-item__name">
                                    {n.database ? `${n.database}.${n.table}` : n.table}
                                </span>
                                <span className="cat-lineage-list-item__hop">下游 {n.depth} 层</span>
                            </button>
                        ))}
                    </div>
                </div>
            )}
        </div>
    );
}
