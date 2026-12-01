/**
 * 作用域表/CTE/子查询字段解析器与智能 JOIN ON 条件推荐
 */

import type { ColumnMetadata, TableSummary } from '../../../api/query';
import type { ScopedTableRef } from '../analysis/sqlScopeAnalyzer';

export interface ResolvedSourceColumn {
    name: string;
    type: string;
    nullable: boolean;
    primaryKey: boolean;
    remarks: string;
    originLabel: string;
}

export interface ColumnResolutionContext {
    activeDb: string;
    databases: string[];
    tables: TableSummary[];
    loadTablesForDatabase: (databaseName: string, keyword?: string) => Promise<TableSummary[]>;
    loadColumnsForTable: (databaseName: string, tableName: string) => Promise<ColumnMetadata[] | null>;
    getCachedColumns: (databaseName: string, tableName: string) => ColumnMetadata[] | undefined;
}

export interface JoinOnRecommendation {
    expression: string;
    detail: string;
    score: number;
}

const NOISY_JOIN_COLUMNS = new Set([
    'created_at',
    'updated_at',
    'deleted_at',
    'create_time',
    'update_time',
    'delete_time',
    'etl_time',
    'dw_create_time',
    'dw_update_time',
    'remarks',
    'comment',
    'description',
    'status',
    'type',
    'name',
]);

export function findMatchingDatabase(databases: string[], candidate: string): string | undefined {
    const target = candidate.toLowerCase();
    return databases.find((db) => db.toLowerCase() === target);
}

export function findMatchingTable(tables: TableSummary[], candidate: string): TableSummary | undefined {
    const target = candidate.toLowerCase();
    return tables.find((table) => table.name.toLowerCase() === target);
}

export function getSourceQualifier(source: ScopedTableRef): string {
    return source.alias || source.tableName;
}

export async function resolvePhysicalTableColumns(
    databaseName: string | undefined,
    tableName: string,
    context: ColumnResolutionContext,
): Promise<{ columns: ColumnMetadata[]; resolvedTableName: string; targetDb: string }> {
    const targetDb = databaseName
        ? (findMatchingDatabase(context.databases, databaseName) ?? databaseName)
        : context.activeDb;
    if (!targetDb) {
        return { columns: [], resolvedTableName: tableName, targetDb: '' };
    }

    const knownTables = targetDb.toLowerCase() === context.activeDb.toLowerCase()
        ? context.tables
        : await context.loadTablesForDatabase(targetDb);
    const matchedTable = findMatchingTable(knownTables, tableName);
    const resolvedTableName = matchedTable?.name || tableName;

    let columns = context.getCachedColumns(targetDb, resolvedTableName)
        ?? context.getCachedColumns(targetDb, tableName);
    if (!columns) {
        columns = (await context.loadColumnsForTable(targetDb, resolvedTableName)) ?? undefined;
    }

    return {
        columns: columns ?? [],
        resolvedTableName,
        targetDb,
    };
}

export async function resolveScopedSourceColumns(
    source: ScopedTableRef,
    context: ColumnResolutionContext,
    visited = new Set<string>(),
): Promise<ResolvedSourceColumn[]> {
    const visitKey = `${source.kind}:${source.databaseName?.toLowerCase() || ''}:${source.tableName.toLowerCase()}`;
    if (visited.has(visitKey)) {
        return [];
    }
    const nextVisited = new Set(visited);
    nextVisited.add(visitKey);

    if (source.kind === 'table') {
        const { columns, resolvedTableName } = await resolvePhysicalTableColumns(
            source.databaseName,
            source.tableName,
            context,
        );
        const originLabel = source.alias
            ? `${source.alias} (${resolvedTableName})`
            : resolvedTableName;
        return columns.map((col) => ({
            name: col.name,
            type: col.type,
            nullable: col.nullable,
            primaryKey: col.primaryKey,
            remarks: col.remarks,
            originLabel,
        }));
    }

    const innerSources = source.innerSources ?? [];
    const innerColumnsByQualifier = new Map<string, ResolvedSourceColumn[]>();
    const allInnerColumns: ResolvedSourceColumn[] = [];

    if (innerSources.length > 0 && (
        source.hasWildcard
        || (source.wildcardAliases?.length ?? 0) > 0
        || (source.projectedColumns?.some((col) => Boolean(col.sourceColumn)) ?? false)
    )) {
        const resolvedInnerList = await Promise.all(
            innerSources.map(async (inner) => ({
                inner,
                cols: await resolveScopedSourceColumns(inner, context, nextVisited),
            })),
        );
        for (const { inner, cols } of resolvedInnerList) {
            innerColumnsByQualifier.set(getSourceQualifier(inner).toLowerCase(), cols);
            if (inner.tableName) {
                innerColumnsByQualifier.set(inner.tableName.toLowerCase(), cols);
            }
            allInnerColumns.push(...cols);
        }
    }

    const originLabel = source.kind === 'cte'
        ? (source.alias ? `${source.alias} (CTE ${source.tableName})` : `CTE ${source.tableName}`)
        : (source.alias ? `${source.alias} (Subquery)` : 'Subquery');

    const result: ResolvedSourceColumn[] = [];
    const seen = new Set<string>();

    const pushResolved = (col: ResolvedSourceColumn) => {
        const key = col.name.toLowerCase();
        if (seen.has(key)) return;
        seen.add(key);
        result.push(col);
    };

    for (const proj of source.projectedColumns ?? []) {
        let matchedInner: ResolvedSourceColumn | undefined;
        if (proj.sourceColumn) {
            const targetCols = proj.sourceAlias
                ? innerColumnsByQualifier.get(proj.sourceAlias.toLowerCase())
                : allInnerColumns;
            matchedInner = targetCols?.find(
                (col) => col.name.toLowerCase() === proj.sourceColumn!.toLowerCase(),
            );
        }

        pushResolved({
            name: proj.name,
            type: matchedInner?.type || (source.kind === 'cte' ? 'CTE' : 'Subquery'),
            nullable: matchedInner?.nullable ?? true,
            primaryKey: matchedInner?.primaryKey ?? false,
            remarks: matchedInner?.remarks || '',
            originLabel,
        });
    }

    if (source.hasWildcard) {
        allInnerColumns.forEach((col) => {
            pushResolved({
                ...col,
                originLabel,
            });
        });
    } else {
        for (const wcAlias of source.wildcardAliases ?? []) {
            const cols = innerColumnsByQualifier.get(wcAlias.toLowerCase()) ?? [];
            cols.forEach((col) => {
                pushResolved({
                    ...col,
                    originLabel,
                });
            });
        }
    }

    return result;
}

function singularizeTableName(tableName: string): string {
    const bare = tableName.includes('.') ? tableName.split('.').pop()! : tableName;
    const lower = bare.toLowerCase();
    if (lower.endsWith('ies') && lower.length > 4) {
        return `${lower.slice(0, -3)}y`;
    }
    if (lower.endsWith('ses') && lower.length > 4) {
        return lower.slice(0, -2);
    }
    if (lower.endsWith('s') && !lower.endsWith('ss') && lower.length > 3) {
        return lower.slice(0, -1);
    }
    return lower;
}

export async function buildJoinOnRecommendations(
    joinedSource: ScopedTableRef,
    existingSources: ScopedTableRef[],
    context: ColumnResolutionContext,
): Promise<JoinOnRecommendation[]> {
    if (existingSources.length === 0) {
        return [];
    }

    const [joinedCols, existingColsList] = await Promise.all([
        resolveScopedSourceColumns(joinedSource, context),
        Promise.all(
            existingSources.map(async (src) => ({
                source: src,
                cols: await resolveScopedSourceColumns(src, context),
            })),
        ),
    ]);

    if (joinedCols.length === 0) {
        return [];
    }

    const joinedQualifier = getSourceQualifier(joinedSource);
    const joinedSingular = singularizeTableName(joinedSource.tableName);
    const recommendations: JoinOnRecommendation[] = [];
    const seen = new Set<string>();

    const addRec = (expression: string, detail: string, score: number) => {
        const key = expression.toLowerCase();
        if (seen.has(key)) return;
        seen.add(key);
        recommendations.push({ expression, detail, score });
    };

    for (const { source: existing, cols: existingCols } of existingColsList) {
        const existingQualifier = getSourceQualifier(existing);
        const existingSingular = singularizeTableName(existing.tableName);

        for (const jCol of joinedCols) {
            const jLower = jCol.name.toLowerCase();

            for (const eCol of existingCols) {
                const eLower = eCol.name.toLowerCase();

                // 1. 惯例主外键匹配：right.<left>_id = left.id 或 right.id = left.<right>_id
                if (jLower === `${existingSingular}_id` && eLower === 'id') {
                    addRec(
                        `${joinedQualifier}.${jCol.name} = ${existingQualifier}.${eCol.name}`,
                        `推荐外键关联 (${joinedSource.tableName} → ${existing.tableName})`,
                        95,
                    );
                    continue;
                }
                if (jLower === 'id' && eLower === `${joinedSingular}_id`) {
                    addRec(
                        `${joinedQualifier}.${jCol.name} = ${existingQualifier}.${eCol.name}`,
                        `推荐外键关联 (${existing.tableName} → ${joinedSource.tableName})`,
                        95,
                    );
                    continue;
                }

                // 2. 同名字段关联（排除审计时间戳等噪音字段）
                if (jLower === eLower && !NOISY_JOIN_COLUMNS.has(jLower)) {
                    let score = 50;
                    if (jLower.endsWith('_id') || jLower.endsWith('_code') || jLower.endsWith('_key') || jLower.endsWith('_no')) {
                        score = 100;
                    } else if (jLower === 'id' || jCol.primaryKey || eCol.primaryKey) {
                        score = 75;
                    }
                    addRec(
                        `${joinedQualifier}.${jCol.name} = ${existingQualifier}.${eCol.name}`,
                        `同名字段关联 (${jCol.name})`,
                        score,
                    );
                }
            }
        }
    }

    return recommendations
        .sort((a, b) => b.score - a.score)
        .slice(0, 5);
}
