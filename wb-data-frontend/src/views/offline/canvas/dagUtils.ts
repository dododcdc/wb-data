import type { Node, Edge } from '@xyflow/react';
import { autoLayout } from '../../../lib/dagLayout';

export { autoLayout };

/**
 * Check if adding an edge would create a cycle.
 * Used for ReactFlow's `isValidConnection` callback.
 */
export function wouldCreateCycle(
    nodes: Node[],
    edges: Edge[],
    newSource: string,
    newTarget: string,
): boolean {
    if (newSource === newTarget) return true; // self-loop

    // Check if target can reach source via existing edges (would form a back-edge)
    const adj = new Map<string, string[]>();
    for (const n of nodes) adj.set(n.id, []);
    for (const e of edges) adj.get(e.source)?.push(e.target);

    // BFS from newTarget: if we can reach newSource, adding newSource→newTarget would create a cycle
    const visited = new Set<string>();
    const queue = [newTarget];
    visited.add(newTarget);
    while (queue.length > 0) {
        const current = queue.shift()!;
        if (current === newSource) return true;
        for (const neighbor of adj.get(current) ?? []) {
            if (!visited.has(neighbor)) {
                visited.add(neighbor);
                queue.push(neighbor);
            }
        }
    }
    return false;
}
