import { cleanup, render } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { buildDagLayoutKey } from './dagCanvasConfig';
import { useDagAutoFit } from './useDagAutoFit';

const { fitViewMock, state } = vi.hoisted(() => ({
    fitViewMock: vi.fn(),
    state: { nodesInitialized: true },
}));

vi.mock('@xyflow/react', () => ({
    MarkerType: { ArrowClosed: 'arrowclosed' },
    useNodesInitialized: () => state.nodesInitialized,
    useReactFlow: () => ({ fitView: fitViewMock }),
}));

function Harness({
    layoutKey,
    fitTrigger = 0,
    onFit,
}: {
    layoutKey: string;
    fitTrigger?: number;
    onFit?: (duration: number) => void;
}) {
    useDagAutoFit({
        layoutKey,
        fitTrigger,
        fitViewOptions: { padding: 0.2, maxZoom: 1.08 },
        animatedDuration: 220,
        onFit,
    });
    return null;
}

describe('useDagAutoFit', () => {
    afterEach(() => {
        cleanup();
        vi.clearAllMocks();
        vi.restoreAllMocks();
        state.nodesInitialized = true;
    });

    it('builds stable layout keys from node ids and edge pairs', () => {
        expect(
            buildDagLayoutKey(['a', 'b'], [{ source: 'a', target: 'b' }]),
        ).toBe('a,b::a->b');
    });

    it('runs initial fit after double requestAnimationFrame and refits on layoutKey change', () => {
        const rafSpy = vi
            .spyOn(window, 'requestAnimationFrame')
            .mockImplementation((callback: FrameRequestCallback) => {
                callback(0);
                return 1;
            });

        const { rerender } = render(<Harness layoutKey="a::" />);
        expect(rafSpy).toHaveBeenCalledTimes(2);
        expect(fitViewMock).toHaveBeenCalledWith({
            padding: 0.2,
            maxZoom: 1.08,
            duration: 0,
        });

        rerender(<Harness layoutKey="a::" />);
        expect(fitViewMock).toHaveBeenCalledTimes(1);

        rerender(<Harness layoutKey="a,b::a->b" />);
        expect(fitViewMock).toHaveBeenCalledTimes(2);
    });

    it('invokes custom onFit handler with animated duration when fitTrigger increments', () => {
        vi.spyOn(window, 'requestAnimationFrame').mockImplementation((callback: FrameRequestCallback) => {
            callback(0);
            return 1;
        });
        const customFit = vi.fn();

        const { rerender } = render(<Harness layoutKey="a::" fitTrigger={0} onFit={customFit} />);
        expect(customFit).toHaveBeenCalledWith(0);

        rerender(<Harness layoutKey="a::" fitTrigger={1} onFit={customFit} />);
        expect(customFit).toHaveBeenLastCalledWith(220);
        expect(fitViewMock).not.toHaveBeenCalled();
    });
});
