import type { WorkspaceDataSourceBrief, WorkspaceDataSourceTypeCount } from '../../api/workspace';
import {
    getStoredLastDatabaseByDataSource,
    getStoredLastDataSourceId,
    LAST_DATASOURCE_STORAGE_KEY,
} from '../../constants/queryStorage';

export type PillTone = 'success' | 'teal' | 'warning' | 'danger' | 'info' | 'neutral';

const DATA_SOURCE_LABELS: Record<string, string> = {
    MYSQL: 'MySQL',
    HIVE: 'Hive',
    POSTGRESQL: 'PostgreSQL',
    CLICKHOUSE: 'ClickHouse',
    ORACLE: 'Oracle',
    SQLSERVER: 'SQL Server',
};

const DATA_SOURCE_BADGE_CLASS: Record<string, string> = {
    MYSQL: 'mysql',
    HIVE: 'hive',
    POSTGRESQL: 'postgresql',
    CLICKHOUSE: 'clickhouse',
    ORACLE: 'oracle',
    SQLSERVER: 'sqlserver',
};

export function formatExecutionDuration(durationMs: number | null | undefined) {
    if (durationMs == null) return '—';
    const seconds = Math.max(0, Math.round(durationMs / 1000));
    if (seconds < 60) return `${seconds}s`;
    const minutes = Math.floor(seconds / 60);
    const rest = seconds % 60;
    return `${minutes}m ${rest}s`;
}

export function formatCount(value: number | null | undefined) {
    return (value ?? 0).toLocaleString('en-US');
}

export function resolveRoleLabel(role: string | null | undefined) {
    if (role === 'SYSTEM_ADMIN') return '系统管理员';
    if (role === 'GROUP_ADMIN') return '组管理员';
    if (role === 'ANALYST') return '分析师';
    return '开发者';
}

export function dataSourceTypeLabel(type: string | null | undefined) {
    const normalized = (type ?? '').trim().toUpperCase();
    return DATA_SOURCE_LABELS[normalized] ?? (normalized || '未知');
}

export function dataSourceTypeBadgeClass(type: string | null | undefined) {
    const normalized = (type ?? '').trim().toUpperCase();
    const variant = DATA_SOURCE_BADGE_CLASS[normalized];
    return variant ? `type-badge ${variant}` : 'type-badge';
}

export function formatDataSourceBreakdown(byType: WorkspaceDataSourceTypeCount[] | undefined) {
    if (!byType || byType.length === 0) return '暂无数据源';
    return byType.slice(0, 4).map((item) => `${dataSourceTypeLabel(item.type)} ${item.count}`).join(' · ');
}

export function gitSyncStatusInfo(status: string | null | undefined): { tone: PillTone; label: string } {
    const normalized = (status ?? '').trim().toUpperCase();
    if (normalized === 'SUCCESS') return { tone: 'success', label: '正常' };
    if (normalized === 'RUNNING' || normalized === 'CREATED' || normalized === 'QUEUED') {
        return { tone: 'info', label: '同步中' };
    }
    if (normalized === 'FAILED' || normalized === 'ERROR') return { tone: 'danger', label: '异常' };
    return { tone: 'neutral', label: '待同步' };
}

export interface LastQueryContext {
    dataSource: WorkspaceDataSourceBrief;
    databaseName: string | null;
    fromHistory: boolean;
}

export function resolveLastQueryContext(items: WorkspaceDataSourceBrief[] | undefined): LastQueryContext | null {
    if (!items || items.length === 0) return null;
    const storedId = getStoredLastDataSourceId();
    const storedDbMap = getStoredLastDatabaseByDataSource();
    const matched = storedId ? items.find((item) => String(item.id) === storedId) : undefined;
    if (matched) {
        return {
            dataSource: matched,
            databaseName: storedDbMap[String(matched.id)] ?? matched.databaseName ?? null,
            fromHistory: true,
        };
    }
    const fallback = items.find((item) => item.status?.toUpperCase() === 'ENABLED') ?? items[0];
    if (!fallback) return null;
    return {
        dataSource: fallback,
        databaseName: storedDbMap[String(fallback.id)] ?? fallback.databaseName ?? null,
        fromHistory: false,
    };
}

export function rememberSelectedQueryDataSource(dataSourceId: number) {
    try {
        localStorage.setItem(LAST_DATASOURCE_STORAGE_KEY, String(dataSourceId));
    } catch {
        // Ignore storage errors (e.g. private browsing).
    }
}

export function formatSignedDurationDelta(deltaMs: number | null | undefined) {
    if (deltaMs == null) return null;
    if (deltaMs === 0) return '0s';
    const sign = deltaMs > 0 ? '+' : '-';
    return `${sign}${formatExecutionDuration(Math.abs(deltaMs))}`;
}

export function formatSignedPercentDelta(delta: number | null | undefined) {
    if (delta == null) return null;
    const sign = delta > 0 ? '+' : '';
    return `${sign}${delta.toFixed(1)}%`;
}
