/**
 * 自助查询 SQL 智能补全 / Hover / 实时诊断 hook
 * 基于共享 SQL 补全与 AST 分析内核，并统一复用 TanStack Query 缓存元数据（与左侧栏共享失效前缀）。
 */

import { useCallback, useEffect, useRef } from 'react';
import { useQueryClient, type QueryClient, type QueryKey } from '@tanstack/react-query';
import type * as Monaco from 'monaco-editor';
import {
    getMetadataColumns,
    getMetadataTableDdl,
    getMetadataTables,
    type ColumnMetadata,
    type DialectMetadata,
    type PageResult,
    type TableSummary,
} from '../../../api/query';
import {
    attachSqlDiagnostics,
    type SqlDiagnosticsHandle,
} from '../../../components/sql-editor/analysis/sqlDiagnosticsController';
import { resolveSqlAnalysisDialect } from '../../../components/sql-editor/analysis/sqlDialect';
import {
    registerSqlCompletionProvider,
    type SqlCompletionContextSnapshot,
} from '../../../components/sql-editor/completion/createSqlCompletionProvider';
import { registerSqlHoverProvider } from '../../../components/sql-editor/completion/createSqlHoverProvider';
import { useSqlTableHoverCard } from '../../../components/sql-editor/hover/useSqlTableHoverCard';

const COMPLETION_TABLE_FETCH_SIZE = 500;
const TABLES_STALE_TIME_MS = 2 * 60_000;
const TABLE_SEARCH_STALE_TIME_MS = 60_000;
const COLUMNS_STALE_TIME_MS = 5 * 60_000;

export interface SqlCompletionDeps {
    /** 当前项目组 ID（用于隔离 TanStack Query 缓存） */
    groupId?: number;
    /** 当前可用的表列表（侧边栏兜底） */
    tables: TableSummary[];
    /** 当前可用的数据库列表 */
    databases: string[];
    /** 已加载的字段缓存 (tableName → columns) */
    columnCache: Map<string, ColumnMetadata[]>;
    /** 数据源方言信息（关键字、函数、数据类型） */
    dialectMetadata: DialectMetadata | null;
    /** 当前数据源类型（MYSQL / POSTGRESQL / HIVE / CLICKHOUSE） */
    dataSourceType?: string;
    /** 当前活跃的数据源 ID */
    activeDsId: string;
    /** 当前活跃的数据库名 */
    activeDb: string;
    /** 异步加载指定表的字段（同步更新侧边栏缓存） */
    loadColumns: (dsId: number, dbName: string, tableName: string) => Promise<ColumnMetadata[] | null>;
}

function completionTablesKey(groupId: number | undefined, dsId: number, databaseName: string) {
    return ['query', 'tables', 'completion', groupId, dsId, databaseName.trim().toLowerCase()] as const;
}

function completionTableSearchKey(
    groupId: number | undefined,
    dsId: number,
    databaseName: string,
    keyword: string,
) {
    return [
        'query',
        'tables',
        'completion-search',
        groupId,
        dsId,
        databaseName.trim().toLowerCase(),
        keyword.trim().toLowerCase(),
    ] as const;
}

function completionColumnsKey(
    groupId: number | undefined,
    dsId: number,
    databaseName: string,
    tableName: string,
) {
    return [
        'query',
        'columns',
        'completion',
        groupId,
        dsId,
        databaseName.trim().toLowerCase(),
        tableName.trim().toLowerCase(),
    ] as const;
}

function getFreshQueryData<T>(
    queryClient: QueryClient,
    queryKey: QueryKey,
    staleTimeMs: number,
): T | undefined {
    const state = queryClient.getQueryState<T>(queryKey);
    if (!state || state.isInvalidated || state.data === undefined) {
        return undefined;
    }
    if (Date.now() - state.dataUpdatedAt >= staleTimeMs) {
        return undefined;
    }
    return state.data;
}

function mergeTableSummaries(primary: TableSummary[], extra: TableSummary[]): TableSummary[] {
    if (extra.length === 0) return primary;
    const seen = new Set(primary.map((t) => t.name.trim().toLowerCase()));
    const merged = [...primary];
    for (const item of extra) {
        const key = item.name.trim().toLowerCase();
        if (!seen.has(key)) {
            seen.add(key);
            merged.push(item);
        }
    }
    return merged;
}

export function useSqlCompletion(deps: SqlCompletionDeps) {
    const queryClient = useQueryClient();
    const depsRef = useRef(deps);
    depsRef.current = deps;

    const resolvedDialect = resolveSqlAnalysisDialect(deps.dataSourceType);
    const dialectRef = useRef(resolvedDialect);
    const diagnosticsHandleRef = useRef<SqlDiagnosticsHandle | null>(null);
    const { tableHoverCardProps, attachEditor: attachTableHoverCard } = useSqlTableHoverCard();

    useEffect(() => {
        dialectRef.current = resolvedDialect;
        diagnosticsHandleRef.current?.revalidate();
    }, [resolvedDialect]);

    const registerCompletionProvider = useCallback((
        monaco: typeof Monaco,
        editor?: Monaco.editor.IStandaloneCodeEditor,
    ): Monaco.IDisposable => {
        const getSnapshot = (): SqlCompletionContextSnapshot => {
            const current = depsRef.current;
            const dsIdStr = current.activeDsId;
            const numericDsId = Number(dsIdStr);
            const hasValidDs = Boolean(dsIdStr) && Number.isFinite(numericDsId) && numericDsId > 0;
            const activeDb = current.activeDb;
            const groupId = current.groupId;

            const cachedActiveTables = hasValidDs && activeDb
                ? getFreshQueryData<PageResult<TableSummary>>(
                    queryClient,
                    completionTablesKey(groupId, numericDsId, activeDb),
                    TABLES_STALE_TIME_MS,
                )?.data
                : undefined;

            return {
                scopeKey: dsIdStr ? `query:${dsIdStr}` : '',
                activeDb,
                databases: current.databases,
                tables: cachedActiveTables ?? current.tables,
                dialectMetadata: current.dialectMetadata,
                dialect: dialectRef.current,
                getTargetModelUri: () => editor?.getModel?.()?.uri?.toString() ?? null,
                loadTablesForDatabase: async (databaseName, keyword) => {
                    if (!hasValidDs || !databaseName) {
                        return databaseName.toLowerCase() === activeDb.toLowerCase() ? current.tables : [];
                    }
                    try {
                        const basePage = await queryClient.fetchQuery({
                            queryKey: completionTablesKey(groupId, numericDsId, databaseName),
                            queryFn: () => getMetadataTables(
                                numericDsId,
                                databaseName,
                                undefined,
                                1,
                                COMPLETION_TABLE_FETCH_SIZE,
                            ),
                            staleTime: TABLES_STALE_TIME_MS,
                        });
                        const baseItems = basePage.data ?? [];
                        const total = basePage.total ?? baseItems.length;
                        const trimmedKeyword = keyword?.trim() ?? '';

                        if (!trimmedKeyword || total <= baseItems.length) {
                            return baseItems;
                        }

                        const matched = await queryClient.fetchQuery({
                            queryKey: completionTableSearchKey(groupId, numericDsId, databaseName, trimmedKeyword),
                            queryFn: () => getMetadataTables(
                                numericDsId,
                                databaseName,
                                trimmedKeyword,
                                1,
                                COMPLETION_TABLE_FETCH_SIZE,
                            ),
                            staleTime: TABLE_SEARCH_STALE_TIME_MS,
                        }).then((page) => page.data ?? []).catch(() => [] as TableSummary[]);

                        return mergeTableSummaries(baseItems, matched);
                    } catch {
                        return databaseName.toLowerCase() === activeDb.toLowerCase() ? current.tables : [];
                    }
                },
                loadColumnsForTable: async (databaseName, tableName) => {
                    if (!hasValidDs || !databaseName || !tableName) {
                        return null;
                    }
                    if (databaseName.toLowerCase() === activeDb.toLowerCase()) {
                        return current.loadColumns(numericDsId, databaseName, tableName);
                    }
                    try {
                        return await queryClient.fetchQuery({
                            queryKey: completionColumnsKey(groupId, numericDsId, databaseName, tableName),
                            queryFn: () => getMetadataColumns(numericDsId, databaseName, tableName),
                            staleTime: COLUMNS_STALE_TIME_MS,
                        });
                    } catch {
                        return null;
                    }
                },
                getCachedColumns: (databaseName, tableName) => {
                    if (databaseName.toLowerCase() === activeDb.toLowerCase()) {
                        const direct = current.columnCache.get(tableName);
                        if (direct) return direct;
                        const lowerTarget = tableName.toLowerCase();
                        for (const [key, cols] of current.columnCache.entries()) {
                            if (key.toLowerCase() === lowerTarget) {
                                return cols;
                            }
                        }
                    }
                    if (!hasValidDs || !databaseName || !tableName) {
                        return undefined;
                    }
                    return getFreshQueryData<ColumnMetadata[]>(
                        queryClient,
                        completionColumnsKey(groupId, numericDsId, databaseName, tableName),
                        COLUMNS_STALE_TIME_MS,
                    );
                },
                loadTableDdl: async (databaseName, tableName) => {
                    if (!hasValidDs || !databaseName || !tableName) {
                        return null;
                    }
                    try {
                        return await getMetadataTableDdl(numericDsId, databaseName, tableName);
                    } catch {
                        return null;
                    }
                },
            };
        };

        const completionDisposable = registerSqlCompletionProvider(monaco, getSnapshot);
        const hoverDisposable = registerSqlHoverProvider(monaco, getSnapshot, { skipTableAndCteHover: true });
        const tableHoverCardDisposable = editor ? attachTableHoverCard(editor, getSnapshot) : null;
        const diagnosticsHandle = editor
            ? attachSqlDiagnostics(monaco, editor, {
                getDialect: () => dialectRef.current,
            })
            : null;
        diagnosticsHandleRef.current = diagnosticsHandle;

        return {
            dispose: () => {
                completionDisposable.dispose();
                hoverDisposable.dispose();
                tableHoverCardDisposable?.dispose();
                diagnosticsHandle?.dispose();
                if (diagnosticsHandleRef.current === diagnosticsHandle) {
                    diagnosticsHandleRef.current = null;
                }
            },
        };
    }, [attachTableHoverCard, queryClient]);

    return { registerCompletionProvider, tableHoverCardProps };
}
