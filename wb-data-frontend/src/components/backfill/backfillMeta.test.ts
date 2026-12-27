import { describe, expect, it } from 'vitest';
import { DEFAULT_FLOW_TIMEZONE, resolveRowBackfillDate, toDayBackfillRange } from './backfillMeta';

describe('resolveRowBackfillDate (SIM-032)', () => {
    it('uses businessPeriod for backfill rows even when plannedAt is empty and startDate is today', () => {
        expect(resolveRowBackfillDate({
            businessPeriod: '2026-12-24',
            plannedAt: null,
            startDate: '2026-12-27T14:21:43Z',
        }, DEFAULT_FLOW_TIMEZONE)).toBe('2026-12-24');
    });

    it('uses businessPeriod over plannedAt when both exist', () => {
        expect(resolveRowBackfillDate({
            businessPeriod: '2026-12-24',
            plannedAt: '2026-12-27T14:21:43Z',
            startDate: '2026-12-27T14:21:43Z',
        }, DEFAULT_FLOW_TIMEZONE)).toBe('2026-12-24');
    });

    it('falls back to plannedAt in flow timezone when businessPeriod is absent', () => {
        expect(resolveRowBackfillDate({
            plannedAt: '2026-12-27T16:30:00Z',
            startDate: '2026-12-28T01:00:00Z',
        }, DEFAULT_FLOW_TIMEZONE)).toBe('2026-12-28');
    });

    it('ignores malformed businessPeriod and produces a range matching the business day', () => {
        const dateStr = resolveRowBackfillDate({
            businessPeriod: 'not-a-date',
            plannedAt: null,
            startDate: '2026-12-27T14:21:43Z',
        }, DEFAULT_FLOW_TIMEZONE);
        expect(toDayBackfillRange(dateStr).startTime.slice(0, 10)).toBe('2026-12-27');
    });
});
