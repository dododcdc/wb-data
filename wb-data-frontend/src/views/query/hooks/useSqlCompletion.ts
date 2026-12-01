/**
 * 自助查询 SQL 智能补全 / Hover / 实时诊断 hook
 * 基于共享 SQL 补全与 AST 分析内核，支持跨库补全、CTE/子查询作用域推导、JOIN ON 推荐、Hover 文档与语法检查。
 */

import { useCallback, useEffect, useRef } from 'react';
import type * as Monaco from 'monaco-editor';
import {
    getDialectMetadata,
    getMetadataColumns,
    getMetadataDatabases,
    getMetadataTableDdl,
    getMetadataTables,
    type ColumnMetadata,
    type DialectMetadata,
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
import {
    sharedSqlCompletionMetadataStore,
    type SqlCompletionMetadataClient,
} from '../../../components/sql-editor/completion/sqlCompletionMetadataStore';
import { useSqlTableHoverCard } from '../../../components/sql-editor/hover/useSqlTableHoverCard';

export interface SqlCompletionDeps {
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

function buildScopeKey(dsId: string): string {
    return dsId ? `query:${dsId}` : '';
}

function createQueryMetadataClient(dsId: number): SqlCompletionMetadataClient {
    return {
        getDatabases: () => getMetadataDatabases(dsId),
        getTables: (databaseName, keyword, size) => getMetadataTables(dsId, databaseName, keyword, 1, size),
        getColumns: (databaseName, tableName) => getMetadataColumns(dsId, databaseName, tableName),
        getDialect: () => getDialectMetadata(dsId),
    };
}

export function useSqlCompletion(deps: SqlCompletionDeps) {
    const tablesRef = useRef(deps.tables);
    const databasesRef = useRef(deps.databases);
    const columnCacheRef = useRef(deps.columnCache);
    const dialectMetadataRef = useRef(deps.dialectMetadata);
    const dialectRef = useRef(resolveSqlAnalysisDialect(deps.dataSourceType));
    const activeDsIdRef = useRef(deps.activeDsId);
    const activeDbRef = useRef(deps.activeDb);
    const loadColumnsRef = useRef(deps.loadColumns);
    const diagnosticsHandleRef = useRef<SqlDiagnosticsHandle | null>(null);
    const { tableHoverCardProps, attachEditor: attachTableHoverCard } = useSqlTableHoverCard();

    const resolvedDialect = resolveSqlAnalysisDialect(deps.dataSourceType);

    useEffect(() => { tablesRef.current = deps.tables; }, [deps.tables]);
    useEffect(() => { databasesRef.current = deps.databases; }, [deps.databases]);
    useEffect(() => { columnCacheRef.current = deps.columnCache; }, [deps.columnCache]);
    useEffect(() => { dialectMetadataRef.current = deps.dialectMetadata; }, [deps.dialectMetadata]);
    useEffect(() => {
        dialectRef.current = resolvedDialect;
        diagnosticsHandleRef.current?.revalidate();
    }, [resolvedDialect]);
    useEffect(() => { activeDsIdRef.current = deps.activeDsId; }, [deps.activeDsId]);
    useEffect(() => { activeDbRef.current = deps.activeDb; }, [deps.activeDb]);
    useEffect(() => { loadColumnsRef.current = deps.loadColumns; }, [deps.loadColumns]);

    // 将页面已获取的元数据同步注入共享缓存，避免重复请求
    useEffect(() => {
        const scopeKey = buildScopeKey(deps.activeDsId);
        if (!scopeKey) return;
        if (deps.databases.length > 0) {
            sharedSqlCompletionMetadataStore.seedDatabases(scopeKey, deps.databases);
        }
        if (deps.dialectMetadata) {
            sharedSqlCompletionMetadataStore.seedDialect(scopeKey, deps.dialectMetadata);
        }
        if (deps.activeDb) {
            deps.columnCache.forEach((cols, tableName) => {
                sharedSqlCompletionMetadataStore.seedColumns(scopeKey, deps.activeDb, tableName, cols);
            });
        }
    }, [deps.activeDb, deps.activeDsId, deps.columnCache, deps.databases, deps.dialectMetadata]);

    const registerCompletionProvider = useCallback((
        monaco: typeof Monaco,
        editor?: Monaco.editor.IStandaloneCodeEditor,
    ): Monaco.IDisposable => {
        const getSnapshot = (): SqlCompletionContextSnapshot => {
            const dsIdStr = activeDsIdRef.current;
            const numericDsId = Number(dsIdStr);
            const hasValidDs = Boolean(dsIdStr) && Number.isFinite(numericDsId) && numericDsId > 0;
            const scopeKey = buildScopeKey(dsIdStr);
            const activeDb = activeDbRef.current;
            const client = hasValidDs ? createQueryMetadataClient(numericDsId) : null;

            const cachedActiveTables = scopeKey && activeDb
                ? sharedSqlCompletionMetadataStore.getCachedTables(scopeKey, activeDb)
                : undefined;

            return {
                scopeKey,
                activeDb,
                databases: databasesRef.current,
                tables: cachedActiveTables ?? tablesRef.current,
                dialectMetadata: dialectMetadataRef.current,
                dialect: dialectRef.current,
                getTargetModelUri: () => editor?.getModel?.()?.uri?.toString() ?? null,
                loadTablesForDatabase: async (databaseName, keyword) => {
                    if (!client || !scopeKey || !databaseName) {
                        return databaseName.toLowerCase() === activeDb.toLowerCase() ? tablesRef.current : [];
                    }
                    try {
                        return await sharedSqlCompletionMetadataStore.getTablesForDatabase(
                            scopeKey,
                            databaseName,
                            client,
                            keyword,
                        );
                    } catch {
                        return databaseName.toLowerCase() === activeDb.toLowerCase() ? tablesRef.current : [];
                    }
                },
                loadColumnsForTable: async (databaseName, tableName) => {
                    if (!client || !scopeKey || !databaseName || !tableName) {
                        return null;
                    }
                    if (databaseName.toLowerCase() === activeDb.toLowerCase()) {
                        const cols = await loadColumnsRef.current(numericDsId, databaseName, tableName);
                        if (cols) {
                            sharedSqlCompletionMetadataStore.seedColumns(scopeKey, databaseName, tableName, cols);
                        }
                        return cols;
                    }
                    return sharedSqlCompletionMetadataStore.getColumnsForTable(scopeKey, databaseName, tableName, client);
                },
                getCachedColumns: (databaseName, tableName) => {
                    if (databaseName.toLowerCase() === activeDb.toLowerCase()) {
                        const direct = columnCacheRef.current.get(tableName);
                        if (direct) return direct;
                        const lowerTarget = tableName.toLowerCase();
                        for (const [key, cols] of columnCacheRef.current.entries()) {
                            if (key.toLowerCase() === lowerTarget) {
                                return cols;
                            }
                        }
                    }
                    return scopeKey
                        ? sharedSqlCompletionMetadataStore.getCachedColumns(scopeKey, databaseName, tableName)
                        : undefined;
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
    }, [attachTableHoverCard]);

    return { registerCompletionProvider, tableHoverCardProps };
}
