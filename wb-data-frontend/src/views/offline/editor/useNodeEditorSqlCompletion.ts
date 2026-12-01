/**
 * 离线 SQL 节点智能补全 / Hover / 实时诊断 hook
 * 为 MYSQL / POSTGRESQL / CLICKHOUSE / HIVE_SQL / SQL 节点提供：
 * 1. 数据源库/表/字段补全（含跨库、CTE、子查询、JOIN ON 推荐）
 * 2. 方言关键字、函数（snippet）、数据类型补全（未选数据源时按节点类型兜底）
 * 3. 离线任务参数 `^[param]` 补全与 Hover 文档
 * 4. 基于 Web Worker AST 解析的实时语法诊断（^[param] 等长脱敏）
 */

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type * as Monaco from 'monaco-editor';
import type { FlowParameterDefinitionSnapshot, OfflineFlowNodeKind } from '../../../api/offline';
import {
    getOfflineSqlColumns,
    getOfflineSqlDatabases,
    getOfflineSqlDialect,
    getOfflineSqlDialectByType,
    getOfflineSqlTableDdl,
    getOfflineSqlTables,
} from '../../../api/offline';
import type { DialectMetadata, TableSummary } from '../../../api/query';
import {
    attachSqlDiagnostics,
    type SqlDiagnosticsHandle,
} from '../../../components/sql-editor/analysis/sqlDiagnosticsController';
import { resolveSqlAnalysisDialect } from '../../../components/sql-editor/analysis/sqlDialect';
import {
    registerSqlCompletionProvider,
    type SqlCompletionContextSnapshot,
    type SqlCompletionParameter,
} from '../../../components/sql-editor/completion/createSqlCompletionProvider';
import { registerSqlHoverProvider } from '../../../components/sql-editor/completion/createSqlHoverProvider';
import {
    sharedSqlCompletionMetadataStore,
    type SqlCompletionMetadataClient,
} from '../../../components/sql-editor/completion/sqlCompletionMetadataStore';
import { useSqlTableHoverCard } from '../../../components/sql-editor/hover/useSqlTableHoverCard';
import { isSqlEditorNodeKind } from '../canvas/offlineNodeKinds';

export interface UseNodeEditorSqlCompletionParams {
    open: boolean;
    readOnly: boolean;
    groupId: number | null;
    nodeKind?: OfflineFlowNodeKind;
    dataSourceId?: number;
    dataSourceType?: string;
    defaultDatabase?: string;
    parameterDefinitions?: FlowParameterDefinitionSnapshot[];
}

function resolveFallbackPluginType(nodeKind?: OfflineFlowNodeKind, dataSourceType?: string): string | null {
    const normalizedDsType = dataSourceType?.trim().toUpperCase();
    if (normalizedDsType) {
        return normalizedDsType === 'HIVE_SQL' ? 'HIVE' : normalizedDsType;
    }
    switch (nodeKind) {
        case 'MYSQL':
            return 'MYSQL';
        case 'POSTGRESQL':
            return 'POSTGRESQL';
        case 'CLICKHOUSE':
            return 'CLICKHOUSE';
        case 'HIVE_SQL':
            return 'HIVE';
        default:
            return null;
    }
}

function formatParameterDetail(param: FlowParameterDefinitionSnapshot): string {
    if (param.valueSource === 'SYSTEM_TIME') {
        return param.format ? `系统时间 (${param.format})` : '系统时间';
    }
    return param.constantValue ? `固定值 (${param.constantValue})` : '任务参数';
}

function createOfflineMetadataClient(groupId: number, dataSourceId: number): SqlCompletionMetadataClient {
    return {
        getDatabases: () => getOfflineSqlDatabases(groupId, dataSourceId),
        getTables: (databaseName, keyword, size) =>
            getOfflineSqlTables(groupId, dataSourceId, {
                databaseName,
                keyword,
                page: 1,
                size,
            }),
        getColumns: (databaseName, tableName) =>
            getOfflineSqlColumns(groupId, dataSourceId, databaseName, tableName),
        getDialect: () => getOfflineSqlDialect(groupId, dataSourceId),
    };
}

export function useNodeEditorSqlCompletion({
    open,
    readOnly,
    groupId,
    nodeKind,
    dataSourceId,
    dataSourceType,
    defaultDatabase,
    parameterDefinitions = [],
}: UseNodeEditorSqlCompletionParams) {
    const isSqlNode = nodeKind ? isSqlEditorNodeKind(nodeKind) : false;
    const enabled = open && !readOnly && isSqlNode && Boolean(groupId);
    const fallbackType = resolveFallbackPluginType(nodeKind, dataSourceType);
    const analysisDialect = resolveSqlAnalysisDialect(dataSourceType, nodeKind);

    const hasDataSource = Boolean(groupId && dataSourceId && dataSourceId > 0);
    const scopeKey = useMemo(() => {
        if (!enabled || !groupId) return '';
        if (hasDataSource && dataSourceId) {
            return `offline:${groupId}:ds:${dataSourceId}`;
        }
        return fallbackType ? `offline:${groupId}:type:${fallbackType}` : '';
    }, [dataSourceId, enabled, fallbackType, groupId, hasDataSource]);

    const [databases, setDatabases] = useState<string[]>([]);
    const [activeDb, setActiveDb] = useState('');
    const [tables, setTables] = useState<TableSummary[]>([]);
    const [dialectMetadata, setDialectMetadata] = useState<DialectMetadata | null>(null);

    const parameters = useMemo<SqlCompletionParameter[]>(
        () => parameterDefinitions.map((param) => ({
            key: param.key,
            detail: formatParameterDetail(param),
            documentation: param.description ?? undefined,
        })),
        [parameterDefinitions],
    );

    const scopeKeyRef = useRef(scopeKey);
    const groupIdRef = useRef(groupId);
    const dataSourceIdRef = useRef(dataSourceId);
    const activeDbRef = useRef(activeDb);
    const databasesRef = useRef(databases);
    const tablesRef = useRef(tables);
    const dialectMetadataRef = useRef(dialectMetadata);
    const dialectRef = useRef(analysisDialect);
    const parametersRef = useRef(parameters);
    const clientRef = useRef<SqlCompletionMetadataClient | null>(null);
    const diagnosticsHandleRef = useRef<SqlDiagnosticsHandle | null>(null);
    const { tableHoverCardProps, attachEditor: attachTableHoverCard } = useSqlTableHoverCard();

    scopeKeyRef.current = scopeKey;
    groupIdRef.current = groupId;
    dataSourceIdRef.current = dataSourceId;
    activeDbRef.current = activeDb;
    databasesRef.current = databases;
    tablesRef.current = tables;
    dialectMetadataRef.current = dialectMetadata;
    parametersRef.current = parameters;
    clientRef.current = hasDataSource && groupId && dataSourceId
        ? createOfflineMetadataClient(groupId, dataSourceId)
        : null;

    useEffect(() => {
        dialectRef.current = analysisDialect;
        diagnosticsHandleRef.current?.revalidate();
    }, [analysisDialect]);

    useEffect(() => {
        if (!enabled || !groupId || !scopeKey) {
            setDatabases([]);
            setActiveDb('');
            setTables([]);
            setDialectMetadata(null);
            return;
        }

        let cancelled = false;

        if (!hasDataSource || !dataSourceId) {
            setDatabases([]);
            setActiveDb('');
            setTables([]);

            if (!fallbackType) {
                setDialectMetadata(null);
                return;
            }

            const cachedDialect = sharedSqlCompletionMetadataStore.getCachedDialect(scopeKey);
            if (cachedDialect !== undefined) {
                setDialectMetadata(cachedDialect);
            } else {
                const typeClient: SqlCompletionMetadataClient = {
                    getDatabases: async () => [],
                    getTables: async () => ({ data: [], total: 0, page: 1, size: 0 }),
                    getColumns: async () => [],
                    getDialect: () => getOfflineSqlDialectByType(groupId, fallbackType),
                };
                void sharedSqlCompletionMetadataStore
                    .getDialect(scopeKey, typeClient)
                    .then((dialect) => {
                        if (!cancelled) {
                            setDialectMetadata(dialect);
                        }
                    })
                    .catch(() => undefined);
            }

            return () => {
                cancelled = true;
            };
        }

        const client = createOfflineMetadataClient(groupId, dataSourceId);
        const preferredDb = defaultDatabase?.trim() || '';

        const cachedDialect = sharedSqlCompletionMetadataStore.getCachedDialect(scopeKey);
        if (cachedDialect !== undefined) {
            setDialectMetadata(cachedDialect);
        } else {
            void sharedSqlCompletionMetadataStore
                .getDialect(scopeKey, client)
                .then((dialect) => {
                    if (!cancelled) {
                        setDialectMetadata(dialect);
                    }
                })
                .catch(() => undefined);
        }

        const applyDatabases = (loadedDbs: string[]) => {
            if (cancelled) return;
            setDatabases(loadedDbs);
            const matchedDefault = preferredDb
                ? loadedDbs.find((db) => db.toLowerCase() === preferredDb.toLowerCase())
                : undefined;
            const resolvedDb = matchedDefault || preferredDb || loadedDbs[0] || '';
            setActiveDb(resolvedDb);

            if (!resolvedDb) {
                setTables([]);
                return;
            }

            const cachedTables = sharedSqlCompletionMetadataStore.getCachedTables(scopeKey, resolvedDb);
            if (cachedTables) {
                setTables(cachedTables);
            } else {
                void sharedSqlCompletionMetadataStore
                    .getTablesForDatabase(scopeKey, resolvedDb, client)
                    .then((loadedTables) => {
                        if (!cancelled) {
                            setTables(loadedTables);
                        }
                    })
                    .catch(() => undefined);
            }
        };

        const cachedDbs = sharedSqlCompletionMetadataStore.getCachedDatabases(scopeKey);
        if (cachedDbs) {
            applyDatabases(cachedDbs);
        } else {
            if (preferredDb) {
                setActiveDb(preferredDb);
            }
            void sharedSqlCompletionMetadataStore
                .getDatabases(scopeKey, client)
                .then((loadedDbs) => {
                    applyDatabases(loadedDbs);
                })
                .catch(() => {
                    if (!cancelled && preferredDb) {
                        setActiveDb(preferredDb);
                    }
                });
        }

        return () => {
            cancelled = true;
        };
    }, [dataSourceId, defaultDatabase, enabled, fallbackType, groupId, hasDataSource, scopeKey]);

    const registerCompletionProvider = useCallback((
        monaco: typeof Monaco,
        editor?: Monaco.editor.IStandaloneCodeEditor,
    ): Monaco.IDisposable => {
        const getSnapshot = (): SqlCompletionContextSnapshot => {
            const currentScope = scopeKeyRef.current;
            const currentClient = clientRef.current;
            const currentDb = activeDbRef.current;
            const cachedActiveTables = currentScope && currentDb
                ? sharedSqlCompletionMetadataStore.getCachedTables(currentScope, currentDb)
                : undefined;

            return {
                scopeKey: currentScope,
                activeDb: currentDb,
                databases: databasesRef.current,
                tables: cachedActiveTables ?? tablesRef.current,
                dialectMetadata: dialectMetadataRef.current,
                dialect: dialectRef.current,
                parameters: parametersRef.current,
                getTargetModelUri: () => editor?.getModel?.()?.uri?.toString() ?? null,
                loadTablesForDatabase: async (databaseName, keyword) => {
                    if (!currentClient || !currentScope || !databaseName) {
                        return [];
                    }
                    try {
                        return await sharedSqlCompletionMetadataStore.getTablesForDatabase(
                            currentScope,
                            databaseName,
                            currentClient,
                            keyword,
                        );
                    } catch {
                        return [];
                    }
                },
                loadColumnsForTable: async (databaseName, tableName) => {
                    if (!currentClient || !currentScope || !databaseName || !tableName) {
                        return null;
                    }
                    return sharedSqlCompletionMetadataStore.getColumnsForTable(
                        currentScope,
                        databaseName,
                        tableName,
                        currentClient,
                    );
                },
                getCachedColumns: (databaseName, tableName) => {
                    return currentScope
                        ? sharedSqlCompletionMetadataStore.getCachedColumns(currentScope, databaseName, tableName)
                        : undefined;
                },
                loadTableDdl: async (databaseName, tableName) => {
                    const currentGroupId = groupIdRef.current;
                    const currentDataSourceId = dataSourceIdRef.current;
                    if (!currentGroupId || !currentDataSourceId || !databaseName || !tableName) {
                        return null;
                    }
                    try {
                        return await getOfflineSqlTableDdl(currentGroupId, currentDataSourceId, databaseName, tableName);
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
