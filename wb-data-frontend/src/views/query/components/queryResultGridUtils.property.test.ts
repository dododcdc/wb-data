import * as fc from 'fast-check';
import { describe, expect, it } from 'vitest';

import type { ColumnMetadata } from '../../../api/query';
import {
    filterResultRows,
    formatRowAsJson,
    formatRowAsTsv,
    sortResultRows,
    type IndexedResultRow,
} from './queryResultGridUtils';

const cellValueArb = fc.oneof(
    fc.constant(null),
    fc.constant(undefined),
    fc.integer({ min: -1000, max: 1000 }),
    fc.constantFrom('-10', '-2', '-5x', '10', '2', '0', 'abc', 'a\tb\nc', 'NULL'),
    fc.string({ maxLength: 20 }),
);

function buildRows(values: unknown[]): IndexedResultRow[] {
    return values.map((val, index) => ({
        row: { val, other: `r_${index}` },
        originalIndex: index,
        globalRowNumber: index + 1,
    }));
}

describe('queryResultGridUtils properties', () => {
    it('sortResultRows is a transitive, idempotent permutation with nulls last', () => {
        fc.assert(
            fc.property(
                fc.array(cellValueArb, { maxLength: 30 }),
                fc.constantFrom<'asc' | 'desc'>('asc', 'desc'),
                (values, direction) => {
                    const rows = buildRows(values);
                    const sortedOnce = sortResultRows(rows, 'val', direction);
                    const sortedTwice = sortResultRows(sortedOnce, 'val', direction);

                    // Permutation of originalIndex
                    expect(sortedOnce.map((r) => r.originalIndex).sort((a, b) => a - b))
                        .toEqual(rows.map((r) => r.originalIndex));

                    // Idempotent
                    expect(sortedTwice.map((r) => r.originalIndex))
                        .toEqual(sortedOnce.map((r) => r.originalIndex));

                    // All nulls/undefined stay at the end in original relative order
                    const firstNullIdx = sortedOnce.findIndex(
                        (r) => r.row.val === null || r.row.val === undefined,
                    );
                    if (firstNullIdx >= 0) {
                        const nullTail = sortedOnce.slice(firstNullIdx);
                        expect(nullTail.every((r) => r.row.val === null || r.row.val === undefined)).toBe(true);
                        for (let i = 1; i < nullTail.length; i += 1) {
                            expect(nullTail[i].originalIndex).toBeGreaterThan(nullTail[i - 1].originalIndex);
                        }
                    }

                    // Strict total order check: reversing input order yields identical sorted output
                    const reversedInput = rows.slice().reverse();
                    const sortedFromReversed = sortResultRows(reversedInput, 'val', direction);
                    expect(sortedFromReversed.map((r) => r.originalIndex))
                        .toEqual(sortedOnce.map((r) => r.originalIndex));
                },
            ),
            { numRuns: 200 },
        );
    });

    it('filterResultRows is monotonic with respect to substring extension and ignores whitespace-only queries', () => {
        const cols: ColumnMetadata[] = [
            { name: 'val', type: 'VARCHAR', size: 20, nullable: true, remarks: '', primaryKey: false },
        ];
        fc.assert(
            fc.property(
                fc.array(cellValueArb, { maxLength: 20 }),
                fc.string({ maxLength: 8 }),
                fc.string({ maxLength: 4 }),
                (values, prefix, suffix) => {
                    const rows = buildRows(values);
                    expect(filterResultRows(rows, cols, '   \t\n ')).toBe(rows);

                    const cleanPrefix = prefix.trim();
                    const combined = `${cleanPrefix}${suffix.trim()}`;
                    if (cleanPrefix.length > 0 && combined.includes(cleanPrefix)) {
                        const broad = new Set(filterResultRows(rows, cols, cleanPrefix).map((r) => r.originalIndex));
                        const narrow = filterResultRows(rows, cols, combined).map((r) => r.originalIndex);
                        expect(narrow.every((idx) => broad.has(idx))).toBe(true);
                    }
                },
            ),
            { numRuns: 150 },
        );
    });

    it('formatRowAsTsv emits exact column count tabs and strips embedded newlines/tabs', () => {
        fc.assert(
            fc.property(
                fc.array(fc.constantFrom('a', 'b', 'c'), { minLength: 1, maxLength: 6 }),
                fc.array(cellValueArb, { minLength: 6, maxLength: 6 }),
                (colNames, vals) => {
                    const cols: ColumnMetadata[] = colNames.map((name) => ({
                        name,
                        type: 'VARCHAR',
                        size: 20,
                        nullable: true,
                        remarks: '',
                        primaryKey: false,
                    }));
                    const row: Record<string, unknown> = {};
                    colNames.forEach((name, idx) => {
                        row[name] = vals[idx];
                    });
                    const tsv = formatRowAsTsv(row, cols);
                    expect(tsv).not.toMatch(/[\r\n]/);
                    expect(tsv.split('\t')).toHaveLength(cols.length);
                },
            ),
            { numRuns: 150 },
        );
    });

    it('formatRowAsJson never overwrites duplicate or collision-prone column names', () => {
        fc.assert(
            fc.property(
                fc.array(fc.constantFrom('id', 'id_2', 'id_3', 'name'), { minLength: 1, maxLength: 8 }),
                (colNames) => {
                    const cols: ColumnMetadata[] = colNames.map((name) => ({
                        name,
                        type: 'VARCHAR',
                        size: 20,
                        nullable: true,
                        remarks: '',
                        primaryKey: false,
                    }));
                    const row = { id: 1, id_2: 2, id_3: 3, name: 'alice' };
                    const parsed = JSON.parse(formatRowAsJson(row, cols)) as Record<string, unknown>;
                    expect(Object.keys(parsed)).toHaveLength(cols.length);
                },
            ),
            { numRuns: 150 },
        );
    });
});
