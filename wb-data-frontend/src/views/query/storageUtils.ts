/**
 * Query 页面 localStorage 相关工具
 */

export {
    DEFAULT_DATASOURCE_STORAGE_KEY,
    LAST_DATASOURCE_STORAGE_KEY,
    LAST_DATABASE_BY_DATASOURCE_STORAGE_KEY,
    getScopedStorageKey,
    getStoredDefaultDataSourceId,
    getStoredLastDataSourceId,
    getStoredLastDatabaseByDataSource,
} from '../../constants/queryStorage';

// ==================== Navigation Detection ====================

export function shouldPreferDefaultDataSourceOnMount(): boolean {
    if (typeof window === 'undefined' || typeof performance === 'undefined') {
        return false;
    }

    const navigationEntry = performance.getEntriesByType?.('navigation')[0] as PerformanceNavigationTiming | undefined;
    if (navigationEntry?.type) {
        return navigationEntry.type === 'reload';
    }

    // Fallback for older browsers.
    return typeof performance.navigation?.type === 'number'
        && performance.navigation.type === performance.navigation.TYPE_RELOAD;
}

// ==================== Database Utilities ====================

export function mergeDatabaseOptions(databases: string[], fallbackDatabase?: string): string[] {
    // Only keep names returned by the metadata API. Never inject an unknown
    // fallback (e.g. the previous datasource's database) into the options list.
    const merged: string[] = [];

    const pushUnique = (database?: string) => {
        const normalized = database?.trim();
        if (!normalized) return;
        if (merged.some(item => item.toLowerCase() === normalized.toLowerCase())) return;
        merged.push(normalized);
    };

    databases.forEach(pushUnique);
    void fallbackDatabase;

    return merged;
}

/** Pick a database that actually exists in the loaded list. */
export function pickSelectedDatabase(
    databases: string[],
    preferred?: string,
    connectionDefault?: string,
): string {
    const list = mergeDatabaseOptions(databases);
    const findInList = (name?: string) => {
        const normalized = name?.trim();
        if (!normalized) return '';
        return list.find(item => item.toLowerCase() === normalized.toLowerCase()) ?? '';
    };

    // Prefer the datasource-configured database, then per-datasource memory, then first.
    return findInList(connectionDefault) || findInList(preferred) || list[0] || '';
}

/**
 * Resolve which database to select after a metadata load.
 * On datasource switch, ignore per-DS memory entirely — shared engines can list the
 * previous schema, so a sticky remembered name must not beat the connection default.
 * Switch policy is strictly: connectionDefault || list[0] (never remembered).
 */
export function resolveDatabaseAfterLoad(
    databases: string[],
    options: {
        connectionDefault?: string;
        rememberedDatabase?: string;
        ignoreRemembered?: boolean;
        preferredDatabase?: string;
    },
): string {
    if (options.preferredDatabase?.trim()) {
        const list = mergeDatabaseOptions(databases);
        const normalized = options.preferredDatabase.trim().toLowerCase();
        const explicitMatch = list.find((item) => item.toLowerCase() === normalized);
        if (explicitMatch) {
            return explicitMatch;
        }
    }
    if (options.ignoreRemembered) {
        // Switch / ignore-remembered: never consult memory — only connection default or first.
        return pickSelectedDatabase(databases, undefined, options.connectionDefault);
    }
    return pickSelectedDatabase(databases, options.rememberedDatabase, options.connectionDefault);
}

// ==================== SQL Draft Persistence ====================

export const QUERY_DRAFT_SQL_MAX_CHARS = 200_000;

export function getQueryDraftSqlStorageKey(
    userId?: number | string | null,
    groupId?: number | string | null,
): string {
    const userSegment = userId !== undefined && userId !== null && String(userId).trim() !== ''
        ? String(userId)
        : 'anon';
    const groupSegment = groupId !== undefined && groupId !== null && String(groupId).trim() !== ''
        ? String(groupId)
        : 'default';
    return `wb-query-draft-sql:u${userSegment}:g${groupSegment}`;
}

export function getStoredQueryDraftSql(
    userId?: number | string | null,
    groupId?: number | string | null,
): string {
    try {
        return localStorage.getItem(getQueryDraftSqlStorageKey(userId, groupId)) ?? '';
    } catch {
        return '';
    }
}

export function saveStoredQueryDraftSql(
    sql: string,
    userId?: number | string | null,
    groupId?: number | string | null,
): void {
    try {
        const key = getQueryDraftSqlStorageKey(userId, groupId);
        if (!sql) {
            localStorage.removeItem(key);
            return;
        }
        if (sql.length > QUERY_DRAFT_SQL_MAX_CHARS) {
            return;
        }
        localStorage.setItem(key, sql);
    } catch {
        /* ignore */
    }
}
