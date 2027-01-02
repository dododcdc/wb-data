import { useCallback, useEffect, useRef, forwardRef, useImperativeHandle } from 'react';
import type { ReactNode } from 'react';
import { useVirtualizer } from '@tanstack/react-virtual';
import { formatTime } from '../../lib/dateTime';
import './LogViewer.css';

export interface LogViewerItem {
    timestamp: string;
    level: string;
    taskId: string;
    message: string;
    index: number;
}

interface LogViewerProps {
    items: LogViewerItem[];
    searchQuery: string;
    currentMatchPosition: number;
    onAtBottomChange?: (atBottom: boolean) => void;
    hideTaskColumn?: boolean;
    emptyText?: string;
}

function escapeRegExp(text: string): string {
    return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

export interface LogMatchRange {
    start: number;
    end: number;
}

export function findLogMatchRanges(text: string, query: string): LogMatchRange[] {
    const normalizedQuery = query.trim();
    if (!normalizedQuery || !text) return [];
    const regex = new RegExp(escapeRegExp(normalizedQuery), 'gi');
    const ranges: LogMatchRange[] = [];
    let match: RegExpExecArray | null = regex.exec(text);
    while (match !== null) {
        if (match[0].length === 0) {
            regex.lastIndex += 1;
        } else {
            ranges.push({ start: match.index, end: match.index + match[0].length });
        }
        match = regex.exec(text);
    }
    return ranges;
}

export function computeLogMatchIndices(items: Pick<LogViewerItem, 'message'>[], query: string): number[] {
    const normalizedQuery = query.trim();
    if (!normalizedQuery) return [];
    const regex = new RegExp(escapeRegExp(normalizedQuery), 'i');
    const result: number[] = [];
    items.forEach((item, i) => {
        if (regex.test(item.message)) {
            result.push(i);
        }
    });
    return result;
}

export function renderHighlightedMessage(text: string, query: string, isCurrent: boolean): ReactNode {
    const ranges = findLogMatchRanges(text, query);
    if (ranges.length === 0) return text;

    const parts: ReactNode[] = [];
    let cursor = 0;
    for (const range of ranges) {
        if (range.start > cursor) {
            parts.push(text.slice(cursor, range.start));
        }
        parts.push(
            <mark key={`${range.start}-${range.end}`} className={isCurrent ? 'log-highlight-current' : 'log-highlight'}>
                {text.slice(range.start, range.end)}
            </mark>,
        );
        cursor = range.end;
    }

    if (cursor < text.length) {
        parts.push(text.slice(cursor));
    }
    return parts;
}

export interface LogViewerHandle {
    scrollToBottom: () => void;
    scrollToIndex: (index: number) => void;
}

const LOG_LINE_ESTIMATE_HEIGHT = 28;
const AT_BOTTOM_THRESHOLD_PX = 24;

const LogViewer = forwardRef<LogViewerHandle, LogViewerProps>(function LogViewer(
    { items, searchQuery, currentMatchPosition, onAtBottomChange, hideTaskColumn = false, emptyText = '暂无日志' },
    ref,
) {
    const scrollElementRef = useRef<HTMLDivElement | null>(null);
    const atBottomRef = useRef(true);
    const prevCountRef = useRef(items.length);
    const itemCountRef = useRef(items.length);
    itemCountRef.current = items.length;

    const emitAtBottom = useCallback(
        (nextAtBottom: boolean) => {
            if (atBottomRef.current !== nextAtBottom) {
                atBottomRef.current = nextAtBottom;
                onAtBottomChange?.(nextAtBottom);
            }
        },
        [onAtBottomChange],
    );

    const virtualizer = useVirtualizer({
        count: items.length,
        getScrollElement: () => scrollElementRef.current,
        estimateSize: () => LOG_LINE_ESTIMATE_HEIGHT,
        overscan: 12,
        initialRect: { width: 960, height: 480 },
        observeElementRect: (instance, cb) => {
            const el = instance.scrollElement;
            if (!el) return;
            const emit = () => {
                const rect = el.getBoundingClientRect();
                cb({
                    width: rect.width > 0 ? Math.round(rect.width) : 960,
                    height: rect.height > 0 ? Math.round(rect.height) : 480,
                });
            };
            emit();
            if (typeof ResizeObserver === 'undefined') return;
            const observer = new ResizeObserver(emit);
            observer.observe(el);
            return () => observer.disconnect();
        },
        measureElement: (element) => {
            const height = element.getBoundingClientRect().height;
            return height > 0 ? height : LOG_LINE_ESTIMATE_HEIGHT;
        },
    });

    const handleScroll = useCallback(() => {
        const el = scrollElementRef.current;
        if (!el) return;
        const distanceFromBottom = el.scrollHeight - el.scrollTop - el.clientHeight;
        emitAtBottom(distanceFromBottom <= AT_BOTTOM_THRESHOLD_PX);
    }, [emitAtBottom]);

    const scrollToBottom = useCallback(() => {
        if (items.length > 0) {
            emitAtBottom(true);
            virtualizer.scrollToIndex(items.length - 1, { align: 'end' });
        }
    }, [emitAtBottom, items.length, virtualizer]);

    const scrollToIndex = useCallback(
        (index: number) => {
            if (index >= 0 && index < items.length) {
                virtualizer.scrollToIndex(index, { align: 'center' });
            }
        },
        [items.length, virtualizer],
    );

    useImperativeHandle(ref, () => ({ scrollToBottom, scrollToIndex }), [scrollToBottom, scrollToIndex]);

    useEffect(() => {
        if (currentMatchPosition >= 0 && currentMatchPosition < itemCountRef.current) {
            virtualizer.scrollToIndex(currentMatchPosition, { align: 'center' });
        }
    }, [currentMatchPosition, virtualizer]);

    useEffect(() => {
        const prevCount = prevCountRef.current;
        prevCountRef.current = items.length;
        if (items.length === 0 || items.length < prevCount) {
            emitAtBottom(true);
            return;
        }
        if (items.length > prevCount && atBottomRef.current) {
            virtualizer.scrollToIndex(items.length - 1, { align: 'end' });
        }
    }, [emitAtBottom, items.length, virtualizer]);

    if (items.length === 0) {
        return <div className="log-viewer-empty">{emptyText}</div>;
    }

    const virtualItems = virtualizer.getVirtualItems();
    const paddingTop = virtualItems.length > 0 ? virtualItems[0].start : 0;
    const paddingBottom = virtualItems.length > 0
        ? Math.max(0, virtualizer.getTotalSize() - virtualItems[virtualItems.length - 1].end)
        : 0;

    return (
        <div className={hideTaskColumn ? 'log-viewer log-viewer--no-task' : 'log-viewer'}>
            <div
                ref={scrollElementRef}
                className="log-viewer-viewport"
                onScroll={handleScroll}
            >
                {paddingTop > 0 ? <div style={{ height: `${paddingTop}px` }} aria-hidden="true" /> : null}
                {virtualItems.map((virtualRow) => {
                    const item = items[virtualRow.index];
                    if (!item) return null;
                    const isCurrentMatch = virtualRow.index === currentMatchPosition;
                    return (
                        <div
                            key={virtualRow.key}
                            data-index={virtualRow.index}
                            ref={virtualizer.measureElement}
                            className="log-line"
                        >
                            <span className="log-line-time">{formatTime(item.timestamp) || '—'}</span>
                            <span className={`log-line-level is-${item.level.toLowerCase()}`}>{item.level}</span>
                            {!hideTaskColumn ? (
                                <span className="log-line-task" title={item.taskId}>{item.taskId}</span>
                            ) : null}
                            <p className="log-line-msg">{renderHighlightedMessage(item.message, searchQuery, isCurrentMatch)}</p>
                        </div>
                    );
                })}
                {paddingBottom > 0 ? <div style={{ height: `${paddingBottom}px` }} aria-hidden="true" /> : null}
            </div>
        </div>
    );
});

export default LogViewer;
