import { describe, expect, it } from 'vitest';
import type { ColumnMetadata } from '../../../api/query';
import {
    estimateColumnWidth,
    filterResultRows,
    formatCellForInspector,
    formatCellText,
    formatRowAsJson,
    formatRowAsTsv,
    isNumericColumnType,
    measureAutoFitColumnWidth,
    sortResultRows,
    type IndexedResultRow,
} from './queryResultGridUtils';

const cols: ColumnMetadata[] = [
    { name: 'id', type: 'BIGINT', size: 20, nullable: false, remarks: '', primaryKey: true },
    { name: 'name', type: 'VARCHAR', size: 100, nullable: true, remarks: '', primaryKey: false },
    { name: 'id', type: 'INT', size: 11, nullable: false, remarks: '', primaryKey: false },
];

describe('queryResultGridUtils', () => {
    it('formats primitive, object, and JSON string values for cells and inspector', () => {
        expect(formatCellText({ a: 1 })).toBe('{"a":1}');
        expect(formatCellText(42)).toBe('42');

        expect(formatCellForInspector(null)).toEqual({ text: 'NULL', prettyJson: null, isNull: true });
        expect(formatCellForInspector('{"a":1,"b":[2,3]}')).toEqual({
            text: '{"a":1,"b":[2,3]}',
            prettyJson: '{\n  "a": 1,\n  "b": [\n    2,\n    3\n  ]\n}',
            isNull: false,
        });
        expect(formatCellForInspector('plain text')).toEqual({
            text: 'plain text',
            prettyJson: null,
            isNull: false,
        });
    });

    it('detects numeric SQL types across dialects including ClickHouse wrappers', () => {
        expect(isNumericColumnType('BIGINT')).toBe(true);
        expect(isNumericColumnType('decimal(18, 4)')).toBe(true);
        expect(isNumericColumnType('Nullable(UInt64)')).toBe(true);
        expect(isNumericColumnType('LowCardinality(Int32)')).toBe(true);
        expect(isNumericColumnType('VARCHAR(255)')).toBe(false);
        expect(isNumericColumnType('DateTime64(3)')).toBe(false);
    });

    it('sorts numeric and string columns with nulls always at bottom', () => {
        const rows: IndexedResultRow[] = [
            { row: { id: 10, name: 'bob' }, originalIndex: 0, globalRowNumber: 1 },
            { row: { id: null, name: null }, originalIndex: 1, globalRowNumber: 2 },
            { row: { id: 2, name: 'alice' }, originalIndex: 2, globalRowNumber: 3 },
            { row: { id: 30, name: 'charlie' }, originalIndex: 3, globalRowNumber: 4 },
        ];

        const ascNum = sortResultRows(rows, 'id', 'asc');
        expect(ascNum.map((r) => r.row.id)).toEqual([2, 10, 30, null]);

        const descNum = sortResultRows(rows, 'id', 'desc');
        expect(descNum.map((r) => r.row.id)).toEqual([30, 10, 2, null]);

        const ascText = sortResultRows(rows, 'name', 'asc');
        expect(ascText.map((r) => r.row.name)).toEqual(['alice', 'bob', 'charlie', null]);
    });

    it('filters rows case-insensitively including NULL keyword', () => {
        const rows: IndexedResultRow[] = [
            { row: { id: 1, name: 'Alpha' }, originalIndex: 0, globalRowNumber: 1 },
            { row: { id: 2, name: null }, originalIndex: 1, globalRowNumber: 2 },
        ];

        expect(filterResultRows(rows, cols, '  ')).toHaveLength(2);
        expect(filterResultRows(rows, cols, 'alp').map((r) => r.globalRowNumber)).toEqual([1]);
        expect(filterResultRows(rows, cols, 'null').map((r) => r.globalRowNumber)).toEqual([2]);
    });

    it('serializes rows to TSV and disambiguated JSON', () => {
        const row = { id: 7, name: 'a\tb\nc' };
        expect(formatRowAsTsv(row, cols)).toBe('7\ta b c\t7');
        expect(JSON.parse(formatRowAsJson(row, cols))).toEqual({
            id: 7,
            name: 'a b c'.replace(/ /g, (_m, idx) => (idx === 1 ? '\t' : '\n')),
            id_2: 7,
        });
    });

    it('estimates bounded initial column width and auto-fits within max cap', () => {
        const col: ColumnMetadata = { name: 'note', type: 'VARCHAR', size: 255, nullable: true, remarks: '', primaryKey: false };
        const shortWidth = estimateColumnWidth(col, [{ note: 'hi' }]);
        expect(shortWidth).toBeGreaterThanOrEqual(96);
        expect(shortWidth).toBeLessThanOrEqual(320);

        const fitWidth = measureAutoFitColumnWidth(col, [{ note: 'x'.repeat(200) }]);
        expect(fitWidth).toBe(560);
    });
});
