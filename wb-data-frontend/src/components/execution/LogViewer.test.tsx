import { createRef } from 'react';
import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import LogViewer, { type LogViewerHandle, type LogViewerItem } from './LogViewer';

const SAMPLE_LOGS: LogViewerItem[] = [
    {
        timestamp: '2027-01-02T04:00:01Z',
        level: 'INFO',
        taskId: 'sql_node_1',
        message: 'Executing query batch 1',
        index: 0,
    },
    {
        timestamp: '2027-01-02T04:00:02Z',
        level: 'ERROR',
        taskId: 'sql_node_1',
        message: 'Caused by: SQLException: Table orders_missing not found\n  at JdbcExecutor.run(JdbcExecutor.java:42)',
        index: 1,
    },
];

describe('LogViewer', () => {
    it('renders empty state when no items are present', () => {
        render(<LogViewer items={[]} searchQuery="" currentMatchPosition={-1} emptyText="自定义空文案" />);
        expect(screen.getByText('自定义空文案')).toBeTruthy();
    });

    it('renders virtualized log lines, highlights current search match, and toggles task column', () => {
        const { container, rerender } = render(
            <LogViewer items={SAMPLE_LOGS} searchQuery="orders_missing" currentMatchPosition={1} />,
        );

        expect(screen.getByText('Executing query batch 1')).toBeTruthy();
        expect(container.querySelector('.log-viewer--no-task')).toBeNull();
        expect(container.querySelectorAll('.log-line-task').length).toBe(2);

        const activeMark = container.querySelector('mark.log-highlight-current');
        expect(activeMark?.textContent).toBe('orders_missing');

        rerender(
            <LogViewer items={SAMPLE_LOGS} searchQuery="orders_missing" currentMatchPosition={0} hideTaskColumn />,
        );
        expect(container.querySelector('.log-viewer--no-task')).toBeTruthy();
        expect(container.querySelectorAll('.log-line-task').length).toBe(0);
        expect(container.querySelector('mark.log-highlight')?.textContent).toBe('orders_missing');
    });

    it('reports at-bottom transitions on scroll and exposes imperative scroll methods', () => {
        const onAtBottomChange = vi.fn();
        const ref = createRef<LogViewerHandle>();

        const { container } = render(
            <LogViewer
                ref={ref}
                items={SAMPLE_LOGS}
                searchQuery=""
                currentMatchPosition={-1}
                onAtBottomChange={onAtBottomChange}
            />,
        );

        const viewport = container.querySelector('.log-viewer-viewport') as HTMLDivElement;
        expect(viewport).toBeTruthy();

        Object.defineProperty(viewport, 'scrollHeight', { value: 1200, configurable: true });
        Object.defineProperty(viewport, 'clientHeight', { value: 300, configurable: true });
        Object.defineProperty(viewport, 'scrollTop', { value: 100, writable: true, configurable: true });

        fireEvent.scroll(viewport);
        expect(onAtBottomChange).toHaveBeenLastCalledWith(false);

        viewport.scrollTop = 890;
        fireEvent.scroll(viewport);
        expect(onAtBottomChange).toHaveBeenLastCalledWith(true);

        expect(() => ref.current?.scrollToIndex(1)).not.toThrow();
        expect(() => ref.current?.scrollToBottom()).not.toThrow();
    });

    it('resets at-bottom tracking when log items clear or switch to a shorter list', () => {
        const onAtBottomChange = vi.fn();
        const { container, rerender } = render(
            <LogViewer
                items={SAMPLE_LOGS}
                searchQuery=""
                currentMatchPosition={-1}
                onAtBottomChange={onAtBottomChange}
            />,
        );

        const viewport = container.querySelector('.log-viewer-viewport') as HTMLDivElement;
        Object.defineProperty(viewport, 'scrollHeight', { value: 1200, configurable: true });
        Object.defineProperty(viewport, 'clientHeight', { value: 300, configurable: true });
        Object.defineProperty(viewport, 'scrollTop', { value: 50, writable: true, configurable: true });

        fireEvent.scroll(viewport);
        expect(onAtBottomChange).toHaveBeenLastCalledWith(false);

        rerender(
            <LogViewer
                items={[]}
                searchQuery=""
                currentMatchPosition={-1}
                onAtBottomChange={onAtBottomChange}
            />,
        );
        expect(onAtBottomChange).toHaveBeenLastCalledWith(true);
    });

    it('does not re-center on currentMatchPosition when streaming appends new log lines', () => {
        const { container, rerender } = render(
            <LogViewer
                items={SAMPLE_LOGS}
                searchQuery="orders_missing"
                currentMatchPosition={1}
            />,
        );

        const viewport = container.querySelector('.log-viewer-viewport') as HTMLDivElement;
        Object.defineProperty(viewport, 'scrollHeight', { value: 1200, configurable: true });
        Object.defineProperty(viewport, 'clientHeight', { value: 300, configurable: true });
        Object.defineProperty(viewport, 'scrollTop', { value: 100, writable: true, configurable: true });
        fireEvent.scroll(viewport);

        const scrollTopBeforeAppend = viewport.scrollTop;
        rerender(
            <LogViewer
                items={[
                    ...SAMPLE_LOGS,
                    {
                        timestamp: '2027-01-02T04:00:03Z',
                        level: 'INFO',
                        taskId: 'sql_node_1',
                        message: 'Streaming appended line',
                        index: 2,
                    },
                ]}
                searchQuery="orders_missing"
                currentMatchPosition={1}
            />,
        );
        expect(viewport.scrollTop).toBe(scrollTopBeforeAppend);
    });
});
