import { afterEach, vi } from 'vitest';
import { cleanup } from '@testing-library/react';

afterEach(() => {
    cleanup();
});

// jsdom does not ship ResizeObserver — react-resizable-panels needs it
global.ResizeObserver = vi.fn().mockImplementation(() => ({
    observe: vi.fn(),
    unobserve: vi.fn(),
    disconnect: vi.fn(),
}));

// jsdom cannot run Monaco Editor browser workers/canvas; skip loading the full local Monaco ESM
// bundle in unit tests unless a test explicitly mocks ./monacoLocalRuntime.
vi.mock('./components/sql-editor/monacoLocalRuntime', () => ({
    ensureLocalMonacoEnvironment: vi.fn(),
    getLocalMonaco: vi.fn(() => undefined),
}));
