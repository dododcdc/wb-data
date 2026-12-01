/**
 * SQL 方言解析与诊断能力判定
 */

export type SqlAnalysisDialect = 'mysql' | 'postgresql' | 'hive' | 'clickhouse' | 'generic';

export function resolveSqlAnalysisDialect(dataSourceType?: string, nodeKind?: string): SqlAnalysisDialect {
    const candidates = [dataSourceType, nodeKind];
    for (const raw of candidates) {
        if (!raw) continue;
        const normalized = raw.trim().toUpperCase();
        if (!normalized) continue;
        if (normalized === 'MYSQL') return 'mysql';
        if (normalized === 'POSTGRESQL' || normalized === 'PG') return 'postgresql';
        if (normalized === 'HIVE' || normalized === 'HIVE_SQL') return 'hive';
        if (normalized === 'CLICKHOUSE') return 'clickhouse';
    }
    return 'generic';
}

export function supportsStrictSyntaxDiagnostics(dialect: SqlAnalysisDialect): boolean {
    return dialect === 'mysql' || dialect === 'postgresql' || dialect === 'hive';
}
