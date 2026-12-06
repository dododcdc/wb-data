import * as fc from 'fast-check';
import { describe, expect, it } from 'vitest';

import {
    computeLogMatchIndices,
    findLogMatchRanges,
    type LogViewerItem,
} from './LogViewer';

const logItemArb = fc.record<LogViewerItem>({
    timestamp: fc.string({ maxLength: 24 }),
    level: fc.constantFrom('INFO', 'WARN', 'ERROR', 'DEBUG'),
    taskId: fc.string({ maxLength: 16 }),
    message: fc.oneof(
        fc.string({ maxLength: 80 }),
        fc.constantFrom(
            'Turkish İ character ERROR test',
            'INFO line with .*+? regex chars [0]',
            'Task failed: timeout after 30s',
            'Normal execution completed',
        ),
    ),
    index: fc.nat(1000),
});

describe('logSearch properties', () => {
    it('computeLogMatchIndices matches iff findLogMatchRanges finds at least one highlight range', () => {
        fc.assert(
            fc.property(fc.array(logItemArb, { maxLength: 20 }), fc.string({ maxLength: 20 }), (items, query) => {
                const indices = computeLogMatchIndices(items, query);
                const indexSet = new Set(indices);

                items.forEach((item, idx) => {
                    const ranges = findLogMatchRanges(item.message, query);
                    expect(indexSet.has(idx)).toBe(ranges.length > 0);
                    for (const range of ranges) {
                        expect(range.start).toBeGreaterThanOrEqual(0);
                        expect(range.end).toBeGreaterThan(range.start);
                        expect(range.end).toBeLessThanOrEqual(item.message.length);
                    }
                });
            }),
            { numRuns: 250 },
        );
    });

    it('mutating non-message metadata fields never affects computeLogMatchIndices', () => {
        fc.assert(
            fc.property(
                fc.array(logItemArb, { maxLength: 15 }),
                fc.string({ maxLength: 15 }),
                fc.string({ maxLength: 15 }),
                (items, newTaskId, query) => {
                    const mutated = items.map((item, i) => ({
                        ...item,
                        timestamp: `2026-01-01T00:00:${String(i).padStart(2, '0')}Z`,
                        level: 'FATAL',
                        taskId: newTaskId,
                    }));
                    expect(computeLogMatchIndices(mutated, query)).toEqual(computeLogMatchIndices(items, query));
                },
            ),
            { numRuns: 150 },
        );
    });

    it('highlighted slice reconstruction preserves exact original message text', () => {
        fc.assert(
            fc.property(fc.string({ maxLength: 80 }), fc.string({ maxLength: 15 }), (message, query) => {
                const ranges = findLogMatchRanges(message, query);
                let reconstructed = '';
                let cursor = 0;
                for (const range of ranges) {
                    expect(range.start).toBeGreaterThanOrEqual(cursor);
                    reconstructed += message.slice(cursor, range.start);
                    reconstructed += message.slice(range.start, range.end);
                    cursor = range.end;
                }
                reconstructed += message.slice(cursor);
                expect(reconstructed).toBe(message);
            }),
            { numRuns: 250 },
        );
    });
});
