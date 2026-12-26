import type { ReactNode } from 'react';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';

vi.mock('@xyflow/react', () => ({
    ReactFlowProvider: ({ children }: { children: ReactNode }) => <div>{children}</div>,
    ReactFlow: ({
        nodes,
        nodeTypes,
    }: {
        nodes: Array<{ id: string; type?: string; data: Record<string, unknown> }>;
        nodeTypes?: Record<string, React.ComponentType<{ data: Record<string, unknown> }>>;
    }) => (
        <div data-testid="mock-reactflow">
            {nodes.map((node) => {
                const Renderer = node.type ? nodeTypes?.[node.type] : undefined;
                return (
                    <div key={node.id} data-testid={`rf-node-${node.id}`}>
                        {Renderer ? <Renderer data={node.data} /> : node.id}
                    </div>
                );
            })}
        </div>
    ),
    Handle: () => null,
    Position: { Top: 'top', Bottom: 'bottom', Left: 'left', Right: 'right' },
    MarkerType: { ArrowClosed: 'arrowclosed' },
    BackgroundVariant: { Dots: 'dots' },
    Background: () => null,
    Controls: () => null,
    useNodesInitialized: () => true,
    useReactFlow: () => ({ fitView: vi.fn(() => Promise.resolve(true)) }),
}));

import type { BackfillPreviewFlowEdge, BackfillPreviewFlowNode } from '../../api/backfill';
import { BackfillDagCanvas } from './BackfillDagCanvas';

function makeFlow(
    flowId: string,
    opts?: Partial<BackfillPreviewFlowNode>,
): BackfillPreviewFlowNode {
    return {
        flowId,
        flowPath: `_flows/${flowId}/flow.yaml`,
        topoOrder: 0,
        depth: 0,
        root: false,
        selected: true,
        schedulePeriod: 'DAILY',
        scheduleCron: '0 2 * * *',
        timezone: 'Asia/Shanghai',
        instanceCount: 2,
        upstreamFlowIds: [],
        ...opts,
    };
}

afterEach(() => {
    cleanup();
});

describe('BackfillDagCanvas', () => {
    it('toggles downstream task, shows hint on locked root click, and triggers toolbar actions', () => {
        const onToggleNode = vi.fn();
        const onSelectAll = vi.fn();
        const onSelectRootsOnly = vi.fn();

        const flows = [
            makeFlow('ods_a', { root: true, depth: 0, topoOrder: 0 }),
            makeFlow('dwd_b', { depth: 1, topoOrder: 1, upstreamFlowIds: ['ods_a'] }),
            makeFlow('ads_c', { depth: 2, topoOrder: 2, selected: false, instanceCount: 0, upstreamFlowIds: ['dwd_b'] }),
        ];
        const edges: BackfillPreviewFlowEdge[] = [
            { source: 'ods_a', target: 'dwd_b' },
            { source: 'dwd_b', target: 'ads_c' },
        ];

        render(
            <BackfillDagCanvas
                flows={flows}
                edges={edges}
                onToggleNode={onToggleNode}
                onSelectAll={onSelectAll}
                onSelectRootsOnly={onSelectRootsOnly}
            />,
        );

        // Clicking locked root displays hint and does not call onToggleNode
        const rootCard = screen.getByRole('checkbox', { name: /ods_a，起点/ });
        expect(rootCard.getAttribute('title')).toBeNull();
        expect(rootCard.textContent).toContain('补 2 实例');
        fireEvent.click(rootCard);
        expect(screen.getByText(/「ods_a」是起点任务，如需取消请返回上一步调整/)).toBeTruthy();
        expect(onToggleNode).not.toHaveBeenCalled();

        // Clicking downstream calls onToggleNode
        fireEvent.click(screen.getByRole('checkbox', { name: /dwd_b，本次补数/ }));
        expect(onToggleNode).toHaveBeenCalledWith('dwd_b');

        // Toolbar quick actions
        fireEvent.click(screen.getByRole('button', { name: '全选下游' }));
        expect(onSelectAll).toHaveBeenCalledTimes(1);

        fireEvent.click(screen.getByRole('button', { name: '仅留起点' }));
        expect(onSelectRootsOnly).toHaveBeenCalledTimes(1);
    });

    it('auto-switches to high-performance list view above 50 tasks and supports keyword filtering', () => {
        const flows: BackfillPreviewFlowNode[] = [
            makeFlow('ods_root', { root: true, depth: 0, topoOrder: 0 }),
            ...Array.from({ length: 52 }, (_, idx) =>
                makeFlow(`dwd_task_${idx + 1}`, {
                    depth: 1,
                    topoOrder: idx + 1,
                    upstreamFlowIds: ['ods_root'],
                }),
            ),
        ];

        render(
            <BackfillDagCanvas
                flows={flows}
                edges={[]}
                onToggleNode={vi.fn()}
                onSelectAll={vi.fn()}
                onSelectRootsOnly={vi.fn()}
            />,
        );

        // Auto-switches to list view with notice banner
        expect(screen.getByText(/超过 50 个/)).toBeTruthy();
        expect(screen.queryByTestId('mock-reactflow')).toBeNull();

        const searchInput = screen.getByLabelText('筛选下游任务');
        fireEvent.change(searchInput, { target: { value: 'dwd_task_42' } });
        expect(screen.getByText('dwd_task_42')).toBeTruthy();
        expect(screen.queryByText('dwd_task_1')).toBeNull();
    });
});
