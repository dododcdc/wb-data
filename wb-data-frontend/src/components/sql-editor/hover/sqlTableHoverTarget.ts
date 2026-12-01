/**
 * SQL 表/CTE 悬浮卡片目标识别、字段加载与单行逗号格式化
 */

import { analyzeSqlScopes, type CteDefinition, type ScopedTableRef } from '../analysis/sqlScopeAnalyzer';
import type { SqlCompletionContextSnapshot } from '../completion/createSqlCompletionProvider';
import { getCurrentStatement, getCursorLexState } from '../completion/sqlContextParser';
import {
    findMatchingDatabase,
    findMatchingTable,
    resolvePhysicalTableColumns,
    resolveScopedSourceColumns,
    type ColumnResolutionContext,
    type ResolvedSourceColumn,
} from '../completion/sqlSourceColumnResolver';

export interface TableHoverCandidate {
    kind: 'table' | 'cte';
    databaseName?: string;
    tableName: string;
    displayName: string;
    alias?: string;
    remarks?: string;
    tableType?: string;
    cteDef?: CteDefinition;
    targetKey: string;
    lineNumber: number;
    startColumn: number;
    endColumn: number;
}

interface ChainSegment {
    text: string;
    startColumn: number;
    endColumn: number;
}

function stripIdentifierQuotes(raw: string): string {
    const trimmed = raw.trim();
    if (trimmed.length >= 2) {
        if (trimmed.startsWith('`') && trimmed.endsWith('`')) {
            return trimmed.slice(1, -1).replace(/``/g, '`');
        }
        if (trimmed.startsWith('"') && trimmed.endsWith('"')) {
            return trimmed.slice(1, -1).replace(/""/g, '"');
        }
    }
    return trimmed;
}

function getOffsetAtPosition(text: string, lineNumber: number, column: number): number {
    const lines = text.split('\n');
    let offset = 0;
    const clampedLine = Math.max(1, Math.min(lineNumber, lines.length));
    for (let i = 0; i < clampedLine - 1; i += 1) {
        offset += lines[i].length + 1;
    }
    const lineLen = lines[clampedLine - 1]?.length ?? 0;
    return offset + Math.max(0, Math.min(column - 1, lineLen));
}

function extractLineChainSegments(lineText: string, column: number): {
    segments: ChainSegment[];
    activeSegmentIndex: number;
} | null {
    const idx = column - 1;
    if (idx < 0 || idx > lineText.length) {
        return null;
    }

    const isIdentOrQuoteOrDot = (ch: string) => /[a-zA-Z0-9_$`.]/.test(ch) || ch === '"';
    const checkIdx = idx < lineText.length && isIdentOrQuoteOrDot(lineText[idx])
        ? idx
        : idx > 0 && isIdentOrQuoteOrDot(lineText[idx - 1])
            ? idx - 1
            : -1;

    if (checkIdx === -1 || lineText[checkIdx] === '.') {
        return null;
    }

    let left = checkIdx;
    while (left > 0 && isIdentOrQuoteOrDot(lineText[left - 1])) {
        left -= 1;
    }
    let right = checkIdx + 1;
    while (right < lineText.length && isIdentOrQuoteOrDot(lineText[right])) {
        right += 1;
    }

    const rawChain = lineText.slice(left, right);
    if (!rawChain || /^\d+(\.\d+)?$/.test(rawChain)) {
        return null;
    }

    const segments: ChainSegment[] = [];
    let segStart = left;
    for (let i = left; i <= right; i += 1) {
        if (i === right || lineText[i] === '.') {
            const rawPart = lineText.slice(segStart, i);
            const cleanPart = stripIdentifierQuotes(rawPart);
            if (!cleanPart) {
                return null;
            }
            segments.push({
                text: cleanPart,
                startColumn: segStart + 1,
                endColumn: i + 1,
            });
            segStart = i + 1;
        }
    }

    const cursorCol = checkIdx + 1;
    const activeSegmentIndex = segments.findIndex(
        (seg) => cursorCol >= seg.startColumn && cursorCol < seg.endColumn,
    );

    if (activeSegmentIndex === -1) {
        return null;
    }

    return { segments, activeSegmentIndex };
}

function findMatchingAliasForTable(
    sources: ScopedTableRef[],
    tableName: string,
    databaseName?: string,
): string | undefined {
    const lowerTable = tableName.toLowerCase();
    const lowerDb = databaseName?.toLowerCase();
    const matched = sources.find((src) => {
        if (src.tableName.toLowerCase() !== lowerTable) return false;
        if (lowerDb && src.databaseName && src.databaseName.toLowerCase() !== lowerDb) {
            return false;
        }
        return Boolean(src.alias);
    });
    return matched?.alias;
}

export function resolveTableHoverTarget(
    fullText: string,
    lineNumber: number,
    column: number,
    snapshot: SqlCompletionContextSnapshot,
): TableHoverCandidate | null {
    const lines = fullText.split('\n');
    const lineText = lines[lineNumber - 1];
    if (!lineText) {
        return null;
    }

    const extracted = extractLineChainSegments(lineText, column);
    if (!extracted) {
        return null;
    }

    const cursorOffset = getOffsetAtPosition(fullText, lineNumber, column);
    const currentStatement = getCurrentStatement(fullText, cursorOffset);
    const lexState = getCursorLexState(currentStatement.textBeforeCursor);
    if (lexState === 'comment' || lexState === 'single_quote') {
        return null;
    }

    const scopeAnalysis = analyzeSqlScopes(currentStatement.text, currentStatement.textBeforeCursor.length);
    const allSources = [...scopeAnalysis.activeSources, ...scopeAnalysis.outerSources];
    const { segments, activeSegmentIndex } = extracted;

    // 1. 多段限定：`db.table` 或 `db.table.col`
    if (segments.length >= 2) {
        const firstSeg = segments[0];
        const secondSeg = segments[1];
        const maybeDb = findMatchingDatabase(snapshot.databases, firstSeg.text)
            ?? allSources.find((src) => src.databaseName?.toLowerCase() === firstSeg.text.toLowerCase())?.databaseName;

        // `db.table`（悬停在 table 上，或 db.table 整体）或 `db.table.col` 中悬停在 table 上
        if (maybeDb && (segments.length === 2 || activeSegmentIndex === 1)) {
            const matchedTable = maybeDb.toLowerCase() === snapshot.activeDb.toLowerCase()
                ? findMatchingTable(snapshot.tables, secondSeg.text)
                : undefined;
            const resolvedTableName = matchedTable?.name || secondSeg.text;
            const alias = findMatchingAliasForTable(scopeAnalysis.activeSources, resolvedTableName, maybeDb);

            return {
                kind: 'table',
                databaseName: maybeDb,
                tableName: resolvedTableName,
                displayName: `${maybeDb}.${resolvedTableName}`,
                alias,
                remarks: matchedTable?.remarks,
                tableType: matchedTable?.type,
                targetKey: `table:${maybeDb.toLowerCase()}.${resolvedTableName.toLowerCase()}:${lineNumber}:${secondSeg.startColumn}`,
                lineNumber,
                startColumn: secondSeg.startColumn,
                endColumn: secondSeg.endColumn,
            };
        }

        // `table.col` 中光标在第一段 `table` 上（需排除别名 `alias.col`）
        if (activeSegmentIndex === 0) {
            const isAlias = allSources.some((src) => src.alias?.toLowerCase() === firstSeg.text.toLowerCase());
            if (isAlias) {
                return null;
            }
            const matchedCte = scopeAnalysis.ctes.find(
                (cte) => cte.name.toLowerCase() === firstSeg.text.toLowerCase(),
            );
            if (matchedCte) {
                return {
                    kind: 'cte',
                    tableName: matchedCte.name,
                    displayName: matchedCte.name,
                    cteDef: matchedCte,
                    targetKey: `cte:${matchedCte.name.toLowerCase()}:${lineNumber}:${firstSeg.startColumn}`,
                    lineNumber,
                    startColumn: firstSeg.startColumn,
                    endColumn: firstSeg.endColumn,
                };
            }

            const matchedSourceTable = allSources.find(
                (src) => src.kind === 'table' && src.tableName.toLowerCase() === firstSeg.text.toLowerCase(),
            );
            const matchedKnownTable = findMatchingTable(snapshot.tables, firstSeg.text);
            if (matchedSourceTable || matchedKnownTable) {
                const dbName = matchedSourceTable?.databaseName || snapshot.activeDb || undefined;
                const tableName = matchedKnownTable?.name || matchedSourceTable?.tableName || firstSeg.text;
                return {
                    kind: 'table',
                    databaseName: dbName,
                    tableName,
                    displayName: dbName ? `${dbName}.${tableName}` : tableName,
                    alias: matchedSourceTable?.alias,
                    remarks: matchedKnownTable?.remarks,
                    tableType: matchedKnownTable?.type,
                    targetKey: `table:${(dbName || '').toLowerCase()}.${tableName.toLowerCase()}:${lineNumber}:${firstSeg.startColumn}`,
                    lineNumber,
                    startColumn: firstSeg.startColumn,
                    endColumn: firstSeg.endColumn,
                };
            }
        }

        return null;
    }

    // 2. 单个标识符
    const seg = segments[0];
    const lowerIdent = seg.text.toLowerCase();

    // 2a. CTE（优先于同名物理表）
    const matchedCte = scopeAnalysis.ctes.find((cte) => cte.name.toLowerCase() === lowerIdent);
    if (matchedCte) {
        const alias = findMatchingAliasForTable(scopeAnalysis.activeSources, matchedCte.name);
        return {
            kind: 'cte',
            tableName: matchedCte.name,
            displayName: matchedCte.name,
            alias,
            cteDef: matchedCte,
            targetKey: `cte:${matchedCte.name.toLowerCase()}:${lineNumber}:${seg.startColumn}`,
            lineNumber,
            startColumn: seg.startColumn,
            endColumn: seg.endColumn,
        };
    }

    // 2b. 语句作用域内显式引用的物理表名（不匹配单纯的别名）
    const matchedSourceTable = allSources.find(
        (src) => src.kind === 'table' && src.tableName.toLowerCase() === lowerIdent,
    );
    const matchedKnownTable = findMatchingTable(snapshot.tables, seg.text);

    if (matchedSourceTable || matchedKnownTable) {
        const dbName = matchedSourceTable?.databaseName || snapshot.activeDb || undefined;
        const tableName = matchedKnownTable?.name || matchedSourceTable?.tableName || seg.text;
        const alias = matchedSourceTable?.alias
            ?? findMatchingAliasForTable(scopeAnalysis.activeSources, tableName, dbName);

        return {
            kind: 'table',
            databaseName: dbName,
            tableName,
            displayName: dbName ? `${dbName}.${tableName}` : tableName,
            alias,
            remarks: matchedKnownTable?.remarks,
            tableType: matchedKnownTable?.type,
            targetKey: `table:${(dbName || '').toLowerCase()}.${tableName.toLowerCase()}:${lineNumber}:${seg.startColumn}`,
            lineNumber,
            startColumn: seg.startColumn,
            endColumn: seg.endColumn,
        };
    }

    return null;
}

export async function loadTableHoverColumns(
    candidate: TableHoverCandidate,
    snapshot: SqlCompletionContextSnapshot,
): Promise<ResolvedSourceColumn[]> {
    const resolutionContext: ColumnResolutionContext = {
        activeDb: snapshot.activeDb,
        databases: snapshot.databases,
        tables: snapshot.tables,
        loadTablesForDatabase: snapshot.loadTablesForDatabase,
        loadColumnsForTable: snapshot.loadColumnsForTable,
        getCachedColumns: snapshot.getCachedColumns,
    };

    if (candidate.kind === 'cte' && candidate.cteDef) {
        return resolveScopedSourceColumns({
            kind: 'cte',
            tableName: candidate.cteDef.name,
            explicitColumns: candidate.cteDef.explicitColumns,
            projectedColumns: candidate.cteDef.projectedColumns,
            hasWildcard: candidate.cteDef.hasWildcard,
            wildcardAliases: candidate.cteDef.wildcardAliases,
            innerSources: candidate.cteDef.sources,
            scopeStart: candidate.cteDef.bodyStart,
            scopeEnd: candidate.cteDef.bodyEnd,
        }, resolutionContext);
    }

    const { columns, resolvedTableName, targetDb } = await resolvePhysicalTableColumns(
        candidate.databaseName,
        candidate.tableName,
        resolutionContext,
    );
    const originLabel = targetDb ? `${targetDb}.${resolvedTableName}` : resolvedTableName;
    return columns.map((col) => ({
        name: col.name,
        type: col.type,
        nullable: col.nullable,
        primaryKey: col.primaryKey,
        remarks: col.remarks,
        originLabel,
    }));
}

export function formatCopiedColumns(columnNames: string[], alias?: string): string {
    const trimmedAlias = alias?.trim();
    return columnNames
        .map((name) => (trimmedAlias ? `${trimmedAlias}.${name}` : name))
        .join(', ');
}
