import { useCallback, useEffect, useMemo, useState, type RefObject } from 'react';
import { computeLogLevelCounts, isUserTaskId } from './executionPresentation';
import {
    computeLogMatchIndices,
    type LogViewerHandle,
    type LogViewerItem,
} from './LogViewer';

export interface LogEntryLike {
    timestamp?: string | null;
    level?: string | null;
    taskId?: string | null;
    message?: string | null;
}

export function toLogViewerItems(
    logs: readonly LogEntryLike[],
    activeLevels: ReadonlySet<string>,
): LogViewerItem[] {
    return logs
        .map((entry, index) => {
            const normalizedTaskId = entry.taskId?.trim();
            const displayTaskId = !normalizedTaskId || !isUserTaskId(normalizedTaskId) ? '编排层' : normalizedTaskId;
            return {
                timestamp: entry.timestamp ?? '',
                level: entry.level ?? 'INFO',
                taskId: displayTaskId,
                message: entry.message ?? '',
                index,
            };
        })
        .filter((item) => {
            if (activeLevels.size > 0 && !activeLevels.has(item.level)) return false;
            return true;
        });
}

export function useExecutionLogControls(
    logs: readonly LogEntryLike[],
    logViewerRef: RefObject<LogViewerHandle | null>,
) {
    const [activeLevels, setActiveLevels] = useState<Set<string>>(new Set());
    const [searchQuery, setSearchQuery] = useState('');
    const [isAtBottom, setIsAtBottom] = useState(true);
    const [currentMatchIndex, setCurrentMatchIndex] = useState(-1);

    const resetControls = useCallback(() => {
        setActiveLevels(new Set());
        setSearchQuery('');
        setCurrentMatchIndex(-1);
    }, []);

    const handleToggleLevel = useCallback((level: string) => {
        setActiveLevels((prev) => {
            const next = new Set(prev);
            if (next.has(level)) {
                next.delete(level);
            } else {
                next.add(level);
                if (next.size === 3) return new Set();
            }
            return next;
        });
    }, []);

    const displayedItems = useMemo(
        () => toLogViewerItems(logs, activeLevels),
        [logs, activeLevels],
    );

    const matchIndices = useMemo(
        () => computeLogMatchIndices(displayedItems, searchQuery),
        [displayedItems, searchQuery],
    );

    const currentMatchPosition = useMemo(
        () => (matchIndices.length > 0 && currentMatchIndex >= 0 ? matchIndices[currentMatchIndex] : -1),
        [matchIndices, currentMatchIndex],
    );

    const handleNextMatch = useCallback(() => {
        if (matchIndices.length === 0) return;
        const next = currentMatchIndex + 1 >= matchIndices.length ? 0 : currentMatchIndex + 1;
        setCurrentMatchIndex(next);
        logViewerRef.current?.scrollToIndex(matchIndices[next]);
    }, [matchIndices, currentMatchIndex, logViewerRef]);

    const handlePrevMatch = useCallback(() => {
        if (matchIndices.length === 0) return;
        const prev = currentMatchIndex - 1 < 0 ? matchIndices.length - 1 : currentMatchIndex - 1;
        setCurrentMatchIndex(prev);
        logViewerRef.current?.scrollToIndex(matchIndices[prev]);
    }, [matchIndices, currentMatchIndex, logViewerRef]);

    useEffect(() => {
        setCurrentMatchIndex(matchIndices.length > 0 ? 0 : -1);
    }, [matchIndices]);

    const levelCounts = useMemo(
        () => computeLogLevelCounts(logs as { level: string | null }[]),
        [logs],
    );

    return {
        activeLevels,
        searchQuery,
        setSearchQuery,
        isAtBottom,
        setIsAtBottom,
        currentMatchIndex,
        displayedItems,
        matchIndices,
        currentMatchPosition,
        levelCounts,
        handleToggleLevel,
        handleNextMatch,
        handlePrevMatch,
        resetControls,
    };
}
