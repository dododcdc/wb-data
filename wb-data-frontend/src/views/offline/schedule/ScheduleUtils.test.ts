import { describe, expect, it } from 'vitest';
import {
    ALL_HOURS,
    buildCronFromPeriodParts,
    buildDependencyAlignmentPreview,
    formatHourlyScheduleSummary,
    getMissingHourlyHours,
    inferPeriodFromCron,
    normalizeTimezone,
    parsePeriodPartsFromCron,
    resolveDependencyAlignmentMode,
} from './ScheduleUtils';

describe('inferPeriodFromCron', () => {
    it('maps standard shapes including continuous and discrete hourly expressions to periods', () => {
        expect(inferPeriodFromCron('30 * * * *')).toBe('HOURLY');
        expect(inferPeriodFromCron('15 8-22 * * *')).toBe('HOURLY');
        expect(inferPeriodFromCron('0 */2 * * *')).toBe('HOURLY');
        expect(inferPeriodFromCron('15 8-22/2 * * *')).toBe('HOURLY');
        expect(inferPeriodFromCron('0 1,3,14 * * *')).toBe('HOURLY');
        expect(inferPeriodFromCron('0 1,8,13 * * *')).toBe('HOURLY');
        expect(inferPeriodFromCron('0 2 * * *')).toBe('DAILY');
        expect(inferPeriodFromCron('0 2 * * 1')).toBe('WEEKLY');
        expect(inferPeriodFromCron('15 3 1 * *')).toBe('MONTHLY');
        expect(inferPeriodFromCron('0 0 1 1 *')).toBe('YEARLY');
    });

    it('falls back to CUSTOM for non-standard shapes', () => {
        expect(inferPeriodFromCron('* * * * *')).toBe('CUSTOM');
        expect(inferPeriodFromCron('*/5 * * * *')).toBe('CUSTOM');
        expect(inferPeriodFromCron('0 22-6 * * *')).toBe('CUSTOM');
        expect(inferPeriodFromCron('0 10-14/6 * * *')).toBe('CUSTOM');
        expect(inferPeriodFromCron('0 2 * * 1,3,5')).toBe('CUSTOM');
        expect(inferPeriodFromCron('not a cron')).toBe('CUSTOM');
        expect(inferPeriodFromCron('')).toBe('CUSTOM');
    });
});

describe('parsePeriodPartsFromCron', () => {
    it('extracts parts from standard crons', () => {
        expect(parsePeriodPartsFromCron('45 * * * *')).toEqual({
            minute: 45,
            hour: 0,
            dayOfMonth: 1,
            dayOfWeek: 1,
            month: 1,
            hourly: {
                mode: 'CONTINUOUS',
                startHour: 0,
                endHour: 23,
                step: 1,
                hours: ALL_HOURS,
            },
        });
        expect(parsePeriodPartsFromCron('15 8-22/2 * * *')).toEqual({
            minute: 15,
            hour: 0,
            dayOfMonth: 1,
            dayOfWeek: 1,
            month: 1,
            hourly: {
                mode: 'CONTINUOUS',
                startHour: 8,
                endHour: 22,
                step: 2,
                hours: [8, 10, 12, 14, 16, 18, 20, 22],
            },
        });
        expect(parsePeriodPartsFromCron('15 14,1,3 * * *')).toEqual({
            minute: 15,
            hour: 0,
            dayOfMonth: 1,
            dayOfWeek: 1,
            month: 1,
            hourly: {
                mode: 'DISCRETE',
                startHour: 0,
                endHour: 23,
                step: 1,
                hours: [1, 3, 14],
            },
        });
        expect(parsePeriodPartsFromCron('30 6 * * *')).toEqual({ minute: 30, hour: 6, dayOfMonth: 1, dayOfWeek: 1, month: 1 });
        expect(parsePeriodPartsFromCron('30 6 * * 5')).toEqual({ minute: 30, hour: 6, dayOfMonth: 1, dayOfWeek: 5, month: 1 });
        expect(parsePeriodPartsFromCron('5 12 20 * *')).toEqual({ minute: 5, hour: 12, dayOfMonth: 20, dayOfWeek: 1, month: 1 });
        expect(parsePeriodPartsFromCron('0 0 1 10 *')).toEqual({ minute: 0, hour: 0, dayOfMonth: 1, dayOfWeek: 1, month: 10 });
    });

    it('returns null for custom crons', () => {
        expect(parsePeriodPartsFromCron('*/5 * * * *')).toBeNull();
        expect(parsePeriodPartsFromCron('0 22-6 * * *')).toBeNull();
    });
});

describe('buildCronFromPeriodParts', () => {
    it('builds standard crons for each period', () => {
        const base = { minute: 45, hour: 6, dayOfMonth: 20, dayOfWeek: 5, month: 10 };
        expect(buildCronFromPeriodParts('HOURLY', base)).toBe('45 * * * *');
        expect(buildCronFromPeriodParts('HOURLY', {
            ...base,
            hourly: { mode: 'CONTINUOUS', startHour: 0, endHour: 23, step: 3, hours: [] },
        })).toBe('45 */3 * * *');
        expect(buildCronFromPeriodParts('HOURLY', {
            ...base,
            hourly: { mode: 'CONTINUOUS', startHour: 8, endHour: 22, step: 1, hours: [] },
        })).toBe('45 8-22 * * *');
        expect(buildCronFromPeriodParts('HOURLY', {
            ...base,
            hourly: { mode: 'CONTINUOUS', startHour: 8, endHour: 22, step: 2, hours: [] },
        })).toBe('45 8-22/2 * * *');
        expect(buildCronFromPeriodParts('HOURLY', {
            ...base,
            hourly: { mode: 'DISCRETE', startHour: 0, endHour: 23, step: 1, hours: [14, 1, 3, 1] },
        })).toBe('45 1,3,14 * * *');
        expect(buildCronFromPeriodParts('HOURLY', {
            ...base,
            hourly: { mode: 'DISCRETE', startHour: 0, endHour: 23, step: 1, hours: ALL_HOURS },
        })).toBe('45 * * * *');
        expect(buildCronFromPeriodParts('DAILY', base)).toBe('45 6 * * *');
        expect(buildCronFromPeriodParts('WEEKLY', base)).toBe('45 6 * * 5');
        expect(buildCronFromPeriodParts('MONTHLY', base)).toBe('45 6 20 * *');
        expect(buildCronFromPeriodParts('YEARLY', base)).toBe('45 6 20 10 *');
    });

    it('clamps out-of-range values', () => {
        const wild = { minute: 99, hour: 25, dayOfMonth: 0, dayOfWeek: 9, month: 13 };
        expect(buildCronFromPeriodParts('DAILY', wild)).toBe('59 23 * * *');
        expect(buildCronFromPeriodParts('MONTHLY', wild)).toBe('59 23 1 * *');
        expect(buildCronFromPeriodParts('WEEKLY', wild)).toBe('59 23 * * 7');
        expect(buildCronFromPeriodParts('YEARLY', wild)).toBe('59 23 1 12 *');
    });

    it('round-trips with parse for standard crons', () => {
        for (const [period, cron] of [
            ['HOURLY', '20 * * * *'],
            ['HOURLY', '20 */2 * * *'],
            ['HOURLY', '20 8-22 * * *'],
            ['HOURLY', '20 8-22/2 * * *'],
            ['HOURLY', '20 1,3,14 * * *'],
            ['DAILY', '20 9 * * *'],
            ['WEEKLY', '20 9 * * 3'],
            ['MONTHLY', '20 9 15 * *'],
            ['YEARLY', '20 9 15 3 *'],
        ] as const) {
            const parts = parsePeriodPartsFromCron(cron);
            expect(parts).not.toBeNull();
            expect(buildCronFromPeriodParts(period, parts!)).toBe(cron);
        }
    });
});

describe('hourly dependency helpers', () => {
    it('computes missing hours between downstream and upstream hourly crons', () => {
        expect(getMissingHourlyHours('15 1,3,14 * * *', '0 * * * *')).toEqual([]);
        expect(getMissingHourlyHours('15 1,3,14 * * *', '0 8-22 * * *')).toEqual([1, 3]);
        expect(getMissingHourlyHours('15 8-12/2 * * *', '0 8,10,12 * * *')).toEqual([]);
        expect(getMissingHourlyHours('0 2 * * *', '0 * * * *')).toBeNull();
    });

    it('formats readable hourly schedule summaries', () => {
        expect(formatHourlyScheduleSummary(17, parsePeriodPartsFromCron('17 * * * *')?.hourly)).toBe('17 分');
        expect(formatHourlyScheduleSummary(15, parsePeriodPartsFromCron('15 */2 * * *')?.hourly)).toBe('每 2 小时 · 15 分');
        expect(formatHourlyScheduleSummary(15, parsePeriodPartsFromCron('15 8-22 * * *')?.hourly)).toBe('08–22 时 · 15 分');
        expect(formatHourlyScheduleSummary(15, parsePeriodPartsFromCron('15 8-22/2 * * *')?.hourly)).toBe('08–22 时（每 2 小时）· 15 分');
        expect(formatHourlyScheduleSummary(15, parsePeriodPartsFromCron('15 1,3,14 * * *')?.hourly)).toBe('01、03、14 时 · 15 分');
    });
});

describe('dependency alignment helpers', () => {
    it('normalizes equivalent UTC aliases and distinguishes SAME_PERIOD vs LATEST_BEFORE', () => {
        expect(normalizeTimezone(null)).toBe('UTC');
        expect(normalizeTimezone('Etc/UTC')).toBe('UTC');
        expect(normalizeTimezone('Asia/Shanghai')).toBe('Asia/Shanghai');

        expect(resolveDependencyAlignmentMode(
            { period: 'DAILY', cron: '0 2 * * *', timezone: 'Asia/Shanghai' },
            { period: 'DAILY', cron: '0 3 * * *', timezone: 'Asia/Shanghai' },
        )).toBe('SAME_PERIOD');

        expect(resolveDependencyAlignmentMode(
            { period: 'DAILY', cron: '0 2 * * *', timezone: 'Etc/UTC' },
            { period: 'DAILY', cron: '0 3 * * *', timezone: null },
        )).toBe('SAME_PERIOD');

        expect(resolveDependencyAlignmentMode(
            { period: 'DAILY', cron: '0 6 * * *', timezone: 'Asia/Shanghai' },
            { period: 'HOURLY', cron: '0 1,5,14 * * *', timezone: 'Asia/Shanghai' },
        )).toBe('LATEST_BEFORE');

        expect(resolveDependencyAlignmentMode(
            { period: 'HOURLY', cron: '15 6,16 * * *', timezone: 'Asia/Shanghai' },
            { period: 'HOURLY', cron: '0 1,5,14 * * *', timezone: 'Asia/Shanghai' },
        )).toBe('LATEST_BEFORE');

        expect(resolveDependencyAlignmentMode(
            { period: 'DAILY', cron: '0 6 * * *', timezone: 'Asia/Shanghai' },
            { period: 'DAILY', cron: '0 1 * * *', timezone: 'UTC' },
        )).toBe('LATEST_BEFORE');
    });

    it('aligns daily downstream to discrete hourly upstream at 06:00 -> 05:00, exact 05:00 -> 05:00, and 00:30 -> prior day 14:00', () => {
        const now = new Date('2026-10-05T15:00:00Z'); // 2026-10-05 23:00 Asia/Shanghai
        const upstream = { period: 'HOURLY' as const, cron: '0 1,5,14 * * *', timezone: 'Asia/Shanghai' };

        const at6 = buildDependencyAlignmentPreview(
            { period: 'DAILY', cron: '0 6 * * *', timezone: 'Asia/Shanghai' },
            upstream,
            3,
            now,
        );
        expect(at6?.mode).toBe('LATEST_BEFORE');
        expect(at6?.crossPeriod).toBe(true);
        expect(at6?.crossTimezone).toBe(false);
        expect(at6?.pairs.map((pair) => [pair.downstreamLabel, pair.upstreamLabel])).toEqual([
            ['2026-10-06 06:00', '2026-10-06 05:00'],
            ['2026-10-07 06:00', '2026-10-07 05:00'],
            ['2026-10-08 06:00', '2026-10-08 05:00'],
        ]);

        const atExact5 = buildDependencyAlignmentPreview(
            { period: 'DAILY', cron: '0 5 * * *', timezone: 'Asia/Shanghai' },
            upstream,
            1,
            now,
        );
        expect(atExact5?.pairs[0].downstreamLabel).toBe('2026-10-06 05:00');
        expect(atExact5?.pairs[0].upstreamLabel).toBe('2026-10-06 05:00');

        const at0030 = buildDependencyAlignmentPreview(
            { period: 'DAILY', cron: '30 0 * * *', timezone: 'Asia/Shanghai' },
            upstream,
            1,
            now,
        );
        expect(at0030?.pairs[0].downstreamLabel).toBe('2026-10-06 00:30');
        expect(at0030?.pairs[0].upstreamLabel).toBe('2026-10-05 14:00');
    });

    it('aligns hourly downstream to daily upstream across midnight boundary', () => {
        const now = new Date('2026-10-05T15:30:00Z'); // 2026-10-05 23:30 Asia/Shanghai
        const preview = buildDependencyAlignmentPreview(
            { period: 'HOURLY', cron: '0 0,8 * * *', timezone: 'Asia/Shanghai' },
            { period: 'DAILY', cron: '0 1 * * *', timezone: 'Asia/Shanghai' },
            2,
            now,
        );
        expect(preview?.mode).toBe('LATEST_BEFORE');
        expect(preview?.pairs.map((pair) => [pair.downstreamLabel, pair.upstreamLabel])).toEqual([
            ['2026-10-06 00:00', '2026-10-05 01:00'],
            ['2026-10-06 08:00', '2026-10-06 01:00'],
        ]);
    });

    it('keeps SAME_PERIOD alignment when same period & timezone even if upstream fires later', () => {
        const now = new Date('2026-10-05T16:00:00Z'); // 2026-10-06 00:00 Asia/Shanghai
        const preview = buildDependencyAlignmentPreview(
            { period: 'DAILY', cron: '0 2 * * *', timezone: 'Asia/Shanghai' },
            { period: 'DAILY', cron: '0 3 * * *', timezone: 'Asia/Shanghai' },
            2,
            now,
        );
        expect(preview?.mode).toBe('SAME_PERIOD');
        expect(preview?.pairs.map((pair) => [pair.downstreamLabel, pair.upstreamLabel])).toEqual([
            ['2026-10-06 02:00', '2026-10-06 03:00'],
            ['2026-10-07 02:00', '2026-10-07 03:00'],
        ]);
    });

    it('formats cross-timezone pairs with each task timezone', () => {
        const now = new Date('2026-10-05T23:30:00Z');
        const hourlyCross = buildDependencyAlignmentPreview(
            { period: 'HOURLY', cron: '30 * * * *', timezone: 'Asia/Shanghai' },
            { period: 'HOURLY', cron: '0 * * * *', timezone: 'UTC' },
            1,
            now,
        );
        expect(hourlyCross?.mode).toBe('LATEST_BEFORE');
        expect(hourlyCross?.crossTimezone).toBe(true);
        expect(hourlyCross?.pairs[0]).toMatchObject({
            downstreamLabel: '2026-10-06 08:30 (Asia/Shanghai)',
            upstreamLabel: '2026-10-06 00:00 (UTC)',
        });

        const dailyCross = buildDependencyAlignmentPreview(
            { period: 'DAILY', cron: '0 18 * * *', timezone: 'Asia/Shanghai' },
            { period: 'DAILY', cron: '0 1 * * *', timezone: 'America/New_York' },
            1,
            now,
        );
        expect(dailyCross?.mode).toBe('LATEST_BEFORE');
        expect(dailyCross?.pairs[0]).toMatchObject({
            downstreamLabel: '2026-10-06 18:00 (Asia/Shanghai)',
            upstreamLabel: '2026-10-06 01:00 (America/New_York)',
        });
    });
});
