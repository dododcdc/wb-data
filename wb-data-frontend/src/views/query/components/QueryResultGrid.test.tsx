import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { QueryResult } from '../../../api/query';
import { QueryResultGrid } from './QueryResultGrid';

const longText = 'abcdefghijklmnopqrstuvwxyz-abcdefghijklmnopqrstuvwxyz-abcdefghijklmnopqrstuvwxyz';
const baseResult: QueryResult = {
    columns: [
        { name: 'id', type: 'INT', size: 11, nullable: false, remarks: '', primaryKey: true },
        { name: 'note', type: 'VARCHAR', size: 255, nullable: true, remarks: '', primaryKey: false },
        { name: 'id', type: 'INT', size: 11, nullable: false, remarks: '', primaryKey: false },
        { name: 'meta', type: 'JSON', size: 0, nullable: true, remarks: '', primaryKey: false },
    ],
    rows: [
        { id: 1, note: longText, meta: { tag: 'vip', items: [1, 2] } },
        { id: 2, note: null, meta: null },
    ],
    executionTimeMs: 12,
    message: '',
    truncated: false,
    rowLimit: 1000,
};

describe('QueryResultGrid', () => {
    const writeTextMock = vi.fn().mockResolvedValue(undefined);

    beforeEach(() => {
        writeTextMock.mockClear();
        Object.defineProperty(navigator, 'clipboard', {
            configurable: true,
            value: { writeText: writeTextMock },
        });
    });

    afterEach(() => {
        cleanup();
    });

    it('renders dynamic columns, NULL labels, JSON objects, and duplicate column names safely', () => {
        const consoleErrorSpy = vi.spyOn(console, 'error').mockImplementation(() => {});
        const { container } = render(<QueryResultGrid result={baseResult} />);

        expect(screen.getByRole('table', { name: 'SQL 查询结果' })).toBeTruthy();
        expect(screen.getAllByRole('columnheader', { name: 'id INT' })).toHaveLength(2);
        expect(screen.getByRole('columnheader', { name: 'note VARCHAR' })).toBeTruthy();
        expect(screen.getByRole('columnheader', { name: 'meta JSON' })).toBeTruthy();
        expect(screen.getByTitle(longText)).toBeTruthy();
        expect(screen.getByTitle('{"tag":"vip","items":[1,2]}')).toBeTruthy();
        expect(screen.getAllByText('NULL')).toHaveLength(2);
        expect(container.querySelector('.query-cell-null')).toBeTruthy();
        expect(container.querySelector('.wb-query-data-grid')).toBeTruthy();
        expect(container.querySelector('.wb-list-cell-truncate')).toBeTruthy();
        expect(container.querySelector('.wb-list-pagination')).toBeNull();
        expect(consoleErrorSpy).not.toHaveBeenCalled();
        consoleErrorSpy.mockRestore();
    });

    it('computes global row numbers across pages and cycles column sort (asc -> desc -> none)', () => {
        const pagedResult: QueryResult = {
            columns: [
                { name: 'id', type: 'BIGINT', size: 20, nullable: false, remarks: '', primaryKey: true },
                { name: 'amount', type: 'DECIMAL(10,2)', size: 10, nullable: true, remarks: '', primaryKey: false },
            ],
            rows: [
                { id: 101, amount: 20 },
                { id: 102, amount: null },
                { id: 103, amount: 5 },
            ],
            executionTimeMs: 9,
            message: '',
            truncated: false,
            rowLimit: 5000,
            page: 2,
            pageSize: 100,
        };

        const { container } = render(<QueryResultGrid result={pagedResult} />);
        const rowNumCells = Array.from(container.querySelectorAll('tbody td.query-row-num-col')).map(
            (el) => el.textContent,
        );
        expect(rowNumCells).toEqual(['101', '102', '103']);

        const amountHeader = screen.getByRole('columnheader', { name: 'amount DECIMAL(10,2)' });
        expect(amountHeader.getAttribute('aria-sort')).toBe('none');

        fireEvent.click(amountHeader);
        expect(amountHeader.getAttribute('aria-sort')).toBe('ascending');
        expect(
            Array.from(container.querySelectorAll('tbody td.query-row-num-col')).map((el) => el.textContent),
        ).toEqual(['103', '101', '102']);

        fireEvent.click(amountHeader);
        expect(amountHeader.getAttribute('aria-sort')).toBe('descending');
        expect(
            Array.from(container.querySelectorAll('tbody td.query-row-num-col')).map((el) => el.textContent),
        ).toEqual(['101', '103', '102']);

        fireEvent.click(amountHeader);
        expect(amountHeader.getAttribute('aria-sort')).toBe('none');
        expect(
            Array.from(container.querySelectorAll('tbody td.query-row-num-col')).map((el) => el.textContent),
        ).toEqual(['101', '102', '103']);
    });

    it('supports column resize drag and double-click auto-fit without triggering sort', () => {
        const { container } = render(<QueryResultGrid result={baseResult} />);
        const colsBefore = container.querySelectorAll('colgroup col');
        const noteColBefore = Number((colsBefore[2] as HTMLElement).style.width.replace('px', ''));
        const resizers = container.querySelectorAll('.query-col-resizer');
        const noteResizer = resizers[1];

        fireEvent.mouseDown(noteResizer, { clientX: 200 });
        fireEvent.mouseMove(window, { clientX: 260 });
        fireEvent.mouseUp(window);

        const noteColAfterDrag = Number(
            (container.querySelectorAll('colgroup col')[2] as HTMLElement).style.width.replace('px', ''),
        );
        expect(noteColAfterDrag).toBe(noteColBefore + 60);

        const noteHeader = screen.getByRole('columnheader', { name: 'note VARCHAR' });
        fireEvent.click(noteHeader);
        expect(noteHeader.getAttribute('aria-sort')).toBe('none');

        fireEvent.doubleClick(noteResizer);
        const noteColAfterAutoFit = Number(
            (container.querySelectorAll('colgroup col')[2] as HTMLElement).style.width.replace('px', ''),
        );
        expect(noteColAfterAutoFit).toBeGreaterThanOrEqual(80);
    });

    it('copies active cell on Ctrl+C, provides right-click context menu actions, and opens CellValueModal on double-click', async () => {
        const onCopyFeedback = vi.fn();
        const { container } = render(
            <QueryResultGrid result={baseResult} onCopyFeedback={onCopyFeedback} />,
        );

        const jsonCellText = screen.getByTitle('{"tag":"vip","items":[1,2]}');
        const jsonCell = jsonCellText.closest('td')!;
        fireEvent.click(jsonCell);
        expect(jsonCell.classList.contains('is-active-cell')).toBe(true);

        const gridRoot = container.querySelector('.wb-query-data-grid')!;
        fireEvent.keyDown(gridRoot, { key: 'c', ctrlKey: true });
        await waitFor(() => {
            expect(writeTextMock).toHaveBeenCalledWith('{"tag":"vip","items":[1,2]}');
            expect(onCopyFeedback).toHaveBeenCalledWith('已复制单元格内容');
        });

        // Right-click menu
        fireEvent.contextMenu(jsonCell, { clientX: 120, clientY: 120 });
        expect(screen.getByRole('menu', { name: '单元格操作菜单' })).toBeTruthy();

        fireEvent.click(screen.getByRole('menuitem', { name: '复制整行 (TSV)' }));
        await waitFor(() => {
            expect(writeTextMock).toHaveBeenCalledWith(`1\t${longText}\t1\t{"tag":"vip","items":[1,2]}`);
            expect(onCopyFeedback).toHaveBeenCalledWith('已复制整行 (TSV)');
        });

        // Open full cell inspector via double-click
        fireEvent.doubleClick(jsonCell);
        const dialog = screen.getByRole('dialog', { name: '单元格完整内容' });
        expect(dialog).toBeTruthy();
        expect(dialog.textContent).toContain('"tag": "vip"');

        fireEvent.click(screen.getByRole('button', { name: '格式化 JSON' }));
        expect(dialog.textContent).toContain('{"tag":"vip","items":[1,2]}');

        fireEvent.click(screen.getByRole('button', { name: '关闭' }));
        expect(screen.queryByRole('dialog', { name: '单元格完整内容' })).toBeNull();
    });

    it('shows empty filter state with clear button when current page filter matches no rows', () => {
        const onClearFilter = vi.fn();
        render(
            <QueryResultGrid
                result={baseResult}
                filterKeyword="not-found-xyz"
                onClearFilter={onClearFilter}
            />,
        );

        expect(screen.getByText('当前页没有匹配 “not-found-xyz” 的记录')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '清空筛选' }));
        expect(onClearFilter).toHaveBeenCalledTimes(1);
    });

    it('virtualizes large row pages and updates col width directly during drag before mouseup', () => {
        const manyRowsResult: QueryResult = {
            columns: [
                { name: 'id', type: 'INT', size: 11, nullable: false, remarks: '', primaryKey: true },
                { name: 'name', type: 'VARCHAR', size: 64, nullable: true, remarks: '', primaryKey: false },
            ],
            rows: Array.from({ length: 500 }, (_, idx) => ({ id: idx + 1, name: `row_${idx + 1}` })),
            executionTimeMs: 15,
            message: '',
            truncated: false,
            rowLimit: 5000,
        };

        const { container } = render(<QueryResultGrid result={manyRowsResult} />);
        const renderedDataRows = container.querySelectorAll('tbody td.query-row-num-col');
        expect(renderedDataRows.length).toBeGreaterThan(0);
        expect(renderedDataRows.length).toBeLessThan(100);

        const colEl = container.querySelectorAll('colgroup col')[1] as HTMLElement;
        const widthBefore = Number(colEl.style.width.replace('px', ''));
        const firstResizer = container.querySelectorAll('.query-col-resizer')[0];

        fireEvent.mouseDown(firstResizer, { clientX: 100 });
        fireEvent.mouseMove(window, { clientX: 145 });
        expect(Number(colEl.style.width.replace('px', ''))).toBe(widthBefore + 45);
        fireEvent.mouseUp(window);
        expect(Number(colEl.style.width.replace('px', ''))).toBe(widthBefore + 45);
    });
});
