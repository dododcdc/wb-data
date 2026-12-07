import { MarkerType } from '@xyflow/react';

export interface DagFitViewOptions {
    padding?: number;
    maxZoom?: number;
    minZoom?: number;
}

export const DAG_BACKGROUND_DEFAULTS = {
    gap: 20,
    size: 1.4,
    color: 'rgba(120, 100, 80, 0.2)',
} as const;

export function buildDagLayoutKey(
    nodeIds: readonly string[],
    edges: readonly { source: string; target: string }[],
): string {
    return `${nodeIds.join(',')}::${edges.map((edge) => `${edge.source}->${edge.target}`).join(',')}`;
}

export function buildDagEdgeMarker(color: string, size = 13) {
    return {
        type: MarkerType.ArrowClosed,
        width: size,
        height: size,
        color,
    };
}
