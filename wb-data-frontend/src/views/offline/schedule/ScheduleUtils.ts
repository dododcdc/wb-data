import { CronExpressionParser } from 'cron-parser';
import type { OfflineSchedulePeriod } from '../../../api/offline';
export { POPULAR_TIMEZONES, TIMEZONES, getTimezoneOffset } from '@/lib/timezones';

export function formatPreviewTime(iso: string, timezone: string): string {
    const d = new Date(iso);
    const parts = new Intl.DateTimeFormat('en-CA', {
        timeZone: timezone || undefined,
        year: 'numeric',
        month: '2-digit',
        day: '2-digit',
        hour: '2-digit',
        minute: '2-digit',
        hour12: false,
        hourCycle: 'h23',
    }).formatToParts(d);
    const map: Record<string, string> = {};
    parts.forEach((p) => { if (p.type !== 'literal') map[p.type] = p.value; });
    const hour = map.hour === '24' ? '00' : map.hour;
    return `${map.year}-${map.month}-${map.day} ${hour}:${map.minute}`;
}

/** Returns true when cron parses successfully for the given timezone. */
export function isValidCronExpression(cron: string, timezone?: string): boolean {
    const expression = cron.trim() || '0 2 * * *';
    try {
        CronExpressionParser.parse(expression, { tz: timezone || undefined });
        return true;
    } catch {
        return false;
    }
}

export type HourlyScheduleMode = 'CONTINUOUS' | 'DISCRETE';

export interface HourlyScheduleSpec {
    mode: HourlyScheduleMode;
    startHour: number;
    endHour: number;
    step: number;
    hours: number[];
}

export const ALL_HOURS: number[] = Array.from({ length: 24 }, (_, hour) => hour);

export const DEFAULT_HOURLY_SPEC: HourlyScheduleSpec = {
    mode: 'CONTINUOUS',
    startHour: 0,
    endHour: 23,
    step: 1,
    hours: ALL_HOURS,
};

export interface SchedulePeriodParts {
    minute: number;
    hour: number;
    dayOfMonth: number;
    /** 1=周一 … 7=周日（cron 周日字段接受 0-7，统一写 1-7） */
    dayOfWeek: number;
    month: number;
    hourly?: HourlyScheduleSpec;
}

const FIXED_NUMBER = /^\d{1,2}$/;
const STEP_ALL_PATTERN = /^\*\/(\d{1,2})$/;
const RANGE_OR_STEP_PATTERN = /^(\d{1,2})-(\d{1,2})(?:\/(\d{1,2}))?$/;
const MAX_FORMATTED_HOURS = 6;

function parseFixedInt(raw: string, min: number, max: number): number | null {
    if (!FIXED_NUMBER.test(raw)) return null;
    const parsed = Number(raw);
    return parsed >= min && parsed <= max ? parsed : null;
}

function parseRangeHours(expr: string): { start: number; end: number; step: number; hours: number[] } | null {
    const match = RANGE_OR_STEP_PATTERN.exec(expr);
    if (!match) return null;
    const start = parseFixedInt(match[1], 0, 23);
    const end = parseFixedInt(match[2], 0, 23);
    const step = match[3] ? parseFixedInt(match[3], 1, 23) : 1;
    if (start === null || end === null || step === null || start >= end) return null;
    const hours: number[] = [];
    for (let h = start; h <= end; h += step) hours.push(h);
    return { start, end, step, hours };
}

/** Parses Cron hour field for standard HOURLY schedules; rejects < 2 firing hours to keep DAILY unambiguous. */
export function parseHourlyHourField(hourField: string): HourlyScheduleSpec | null {
    const trimmed = hourField.trim();
    if (!trimmed) return null;
    if (trimmed === '*') {
        return { mode: 'CONTINUOUS', startHour: 0, endHour: 23, step: 1, hours: [...ALL_HOURS] };
    }
    const stepAll = STEP_ALL_PATTERN.exec(trimmed);
    if (stepAll) {
        const step = parseFixedInt(stepAll[1], 1, 23);
        if (step === null) return null;
        const hours: number[] = [];
        for (let h = 0; h <= 23; h += step) hours.push(h);
        if (hours.length < 2) return null;
        return { mode: 'CONTINUOUS', startHour: 0, endHour: 23, step, hours };
    }
    if (trimmed.includes(',')) {
        const collected = new Set<number>();
        for (const rawToken of trimmed.split(',')) {
            const token = rawToken.trim();
            if (!token) return null;
            const single = parseFixedInt(token, 0, 23);
            if (single !== null) {
                collected.add(single);
                continue;
            }
            const range = parseRangeHours(token);
            if (!range) return null;
            range.hours.forEach((h) => collected.add(h));
        }
        const hours = Array.from(collected).sort((a, b) => a - b);
        if (hours.length < 2) return null;
        return { mode: 'DISCRETE', startHour: 0, endHour: 23, step: 1, hours };
    }
    const range = parseRangeHours(trimmed);
    if (!range || range.hours.length < 2) return null;
    return { mode: 'CONTINUOUS', startHour: range.start, endHour: range.end, step: range.step, hours: range.hours };
}

/** Expands an editable HourlyScheduleSpec into a deduplicated sorted list of execution hours (0..23). */
export function expandHourlySpecHours(spec: HourlyScheduleSpec): number[] {
    if (spec.mode === 'DISCRETE') {
        return Array.from(new Set(spec.hours.map((h) => Math.trunc(h)).filter((h) => Number.isInteger(h) && h >= 0 && h <= 23)))
            .sort((a, b) => a - b);
    }
    const start = Math.min(Math.max(Math.trunc(spec.startHour) || 0, 0), 22);
    const end = Math.min(Math.max(Math.trunc(spec.endHour) || 0, start + 1), 23);
    const step = Math.min(Math.max(Math.trunc(spec.step) || 1, 1), 23);
    const hours: number[] = [];
    for (let h = start; h <= end; h += step) hours.push(h);
    return hours;
}

/** Returns sorted firing hours (0..23) for a valid HOURLY cron, or null when invalid or < 2 hours. */
export function parseHourlyCronHours(cron: string): number[] | null {
    const parts = cron.trim().split(/\s+/);
    if (parts.length !== 5) return null;
    const [minute, hour, dayOfMonth, month, dayOfWeek] = parts;
    if (parseFixedInt(minute, 0, 59) === null || dayOfMonth !== '*' || month !== '*' || dayOfWeek !== '*') {
        return null;
    }
    return parseHourlyHourField(hour)?.hours ?? null;
}

/** Returns sorted hours required by downstream that upstream does not cover, or null if either cron is non-standard. */
export function getMissingHourlyHours(
    downstreamCron: string | null | undefined,
    upstreamCron: string | null | undefined,
): number[] | null {
    if (!downstreamCron || !upstreamCron) return null;
    const downstream = parseHourlyCronHours(downstreamCron);
    const upstream = parseHourlyCronHours(upstreamCron);
    if (!downstream || !upstream) return null;
    const upstreamSet = new Set(upstream);
    return downstream.filter((h) => !upstreamSet.has(h));
}

function pad2(value: number): string {
    return String(value).padStart(2, '0');
}

export function formatHourlyHoursLabel(hours: number[]): string {
    const sorted = Array.from(new Set(hours.filter((h) => h >= 0 && h <= 23))).sort((a, b) => a - b);
    if (sorted.length === 0) return '';
    const head = sorted.slice(0, MAX_FORMATTED_HOURS).map(pad2).join('、');
    if (sorted.length > MAX_FORMATTED_HOURS) {
        return `${head} 等 ${sorted.length} 个小时`;
    }
    return `${head} 时`;
}

export function formatHourlyScheduleSummary(minute: number, spec?: HourlyScheduleSpec): string {
    if (!spec) return `${minute} 分`;
    if (spec.mode === 'DISCRETE') {
        const hours = expandHourlySpecHours(spec);
        if (hours.length === 24) return `${minute} 分`;
        return `${formatHourlyHoursLabel(hours)} · ${minute} 分`;
    }
    const start = Math.min(Math.max(Math.trunc(spec.startHour) || 0, 0), 22);
    const end = Math.min(Math.max(Math.trunc(spec.endHour) || 0, start + 1), 23);
    const step = Math.min(Math.max(Math.trunc(spec.step) || 1, 1), 23);
    if (start === 0 && end === 23) {
        return step === 1 ? `${minute} 分` : `每 ${step} 小时 · ${minute} 分`;
    }
    const range = `${pad2(start)}–${pad2(end)} 时`;
    return step === 1 ? `${range} · ${minute} 分` : `${range}（每 ${step} 小时）· ${minute} 分`;
}

/** Mirrors the backend inference: only unambiguous standard shapes map to a period. */
export function inferPeriodFromCron(cron: string): OfflineSchedulePeriod {
    const parts = cron.trim().split(/\s+/);
    if (parts.length !== 5) return 'CUSTOM';
    if (parseHourlyCronHours(cron) !== null) {
        return 'HOURLY';
    }
    const [minute, hour, dayOfMonth, month, dayOfWeek] = parts;
    if (FIXED_NUMBER.test(minute) && FIXED_NUMBER.test(hour) && dayOfMonth === '*' && month === '*' && dayOfWeek === '*') {
        return 'DAILY';
    }
    if (FIXED_NUMBER.test(minute) && FIXED_NUMBER.test(hour) && FIXED_NUMBER.test(dayOfMonth) && month === '*' && dayOfWeek === '*') {
        return 'MONTHLY';
    }
    if (FIXED_NUMBER.test(minute) && FIXED_NUMBER.test(hour) && dayOfMonth === '*' && month === '*' && FIXED_NUMBER.test(dayOfWeek)) {
        return 'WEEKLY';
    }
    if (FIXED_NUMBER.test(minute) && FIXED_NUMBER.test(hour) && FIXED_NUMBER.test(dayOfMonth) && FIXED_NUMBER.test(month) && dayOfWeek === '*') {
        return 'YEARLY';
    }
    return 'CUSTOM';
}

/** Parses a standard-shape cron into editable parts; returns null when the cron is not a standard shape. */
export function parsePeriodPartsFromCron(cron: string): SchedulePeriodParts | null {
    const period = inferPeriodFromCron(cron);
    if (period === 'CUSTOM') return null;
    const [minute, hour, dayOfMonth, month, dayOfWeek] = cron.trim().split(/\s+/);
    const base: SchedulePeriodParts = {
        minute: Number(minute),
        hour: period === 'HOURLY' ? 0 : Number(hour),
        dayOfMonth: period === 'MONTHLY' || period === 'YEARLY' ? Number(dayOfMonth) : 1,
        dayOfWeek: period === 'WEEKLY' ? Number(dayOfWeek) : 1,
        month: period === 'YEARLY' ? Number(month) : 1,
    };
    if (period === 'HOURLY') {
        const hourly = parseHourlyHourField(hour);
        if (hourly) base.hourly = hourly;
    }
    return base;
}

function buildHourlyField(spec?: HourlyScheduleSpec): string {
    if (!spec) return '*';
    if (spec.mode === 'DISCRETE') {
        const hours = expandHourlySpecHours(spec);
        if (hours.length === 0 || hours.length === 24) return '*';
        return hours.join(',');
    }
    const start = Math.min(Math.max(Math.trunc(spec.startHour) || 0, 0), 22);
    const end = Math.min(Math.max(Math.trunc(spec.endHour) || 0, start + 1), 23);
    const step = Math.min(Math.max(Math.trunc(spec.step) || 1, 1), 23);
    if (start === 0 && end === 23) {
        return step === 1 ? '*' : `*/${step}`;
    }
    return step === 1 ? `${start}-${end}` : `${start}-${end}/${step}`;
}

/** Builds the cron for a standard period from editable parts. */
export function buildCronFromPeriodParts(period: Exclude<OfflineSchedulePeriod, 'CUSTOM'>, parts: SchedulePeriodParts): string {
    const minute = Math.min(Math.max(Math.trunc(parts.minute) || 0, 0), 59);
    const hour = Math.min(Math.max(Math.trunc(parts.hour) || 0, 0), 23);
    const dayOfMonth = Math.min(Math.max(Math.trunc(parts.dayOfMonth) || 1, 1), 31);
    const dayOfWeek = Math.min(Math.max(Math.trunc(parts.dayOfWeek) || 1, 1), 7);
    const month = Math.min(Math.max(Math.trunc(parts.month) || 1, 1), 12);
    switch (period) {
        case 'HOURLY':
            return `${minute} ${buildHourlyField(parts.hourly)} * * *`;
        case 'DAILY':
            return `${minute} ${hour} * * *`;
        case 'WEEKLY':
            return `${minute} ${hour} * * ${dayOfWeek}`;
        case 'MONTHLY':
            return `${minute} ${hour} ${dayOfMonth} * *`;
        case 'YEARLY':
            return `${minute} ${hour} ${dayOfMonth} ${month} *`;
    }
}

export const DEFAULT_PERIOD_PARTS: SchedulePeriodParts = { minute: 0, hour: 2, dayOfMonth: 1, dayOfWeek: 1, month: 1 };

export type DependencyAlignmentMode = 'SAME_PERIOD' | 'LATEST_BEFORE';

export interface AlignmentScheduleInput {
    period: OfflineSchedulePeriod | null | undefined;
    cron: string | null | undefined;
    timezone: string | null | undefined;
}

export interface DependencyAlignmentPair {
    downstreamIso: string;
    upstreamIso: string;
    downstreamLabel: string;
    upstreamLabel: string;
}

export interface DependencyAlignmentPreview {
    mode: DependencyAlignmentMode;
    crossPeriod: boolean;
    crossTimezone: boolean;
    pairs: DependencyAlignmentPair[];
}

function isStandardPeriod(period: OfflineSchedulePeriod | null | undefined): period is Exclude<OfflineSchedulePeriod, 'CUSTOM'> {
    return period != null && period !== 'CUSTOM';
}

export function normalizeTimezone(tz: string | null | undefined): string {
    const trimmed = tz?.trim();
    if (!trimmed) return 'UTC';
    try {
        const resolved = new Intl.DateTimeFormat('en-US', { timeZone: trimmed }).resolvedOptions().timeZone;
        if (resolved === 'Etc/UTC' || resolved === 'Etc/GMT' || resolved === 'GMT' || resolved === 'UTC') {
            return 'UTC';
        }
        return resolved || trimmed;
    } catch {
        return trimmed;
    }
}

export function resolveDependencyAlignmentMode(
    downstream: AlignmentScheduleInput | null | undefined,
    upstream: AlignmentScheduleInput | null | undefined,
): DependencyAlignmentMode {
    if (!downstream || !upstream || !isStandardPeriod(downstream.period) || !isStandardPeriod(upstream.period)) {
        return 'LATEST_BEFORE';
    }
    if (downstream.period !== upstream.period) {
        return 'LATEST_BEFORE';
    }
    if (normalizeTimezone(downstream.timezone) !== normalizeTimezone(upstream.timezone)) {
        return 'LATEST_BEFORE';
    }
    if (downstream.period === 'HOURLY') {
        const missing = getMissingHourlyHours(downstream.cron, upstream.cron);
        if (missing === null || missing.length > 0) {
            return 'LATEST_BEFORE';
        }
    }
    return 'SAME_PERIOD';
}

function getZonedParts(date: Date, timezone: string): { year: string; month: string; day: string; hour: string; minute: string } {
    const parts = new Intl.DateTimeFormat('en-CA', {
        timeZone: timezone,
        year: 'numeric',
        month: '2-digit',
        day: '2-digit',
        hour: '2-digit',
        minute: '2-digit',
        hour12: false,
        hourCycle: 'h23',
    }).formatToParts(date);
    const map: Record<string, string> = {};
    for (const part of parts) {
        if (part.type !== 'literal') map[part.type] = part.value;
    }
    return {
        year: map.year ?? '0000',
        month: map.month ?? '01',
        day: map.day ?? '01',
        hour: map.hour === '24' ? '00' : (map.hour ?? '00'),
        minute: map.minute ?? '00',
    };
}

function isoWeekKey(yearNum: number, monthNum: number, dayNum: number): string {
    const utc = new Date(Date.UTC(yearNum, monthNum - 1, dayNum));
    const dayOfWeek = utc.getUTCDay() || 7;
    utc.setUTCDate(utc.getUTCDate() + 4 - dayOfWeek);
    const weekYear = utc.getUTCFullYear();
    const yearStart = new Date(Date.UTC(weekYear, 0, 1));
    const weekNo = Math.ceil(((utc.getTime() - yearStart.getTime()) / 86400000 + 1) / 7);
    return `${String(weekYear).padStart(4, '0')}-W${String(weekNo).padStart(2, '0')}`;
}

function scheduleKeyForDate(
    period: Exclude<OfflineSchedulePeriod, 'CUSTOM'>,
    date: Date,
    timezone: string,
): string {
    const { year, month, day, hour } = getZonedParts(date, timezone);
    switch (period) {
        case 'HOURLY': return `${year}-${month}-${day}T${hour}`;
        case 'DAILY': return `${year}-${month}-${day}`;
        case 'WEEKLY': return isoWeekKey(Number(year), Number(month), Number(day));
        case 'MONTHLY': return `${year}-${month}`;
        case 'YEARLY': return year;
    }
}

function samePeriodLookbackMs(period: Exclude<OfflineSchedulePeriod, 'CUSTOM'>): number {
    switch (period) {
        case 'HOURLY': return 2 * 3600 * 1000;
        case 'DAILY': return 2 * 86400 * 1000;
        case 'WEEKLY': return 8 * 86400 * 1000;
        case 'MONTHLY': return 32 * 86400 * 1000;
        case 'YEARLY': return 367 * 86400 * 1000;
    }
}

function formatAlignmentTime(iso: string, timezone: string, includeZone: boolean): string {
    const base = formatPreviewTime(iso, timezone);
    return includeZone ? `${base} (${timezone})` : base;
}

export function buildDependencyAlignmentPreview(
    downstream: AlignmentScheduleInput | null | undefined,
    upstream: AlignmentScheduleInput | null | undefined,
    count = 3,
    now: Date = new Date(),
): DependencyAlignmentPreview | null {
    if (
        !downstream
        || !upstream
        || !isStandardPeriod(downstream.period)
        || !isStandardPeriod(upstream.period)
        || !downstream.cron?.trim()
        || !upstream.cron?.trim()
    ) {
        return null;
    }
    const downTz = normalizeTimezone(downstream.timezone);
    const upTz = normalizeTimezone(upstream.timezone);
    const crossPeriod = downstream.period !== upstream.period;
    const crossTimezone = downTz !== upTz;
    const mode = resolveDependencyAlignmentMode(downstream, upstream);

    try {
        const downExpr = CronExpressionParser.parse(downstream.cron.trim(), { currentDate: now, tz: downTz });
        const pairs: DependencyAlignmentPair[] = [];
        for (let i = 0; i < count; i += 1) {
            const downDate = downExpr.next().toDate();
            let upDate: Date | null = null;
            if (mode === 'LATEST_BEFORE') {
                const flooredMs = Math.floor(downDate.getTime() / 1000) * 1000;
                const upExpr = CronExpressionParser.parse(upstream.cron.trim(), {
                    currentDate: new Date(flooredMs + 1000),
                    tz: upTz,
                });
                upDate = upExpr.prev().toDate();
            } else {
                const targetKey = scheduleKeyForDate(downstream.period, downDate, downTz);
                const start = new Date(downDate.getTime() - samePeriodLookbackMs(downstream.period));
                const upExpr = CronExpressionParser.parse(upstream.cron.trim(), { currentDate: start, tz: upTz });
                for (let step = 0; step < 64; step += 1) {
                    const candidate = upExpr.next().toDate();
                    const candidateKey = scheduleKeyForDate(upstream.period, candidate, upTz);
                    if (candidateKey === targetKey) {
                        upDate = candidate;
                        break;
                    }
                    if (candidateKey > targetKey) {
                        break;
                    }
                }
            }
            if (!upDate) {
                continue;
            }
            const downstreamIso = downDate.toISOString();
            const upstreamIso = upDate.toISOString();
            pairs.push({
                downstreamIso,
                upstreamIso,
                downstreamLabel: formatAlignmentTime(downstreamIso, downTz, crossTimezone),
                upstreamLabel: formatAlignmentTime(upstreamIso, upTz, crossTimezone),
            });
        }
        if (pairs.length === 0) {
            return null;
        }
        return { mode, crossPeriod, crossTimezone, pairs };
    } catch {
        return null;
    }
}
