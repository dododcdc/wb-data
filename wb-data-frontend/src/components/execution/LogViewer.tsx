import { useCallback, useRef, forwardRef, useImperativeHandle } from 'react';
import type { ReactNode } from 'react';
import { Virtuoso, type VirtuosoHandle } from 'react-virtuoso';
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

const LogViewer = forwardRef<LogViewerHandle, LogViewerProps>(function LogViewer(
    { items, searchQuery, currentMatchPosition, onAtBottomChange, hideTaskColumn = false, emptyText = '暂无日志' },
    ref,
) {
    const virtuosoRef = useRef<VirtuosoHandle>(null);

    const handleAtBottomStateChange = useCallback(
        (atBottom: boolean) => {
            onAtBottomChange?.(atBottom);
        },
        [onAtBottomChange],
    );

    const scrollToBottom = useCallback(() => {
        if (items.length > 0) {
            virtuosoRef.current?.scrollToIndex({ index: items.length - 1, behavior: 'smooth' });
        }
    }, [items.length]);

    const scrollToIndex = useCallback((index: number) => {
        virtuosoRef.current?.scrollToIndex({ index, behavior: 'smooth', align: 'center' });
    }, []);

    useImperativeHandle(ref, () => ({ scrollToBottom, scrollToIndex }), [scrollToBottom, scrollToIndex]);

    const renderItem = useCallback(
        (_index: number, item: LogViewerItem) => {
            const isCurrentMatch = _index === currentMatchPosition;
            return (
                <div className="log-line">
                    <span className="log-line-time">{formatTime(item.timestamp) || '—'}</span>
                    <span className={`log-line-level is-${item.level.toLowerCase()}`}>{item.level}</span>
                    {!hideTaskColumn ? (
                        <span className="log-line-task" title={item.taskId}>{item.taskId}</span>
                    ) : null}
                    <p className="log-line-msg">{renderHighlightedMessage(item.message, searchQuery, isCurrentMatch)}</p>
                </div>
            );
        },
        [searchQuery, currentMatchPosition, hideTaskColumn],
    );

    if (items.length === 0) {
        return <div className="log-viewer-empty">{emptyText}</div>;
    }

    return (
        <div className={hideTaskColumn ? 'log-viewer log-viewer--no-task' : 'log-viewer'}>
            <Virtuoso
                ref={virtuosoRef}
                style={{ height: '100%' }}
                data={items}
                itemContent={renderItem}
                followOutput="smooth"
                atBottomStateChange={handleAtBottomStateChange}
            />
        </div>
    );
});

export default LogViewer;
