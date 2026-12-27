import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ComponentProps } from 'react';
import { TooltipProvider } from '../../../components/ui/tooltip';
import { OfflineExecutionParameters, OfflineExecutionTaskTable } from './OfflineExecutionDialog';
import { formatTaskExecutionTime } from './formatUtils';

afterEach(cleanup);

const parameters: ComponentProps<typeof OfflineExecutionParameters>['parameters'] = [
    { key: 'bizDate', dataType: 'STRING', value: '20260913', source: 'MANUAL_OVERRIDE' },
    { key: 'empty', dataType: 'STRING', value: '', source: 'CONSTANT' },
    { key: 'missing', dataType: 'STRING', value: null, source: 'CONSTANT' },
];

const successTask: ComponentProps<typeof OfflineExecutionTaskTable>['tasks'][number] = {
    taskId: 'sql_node_1',
    status: 'SUCCESS',
    startDate: '2026-09-13T04:48:06',
    endDate: '2026-09-13T04:48:09',
    durationMs: 3000,
};

describe('OfflineExecutionParameters', () => {
    it('preserves raw values and source labels without hardcoded minWidth', () => {
        render(<OfflineExecutionParameters parameters={parameters} />);

        const table = screen.getByRole('table', { name: '执行参数快照' });
        expect(table.style.minWidth).toBe('');
        expect(screen.getByText(':bizDate')).toBeTruthy();
        expect(screen.getByText('20260913')).toBeTruthy();
        expect(screen.getByText('手动覆盖')).toBeTruthy();
        expect(screen.getByText('""')).toBeTruthy();
        expect(screen.getByText('—')).toBeTruthy();
        expect(screen.getAllByText('固定值')).toHaveLength(2);
    });
});

describe('formatTaskExecutionTime', () => {
    it('formats same-day, running, and cross-day intervals', () => {
        expect(formatTaskExecutionTime('2026-09-13T08:05:01', '2026-09-13T08:06:12', 'SUCCESS')).toEqual({
            display: '08:05:01 → 08:06:12',
            tooltip: '2026-09-13 08:05:01 → 2026-09-13 08:06:12',
        });
        expect(formatTaskExecutionTime('2026-09-13T08:05:01', null, 'RUNNING')).toEqual({
            display: '08:05:01 → 进行中',
            tooltip: '2026-09-13 08:05:01 → 进行中',
        });
        expect(formatTaskExecutionTime('2026-09-13T23:59:00', '2026-09-14T00:02:10', 'SUCCESS')).toEqual({
            display: '09-13 23:59:00 → 09-14 00:02:10',
            tooltip: '2026-09-13 23:59:00 → 2026-09-14 00:02:10',
        });
    });
});

describe('OfflineExecutionTaskTable', () => {
    it('renders 5 columns without progress column and opens logs once on button or row click', () => {
        const onOpenLogs = vi.fn();
        render(
            <TooltipProvider>
                <OfflineExecutionTaskTable tasks={[successTask]} onOpenLogs={onOpenLogs} />
            </TooltipProvider>,
        );

        const table = screen.getByRole('table', { name: '节点执行表' });
        expect(table.style.minWidth).toBe('600px');
        const headers = screen.getAllByRole('columnheader');
        expect(headers.map((th) => th.textContent)).toEqual([
            '节点',
            '状态',
            '执行时间',
            '耗时',
            '操作',
        ]);
        expect(headers[1].style.width).toBe('96px');
        expect(headers[2].style.width).toBe('176px');
        expect(headers[3].style.width).toBe('76px');
        expect(headers[4].style.width).toBe('110px');
        expect(screen.queryByText('进度')).toBeNull();
        expect(screen.getByText('04:48:06 → 04:48:09')).toBeTruthy();
        expect(screen.getByText('3s')).toBeTruthy();
        expect(screen.getByText('成功')).toBeTruthy();

        const btn = screen.getByRole('button', { name: '查看 sql_node_1 日志' });
        expect(btn.textContent).toContain('查看日志');
        fireEvent.click(btn);
        expect(onOpenLogs).toHaveBeenCalledTimes(1);
        expect(onOpenLogs).toHaveBeenCalledWith('sql_node_1');

        const row = screen.getByText('sql_node_1').closest('tr');
        expect(row).toBeTruthy();
        if (row) fireEvent.click(row);
        expect(onOpenLogs).toHaveBeenCalledTimes(2);
        expect(onOpenLogs).toHaveBeenLastCalledWith('sql_node_1');
    });

    it('highlights failed node row and log button', () => {
        render(
            <TooltipProvider>
                <OfflineExecutionTaskTable
                    tasks={[{ ...successTask, status: 'FAILED', endDate: null }]}
                    onOpenLogs={vi.fn()}
                />
            </TooltipProvider>,
        );

        expect(screen.getByText('失败')).toBeTruthy();
        const row = screen.getByText('sql_node_1').closest('tr');
        const btn = screen.getByRole('button', { name: '查看 sql_node_1 日志' });
        expect(row?.classList.contains('is-failed')).toBe(true);
        expect(btn.classList.contains('is-failed')).toBe(true);
    });

    it('displays running interval for active tasks', () => {
        render(
            <TooltipProvider>
                <OfflineExecutionTaskTable
                    tasks={[{ ...successTask, status: 'RUNNING', endDate: null, durationMs: null }]}
                    onOpenLogs={vi.fn()}
                />
            </TooltipProvider>,
        );

        expect(screen.getByText('执行中')).toBeTruthy();
        expect(screen.getByText('04:48:06 → 进行中')).toBeTruthy();
    });
});

describe('OfflineExecutionDialog source and style contracts', () => {
    const dialogSource = readFileSync(
        resolve(process.cwd(), 'src/views/offline/execution/OfflineExecutionDialog.tsx'),
        'utf8',
    );
    const dialogStyles = readFileSync(
        resolve(process.cwd(), 'src/views/offline/execution/OfflineExecutionDialog.css'),
        'utf8',
    );

    it('keeps every TooltipContent above the dialog overlay and uses stable ref={setDialogEl}', () => {
        const tooltipTags = dialogSource.match(/<TooltipContent\b[^>]*>/g) ?? [];
        expect(tooltipTags.length).toBe(4);
        for (const tag of tooltipTags) {
            expect(tag).toContain('className="tooltip-content z-[2400]"');
        }
        expect(dialogSource).toContain('ref={setDialogEl}');
        expect(dialogSource).not.toContain('ref={(el) => { setDialogEl(el); }}');
    });

    it('keeps responsive padding, table spacing, and scope trigger overflow guards in CSS', () => {
        expect(dialogStyles).toMatch(/\.offline-task-time\s*\{[^}]*font-size:\s*0\.72rem/s);
        expect(dialogStyles).toMatch(/\.wb-offline-task-grid \.wb-list-table td\s*\{[^}]*padding:\s*7px 8px/s);
        expect(dialogStyles).toMatch(/\.offline-task-log-btn\s*\{[^}]*padding:\s*0 7px/s);
        expect(dialogStyles).toMatch(/\.offline-log-scope-trigger\s*\{[^}]*flex:\s*0 1 auto;[^}]*min-width:\s*0/s);
        expect(dialogStyles).toMatch(
            /@media\s*\(max-width:\s*767px\)\s*\{[\s\S]*?\.dialog-positioner:has\(\.offline-execution-dialog\)\s*\{[^}]*padding:\s*8px/s,
        );
        expect(dialogStyles).toMatch(
            /@media\s*\(max-width:\s*767px\)\s*\{[\s\S]*?max-height:\s*calc\(100dvh - 16px\)/s,
        );
    });

    it('keeps dialog toolbar title truncation and history pill shrink guards in CSS', () => {
        expect(dialogStyles).toMatch(
            /\.offline-execution-toolbar-left\s*\{[^}]*flex:\s*1 1 auto;[^}]*min-width:\s*0/s,
        );
        expect(dialogStyles).toMatch(
            /\.offline-execution-dialog-title\s*\{[^}]*min-width:\s*0;[^}]*overflow:\s*hidden;[^}]*text-overflow:\s*ellipsis;[^}]*white-space:\s*nowrap/s,
        );
        expect(dialogStyles).toMatch(
            /\.offline-history-pill-btn\s*\{[^}]*flex-shrink:\s*0/s,
        );
    });
});
