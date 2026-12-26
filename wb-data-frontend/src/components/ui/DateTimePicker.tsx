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
    value: string; // e.g. "2026-08-18T10:00" or "2026-08-18"
    mode?: 'datetime' | 'date';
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

function parseDateValue(value: string): Date {
    if (!value) return new Date();
    const trimmed = value.trim();
    if (/^\d{4}-\d{2}-\d{2}$/.test(trimmed)) {
        const [y, m, d] = trimmed.split('-').map(Number);
        return new Date(y, m - 1, d, 0, 0, 0, 0);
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

export function DateTimePicker({
    id,
    value,
    mode = 'datetime',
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
    const presets = isDateOnly ? DATE_PRESETS : DATETIME_PRESETS;
    const [open, setOpen] = React.useState(false);
    const selectedDate = React.useMemo(() => (value ? parseDateValue(value) : null), [value]);

    const [draftDate, setDraftDate] = React.useState<Date>(() => selectedDate ?? new Date());
    const [hours, setHours] = React.useState(() => padZero(selectedDate ? selectedDate.getHours() : 0));
    const [minutes, setMinutes] = React.useState(() => padZero(selectedDate ? selectedDate.getMinutes() : 0));

    React.useEffect(() => {
        if (open && selectedDate) {
            setDraftDate(selectedDate);
            setHours(padZero(selectedDate.getHours()));
            setMinutes(padZero(selectedDate.getMinutes()));
        }
    }, [open, selectedDate]);

    const emitDate = (d: Date, h: number, m: number) => {
        if (isDateOnly) {
            onChange(formatDateOnly(d));
        } else {
            onChange(`${formatDateOnly(d)}T${padZero(h)}:${padZero(m)}`);
        }
        setOpen(false);
    };

    const handleApply = () => {
        const h = Math.min(23, Math.max(0, parseInt(hours, 10) || 0));
        const m = Math.min(59, Math.max(0, parseInt(minutes, 10) || 0));
        emitDate(draftDate, h, m);
    };

    const handlePreset = (preset: { label: string; compute: () => Date }) => {
        const d = preset.compute();
        setDraftDate(d);
        setHours(padZero(d.getHours()));
        setMinutes(padZero(d.getMinutes()));
        emitDate(d, d.getHours(), d.getMinutes());
    };

    const displayFormatted = React.useMemo(() => {
        if (!value) return '';
        const d = parseDateValue(value);
        if (isDateOnly) {
            return formatDateOnly(d);
        }
        return `${formatLocalDateTime(d).slice(0, 16).replace('T', ' ')}`;
    }, [value, isDateOnly]);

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
                                    defaultMonth={draftDate}
                                    onSelect={(date) => {
                                        if (!date) return;
                                        setDraftDate(date);
                                        if (isDateOnly) {
                                            emitDate(date, 0, 0);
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
                                            <span>时间 (时:分)</span>
                                        </div>
                                        <div className="datetime-picker__time-inputs">
                                            <input
                                                type="number"
                                                min={0}
                                                max={23}
                                                className="datetime-picker__time-input"
                                                value={hours}
                                                onChange={(e) => setHours(e.target.value.slice(0, 2))}
                                            />
                                            <span>:</span>
                                            <input
                                                type="number"
                                                min={0}
                                                max={59}
                                                className="datetime-picker__time-input"
                                                value={minutes}
                                                onChange={(e) => setMinutes(e.target.value.slice(0, 2))}
                                            />
                                        </div>
                                    </div>
                                ) : null}
                            </div>
                        </div>

                        {!isDateOnly ? (
                            <div className="datetime-picker__footer">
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
                        ) : null}
                    </PopoverPrimitive.Popup>
                </PopoverPrimitive.Positioner>
            </PopoverPrimitive.Portal>
        </PopoverPrimitive.Root>
    );
}
