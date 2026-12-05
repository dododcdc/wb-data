/**
 * SQL 补全元数据独立缓存与按需检索 Store（与左侧边栏分页解耦）
 */

import type { ColumnMetadata, DialectMetadata, PageResult, TableSummary } from '../../../api/query';

export const COMPLETION_TABLE_FETCH_SIZE = 500;

const DATABASES_TTL_MS = 2 * 60_000;
const TABLES_TTL_MS = 2 * 60_000;
const TABLE_KEYWORD_TTL_MS = 60_000;
const COLUMNS_TTL_MS = 5 * 60_000;
const DIALECT_TTL_MS = 5 * 60_000;

export interface SqlCompletionMetadataClient {
    getDatabases: () => Promise<string[]>;
    getTables: (databaseName: string, keyword?: string, size?: number) => Promise<PageResult<TableSummary>>;
    getColumns: (databaseName: string, tableName: string) => Promise<ColumnMetadata[]>;
    getDialect: () => Promise<DialectMetadata | null>;
}

interface CacheEntry<T> {
    data: T;
    expiresAt: number;
}

interface TableCacheEntry {
    items: TableSummary[];
    total: number;
    expiresAt: number;
}

function normalizeKey(value: string): string {
    return value.trim().toLowerCase();
}

function mergeTableSummaries(primary: TableSummary[], extra: TableSummary[]): TableSummary[] {
    if (extra.length === 0) return primary;
    const seen = new Set(primary.map((t) => normalizeKey(t.name)));
    const merged = [...primary];
    for (const item of extra) {
        const key = normalizeKey(item.name);
        if (!seen.has(key)) {
            seen.add(key);
            merged.push(item);
        }
    }
    return merged;
}

export interface SqlCompletionMetadataStore {
    getDatabases: (scopeKey: string, client: SqlCompletionMetadataClient) => Promise<string[]>;
    getTablesForDatabase: (
        scopeKey: string,
        databaseName: string,
        client: SqlCompletionMetadataClient,
        keyword?: string,
    ) => Promise<TableSummary[]>;
    getColumnsForTable: (
        scopeKey: string,
        databaseName: string,
        tableName: string,
        client: SqlCompletionMetadataClient,
    ) => Promise<ColumnMetadata[] | null>;
    getDialect: (scopeKey: string, client: SqlCompletionMetadataClient) => Promise<DialectMetadata | null>;
    getCachedDatabases: (scopeKey: string) => string[] | undefined;
    getCachedTables: (scopeKey: string, databaseName: string) => TableSummary[] | undefined;
    getCachedColumns: (scopeKey: string, databaseName: string, tableName: string) => ColumnMetadata[] | undefined;
    getCachedDialect: (scopeKey: string) => DialectMetadata | null | undefined;
    seedDatabases: (scopeKey: string, databases: string[]) => void;
    seedColumns: (scopeKey: string, databaseName: string, tableName: string, columns: ColumnMetadata[]) => void;
    seedDialect: (scopeKey: string, dialect: DialectMetadata) => void;
    invalidateScope: (scopeKey: string) => void;
    clear: () => void;
}

export function createSqlCompletionMetadataStore(): SqlCompletionMetadataStore {
    const databasesCache = new Map<string, CacheEntry<string[]>>();
    const tablesCache = new Map<string, TableCacheEntry>();
    const tableSearchCache = new Map<string, CacheEntry<TableSummary[]>>();
    const columnsCache = new Map<string, CacheEntry<ColumnMetadata[]>>();
    const dialectCache = new Map<string, CacheEntry<DialectMetadata | null>>();

    const inflightDatabases = new Map<string, Promise<string[]>>();
    const inflightTables = new Map<string, Promise<TableCacheEntry>>();
    const inflightTableSearch = new Map<string, Promise<TableSummary[]>>();
    const inflightColumns = new Map<string, Promise<ColumnMetadata[] | null>>();
    const inflightDialect = new Map<string, Promise<DialectMetadata | null>>();

    let globalGeneration = 0;
    const scopeGenerations = new Map<string, number>();

    const getGeneration = (scopeKey: string) => `${globalGeneration}:${scopeGenerations.get(scopeKey) ?? 0}`;

    const isFresh = (expiresAt: number) => Date.now() < expiresAt;

    const dbKey = (scopeKey: string, databaseName: string) => `${scopeKey}::${normalizeKey(databaseName)}`;
    const colKey = (scopeKey: string, databaseName: string, tableName: string) =>
        `${scopeKey}::${normalizeKey(databaseName)}::${normalizeKey(tableName)}`;

    const getCachedDatabases = (scopeKey: string) => {
        const entry = databasesCache.get(scopeKey);
        return entry && isFresh(entry.expiresAt) ? entry.data : undefined;
    };

    const getCachedTables = (scopeKey: string, databaseName: string) => {
        if (!databaseName) return undefined;
        const entry = tablesCache.get(dbKey(scopeKey, databaseName));
        return entry && isFresh(entry.expiresAt) ? entry.items : undefined;
    };

    const getCachedColumns = (scopeKey: string, databaseName: string, tableName: string) => {
        if (!databaseName || !tableName) return undefined;
        const entry = columnsCache.get(colKey(scopeKey, databaseName, tableName));
        return entry && isFresh(entry.expiresAt) ? entry.data : undefined;
    };

    const getCachedDialect = (scopeKey: string) => {
        const entry = dialectCache.get(scopeKey);
        return entry && isFresh(entry.expiresAt) ? entry.data : undefined;
    };

    const seedDatabases = (scopeKey: string, databases: string[]) => {
        if (!scopeKey || databases.length === 0) return;
        databasesCache.set(scopeKey, {
            data: databases,
            expiresAt: Date.now() + DATABASES_TTL_MS,
        });
    };

    const seedColumns = (scopeKey: string, databaseName: string, tableName: string, columns: ColumnMetadata[]) => {
        if (!scopeKey || !databaseName || !tableName) return;
        columnsCache.set(colKey(scopeKey, databaseName, tableName), {
            data: columns,
            expiresAt: Date.now() + COLUMNS_TTL_MS,
        });
    };

    const seedDialect = (scopeKey: string, dialect: DialectMetadata) => {
        if (!scopeKey) return;
        dialectCache.set(scopeKey, {
            data: dialect,
            expiresAt: Date.now() + DIALECT_TTL_MS,
        });
    };

    const getDatabases = async (scopeKey: string, client: SqlCompletionMetadataClient): Promise<string[]> => {
        if (!scopeKey) return [];
        const cached = getCachedDatabases(scopeKey);
        if (cached) return cached;

        const inflight = inflightDatabases.get(scopeKey);
        if (inflight) return inflight;

        const generation = getGeneration(scopeKey);
        const promise = client
            .getDatabases()
            .then((dbs) => {
                if (getGeneration(scopeKey) === generation) {
                    databasesCache.set(scopeKey, {
                        data: dbs,
                        expiresAt: Date.now() + DATABASES_TTL_MS,
                    });
                }
                return dbs;
            })
            .finally(() => {
                if (inflightDatabases.get(scopeKey) === promise) {
                    inflightDatabases.delete(scopeKey);
                }
            });

        inflightDatabases.set(scopeKey, promise);
        return promise;
    };

    const loadBaseTables = async (
        scopeKey: string,
        databaseName: string,
        client: SqlCompletionMetadataClient,
    ): Promise<TableCacheEntry> => {
        const key = dbKey(scopeKey, databaseName);
        const existing = tablesCache.get(key);
        if (existing && isFresh(existing.expiresAt)) {
            return existing;
        }

        const inflight = inflightTables.get(key);
        if (inflight) return inflight;

        const generation = getGeneration(scopeKey);
        const promise = client
            .getTables(databaseName, undefined, COMPLETION_TABLE_FETCH_SIZE)
            .then((page) => {
                const entry: TableCacheEntry = {
                    items: page.data ?? [],
                    total: page.total ?? (page.data?.length ?? 0),
                    expiresAt: Date.now() + TABLES_TTL_MS,
                };
                if (getGeneration(scopeKey) === generation) {
                    tablesCache.set(key, entry);
                }
                return entry;
            })
            .finally(() => {
                if (inflightTables.get(key) === promise) {
                    inflightTables.delete(key);
                }
            });

        inflightTables.set(key, promise);
        return promise;
    };

    const getTablesForDatabase = async (
        scopeKey: string,
        databaseName: string,
        client: SqlCompletionMetadataClient,
        keyword?: string,
    ): Promise<TableSummary[]> => {
        if (!scopeKey || !databaseName) return [];
        const base = await loadBaseTables(scopeKey, databaseName, client);
        const trimmedKeyword = keyword?.trim() ?? '';

        if (!trimmedKeyword || base.total <= base.items.length) {
            return base.items;
        }

        const searchKey = `${dbKey(scopeKey, databaseName)}::kw=${normalizeKey(trimmedKeyword)}`;
        const cachedSearch = tableSearchCache.get(searchKey);
        if (cachedSearch && isFresh(cachedSearch.expiresAt)) {
            return mergeTableSummaries(base.items, cachedSearch.data);
        }

        let searchPromise = inflightTableSearch.get(searchKey);
        if (!searchPromise) {
            const generation = getGeneration(scopeKey);
            const createdPromise = client
                .getTables(databaseName, trimmedKeyword, COMPLETION_TABLE_FETCH_SIZE)
                .then((page) => {
                    const matched = page.data ?? [];
                    if (getGeneration(scopeKey) === generation) {
                        tableSearchCache.set(searchKey, {
                            data: matched,
                            expiresAt: Date.now() + TABLE_KEYWORD_TTL_MS,
                        });
                    }
                    return matched;
                })
                .catch(() => [])
                .finally(() => {
                    if (inflightTableSearch.get(searchKey) === createdPromise) {
                        inflightTableSearch.delete(searchKey);
                    }
                });
            searchPromise = createdPromise;
            inflightTableSearch.set(searchKey, searchPromise);
        }

        const matched = await searchPromise;
        return mergeTableSummaries(base.items, matched);
    };

    const getColumnsForTable = async (
        scopeKey: string,
        databaseName: string,
        tableName: string,
        client: SqlCompletionMetadataClient,
    ): Promise<ColumnMetadata[] | null> => {
        if (!scopeKey || !databaseName || !tableName) return null;
        const cached = getCachedColumns(scopeKey, databaseName, tableName);
        if (cached) return cached;

        const key = colKey(scopeKey, databaseName, tableName);
        const inflight = inflightColumns.get(key);
        if (inflight) return inflight;

        const generation = getGeneration(scopeKey);
        const promise = client
            .getColumns(databaseName, tableName)
            .then((cols) => {
                if (getGeneration(scopeKey) === generation) {
                    columnsCache.set(key, {
                        data: cols,
                        expiresAt: Date.now() + COLUMNS_TTL_MS,
                    });
                }
                return cols;
            })
            .catch(() => null)
            .finally(() => {
                if (inflightColumns.get(key) === promise) {
                    inflightColumns.delete(key);
                }
            });

        inflightColumns.set(key, promise);
        return promise;
    };

    const getDialect = async (
        scopeKey: string,
        client: SqlCompletionMetadataClient,
    ): Promise<DialectMetadata | null> => {
        if (!scopeKey) return null;
        const cached = getCachedDialect(scopeKey);
        if (cached !== undefined) return cached;

        const inflight = inflightDialect.get(scopeKey);
        if (inflight) return inflight;

        const promise = client
            .getDialect()
            .then((dialect) => {
                dialectCache.set(scopeKey, {
                    data: dialect,
                    expiresAt: Date.now() + DIALECT_TTL_MS,
                });
                return dialect;
            })
            .catch(() => null)
            .finally(() => {
                inflightDialect.delete(scopeKey);
            });

        inflightDialect.set(scopeKey, promise);
        return promise;
    };

    const deleteByPrefix = <V>(map: Map<string, V>, prefix: string) => {
        for (const key of Array.from(map.keys())) {
            if (key.startsWith(prefix)) {
                map.delete(key);
            }
        }
    };

    const invalidateScope = (scopeKey: string) => {
        if (!scopeKey) return;
        scopeGenerations.set(scopeKey, (scopeGenerations.get(scopeKey) ?? 0) + 1);
        databasesCache.delete(scopeKey);
        inflightDatabases.delete(scopeKey);
        const prefix = `${scopeKey}::`;
        deleteByPrefix(tablesCache, prefix);
        deleteByPrefix(tableSearchCache, prefix);
        deleteByPrefix(columnsCache, prefix);
        deleteByPrefix(inflightTables, prefix);
        deleteByPrefix(inflightTableSearch, prefix);
        deleteByPrefix(inflightColumns, prefix);
    };

    const clear = () => {
        globalGeneration += 1;
        scopeGenerations.clear();
        databasesCache.clear();
        tablesCache.clear();
        tableSearchCache.clear();
        columnsCache.clear();
        dialectCache.clear();
        inflightDatabases.clear();
        inflightTables.clear();
        inflightTableSearch.clear();
        inflightColumns.clear();
        inflightDialect.clear();
    };

    return {
        getDatabases,
        getTablesForDatabase,
        getColumnsForTable,
        getDialect,
        getCachedDatabases,
        getCachedTables,
        getCachedColumns,
        getCachedDialect,
        seedDatabases,
        seedColumns,
        seedDialect,
        invalidateScope,
        clear,
    };
}

export const sharedSqlCompletionMetadataStore = createSqlCompletionMetadataStore();
