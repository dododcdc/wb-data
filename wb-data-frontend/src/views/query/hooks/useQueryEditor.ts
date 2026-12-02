/**
 * Query 页面 SQL 编辑器 hook
 * 管理 SQL 内容（含按用户 + 项目组隔离的草稿持久化）、查询执行和结果状态
 */

import { useState, useCallback, useEffect, useRef } from 'react';
import { executeQuery, QueryResult } from '../../../api/query';
import {
  getQueryDraftSqlStorageKey,
  getStoredQueryDraftSql,
  saveStoredQueryDraftSql,
} from '../storageUtils';

// ==================== 常量 ====================

const QUERY_EXECUTION_TIMEOUT_MS = 10_000;
const DRAFT_SAVE_DEBOUNCE_MS = 300;

// ==================== 类型 ====================

type QueryEditorError = {
  code?: string;
  response?: {
    data?: {
      message?: string;
    };
  };
  message?: string;
};

export interface UseQueryEditorOptions {
  userId?: number | string | null;
  groupId?: number | string | null;
}

export interface UseQueryEditorReturn {
  // State
  sql: string;
  result: QueryResult | null;
  queryError: string;
  loadingQuery: boolean;

  // Setters (for backward compatibility)
  setResult: (result: QueryResult | null) => void;
  setQueryError: (error: string) => void;
  setLoadingQuery: (loading: boolean) => void;

  // Actions
  setSql: (sql: string) => void;
  executeQuery: (options?: {
    sqlToRun?: string;
    dataSourceId: string;
    database?: string;
    onBeforeExecute?: () => void;
    onResultPanelState?: (collapsed: boolean) => void;
  }) => Promise<void>;
}

export function useQueryEditor(options?: UseQueryEditorOptions): UseQueryEditorReturn {
  const userId = options?.userId;
  const groupId = options?.groupId;

  // State
  const [sql, setSql] = useState(() => getStoredQueryDraftSql(userId, groupId));
  const [result, setResult] = useState<QueryResult | null>(null);
  const [queryError, setQueryError] = useState<string>('');
  const [loadingQuery, setLoadingQuery] = useState(false);

  const sqlRef = useRef(sql);
  sqlRef.current = sql;
  const scopeRef = useRef<{ userId: number | string | null | undefined; groupId: number | string | null | undefined }>({
    userId,
    groupId,
  });
  const scopeKey = getQueryDraftSqlStorageKey(userId, groupId);
  const prevScopeKeyRef = useRef(scopeKey);
  const debounceTimerRef = useRef<number | null>(null);

  // Flush previous scope and load new draft when userId or groupId changes
  useEffect(() => {
    if (prevScopeKeyRef.current === scopeKey) {
      return;
    }
    if (debounceTimerRef.current !== null) {
      window.clearTimeout(debounceTimerRef.current);
      debounceTimerRef.current = null;
    }
    saveStoredQueryDraftSql(sqlRef.current, scopeRef.current.userId, scopeRef.current.groupId);
    scopeRef.current = { userId, groupId };
    prevScopeKeyRef.current = scopeKey;

    const loaded = getStoredQueryDraftSql(userId, groupId);
    sqlRef.current = loaded;
    setSql(loaded);
  }, [groupId, scopeKey, userId]);

  // Debounce persisting SQL edits
  useEffect(() => {
    if (debounceTimerRef.current !== null) {
      window.clearTimeout(debounceTimerRef.current);
    }
    debounceTimerRef.current = window.setTimeout(() => {
      debounceTimerRef.current = null;
      saveStoredQueryDraftSql(sql, scopeRef.current.userId, scopeRef.current.groupId);
    }, DRAFT_SAVE_DEBOUNCE_MS);

    return () => {
      if (debounceTimerRef.current !== null) {
        window.clearTimeout(debounceTimerRef.current);
        debounceTimerRef.current = null;
      }
    };
  }, [sql]);

  // Flush immediately on route unmount or browser pagehide so rapid navigation never drops SQL
  useEffect(() => {
    const flushCurrentDraft = () => {
      if (debounceTimerRef.current !== null) {
        window.clearTimeout(debounceTimerRef.current);
        debounceTimerRef.current = null;
      }
      saveStoredQueryDraftSql(sqlRef.current, scopeRef.current.userId, scopeRef.current.groupId);
    };

    window.addEventListener('pagehide', flushCurrentDraft);
    return () => {
      window.removeEventListener('pagehide', flushCurrentDraft);
      flushCurrentDraft();
    };
  }, []);

  // Execute query
  const executeQueryAction = useCallback(async (runOptions?: {
    sqlToRun?: string;
    dataSourceId: string;
    database?: string;
    onBeforeExecute?: () => void;
    onResultPanelState?: (collapsed: boolean) => void;
  }) => {
    const { sqlToRun, dataSourceId, database, onBeforeExecute, onResultPanelState } = runOptions ?? {};

    // Use provided SQL or editor content
    const finalSql = sqlToRun ?? sql;

    // Validate
    if (!dataSourceId) {
      setResult(null);
      setQueryError('请先选择数据源后再执行 SQL。');
      onResultPanelState?.(false);
      return;
    }

    if (!finalSql.trim()) {
      setResult(null);
      setQueryError('请输入 SQL 语句后再执行。');
      onResultPanelState?.(false);
      return;
    }

    // Reset state before execution
    onBeforeExecute?.();
    setResult(null);
    setQueryError('');
    setLoadingQuery(true);

    try {
      const data = await executeQuery(Number(dataSourceId), finalSql, database);
      setResult(data);
      setQueryError('');
    } catch (error: unknown) {
      const requestError = error as QueryEditorError;
      const rawMessage = requestError.response?.data?.message
        || requestError.message
        || '执行查询失败';
      const isTimeoutError =
        requestError.code === 'ECONNABORTED'
        || rawMessage.toLowerCase().includes('timeout')
        || rawMessage.includes('超时');
      const message = isTimeoutError
        ? `查询超过 ${QUERY_EXECUTION_TIMEOUT_MS / 1000} 秒未完成，请检查 SQL 或数据源响应情况。`
        : rawMessage;
      setQueryError(message);
      onResultPanelState?.(false);
    } finally {
      setLoadingQuery(false);
    }
  }, [sql]);

  return {
    sql,
    result,
    queryError,
    loadingQuery,
    // Setters
    setResult,
    setQueryError,
    setLoadingQuery,
    setSql,
    executeQuery: executeQueryAction,
  };
}
