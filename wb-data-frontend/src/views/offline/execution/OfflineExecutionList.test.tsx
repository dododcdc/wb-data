import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ComponentProps } from 'react';
import { OfflineExecutionList } from './OfflineExecutionDialog';
import { formatCompactDateTime, formatFullDateTime } from './formatUtils';

afterEach(cleanup);

const execution: ComponentProps<typeof OfflineExecutionList>['executions'][number] = {
    executionId: 'exec-1234567890',
    flowPath: '_flows/example/flow.yaml',
    displayName: 'debug-1',
    requestedBy: 1,
    mode: 'DEBUG',
    status: 'SUCCESS',
    triggerType: 'MANUAL',
    startDate: '2026-09-13T04:48:06Z',
    endDate: '2026-09-13T04:48:06.109Z',
    durationMs: 109,
    sourceRevision: 'abc',
};

function renderList(overrides: Partial<ComponentProps<typeof OfflineExecutionList>> = {}) {
    const props: ComponentProps<typeof OfflineExecutionList> = {
        executions: [execution],
        listBusy: false,
        activeExecutionId: 'exec-1234567890',
        onSelectExecution: vi.fn(),
        ...overrides,
    };
    const view = render(<OfflineExecutionList {...props} />);
    return { props, ...view };
}

describe('OfflineExecutionList', () => {
    it('renders compact two-line card with status, compact time tooltip, and duration', () => {
        const { props } = renderList();

        expect(screen.getByText('debug-1')).toBeTruthy();
        expect(screen.getByText('成功')).toBeTruthy();
        expect(screen.getByText('109ms')).toBeTruthy();

        const compactTime = formatCompactDateTime(execution.startDate);
        const fullTime = formatFullDateTime(execution.startDate);
        const timeEl = screen.getByText(compactTime);
        expect(timeEl.getAttribute('title')).toBe(fullTime);

        const row = screen.getByText('debug-1').closest('button');
        expect(row?.getAttribute('aria-pressed')).toBe('true');
        if (row) fireEvent.click(row);
        expect(props.onSelectExecution).toHaveBeenCalledWith('exec-1234567890');
    });

    it('falls back to short execution id when displayName is empty', () => {
        renderList({
            executions: [{ ...execution, displayName: '' }],
        });

        expect(screen.getByText('34567890')).toBeTruthy();
    });

    it('shows the shared loading shell for initial loading', () => {
        const { container } = renderList({ executions: [], listBusy: true });

        expect(screen.getByRole('status')).toBeTruthy();
        expect(container.querySelector('.offline-execution-skeleton')).toBeTruthy();
    });

    it('keeps old records visible during refresh', () => {
        const { container } = renderList({ listBusy: true });

        expect(screen.getByText('debug-1')).toBeTruthy();
        expect(container.querySelector('.offline-execution-list-shell.is-refreshing')).toBeTruthy();
        expect(container.querySelector('.offline-execution-skeleton')).toBeNull();
    });

    it('renders filtered-empty state with reset action', () => {
        const onClearFilter = vi.fn();
        renderList({ executions: [], filteredEmpty: true, onClearFilter });

        expect(screen.getByText('暂无匹配记录')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '查看全部用户' }));
        expect(onClearFilter).toHaveBeenCalledTimes(1);
    });

    it('renders error state with retry action when list is empty and listError is set', () => {
        const onRefresh = vi.fn();
        renderList({ executions: [], listError: '仅我查询失败', onRefresh });

        expect(screen.getByText('列表加载失败')).toBeTruthy();
        expect(screen.getByText('仅我查询失败')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '重试' }));
        expect(onRefresh).toHaveBeenCalledTimes(1);
    });

    it('renders inline refresh error banner while keeping existing rows visible', () => {
        const onRefresh = vi.fn();
        renderList({ listError: '后台刷新超时', onRefresh });

        expect(screen.getByText('debug-1')).toBeTruthy();
        expect(screen.getByText('最新一次刷新失败')).toBeTruthy();
        expect(screen.getByText('后台刷新超时')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '重试' }));
        expect(onRefresh).toHaveBeenCalledTimes(1);
    });
});
