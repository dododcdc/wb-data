import { act, cleanup, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
    getOfflineExecutionLogs,
    type OfflineExecutionLogEntry,
} from '../../../api/offline';
import { useAuthStore } from '../../../utils/auth';
import { ExecutionTaskLogPanel } from './ExecutionTaskLogPanel';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        getOfflineExecutionLogs: vi.fn(),
    };
});

vi.mock('react-virtuoso', () => ({
    Virtuoso: ({ data, itemContent }: {
        data: unknown[];
        itemContent: (index: number, item: unknown) => React.ReactNode;
    }) => (
        <div>{data.map((item, index) => <div key={index}>{itemContent(index, item)}</div>)}</div>
    ),
}));

const getOfflineExecutionLogsMock = vi.mocked(getOfflineExecutionLogs);

function deferred<T>() {
    let resolve!: (value: T) => void;
    let reject!: (reason?: unknown) => void;
    const promise = new Promise<T>((res, rej) => {
        resolve = res;
        reject = rej;
    });
    return { promise, resolve, reject };
}

async function flushMicrotasks() {
    await act(async () => {
        await Promise.resolve();
        await Promise.resolve();
    });
}

describe('ExecutionTaskLogPanel', () => {
    beforeEach(() => {
        vi.useFakeTimers();
        useAuthStore.setState({
            token: 'token',
            userInfo: { id: 1, username: 'alice', displayName: 'Alice', systemRole: 'USER' },
            systemAdmin: false,
            currentGroup: { id: 4, name: 'policy', description: '', role: 'DEVELOPER' },
            accessibleGroups: [{ id: 4, name: 'policy', description: '', role: 'DEVELOPER' }],
            permissions: ['offline.read'],
            contextLoaded: true,
        });
    });

    afterEach(() => {
        cleanup();
        vi.useRealTimers();
        vi.clearAllMocks();
    });

    it('guards silent polls against overlapping in-flight requests and resumes after settlement', async () => {
        const poll1 = deferred<OfflineExecutionLogEntry[]>();
        const poll2 = deferred<OfflineExecutionLogEntry[]>();

        getOfflineExecutionLogsMock
            .mockResolvedValueOnce([
                { timestamp: '2026-09-13T04:48:06Z', taskId: 'sql_node_1', level: 'INFO', message: 'initial line' },
            ])
            .mockReturnValueOnce(poll1.promise)
            .mockReturnValueOnce(poll2.promise);

        render(
            <ExecutionTaskLogPanel
                executionId="exec-1"
                taskId="sql_node_1"
                running
                onBack={vi.fn()}
            />,
        );
        await flushMicrotasks();

        expect(getOfflineExecutionLogsMock).toHaveBeenCalledTimes(1);
        expect(screen.getByText('initial line')).toBeTruthy();

        await act(async () => {
            await vi.advanceTimersByTimeAsync(3000);
        });
        expect(getOfflineExecutionLogsMock).toHaveBeenCalledTimes(2);

        // Still in flight: next interval tick must not overlap
        await act(async () => {
            await vi.advanceTimersByTimeAsync(3000);
        });
        expect(getOfflineExecutionLogsMock).toHaveBeenCalledTimes(2);

        poll1.resolve([
            { timestamp: '2026-09-13T04:48:09Z', taskId: 'sql_node_1', level: 'INFO', message: 'poll 1 line' },
        ]);
        await flushMicrotasks();
        expect(screen.getByText('poll 1 line')).toBeTruthy();

        await act(async () => {
            await vi.advanceTimersByTimeAsync(3000);
        });
        expect(getOfflineExecutionLogsMock).toHaveBeenCalledTimes(3);

        poll2.resolve([
            { timestamp: '2026-09-13T04:48:12Z', taskId: 'sql_node_1', level: 'INFO', message: 'poll 2 line' },
        ]);
        await flushMicrotasks();
        expect(screen.getByText('poll 2 line')).toBeTruthy();
    });

    it('forces a terminal log fetch on running true -> false and ignores stale in-flight poll responses', async () => {
        const stalePoll = deferred<OfflineExecutionLogEntry[]>();
        const terminalFetch = deferred<OfflineExecutionLogEntry[]>();

        getOfflineExecutionLogsMock
            .mockResolvedValueOnce([
                { timestamp: '2026-09-13T04:48:06Z', taskId: null, level: 'INFO', message: 'booting' },
            ])
            .mockReturnValueOnce(stalePoll.promise)
            .mockReturnValueOnce(terminalFetch.promise);

        const { rerender } = render(
            <ExecutionTaskLogPanel
                executionId="exec-fast-fail"
                taskId={null}
                running
                onBack={vi.fn()}
            />,
        );
        await flushMicrotasks();
        expect(getOfflineExecutionLogsMock).toHaveBeenCalledTimes(1);

        // Start a silent poll and leave it pending
        await act(async () => {
            await vi.advanceTimersByTimeAsync(3000);
        });
        expect(getOfflineExecutionLogsMock).toHaveBeenCalledTimes(2);

        // Transition running true -> false while stalePoll is still in flight
        rerender(
            <ExecutionTaskLogPanel
                executionId="exec-fast-fail"
                taskId={null}
                running={false}
                onBack={vi.fn()}
            />,
        );
        await flushMicrotasks();
        expect(getOfflineExecutionLogsMock).toHaveBeenCalledTimes(3);

        // Terminal fetch resolves first
        terminalFetch.resolve([
            { timestamp: '2026-09-13T04:48:07Z', taskId: null, level: 'ERROR', message: 'terminal fast fail' },
        ]);
        await flushMicrotasks();
        expect(screen.getByText('terminal fast fail')).toBeTruthy();

        // Older in-flight poll resolves afterwards: must NOT overwrite terminal log
        stalePoll.resolve([
            { timestamp: '2026-09-13T04:48:06Z', taskId: null, level: 'INFO', message: 'stale poll output' },
        ]);
        await flushMicrotasks();
        expect(screen.getByText('terminal fast fail')).toBeTruthy();
        expect(screen.queryByText('stale poll output')).toBeNull();
    });

    it('renders external detail link with target=_blank and rel=noopener noreferrer', async () => {
        getOfflineExecutionLogsMock.mockResolvedValueOnce([]);

        render(
            <ExecutionTaskLogPanel
                executionId="exec-1"
                taskId="sql_node_1"
                running={false}
                onBack={vi.fn()}
            />,
        );
        await flushMicrotasks();

        const extLink = screen.getByRole('link', { name: '完整详情页' });
        expect(extLink.getAttribute('href')).toBe('/offline/executions/exec-1?taskId=sql_node_1');
        expect(extLink.getAttribute('target')).toBe('_blank');
        expect(extLink.getAttribute('rel')).toBe('noopener noreferrer');
    });
});
