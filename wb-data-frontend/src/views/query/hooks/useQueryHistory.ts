import { useInfiniteQuery, useQueryClient } from '@tanstack/react-query';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
    clearQueryHistory,
    deleteQueryHistory,
    getQueryHistory,
    type QueryHistoryItem,
    type QueryHistoryStatus,
} from '../../../api/query';
import { useDebouncedValue } from '../../../hooks/useDebouncedValue';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import { getErrorMessage } from '../../../utils/error';

export type QueryHistoryStatusFilter = 'ALL' | QueryHistoryStatus;

const HISTORY_PAGE_SIZE = 30;

export interface UseQueryHistoryParams {
    groupId: number | undefined;
    selectedDsId: string | null;
    enabled: boolean;
    showFeedback: (payload: FeedbackPayload, durationMs?: number) => void;
}

export function useQueryHistory({
    groupId,
    selectedDsId,
    enabled,
    showFeedback,
}: UseQueryHistoryParams) {
    const queryClient = useQueryClient();
    const [keyword, setKeyword] = useState('');
    const [keywordCommitted, setKeywordCommitted] = useState('');
    const [statusFilter, setStatusFilter] = useState<QueryHistoryStatusFilter>('ALL');
    const [onlyCurrentDataSource, setOnlyCurrentDataSource] = useState(false);
    const [deletingIds, setDeletingIds] = useState<Set<number>>(new Set());
    const [clearing, setClearing] = useState(false);

    const prevGroupIdRef = useRef(groupId);
    const debouncedKeyword = useDebouncedValue(keywordCommitted.trim(), 250);

    useEffect(() => {
        if (prevGroupIdRef.current === groupId) {
            return;
        }
        prevGroupIdRef.current = groupId;
        setKeyword('');
        setKeywordCommitted('');
        setStatusFilter('ALL');
        setOnlyCurrentDataSource(false);
        setDeletingIds(new Set());
    }, [groupId]);

    const effectiveDataSourceId = useMemo(() => {
        if (!onlyCurrentDataSource || !selectedDsId) {
            return undefined;
        }
        const parsed = Number(selectedDsId);
        return Number.isFinite(parsed) && parsed > 0 ? parsed : undefined;
    }, [onlyCurrentDataSource, selectedDsId]);

    const effectiveStatus = statusFilter === 'ALL' ? undefined : statusFilter;

    const historyQuery = useInfiniteQuery({
        queryKey: ['query', 'history', groupId, effectiveDataSourceId ?? null, effectiveStatus ?? 'ALL', debouncedKeyword],
        initialPageParam: 1,
        enabled: Boolean(groupId && enabled),
        queryFn: ({ pageParam }) => getQueryHistory({
            groupId: groupId!,
            dataSourceId: effectiveDataSourceId,
            status: effectiveStatus,
            keyword: debouncedKeyword || undefined,
            page: pageParam,
            size: HISTORY_PAGE_SIZE,
        }),
        getNextPageParam: (lastPage) => {
            if (lastPage.pages > 0) {
                return lastPage.current < lastPage.pages ? lastPage.current + 1 : undefined;
            }
            return lastPage.records.length === HISTORY_PAGE_SIZE ? lastPage.current + 1 : undefined;
        },
        staleTime: 15_000,
    });

    const items = useMemo<QueryHistoryItem[]>(() => {
        if (!historyQuery.data) return [];
        const seen = new Set<number>();
        const merged: QueryHistoryItem[] = [];
        for (const page of historyQuery.data.pages) {
            for (const record of page.records) {
                if (!seen.has(record.id)) {
                    seen.add(record.id);
                    merged.push(record);
                }
            }
        }
        return merged;
    }, [historyQuery.data]);

    const total = historyQuery.data?.pages[0]?.total ?? 0;
    const loading = historyQuery.isLoading || (historyQuery.isFetching && !historyQuery.isFetchingNextPage && items.length === 0);
    const refreshing = historyQuery.isFetching && !historyQuery.isFetchingNextPage && items.length > 0;
    const loadingMore = historyQuery.isFetchingNextPage;
    const hasMore = Boolean(historyQuery.hasNextPage);
    const isError = historyQuery.isError;
    const isLoadMoreError = historyQuery.isFetchNextPageError;
    const hasActiveFilters = Boolean(keywordCommitted.trim() || statusFilter !== 'ALL' || Boolean(effectiveDataSourceId));

    const { fetchNextPage, refetch } = historyQuery;

    const loadMore = useCallback(() => {
        if (loading || loadingMore || !hasMore) return;
        void fetchNextPage();
    }, [fetchNextPage, hasMore, loading, loadingMore]);

    const refetchHistory = useCallback(() => {
        if (!groupId) return;
        void refetch();
    }, [groupId, refetch]);

    const invalidateHistory = useCallback(() => {
        if (!groupId) return;
        void queryClient.invalidateQueries({ queryKey: ['query', 'history', groupId] });
    }, [groupId, queryClient]);

    const clearFilters = useCallback(() => {
        setKeyword('');
        setKeywordCommitted('');
        setStatusFilter('ALL');
        setOnlyCurrentDataSource(false);
    }, []);

    const handleDeleteItem = useCallback(async (historyId: number) => {
        if (!groupId || deletingIds.has(historyId)) return;
        setDeletingIds((prev) => {
            const next = new Set(prev);
            next.add(historyId);
            return next;
        });
        try {
            await deleteQueryHistory(historyId, groupId);
            invalidateHistory();
        } catch (error: unknown) {
            const detail = getErrorMessage(error, '删除历史失败，请稍后重试。');
            showFeedback({ tone: 'error', title: '删除历史失败', detail });
        } finally {
            setDeletingIds((prev) => {
                if (!prev.has(historyId)) return prev;
                const next = new Set(prev);
                next.delete(historyId);
                return next;
            });
        }
    }, [deletingIds, groupId, invalidateHistory, showFeedback]);

    const handleClearAll = useCallback(async () => {
        if (!groupId || clearing) return;
        setClearing(true);
        try {
            await clearQueryHistory(groupId);
            invalidateHistory();
            showFeedback({ tone: 'success', title: '已清空查询历史', detail: '当前项目组下的查询历史已移除。' }, 2000);
        } catch (error: unknown) {
            const detail = getErrorMessage(error, '清空历史失败，请稍后重试。');
            showFeedback({ tone: 'error', title: '清空历史失败', detail });
        } finally {
            setClearing(false);
        }
    }, [clearing, groupId, invalidateHistory, showFeedback]);

    return {
        items,
        total,
        keyword,
        setKeyword,
        setKeywordCommitted,
        statusFilter,
        setStatusFilter,
        onlyCurrentDataSource,
        setOnlyCurrentDataSource,
        hasActiveFilters,
        clearFilters,
        loading,
        refreshing,
        loadingMore,
        hasMore,
        isError,
        isLoadMoreError,
        loadMore,
        refetchHistory,
        invalidateHistory,
        deletingIds,
        clearing,
        handleDeleteItem,
        handleClearAll,
    };
}
