import { cleanup, render } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { LoginAsciiBackdrop } from './LoginAsciiBackdrop';

interface MockCanvasContext {
    font: string;
    fillStyle: string;
    textAlign: string;
    textBaseline: string;
    globalCompositeOperation: string;
    imageSmoothingEnabled: boolean;
    fillText: ReturnType<typeof vi.fn>;
    clearRect: ReturnType<typeof vi.fn>;
    drawImage: ReturnType<typeof vi.fn>;
    createImageData: ReturnType<typeof vi.fn>;
    putImageData: ReturnType<typeof vi.fn>;
}

function createMockContext(): MockCanvasContext {
    return {
        font: '',
        fillStyle: '',
        textAlign: '',
        textBaseline: '',
        globalCompositeOperation: 'source-over',
        imageSmoothingEnabled: true,
        fillText: vi.fn(),
        clearRect: vi.fn(),
        drawImage: vi.fn(),
        createImageData: vi.fn((w: number, h: number) => ({
            width: w,
            height: h,
            data: new Uint8ClampedArray(w * h * 4),
        })),
        putImageData: vi.fn(),
    };
}

let resizeCallbacks: Array<() => void> = [];
let resizeDisconnectMock = vi.fn();

class MockResizeObserver {
    constructor(cb: () => void) {
        resizeCallbacks.push(cb);
    }

    observe() {}

    unobserve() {}

    disconnect() {
        resizeDisconnectMock();
    }
}

describe('LoginAsciiBackdrop', () => {
    const originalResizeObserver = globalThis.ResizeObserver;
    const originalGetContext = HTMLCanvasElement.prototype.getContext;
    const originalGetBoundingClientRect = HTMLCanvasElement.prototype.getBoundingClientRect;
    const originalRaf = window.requestAnimationFrame;
    const originalCancelRaf = window.cancelAnimationFrame;

    let contexts: MockCanvasContext[];
    let rafCallbacks: Map<number, FrameRequestCallback>;
    let nextRafId: number;
    let cancelRafSpy: ReturnType<typeof vi.fn>;
    let rectWidth: number;
    let rectHeight: number;

    beforeEach(() => {
        contexts = [];
        resizeCallbacks = [];
        resizeDisconnectMock = vi.fn();
        rafCallbacks = new Map();
        nextRafId = 1;
        rectWidth = 400;
        rectHeight = 200;

        globalThis.ResizeObserver = MockResizeObserver as unknown as typeof ResizeObserver;
        HTMLCanvasElement.prototype.getContext = vi.fn(() => {
            const ctx = createMockContext();
            contexts.push(ctx);
            return ctx as unknown as CanvasRenderingContext2D;
        }) as unknown as typeof HTMLCanvasElement.prototype.getContext;

        HTMLCanvasElement.prototype.getBoundingClientRect = vi.fn(() => ({
            width: rectWidth,
            height: rectHeight,
            top: 0,
            left: 0,
            right: rectWidth,
            bottom: rectHeight,
            x: 0,
            y: 0,
            toJSON: () => ({}),
        }));

        window.requestAnimationFrame = vi.fn((cb: FrameRequestCallback) => {
            const id = nextRafId++;
            rafCallbacks.set(id, cb);
            return id;
        });
        cancelRafSpy = vi.fn((id: number) => {
            rafCallbacks.delete(id);
        });
        window.cancelAnimationFrame = cancelRafSpy as unknown as typeof window.cancelAnimationFrame;

        Object.defineProperty(document, 'visibilityState', {
            configurable: true,
            value: 'visible',
        });
        Object.defineProperty(document, 'fonts', {
            configurable: true,
            value: { ready: Promise.resolve() },
        });
        document.documentElement.classList.remove('dark');
    });

    afterEach(() => {
        cleanup();
        globalThis.ResizeObserver = originalResizeObserver;
        HTMLCanvasElement.prototype.getContext = originalGetContext;
        HTMLCanvasElement.prototype.getBoundingClientRect = originalGetBoundingClientRect;
        window.requestAnimationFrame = originalRaf;
        window.cancelAnimationFrame = originalCancelRaf;
        vi.restoreAllMocks();
    });

    it('degrades gracefully when 2D canvas context is unavailable', () => {
        HTMLCanvasElement.prototype.getContext = vi.fn(() => null) as unknown as typeof HTMLCanvasElement.prototype.getContext;

        const { container } = render(<LoginAsciiBackdrop paused={false} />);
        const backdrop = container.querySelector('.login-backdrop');
        expect(backdrop?.getAttribute('aria-hidden')).toBe('true');
        expect(window.requestAnimationFrame).not.toHaveBeenCalled();
    });

    it('renders once without scheduling rAF when mounted paused and skips redundant same-size resize redraws', () => {
        render(<LoginAsciiBackdrop paused={true} />);

        // contexts[0] is supportsCanvasBackdrop probe, contexts[1] is mainCtx
        const mainCtx = contexts[1];
        expect(mainCtx.clearRect).toHaveBeenCalledTimes(1);
        expect(window.requestAnimationFrame).not.toHaveBeenCalled();

        // Firing ResizeObserver with unchanged dimensions should NOT re-render
        resizeCallbacks.forEach((cb) => cb());
        expect(mainCtx.clearRect).toHaveBeenCalledTimes(1);

        // Changing dimensions triggers a single re-render
        rectWidth = 640;
        resizeCallbacks.forEach((cb) => cb());
        expect(mainCtx.clearRect).toHaveBeenCalledTimes(2);
    });

    it('starts rAF when active, cancels on pause or hidden tab, and cleans up observers/listeners on unmount', () => {
        const docRemoveSpy = vi.spyOn(document.documentElement, 'removeEventListener');
        const winRemoveSpy = vi.spyOn(window, 'removeEventListener');

        const { rerender, unmount } = render(<LoginAsciiBackdrop paused={false} />);
        const mainCtx = contexts[1];
        expect(window.requestAnimationFrame).toHaveBeenCalledTimes(1);
        expect(mainCtx.clearRect).toHaveBeenCalledTimes(1);

        // Pause cancels rAF without triggering an extra redraw
        rerender(<LoginAsciiBackdrop paused={true} />);
        expect(cancelRafSpy).toHaveBeenCalledWith(1);
        expect(mainCtx.clearRect).toHaveBeenCalledTimes(1);

        // Resume restarts rAF
        rerender(<LoginAsciiBackdrop paused={false} />);
        expect(window.requestAnimationFrame).toHaveBeenCalledTimes(2);

        // Hiding the document cancels rAF and skips rendering
        Object.defineProperty(document, 'visibilityState', {
            configurable: true,
            value: 'hidden',
        });
        document.dispatchEvent(new Event('visibilitychange'));
        expect(cancelRafSpy).toHaveBeenCalledWith(2);
        expect(mainCtx.clearRect).toHaveBeenCalledTimes(1);

        // Unmount cleans up ResizeObserver, pointerleave on documentElement, and window blur
        unmount();
        expect(resizeDisconnectMock).toHaveBeenCalledTimes(1);
        expect(docRemoveSpy).toHaveBeenCalledWith('pointerleave', expect.any(Function));
        expect(winRemoveSpy).toHaveBeenCalledWith('blur', expect.any(Function));
    });

    it('re-renders on dark theme class toggle while paused', async () => {
        render(<LoginAsciiBackdrop paused={true} />);
        const mainCtx = contexts[1];
        // Flush initial document.fonts.ready microtask before asserting theme toggle redraw
        await Promise.resolve();
        mainCtx.clearRect.mockClear();

        document.documentElement.classList.add('dark');
        await Promise.resolve();
        expect(mainCtx.clearRect).toHaveBeenCalledTimes(1);
    });
});
