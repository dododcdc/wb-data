import '@xyflow/react/dist/style.css';
import type { ReactNode } from 'react';
import {
    Background,
    BackgroundVariant,
    Controls,
    MarkerType,
    ReactFlow,
    ReactFlowProvider,
    type Edge,
    type Node,
    type NodeTypes,
} from '@xyflow/react';
import { DAG_BACKGROUND_DEFAULTS, type DagFitViewOptions } from './dagCanvasConfig';
import { useDagAutoFit } from './useDagAutoFit';

export function buildDagEdgeMarker(color: string, size = 13) {
    return {
        type: MarkerType.ArrowClosed,
        width: size,
        height: size,
        color,
    };
}

export interface ReadOnlyDagCanvasProps<TNodeData extends Record<string, unknown>> {
    wrapperClassName: string;
    nodes: Node<TNodeData>[];
    edges: Edge[];
    nodeTypes: NodeTypes;
    layoutKey: string;
    fitTrigger?: number;
    fitViewOptions: DagFitViewOptions;
    animatedFitDuration?: number;
    backgroundSize?: number;
    backgroundColor?: string;
    emptyOverlay?: ReactNode;
}

function ReadOnlyDagCanvasInner<TNodeData extends Record<string, unknown>>({
    wrapperClassName,
    nodes,
    edges,
    nodeTypes,
    layoutKey,
    fitTrigger = 0,
    fitViewOptions,
    animatedFitDuration = 200,
    backgroundSize = DAG_BACKGROUND_DEFAULTS.size,
    backgroundColor = DAG_BACKGROUND_DEFAULTS.color,
    emptyOverlay,
}: ReadOnlyDagCanvasProps<TNodeData>) {
    useDagAutoFit({
        layoutKey,
        fitTrigger,
        fitViewOptions,
        animatedDuration: animatedFitDuration,
    });

    return (
        <div className={wrapperClassName}>
            {emptyOverlay}
            <ReactFlow
                nodes={nodes}
                edges={edges}
                nodeTypes={nodeTypes}
                proOptions={{ hideAttribution: true }}
                fitView
                fitViewOptions={fitViewOptions}
                nodesDraggable={false}
                nodesConnectable={false}
                elementsSelectable={false}
            >
                <Background
                    variant={BackgroundVariant.Dots}
                    gap={DAG_BACKGROUND_DEFAULTS.gap}
                    size={backgroundSize}
                    color={backgroundColor}
                />
                <Controls showInteractive={false} />
            </ReactFlow>
        </div>
    );
}

export function ReadOnlyDagCanvas<TNodeData extends Record<string, unknown>>(
    props: ReadOnlyDagCanvasProps<TNodeData>,
) {
    return (
        <ReactFlowProvider>
            <ReadOnlyDagCanvasInner {...props} />
        </ReactFlowProvider>
    );
}
