/**
 * 查询执行编排 hook
 * 组合 SQL 执行（含高危确认、DDL 失效通知、格式化）与结果分页/Pin 标签（useQueryResultTabs）、异步导出（useQueryExport）。
 */

import { useCallback, useEffect, useRef, useState } from 'react';
import type * as Monaco from 'monaco-editor';
import type { DataSource } from '../../../api/datasource';
import {
    cancelQueryExecution,
    executeQuery,
    type HighRiskConfirmationPayload,
    type QueryResult,
} from '../../../api/query';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import { QUERY_EXECUTION_TIMEOUT_MS } from '../queryConstants';
import {
    detectHighRiskSql,
    extractStatementAtCursor,
    isDdlSql,
    type HighRiskSqlMatch,
} from '../sqlStatementGuard';
import type { MonacoEditorInstance, QueryEditorError } from '../types';
import { useQueryExport } from './useQueryExport';
import { useQueryResultTabs } from './useQueryResultTabs';

export interface PendingDangerousExecution {
    sql: string;
    risk: HighRiskSqlMatch;
    dataSourceName: string;
    databaseName: string;
}

interface UseQueryExecutionParams {
    /** Active project group ID for scoping & reset */
    groupId?: number;
    /** Whether current user holds query.export permission */
    canExport?: boolean;
    /** Current SQL from editor */
    sql: string;
    /** Current result from useQueryEditor */
    result: QueryResult | null;
    /** Current query error from useQueryEditor */
    queryError: string;
    /** Loading state from useQueryEditor */
    loadingQuery: boolean;
    /** Setters from useQueryEditor */
    setResult: (result: QueryResult | null) => void;
    setQueryError: (error: string) => void;
    setLoadingQuery: (loading: boolean) => void;
    setSql: (sql: string) => void;
    /** Selected data source ID */
    selectedDsId: string;
    /** Selected database */
    selectedDb: string;
    /** Get active data source object */
    getActiveDataSource: () => DataSource | null;
    /** Whether result auto-opens on query run */
    resultAutoOpen: boolean;
    /** Result panel collapsed state */
    resultCollapsed: boolean;
    /** Set result panel state */
    setResultPanelState: (collapsed: boolean) => void;
    /** Editor instance ref */
    editorRef: React.RefObject<MonacoEditorInstance | null>;
    /** Monaco instance ref */
    monacoRef: React.RefObject<typeof Monaco | null>;
    /** Global operation feedback */
    showFeedback: (payload: FeedbackPayload, durationMs?: number) => void;
    /** Optional schema invalidation callback after DDL execution */
    onSchemaChanged?: (dataSourceId: string) => void;
    /** Optional callback fired after each server query attempt settles (success or non-canceled failure) */
    onQuerySettled?: () => void;
}

function createClientQueryId(): string {
    if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
        return crypto.randomUUID();
    }
    return `q-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}

function resolveFormatterLanguage(dataSourceType?: string): 'mysql' | 'postgresql' | 'hive' | 'sql' {
    switch (dataSourceType?.trim().toUpperCase()) {
        case 'MYSQL':
            return 'mysql';
        case 'POSTGRESQL':
            return 'postgresql';
        case 'HIVE':
        case 'HIVE_SQL':
            return 'hive';
        default:
            return 'sql';
    }
}

export function useQueryExecution(params: UseQueryExecutionParams) {
    const {
        groupId,
        canExport = true,
        sql,
        result,
        queryError,
        setResult,
        setQueryError,
        setLoadingQuery,
        setSql,
        selectedDsId,
        selectedDb,
        getActiveDataSource,
        resultAutoOpen,
        resultCollapsed,
        setResultPanelState,
        editorRef,
        monacoRef,
        showFeedback,
        onSchemaChanged,
        onQuerySettled,
    } = params;

    const [lastExecutedSql, setLastExecutedSql] = useState('');
    const [lastExecutedDataSourceId, setLastExecutedDataSourceId] = useState('');
    const [lastExecutedDataSourceName, setLastExecutedDataSourceName] = useState('');
    const [lastExecutedDatabase, setLastExecutedDatabase] = useState('');
    const [pendingDangerousExecution, setPendingDangerousExecution] = useState<PendingDangerousExecution | null>(null);

    const prevGroupIdRef = useRef(groupId);
    const queryRequestSeqRef = useRef(0);
    const queryAbortControllerRef = useRef<AbortController | null>(null);
    const activeQueryIdRef = useRef<string | null>(null);
    const exportMenuCloseRef = useRef<() => void>(() => undefined);
    const exportMenusCloseRef = useRef<() => void>(() => undefined);

    const requestServerQueryCancel = useCallback((queryId: string | null) => {
        if (!queryId) return;
        void Promise.resolve(cancelQueryExecution(queryId)).catch(() => {
            // Query may already have completed or connection dropped; cancellation is best-effort.
        });
    }, []);

    const handleCloseExportMenu = useCallback(() => {
        exportMenuCloseRef.current();
    }, []);

    const handleCloseExportMenus = useCallback(() => {
        exportMenusCloseRef.current();
    }, []);

    const resultTabs = useQueryResultTabs({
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
        onCloseExportMenu: handleCloseExportMenu,
        onCloseExportMenus: handleCloseExportMenus,
    });

    const queryExport = useQueryExport({
        canExport,
        resultCollapsed,
        activeResultDataSourceId: resultTabs.activeResultDataSourceId,
        activeResultSql: resultTabs.activeResultSql,
        activeResultDatabase: resultTabs.activeResultDatabase,
        showFeedback,
    });

    exportMenuCloseRef.current = () => queryExport.setShowExportMenu(false);
    exportMenusCloseRef.current = queryExport.closeExportMenus;

    const {
        ensureCurrentResultTab,
        prepareForNewQuery,
        resetForGroupChange: resetTabsForGroupChange,
        resultPageSize,
    } = resultTabs;
    const {
        showExportFeedback,
        closeExportMenus,
        resetForGroupChange: resetExportForGroupChange,
    } = queryExport;

    const handleRunQuery = useCallback(async (sqlToRun?: string, options?: { skipRiskCheck?: boolean }) => {
        let finalSql = sqlToRun;

        const editor = editorRef.current;
        const monacoInstance = monacoRef.current;

        if (finalSql === undefined) {
            if (editor) {
                const selection = editor.getSelection();
                const model = editor.getModel();
                if (selection && !selection.isEmpty() && model) {
                    finalSql = model.getValueInRange(selection);
                } else if (model) {
                    const position = editor.getPosition();
                    finalSql = position
                        ? extractStatementAtCursor(model.getValue(), model.getOffsetAt(position), getActiveDataSource()?.type)
                        : model.getValue();
                } else {
                    finalSql = '';
                }
            } else if (monacoInstance) {
                const editors = monacoInstance.editor.getEditors();
                if (editors.length > 0) {
                    finalSql = editors[0].getModel()?.getValue() ?? '';
                }
            }
        }

        finalSql = finalSql ?? sql;

        if (!selectedDsId) {
            ensureCurrentResultTab();
            setResult(null);
            setQueryError('请先选择数据源后再执行 SQL。');
            setResultPanelState(false);
            return;
        }
        if (!finalSql.trim()) {
            ensureCurrentResultTab();
            setResult(null);
            setQueryError('请输入 SQL 语句后再执行。');
            setResultPanelState(false);
            return;
        }

        const activeDataSourceBeforeRun = getActiveDataSource();
        if (!options?.skipRiskCheck && !activeDataSourceBeforeRun?.queryReadOnly) {
            const risk = detectHighRiskSql(finalSql, activeDataSourceBeforeRun?.type);
            if (risk) {
                setPendingDangerousExecution({
                    sql: finalSql,
                    risk,
                    dataSourceName: activeDataSourceBeforeRun?.name || `数据源 #${selectedDsId}`,
                    databaseName: selectedDb,
                });
                return;
            }
        }

        const prevResult = result;
        const prevQueryError = queryError;
        const prevResultCollapsed = resultCollapsed;

        prepareForNewQuery();
        const previousQueryId = activeQueryIdRef.current;
        if (previousQueryId) {
            activeQueryIdRef.current = null;
            requestServerQueryCancel(previousQueryId);
        }
        queryAbortControllerRef.current?.abort();
        const controller = new AbortController();
        queryAbortControllerRef.current = controller;
        const clientQueryId = createClientQueryId();
        activeQueryIdRef.current = clientQueryId;
        const reqSeq = ++queryRequestSeqRef.current;

        setResult(null);
        setQueryError('');
        showExportFeedback({ status: 'idle' });
        closeExportMenus();
        if (resultAutoOpen) {
            setResultPanelState(false);
        }
        setLoadingQuery(true);
        try {
            const data = await executeQuery(Number(selectedDsId), finalSql, selectedDb, {
                page: 1,
                pageSize: resultPageSize,
                signal: controller.signal,
                confirmHighRisk: Boolean(options?.skipRiskCheck),
                queryId: clientQueryId,
            });
            if (reqSeq !== queryRequestSeqRef.current) {
                return;
            }
            const activeDataSource = getActiveDataSource();
            setResult(data);
            setLastExecutedSql(finalSql.trim());
            setLastExecutedDataSourceId(selectedDsId);
            setLastExecutedDataSourceName(activeDataSource?.name || '');
            setLastExecutedDatabase(selectedDb);
            setQueryError('');
            if (isDdlSql(finalSql)) {
                onSchemaChanged?.(selectedDsId);
            }
            onQuerySettled?.();
        } catch (error: unknown) {
            const requestError = error as QueryEditorError & { name?: string };
            if (
                reqSeq !== queryRequestSeqRef.current
                || requestError.code === 'ERR_CANCELED'
                || requestError.name === 'CanceledError'
            ) {
                return;
            }
            const maybeHighRiskPayload = requestError.response?.status === 409
                ? (requestError.response?.data?.data as HighRiskConfirmationPayload | undefined)
                : undefined;
            if (maybeHighRiskPayload?.code === 'HIGH_RISK_SQL_CONFIRMATION_REQUIRED') {
                setResult(prevResult);
                setQueryError(prevQueryError);
                if (resultAutoOpen && prevResultCollapsed) {
                    setResultPanelState(true);
                }
                const activeDataSource = getActiveDataSource();
                setPendingDangerousExecution({
                    sql: finalSql,
                    risk: {
                        kind: maybeHighRiskPayload.kind,
                        label: maybeHighRiskPayload.label,
                        summary: maybeHighRiskPayload.summary,
                    },
                    dataSourceName: maybeHighRiskPayload.dataSourceName || activeDataSource?.name || `数据源 #${selectedDsId}`,
                    databaseName: maybeHighRiskPayload.databaseName || selectedDb,
                });
                return;
            }
            const responseMessage = requestError.response?.data?.message;
            const rawMessage = responseMessage || requestError.message || '执行查询失败';
            const isTimeoutError =
                requestError.code === 'ECONNABORTED'
                || (!responseMessage && (rawMessage.toLowerCase().includes('timeout') || rawMessage.includes('超时')));
            const message = isTimeoutError
                ? `查询超过 ${QUERY_EXECUTION_TIMEOUT_MS / 1000} 秒未完成，请检查 SQL 或数据源响应情况。`
                : rawMessage;
            setQueryError(message);
            setResultPanelState(false);
            onQuerySettled?.();
        } finally {
            if (activeQueryIdRef.current === clientQueryId) {
                activeQueryIdRef.current = null;
            }
            if (reqSeq === queryRequestSeqRef.current) {
                setLoadingQuery(false);
                if (queryAbortControllerRef.current === controller) {
                    queryAbortControllerRef.current = null;
                }
            }
        }
    }, [
        closeExportMenus,
        editorRef,
        ensureCurrentResultTab,
        getActiveDataSource,
        monacoRef,
        onQuerySettled,
        onSchemaChanged,
        prepareForNewQuery,
        queryError,
        requestServerQueryCancel,
        result,
        resultAutoOpen,
        resultCollapsed,
        resultPageSize,
        selectedDb,
        selectedDsId,
        setLoadingQuery,
        setQueryError,
        setResult,
        setResultPanelState,
        showExportFeedback,
        sql,
    ]);

    const handleCancelQuery = useCallback(() => {
        const targetQueryId = activeQueryIdRef.current;
        if (!targetQueryId && !queryAbortControllerRef.current) {
            return;
        }
        activeQueryIdRef.current = null;
        queryRequestSeqRef.current += 1;
        queryAbortControllerRef.current?.abort();
        queryAbortControllerRef.current = null;
        setLoadingQuery(false);
        setQueryError('查询已手动停止。');
        setResultPanelState(false);
        requestServerQueryCancel(targetQueryId);
        showFeedback({
            tone: 'info',
            title: '已发送停止查询请求',
            detail: '正在通知数据源中断当前 SQL 执行。',
        }, 2500);
    }, [requestServerQueryCancel, setLoadingQuery, setQueryError, setResultPanelState, showFeedback]);

    const cancelDangerousExecution = useCallback(() => {
        setPendingDangerousExecution(null);
    }, []);

    const confirmDangerousExecution = useCallback(async () => {
        if (!pendingDangerousExecution) return;
        const sqlToExecute = pendingDangerousExecution.sql;
        setPendingDangerousExecution(null);
        await handleRunQuery(sqlToExecute, { skipRiskCheck: true });
    }, [handleRunQuery, pendingDangerousExecution]);

    const handleFormat = useCallback(async () => {
        const activeDataSource = getActiveDataSource();
        const language = resolveFormatterLanguage(activeDataSource?.type);
        const [{ formatSqlContent }, { applyFormattedSqlToEditor }] = await Promise.all([
            import('../../../components/sql-editor/sqlFormatting'),
            import('../../../components/sql-editor/sqlEditorCore'),
        ]);
        const editor = editorRef.current;
        if (!editor) return;
        const raw = editor.getValue();
        const formatted = formatSqlContent(raw, { language });
        if (formatted !== raw) {
            applyFormattedSqlToEditor(editor, formatted);
        }
    }, [editorRef, getActiveDataSource]);

    useEffect(() => {
        return () => {
            const activeId = activeQueryIdRef.current;
            activeQueryIdRef.current = null;
            if (activeId) {
                requestServerQueryCancel(activeId);
            }
            queryAbortControllerRef.current?.abort();
            queryAbortControllerRef.current = null;
        };
    }, [requestServerQueryCancel]);

    useEffect(() => {
        if (prevGroupIdRef.current === groupId) {
            return;
        }
        prevGroupIdRef.current = groupId;
        queryRequestSeqRef.current += 1;
        const activeId = activeQueryIdRef.current;
        activeQueryIdRef.current = null;
        if (activeId) {
            requestServerQueryCancel(activeId);
        }
        queryAbortControllerRef.current?.abort();
        queryAbortControllerRef.current = null;
        setLoadingQuery(false);
        setResult(null);
        setQueryError('');
        setLastExecutedSql('');
        setLastExecutedDataSourceId('');
        setLastExecutedDataSourceName('');
        setLastExecutedDatabase('');
        setPendingDangerousExecution(null);
        resetTabsForGroupChange();
        resetExportForGroupChange();
    }, [
        groupId,
        requestServerQueryCancel,
        resetExportForGroupChange,
        resetTabsForGroupChange,
        setLoadingQuery,
        setQueryError,
        setResult,
    ]);

    return {
        // Export menu & tasks
        showExportMenu: queryExport.showExportMenu,
        setShowExportMenu: queryExport.setShowExportMenu,
        showExportTasksMenu: queryExport.showExportTasksMenu,
        setShowExportTasksMenu: queryExport.setShowExportTasksMenu,
        exportMenuRef: queryExport.exportMenuRef,
        exportTasksMenuRef: queryExport.exportTasksMenuRef,
        exportState: queryExport.exportState,
        exportTasks: queryExport.exportTasks,
        loadingExportTasks: queryExport.loadingExportTasks,
        activeExportTaskCount: queryExport.activeExportTaskCount,
        shouldShowExportTasksButton: queryExport.shouldShowExportTasksButton,
        cancellingExportTaskIds: queryExport.cancellingExportTaskIds,

        // Execution tracking
        lastExecutedSql,
        pendingDangerousExecution,

        // Pagination & result tabs
        resultPageSize: resultTabs.resultPageSize,
        loadingResultPage: resultTabs.loadingResultPage,
        savedResults: resultTabs.savedResults,
        activeResultTab: resultTabs.activeResultTab,
        setActiveResultTab: resultTabs.setActiveResultTab,
        currentResultTabNumber: resultTabs.currentResultTabNumber,
        activeSavedResult: resultTabs.activeSavedResult,
        hasCurrentResultTab: resultTabs.hasCurrentResultTab,
        displayedCurrentResult: resultTabs.displayedCurrentResult,
        displayedResult: resultTabs.displayedResult,
        displayedQueryError: resultTabs.displayedQueryError,
        currentResultCanPin: resultTabs.currentResultCanPin,
        activeResultSql: resultTabs.activeResultSql,
        activeResultDataSourceId: resultTabs.activeResultDataSourceId,
        activeResultDatabase: resultTabs.activeResultDatabase,

        // Actions
        handleRunQuery,
        handleCancelQuery,
        confirmDangerousExecution,
        cancelDangerousExecution,
        handleFormat,
        handleResultPageChange: resultTabs.handleResultPageChange,
        handleResultPageSizeChange: resultTabs.handleResultPageSizeChange,
        handlePinCurrentResult: resultTabs.handlePinCurrentResult,
        handleCloseSavedResult: resultTabs.handleCloseSavedResult,
        handleToggleSavedResultPin: resultTabs.handleToggleSavedResultPin,
        handleFillSavedSql: resultTabs.handleFillSavedSql,
        createAsyncExportTask: queryExport.createAsyncExportTask,
        downloadExportTask: queryExport.downloadExportTask,
        cancelExportTask: queryExport.cancelExportTask,
        showExportFeedback: queryExport.showExportFeedback,
        loadExportTasks: queryExport.loadExportTasks,
    };
}
