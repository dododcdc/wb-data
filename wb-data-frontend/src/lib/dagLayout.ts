import dagre from 'dagre';
import type { Edge, Node } from '@xyflow/react';

export interface DagEdgeLike {
    source: string;
    target: string;
}

/**
 * Compute deterministic Dagre coordinates for DAG nodes.
 */
export function autoLayout(
    nodes: Node[],
    edges: Edge[],
    direction: 'TB' | 'LR' = 'TB',
    options?: { nodeWidth?: number; nodeHeight?: number; nodesep?: number; ranksep?: number },
): Node[] {
    const g = new dagre.graphlib.Graph();
    g.setGraph({
        rankdir: direction,
        nodesep: options?.nodesep ?? 60,
        ranksep: options?.ranksep ?? 80,
        marginx: 40,
        marginy: 40,
    });
    g.setDefaultEdgeLabel(() => ({}));

    const nodeWidth = options?.nodeWidth ?? 240;
    const nodeHeight = options?.nodeHeight ?? 56;

    for (const node of nodes) {
        g.setNode(node.id, { width: nodeWidth, height: nodeHeight });
    }
    for (const edge of edges) {
        g.setEdge(edge.source, edge.target);
    }

    dagre.layout(g);

    return nodes.map((node) => {
        const pos = g.node(node.id);
        return {
            ...node,
            position: {
                x: pos.x - nodeWidth / 2,
                y: pos.y - nodeHeight / 2,
            },
        };
    });
}

/**
 * Check if adding edge source -> target would form a cycle in the existing edge list.
 */
export function wouldEdgeCreateCycle(
    edges: readonly DagEdgeLike[],
    source: string,
    target: string,
): boolean {
    if (source === target) return true;

    const adj = new Map<string, string[]>();
    for (const edge of edges) {
        const list = adj.get(edge.source);
        if (list) {
            list.push(edge.target);
        } else {
            adj.set(edge.source, [edge.target]);
        }
    }

    const visited = new Set<string>([target]);
    const queue = [target];
    while (queue.length > 0) {
        const current = queue.shift()!;
        if (current === source) return true;
        for (const neighbor of adj.get(current) ?? []) {
            if (!visited.has(neighbor)) {
                visited.add(neighbor);
                queue.push(neighbor);
            }
        }
    }
    return false;
}

/**
 * Check if adding an edge would create a cycle.
 * Used for ReactFlow's `isValidConnection` callback.
 */
export function wouldCreateCycle(
    _nodes: readonly { id: string }[],
    edges: readonly DagEdgeLike[],
    newSource: string,
    newTarget: string,
): boolean {
    return wouldEdgeCreateCycle(edges, newSource, newTarget);
}
