import * as React from 'react';
import { Popover as PopoverPrimitive } from '@base-ui/react/popover';
import { Calendar, ChevronLeft, ChevronRight, Clock } from 'lucide-react';
import { DayPicker, useNavigation, type CaptionProps } from 'react-day-picker';
import { zhCN } from 'date-fns/locale';

import { Button } from './button';
import { formatLocalDateTime, parseLocalDateTime } from '../../lib/dateTime';
import 'react-day-picker/dist/style.css';
import './DateTimePicker.css';

export interface DateTimePickerProps {
    id?: string;
    value: string; // e.g. "2026-08-18T10:00", "2026-08-18 10:00:00", or "2026-08-18"
    mode?: 'datetime' | 'date';
    showSeconds?: boolean;
    defaultTimeBoundary?: 'start' | 'end';
    timezone?: string | null;
    disabled?: boolean;
    placeholder?: string;
    ariaLabel?: string;
    className?: string;
    align?: 'start' | 'center' | 'end';
    side?: 'bottom' | 'top' | 'left' | 'right';
    sideOffset?: number;
    container?: HTMLElement | null;
    onChange: (value: string) => void;
}

const DATETIME_PRESETS = [
    {
        label: '今天 00:00',
        compute: () => {
            const d = new Date();
            d.setHours(0, 0, 0, 0);
            return d;
        },
    },
    {
        label: '昨天 00:00',
        compute: () => {
            const d = new Date();
            d.setDate(d.getDate() - 1);
            d.setHours(0, 0, 0, 0);
            return d;
        },
    },
    {
        label: '前天 00:00',
        compute: () => {
            const d = new Date();
            d.setDate(d.getDate() - 2);
            d.setHours(0, 0, 0, 0);
            return d;
        },
    },
    {
        label: '当前整点',
        compute: () => {
            const d = new Date();
            d.setMinutes(0, 0, 0);
            return d;
        },
    },
];

const DATE_PRESETS = [
    {
        label: '今天',
        compute: () => {
            const d = new Date();
            d.setHours(0, 0, 0, 0);
            return d;
        },
    },
    {
        label: '昨天',
        compute: () => {
            const d = new Date();
            d.setDate(d.getDate() - 1);
            d.setHours(0, 0, 0, 0);
            return d;
        },
    },
    {
        label: '前天',
        compute: () => {
            const d = new Date();
            d.setDate(d.getDate() - 2);
            d.setHours(0, 0, 0, 0);
            return d;
        },
    },
    {
        label: '7 天前',
        compute: () => {
            const d = new Date();
            d.setDate(d.getDate() - 7);
            d.setHours(0, 0, 0, 0);
            return d;
        },
    },
    {
        label: '30 天前',
        compute: () => {
            const d = new Date();
            d.setDate(d.getDate() - 30);
            d.setHours(0, 0, 0, 0);
            return d;
        },
    },
];

function MonthCaption({ displayMonth, id }: CaptionProps) {
    const { goToMonth, previousMonth, nextMonth } = useNavigation();
    return (
        <div className="datetime-picker__month-caption">
            <button
                type="button"
                className="datetime-picker__nav-btn"
                aria-label="上个月"
                disabled={!previousMonth}
                onClick={() => previousMonth && goToMonth(previousMonth)}
            >
                <ChevronLeft size={15} />
            </button>
            <div id={id} className="datetime-picker__month-label">
                {displayMonth.getFullYear()}年{displayMonth.getMonth() + 1}月
            </div>
            <button
                type="button"
                className="datetime-picker__nav-btn"
                aria-label="下个月"
                disabled={!nextMonth}
                onClick={() => nextMonth && goToMonth(nextMonth)}
            >
                <ChevronRight size={15} />
            </button>
        </div>
    );
}

function buildSecondsPresets(boundary: 'start' | 'end') {
    const applyBoundary = (d: Date) => {
        if (boundary === 'end') {
            d.setHours(23, 59, 59, 0);
        } else {
            d.setHours(0, 0, 0, 0);
        }
        return d;
    };
    const suffix = boundary === 'end' ? '23:59:59' : '00:00:00';
    return [
        {
            label: `今天 ${suffix}`,
            compute: () => applyBoundary(new Date()),
        },
        {
            label: `昨天 ${suffix}`,
            compute: () => {
                const d = new Date();
                d.setDate(d.getDate() - 1);
                return applyBoundary(d);
            },
        },
        {
            label: `前天 ${suffix}`,
            compute: () => {
                const d = new Date();
                d.setDate(d.getDate() - 2);
                return applyBoundary(d);
            },
        },
        {
            label: `7 天前`,
            compute: () => {
                const d = new Date();
                d.setDate(d.getDate() - 7);
                return applyBoundary(d);
            },
        },
        {
            label: `30 天前`,
            compute: () => {
                const d = new Date();
                d.setDate(d.getDate() - 30);
                return applyBoundary(d);
            },
        },
        {
            label: '此时此刻',
            compute: () => new Date(),
        },
    ];
}

function parseDateValue(value: string, defaultTimeBoundary: 'start' | 'end' = 'start'): Date {
    if (!value) return new Date();
    const trimmed = value.trim();
    const dateOnlyMatch = /^(\d{4})-(\d{2})-(\d{2})$/.exec(trimmed);
    if (dateOnlyMatch) {
        const [, y, m, d] = dateOnlyMatch.map(Number);
        return defaultTimeBoundary === 'end'
            ? new Date(y, m - 1, d, 23, 59, 59, 0)
            : new Date(y, m - 1, d, 0, 0, 0, 0);
    }
    const dateTimeMatch = /^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})(?::(\d{2}))?/.exec(trimmed);
    if (dateTimeMatch) {
        const y = Number(dateTimeMatch[1]);
        const m = Number(dateTimeMatch[2]);
        const d = Number(dateTimeMatch[3]);
        const hh = Number(dateTimeMatch[4]);
        const mm = Number(dateTimeMatch[5]);
        const ss = dateTimeMatch[6] !== undefined
            ? Number(dateTimeMatch[6])
            : (defaultTimeBoundary === 'end' ? 59 : 0);
        return new Date(y, m - 1, d, hh, mm, ss, 0);
    }
    const parsed = parseLocalDateTime(trimmed);
    if (parsed && !isNaN(parsed.getTime())) return parsed;
    const fallback = new Date(trimmed);
    if (!isNaN(fallback.getTime())) return fallback;
    return new Date();
}

function formatDateOnly(d: Date): string {
    return `${d.getFullYear()}-${padZero(d.getMonth() + 1)}-${padZero(d.getDate())}`;
}

function padZero(n: number): string {
    return String(n).padStart(2, '0');
}

function clampInt(raw: string, max: number): number {
    return Math.min(max, Math.max(0, parseInt(raw, 10) || 0));
}

export function DateTimePicker({
    id,
    value,
    mode = 'datetime',
    showSeconds = false,
    defaultTimeBoundary = 'start',
    timezone,
    disabled = false,
    placeholder = mode === 'date' ? '选择日期' : '选择计划时间',
    ariaLabel,
    className,
    align = 'start',
    side = 'bottom',
    sideOffset = 4,
    container,
    onChange,
}: DateTimePickerProps) {
    const isDateOnly = mode === 'date';
    const presets = React.useMemo(() => {
        if (isDateOnly) return DATE_PRESETS;
        if (showSeconds) return buildSecondsPresets(defaultTimeBoundary);
        return DATETIME_PRESETS;
    }, [isDateOnly, showSeconds, defaultTimeBoundary]);

    const [open, setOpen] = React.useState(false);
    const selectedDate = React.useMemo(
        () => (value ? parseDateValue(value, defaultTimeBoundary) : null),
        [value, defaultTimeBoundary],
    );

    const [draftDate, setDraftDate] = React.useState<Date>(() => selectedDate ?? new Date());
    const [displayMonth, setDisplayMonth] = React.useState<Date>(() => selectedDate ?? new Date());
    const [hours, setHours] = React.useState(() => padZero(selectedDate ? selectedDate.getHours() : (defaultTimeBoundary === 'end' ? 23 : 0)));
    const [minutes, setMinutes] = React.useState(() => padZero(selectedDate ? selectedDate.getMinutes() : (defaultTimeBoundary === 'end' ? 59 : 0)));
    const [seconds, setSeconds] = React.useState(() => padZero(selectedDate ? selectedDate.getSeconds() : (defaultTimeBoundary === 'end' ? 59 : 0)));

    React.useEffect(() => {
        if (open && selectedDate) {
            setDraftDate(selectedDate);
            setDisplayMonth(selectedDate);
            setHours(padZero(selectedDate.getHours()));
            setMinutes(padZero(selectedDate.getMinutes()));
            setSeconds(padZero(selectedDate.getSeconds()));
        }
    }, [open, selectedDate]);

    const emitDate = (d: Date, h: number, m: number, s: number) => {
        if (isDateOnly) {
            onChange(formatDateOnly(d));
        } else if (showSeconds) {
            onChange(`${formatDateOnly(d)} ${padZero(h)}:${padZero(m)}:${padZero(s)}`);
        } else {
            onChange(`${formatDateOnly(d)}T${padZero(h)}:${padZero(m)}`);
        }
        setOpen(false);
    };

    const handleApply = () => {
        const h = clampInt(hours, 23);
        const m = clampInt(minutes, 59);
        const s = showSeconds ? clampInt(seconds, 59) : 0;
        emitDate(draftDate, h, m, s);
    };

    const handlePreset = (preset: { label: string; compute: () => Date }) => {
        const d = preset.compute();
        setDraftDate(d);
        setDisplayMonth(d);
        setHours(padZero(d.getHours()));
        setMinutes(padZero(d.getMinutes()));
        setSeconds(padZero(d.getSeconds()));
        emitDate(d, d.getHours(), d.getMinutes(), d.getSeconds());
    };

    const snapTime = (h: string, m: string, s: string) => {
        setHours(h);
        setMinutes(m);
        setSeconds(s);
    };

    const displayFormatted = React.useMemo(() => {
        if (!value) return '';
        const d = parseDateValue(value, defaultTimeBoundary);
        if (isDateOnly) {
            return formatDateOnly(d);
        }
        if (showSeconds) {
            return `${formatDateOnly(d)} ${padZero(d.getHours())}:${padZero(d.getMinutes())}:${padZero(d.getSeconds())}`;
        }
        return `${formatLocalDateTime(d).slice(0, 16).replace('T', ' ')}`;
    }, [value, isDateOnly, showSeconds, defaultTimeBoundary]);

    return (
        <PopoverPrimitive.Root open={open} onOpenChange={setOpen}>
            <PopoverPrimitive.Trigger
                id={id}
                type="button"
                className={className ? `datetime-picker__trigger ${className}` : 'datetime-picker__trigger'}
                disabled={disabled}
                aria-label={ariaLabel || placeholder || '选择计划时间'}
            >
                <div className="datetime-picker__trigger-left">
                    <Calendar size={14} className="datetime-picker__trigger-icon" />
                    <span className={displayFormatted ? 'datetime-picker__value' : 'datetime-picker__placeholder'}>
                        {displayFormatted || placeholder}
                    </span>
                </div>
                {timezone ? (
                    <span className="datetime-picker__timezone-badge">{timezone}</span>
                ) : null}
            </PopoverPrimitive.Trigger>

            <PopoverPrimitive.Portal container={container}>
                <PopoverPrimitive.Positioner
                    side={side}
                    align={align}
                    sideOffset={sideOffset}
                    className="pointer-events-auto isolate z-[2200] datetime-picker__positioner"
                >
                    <PopoverPrimitive.Popup
                        data-slot="datetime-picker-content"
                        className="datetime-picker__popup"
                    >
                        <div className={isDateOnly ? 'datetime-picker__body datetime-picker__body--date-only' : 'datetime-picker__body'}>
                            <div className="datetime-picker__presets">
                                <div className="datetime-picker__preset-header">快捷选择</div>
                                <div className="datetime-picker__preset-list">
                                    {presets.map((preset) => (
                                        <button
                                            key={preset.label}
                                            type="button"
                                            className="datetime-picker__preset-btn"
                                            onClick={() => handlePreset(preset)}
                                        >
                                            {preset.label}
                                        </button>
                                    ))}
                                </div>
                            </div>

                            <div className="datetime-picker__calendar-col">
                                <DayPicker
                                    mode="single"
                                    selected={draftDate}
                                    month={displayMonth}
                                    onMonthChange={setDisplayMonth}
                                    onSelect={(date) => {
                                        if (!date) return;
                                        setDraftDate(date);
                                        setDisplayMonth(date);
                                        if (isDateOnly) {
                                            emitDate(date, 0, 0, 0);
                                        }
                                    }}
                                    locale={zhCN}
                                    components={{
                                        Caption: MonthCaption,
                                    }}
                                />

                                {!isDateOnly ? (
                                    <div className="datetime-picker__time-row">
                                        <div className="datetime-picker__time-label">
                                            <Clock size={14} />
                                            <span>{showSeconds ? '时间' : '时间 (时:分)'}</span>
                                        </div>
                                        <div className="datetime-picker__time-inputs">
                                            <input
                                                type="number"
                                                min={0}
                                                max={23}
                                                aria-label="小时"
                                                className="datetime-picker__time-input"
                                                value={hours}
                                                onChange={(e) => setHours(e.target.value.slice(0, 2))}
                                                onBlur={() => setHours(padZero(clampInt(hours, 23)))}
                                            />
                                            <span>:</span>
                                            <input
                                                type="number"
                                                min={0}
                                                max={59}
                                                aria-label="分钟"
                                                className="datetime-picker__time-input"
                                                value={minutes}
                                                onChange={(e) => setMinutes(e.target.value.slice(0, 2))}
                                                onBlur={() => setMinutes(padZero(clampInt(minutes, 59)))}
                                            />
                                            {showSeconds ? (
                                                <>
                                                    <span>:</span>
                                                    <input
                                                        type="number"
                                                        min={0}
                                                        max={59}
                                                        aria-label="秒"
                                                        className="datetime-picker__time-input"
                                                        value={seconds}
                                                        onChange={(e) => setSeconds(e.target.value.slice(0, 2))}
                                                        onBlur={() => setSeconds(padZero(clampInt(seconds, 59)))}
                                                    />
                                                </>
                                            ) : null}
                                        </div>
                                    </div>
                                ) : null}
                            </div>
                        </div>

                        {!isDateOnly ? (
                            <div className="datetime-picker__footer">
                                {showSeconds ? (
                                    <div className="datetime-picker__footer-quick">
                                        <button
                                            type="button"
                                            className="datetime-picker__quick-time-btn"
                                            onClick={() => snapTime('00', '00', '00')}
                                        >
                                            00:00:00
                                        </button>
                                        <button
                                            type="button"
                                            className="datetime-picker__quick-time-btn"
                                            onClick={() => snapTime('23', '59', '59')}
                                        >
                                            23:59:59
                                        </button>
                                    </div>
                                ) : null}
                                <div className="datetime-picker__footer-actions">
                                    <Button
                                        type="button"
                                        variant="ghost"
                                        size="sm"
                                        onClick={() => setOpen(false)}
                                    >
                                        取消
                                    </Button>
                                    <Button
                                        type="button"
                                        size="sm"
                                        onClick={handleApply}
                                    >
                                        确定
                                    </Button>
                                </div>
                            </div>
                        ) : null}
                    </PopoverPrimitive.Popup>
                </PopoverPrimitive.Positioner>
            </PopoverPrimitive.Portal>
        </PopoverPrimitive.Root>
    );
}
