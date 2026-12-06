import * as fc from 'fast-check';
import { describe, expect, it } from 'vitest';

import {
    formatBrowserDateTime,
    formatLocalDateTime,
    parseLocalDateTime,
    validateLocalRange,
} from './dateTime';
import { formatPreviewTime } from '../views/offline/schedule/ScheduleUtils';

const VALID_DATES = fc
    .integer({
        min: Date.UTC(2000, 0, 1, 0, 0, 0),
        max: Date.UTC(2035, 11, 31, 23, 59, 59),
    })
    .map((ms) => new Date(ms));

const TIMEZONES = fc.constantFrom(
    'UTC',
    'Asia/Shanghai',
    'America/New_York',
    'Europe/London',
    'Asia/Tokyo',
);

describe('dateTime & schedule properties', () => {
    it('formatBrowserDateTime always matches yyyy-MM-dd HH:mm:ss for valid dates and returns dash for invalid', () => {
        fc.assert(
            fc.property(VALID_DATES, (date) => {
                const formatted = formatBrowserDateTime(date);
                expect(formatted).toMatch(/^\d{4}-\d{2}-\d{2} ([01]\d|2[0-3]):[0-5]\d:[0-5]\d$/);
            }),
            { numRuns: 200 },
        );

        expect(formatBrowserDateTime(null)).toBe('—');
        expect(formatBrowserDateTime(undefined)).toBe('—');
        expect(formatBrowserDateTime('not-a-date')).toBe('—');
    });

    it('formatLocalDateTime round-trips through parseLocalDateTime to second precision', () => {
        fc.assert(
            fc.property(VALID_DATES, (date) => {
                const formatted = formatLocalDateTime(date);
                const parsed = parseLocalDateTime(formatted);
                if (parsed !== null) {
                    expect(formatLocalDateTime(parsed)).toBe(formatted);
                }
            }),
            { numRuns: 200 },
        );
    });

    it('validateLocalRange agrees with chronological ordering', () => {
        fc.assert(
            fc.property(VALID_DATES, VALID_DATES, (d1, d2) => {
                const s1 = formatLocalDateTime(d1);
                const s2 = formatLocalDateTime(d2);
                const p1 = parseLocalDateTime(s1);
                const p2 = parseLocalDateTime(s2);
                if (p1 && p2) {
                    expect(validateLocalRange(s1, s2) === null).toBe(p1.getTime() <= p2.getTime());
                }
            }),
            { numRuns: 200 },
        );
    });

    it('formatPreviewTime never emits hour 24 at midnight across arbitrary timezones', () => {
        const midnightDates = fc
            .integer({ min: 0, max: 3650 })
            .chain((days) =>
                fc.integer({ min: 0, max: 59 }).map((minute) => {
                    const base = Date.UTC(2024, 0, 1 + days, 0, minute, 0);
                    return new Date(base);
                }),
            );

        fc.assert(
            fc.property(fc.oneof(VALID_DATES, midnightDates), TIMEZONES, (date, tz) => {
                const preview = formatPreviewTime(date.toISOString(), tz);
                expect(preview).toMatch(/^\d{4}-\d{2}-\d{2} ([01]\d|2[0-3]):[0-5]\d$/);
            }),
            { numRuns: 250 },
        );
    });
});
