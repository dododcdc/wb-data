/**
 * 查询结果分页与固定（Pin）标签页管理 hook
 */

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { getQueryResultPage, type QueryResult } from '../../../api/query';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import {
    DEFAULT_RESULT_PAGE_SIZE,
    PINNED_RESULT_LIMIT,
    RESULT_PAGE_SIZE_OPTIONS,
    RESULT_PAGE_SIZE_STORAGE_KEY,
} from '../queryConstants';
import type {
    MonacoEditorInstance,
    QueryEditorError,
    ResultTabId,
    SavedQueryResult,
} from '../types';

function getStoredResultPageSize(): number {
    try {
        const raw = Number(localStorage.getItem(RESULT_PAGE_SIZE_STORAGE_KEY));
        if ((RESULT_PAGE_SIZE_OPTIONS as readonly number[]).includes(raw)) {
            return raw;
        }
    } catch {
        /* ignore */
    }
    return DEFAULT_RESULT_PAGE_SIZE;
}

function persistResultPageSize(pageSize: number) {
    try {
        localStorage.setItem(RESULT_PAGE_SIZE_STORAGE_KEY, String(pageSize));
    } catch {
        /* ignore */
    }
}

export interface UseQueryResultTabsParams {
    result: QueryResult | null;
    queryError: string;
    lastExecutedSql: string;
    lastExecutedDataSourceId: string;
    lastExecutedDataSourceName: string;
    lastExecutedDatabase: string;
    setResult: (result: QueryResult | null) => void;
    setSql: (sql: string) => void;
    editorRef: React.RefObject<MonacoEditorInstance | null>;
    showFeedback: (payload: FeedbackPayload, durationMs?: number) => void;
    onCloseExportMenu: () => void;
    onCloseExportMenus: () => void;
}

export function useQueryResultTabs({
    result,
    queryError,
    lastExecutedSql,
    lastExecutedDataSourceId,
    lastExecutedDataSourceName,
    lastExecutedDatabase,
    setResult,
    setSql,
    editorRef,
    showFeedback,
    onCloseExportMenu,
    onCloseExportMenus,
}: UseQueryResultTabsParams) {
    const [resultPageSize, setResultPageSize] = useState<number>(getStoredResultPageSize);
    const [loadingResultPage, setLoadingResultPage] = useState(false);

    const [savedResults, setSavedResults] = useState<SavedQueryResult[]>([]);
    const [activeResultTab, setActiveResultTab] = useState<ResultTabId>('current');
    const [currentResultTabNumber, setCurrentResultTabNumber] = useState<number | null>(null);

    const resultTabSequenceRef = useRef(1);
    const pageRequestSeqRef = useRef(0);
    const pageAbortControllerRef = useRef<AbortController | null>(null);
    const currentResultRef = useRef<QueryResult | null>(result);
    currentResultRef.current = result;

    useEffect(() => {
        return () => {
            pageAbortControllerRef.current?.abort();
            pageAbortControllerRef.current = null;
        };
    }, []);

    const activeSavedResult = useMemo(() => {
        if (activeResultTab === 'current') return null;
        return savedResults.find((item) => item.id === activeResultTab) ?? null;
    }, [activeResultTab, savedResults]);

    const hasCurrentResultTab = currentResultTabNumber !== null;
    const displayedCurrentResult = hasCurrentResultTab ? result : null;
    const displayedResult = activeSavedResult?.result ?? displayedCurrentResult;
    const displayedQueryError = activeSavedResult ? '' : (hasCurrentResultTab ? queryError : '');
    const hasUnpinnedSavedResult = useMemo(
        () => savedResults.some((item) => !item.isPinned),
        [savedResults],
    );
    const currentResultCanPin = Boolean(
        result
        && result.columns.length > 0
        && !queryError
        && (savedResults.length < PINNED_RESULT_LIMIT || hasUnpinnedSavedResult),
    );
    const activeResultSql = activeSavedResult?.sql ?? (hasCurrentResultTab ? lastExecutedSql : '');
    const activeResultDataSourceId = activeSavedResult?.dataSourceId ?? (hasCurrentResultTab ? lastExecutedDataSourceId : '');
    const activeResultDatabase = activeSavedResult?.databaseName ?? (hasCurrentResultTab ? lastExecutedDatabase : '');

    const ensureCurrentResultTab = useCallback(() => {
        if (currentResultTabNumber === null) {
            setCurrentResultTabNumber(resultTabSequenceRef.current++);
        }
        setActiveResultTab('current');
    }, [currentResultTabNumber]);

    const prepareForNewQuery = useCallback(() => {
        ensureCurrentResultTab();
        pageAbortControllerRef.current?.abort();
        pageAbortControllerRef.current = null;
        pageRequestSeqRef.current += 1;
        setLoadingResultPage(false);
    }, [ensureCurrentResultTab]);

    const resetForGroupChange = useCallback(() => {
        pageRequestSeqRef.current += 1;
        pageAbortControllerRef.current?.abort();
        pageAbortControllerRef.current = null;
        setLoadingResultPage(false);
        setSavedResults([]);
        setActiveResultTab('current');
        setCurrentResultTabNumber(null);
    }, []);

    const fetchResultPage = useCallback(async (targetPage: number, targetPageSize: number) => {
        const targetTabId = activeResultTab;
        const targetResult = activeSavedResult?.result ?? (targetTabId === 'current' ? result : null);
        const targetResultId = targetResult?.resultId;
        if (!targetResultId) {
            return;
        }

        pageAbortControllerRef.current?.abort();
        const controller = new AbortController();
        pageAbortControllerRef.current = controller;
        const seq = ++pageRequestSeqRef.current;
        setLoadingResultPage(true);

        try {
            const pageData = await getQueryResultPage(targetResultId, targetPage, targetPageSize, controller.signal);
            if (seq !== pageRequestSeqRef.current) {
                return;
            }
            if (targetTabId === 'current') {
                if (currentResultRef.current?.resultId === targetResultId) {
                    setResult(pageData);
                }
            } else {
                setSavedResults((currentResults) => currentResults.map((item) => (
                    item.id === targetTabId ? { ...item, result: pageData } : item
                )));
            }
        } catch (error: unknown) {
            const requestError = error as QueryEditorError & { name?: string; response?: { status?: number; data?: { message?: string } } };
            if (
                seq !== pageRequestSeqRef.current
                || requestError.code === 'ERR_CANCELED'
                || requestError.name === 'CanceledError'
            ) {
                return;
            }
            const statusCode = requestError.response?.status;
            const detail = requestError.response?.data?.message || requestError.message || '请稍后重试。';
            if (statusCode === 404) {
                showFeedback({
                    tone: 'info',
                    title: '分页缓存已过期',
                    detail: '该结果集的服务端缓存已过期（超过 10 分钟未访问），请重新执行 SQL。',
                });
            } else {
                showFeedback({
                    tone: 'error',
                    title: '翻页失败',
                    detail,
                });
            }
        } finally {
            if (seq === pageRequestSeqRef.current) {
                setLoadingResultPage(false);
                if (pageAbortControllerRef.current === controller) {
                    pageAbortControllerRef.current = null;
                }
            }
        }
    }, [activeResultTab, activeSavedResult, result, setResult, showFeedback]);

    const handleResultPageChange = useCallback(async (nextPage: number) => {
        const currentDisplayed = activeSavedResult?.result ?? (activeResultTab === 'current' ? result : null);
        if (!currentDisplayed?.resultId) {
            return;
        }
        const totalPages = Math.max(1, currentDisplayed.totalPages ?? 1);
        const clampedPage = Math.min(Math.max(1, Math.trunc(nextPage)), totalPages);
        const pageSizeToUse = currentDisplayed.pageSize ?? resultPageSize;
        if (clampedPage === (currentDisplayed.page ?? 1)) {
            return;
        }
        await fetchResultPage(clampedPage, pageSizeToUse);
    }, [activeResultTab, activeSavedResult, fetchResultPage, result, resultPageSize]);

    const handleResultPageSizeChange = useCallback(async (nextPageSize: number) => {
        setResultPageSize(nextPageSize);
        persistResultPageSize(nextPageSize);
        const currentDisplayed = activeSavedResult?.result ?? (activeResultTab === 'current' ? result : null);
        if (!currentDisplayed?.resultId) {
            return;
        }
        await fetchResultPage(1, nextPageSize);
    }, [activeResultTab, activeSavedResult, fetchResultPage, result]);

    const handlePinCurrentResult = useCallback(() => {
        if (!result || result.columns.length === 0 || queryError || !lastExecutedSql || !lastExecutedDataSourceId || currentResultTabNumber === null) {
            return;
        }
        if (savedResults.length >= PINNED_RESULT_LIMIT && !hasUnpinnedSavedResult) {
            return;
        }

        const executedAt = new Date().toISOString();
        const savedResult: SavedQueryResult = {
            id: `pinned-${Date.now()}-${currentResultTabNumber}`,
            tabNumber: currentResultTabNumber,
            isPinned: true,
            sql: lastExecutedSql,
            dataSourceId: lastExecutedDataSourceId,
            dataSourceName: lastExecutedDataSourceName,
            databaseName: lastExecutedDatabase,
            executedAt,
            rowCount: result.totalRows ?? result.rows.length,
            executionTimeMs: result.executionTimeMs,
            result,
        };

        setSavedResults((currentResults) => {
            if (currentResults.length < PINNED_RESULT_LIMIT) {
                return [...currentResults, savedResult];
            }
            const replaceableIndex = currentResults.findIndex((item) => !item.isPinned);
            if (replaceableIndex < 0) {
                return currentResults;
            }
            const nextResults = currentResults.slice();
            nextResults.splice(replaceableIndex, 1);
            return [...nextResults, savedResult];
        });
        setCurrentResultTabNumber(null);
        setActiveResultTab(savedResult.id);
        onCloseExportMenus();
    }, [
        currentResultTabNumber,
        hasUnpinnedSavedResult,
        lastExecutedDataSourceId,
        lastExecutedDataSourceName,
        lastExecutedDatabase,
        lastExecutedSql,
        onCloseExportMenus,
        queryError,
        result,
        savedResults.length,
    ]);

    const handleCloseSavedResult = useCallback((tabId: string) => {
        setSavedResults((currentResults) => {
            const nextResults = currentResults.filter((item) => item.id !== tabId);
            setActiveResultTab((currentTab) => {
                if (currentTab !== tabId) return currentTab;
                if (hasCurrentResultTab) return 'current';
                return nextResults[0]?.id ?? 'current';
            });
            return nextResults;
        });
        onCloseExportMenu();
    }, [hasCurrentResultTab, onCloseExportMenu]);

    const handleToggleSavedResultPin = useCallback((tabId: string) => {
        setSavedResults((currentResults) => currentResults.map((item) => (
            item.id === tabId ? { ...item, isPinned: !item.isPinned } : item
        )));
    }, []);

    const handleFillSavedSql = useCallback(() => {
        if (!activeSavedResult) return;
        setSql(activeSavedResult.sql);
        editorRef.current?.focus();
    }, [activeSavedResult, editorRef, setSql]);

    return {
        resultPageSize,
        loadingResultPage,
        savedResults,
        activeResultTab,
        setActiveResultTab,
        currentResultTabNumber,
        activeSavedResult,
        hasCurrentResultTab,
        displayedCurrentResult,
        displayedResult,
        displayedQueryError,
        currentResultCanPin,
        activeResultSql,
        activeResultDataSourceId,
        activeResultDatabase,
        ensureCurrentResultTab,
        prepareForNewQuery,
        resetForGroupChange,
        handleResultPageChange,
        handleResultPageSizeChange,
        handlePinCurrentResult,
        handleCloseSavedResult,
        handleToggleSavedResultPin,
        handleFillSavedSql,
    };
}
