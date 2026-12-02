import { render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import type { QueryResult } from '../../../api/query';
import { QueryResultGrid } from './QueryResultGrid';

const longText = 'abcdefghijklmnopqrstuvwxyz-abcdefghijklmnopqrstuvwxyz-abcdefghijklmnopqrstuvwxyz';
const result: QueryResult = {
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
    it('renders dynamic columns, NULL labels, JSON objects, and duplicate column names safely', () => {
        const consoleErrorSpy = vi.spyOn(console, 'error').mockImplementation(() => {});
        const { container } = render(<QueryResultGrid result={result} />);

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
});
