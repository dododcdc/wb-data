/**
 * 共享 SQL Hover 悬浮文档 Provider
 * 支持悬停查看：任务参数 `^[key]`、限定列 `alias.col` / `db.tbl.col`、CTE、物理表、作用域列及方言函数文档
 */

import type * as Monaco from 'monaco-editor';
import { analyzeSqlScopes } from '../analysis/sqlScopeAnalyzer';
import type { SqlCompletionContextSnapshot } from './createSqlCompletionProvider';
import { getCurrentStatement } from './sqlContextParser';
import {
    findMatchingDatabase,
    findMatchingTable,
    resolvePhysicalTableColumns,
    resolveScopedSourceColumns,
    type ColumnResolutionContext,
} from './sqlSourceColumnResolver';

function extractHoverChain(lineText: string, column: number): {
    paramKey?: string;
    chain?: string[];
    startColumn: number;
    endColumn: number;
} | null {
    const idx = column - 1;
    if (idx < 0 || idx > lineText.length) {
        return null;
    }

    // 1. 检测光标是否落在 `^[param_key]` 内
    const openStart = lineText.lastIndexOf('^[', idx);
    if (openStart !== -1) {
        const closeEnd = lineText.indexOf(']', openStart + 2);
        if (closeEnd !== -1 && idx <= closeEnd + 1) {
            const paramKey = lineText.slice(openStart + 2, closeEnd);
            if (/^[a-zA-Z0-9_]+$/.test(paramKey)) {
                return {
                    paramKey,
                    startColumn: openStart + 1,
                    endColumn: closeEnd + 2,
                };
            }
        }
    }

    // 2. 提取光标所在的 `a.b.c` 或单词链
    const isChainChar = (ch: string) => /[a-zA-Z0-9_$`.]/.test(ch);
    let left = idx;
    while (left > 0 && isChainChar(lineText[left - 1])) {
        left -= 1;
    }
    let right = idx;
    while (right < lineText.length && isChainChar(lineText[right])) {
        right += 1;
    }

    const rawChain = lineText.slice(left, right).replace(/`/g, '');
    if (!rawChain || /^\d+(\.\d+)?$/.test(rawChain)) {
        return null;
    }

    const parts = rawChain.split('.').filter(Boolean);
    if (parts.length === 0) {
        return null;
    }

    return {
        chain: parts,
        startColumn: left + 1,
        endColumn: right + 1,
    };
}

function formatColumnHover(
    colName: string,
    type: string,
    nullable: boolean,
    primaryKey: boolean,
    originLabel: string,
    remarks?: string,
): string {
    const badges: string[] = [];
    if (primaryKey) badges.push('PK');
    badges.push(nullable ? 'NULL' : 'NOT NULL');

    const lines = [
        `**\`${colName}\`** \`${type}\` · ${badges.join(' · ')}`,
        `来源：${originLabel}`,
    ];
    if (remarks && remarks.trim()) {
        lines.push('', remarks.trim());
    }
    return lines.join('\n\n');
}

export interface SqlHoverProviderOptions {
    /** 由交互式表字段悬浮卡片接管表/CTE 提示时，避免原生 Hover 重复弹窗 */
    skipTableAndCteHover?: boolean;
}

export function registerSqlHoverProvider(
    monaco: typeof Monaco,
    getSnapshot: () => SqlCompletionContextSnapshot,
    options?: SqlHoverProviderOptions,
): Monaco.IDisposable {
    const skipTableAndCteHover = Boolean(options?.skipTableAndCteHover);
    return monaco.languages.registerHoverProvider('sql', {
        provideHover: async (model, position) => {
            const snapshot = getSnapshot();
            const targetModelUri = snapshot.getTargetModelUri?.();
            if (targetModelUri && model.uri?.toString() !== targetModelUri) {
                return null;
            }

            const lineText = model.getLineContent(position.lineNumber);
            const hoverTarget = extractHoverChain(lineText, position.column);
            if (!hoverTarget) {
                return null;
            }

            const range: Monaco.IRange = {
                startLineNumber: position.lineNumber,
                endLineNumber: position.lineNumber,
                startColumn: hoverTarget.startColumn,
                endColumn: hoverTarget.endColumn,
            };

            // 1. 离线参数悬停
            if (hoverTarget.paramKey) {
                const param = snapshot.parameters?.find(
                    (p) => p.key.toLowerCase() === hoverTarget.paramKey!.toLowerCase(),
                );
                if (!param) return null;
                const lines = [
                    `**任务参数** \`^[${param.key}]\``,
                    param.detail ? `类型：${param.detail}` : '',
                    param.documentation ? param.documentation : '',
                ].filter(Boolean);
                return {
                    range,
                    contents: [{ value: lines.join('\n\n') }],
                };
            }

            const chain = hoverTarget.chain ?? [];
            if (chain.length === 0) {
                return null;
            }

            const fullText = model.getValue();
            const cursorOffset = model.getOffsetAt(position);
            const currentStatement = getCurrentStatement(fullText, cursorOffset);
            const scopeAnalysis = analyzeSqlScopes(currentStatement.text, currentStatement.textBeforeCursor.length);

            const resolutionContext: ColumnResolutionContext = {
                activeDb: snapshot.activeDb,
                databases: snapshot.databases,
                tables: snapshot.tables,
                loadTablesForDatabase: snapshot.loadTablesForDatabase,
                loadColumnsForTable: snapshot.loadColumnsForTable,
                getCachedColumns: snapshot.getCachedColumns,
            };

            // 2. 限定链 hover：`db.table.col` / `db.table` / `alias.col` / `table.col`
            if (chain.length >= 2) {
                const maybeDb = findMatchingDatabase(snapshot.databases, chain[0]);
                if (maybeDb && chain.length >= 3) {
                    const tableName = chain.slice(1, -1).join('.');
                    const colName = chain[chain.length - 1];
                    const { columns, resolvedTableName } = await resolvePhysicalTableColumns(
                        maybeDb,
                        tableName,
                        resolutionContext,
                    );
                    const col = columns.find((c) => c.name.toLowerCase() === colName.toLowerCase());
                    if (col) {
                        return {
                            range,
                            contents: [{
                                value: formatColumnHover(
                                    col.name,
                                    col.type,
                                    col.nullable,
                                    col.primaryKey,
                                    `${maybeDb}.${resolvedTableName}`,
                                    col.remarks,
                                ),
                            }],
                        };
                    }
                }

                if (maybeDb && chain.length === 2) {
                    if (skipTableAndCteHover) {
                        return null;
                    }
                    const tableName = chain[1];
                    const dbTables = await snapshot.loadTablesForDatabase(maybeDb, tableName);
                    const matched = findMatchingTable(dbTables, tableName);
                    const { columns, resolvedTableName } = await resolvePhysicalTableColumns(
                        maybeDb,
                        matched?.name || tableName,
                        resolutionContext,
                    );
                    if (matched || columns.length > 0) {
                        const colPreview = columns.slice(0, 8).map((c) => `\`${c.name}\` (${c.type})`).join('、');
                        const lines = [
                            `**表** \`${maybeDb}.${resolvedTableName}\`${matched?.type ? ` (${matched.type})` : ''}`,
                            matched?.remarks ? matched.remarks : '',
                            colPreview ? `字段（共 ${columns.length} 列）：${colPreview}${columns.length > 8 ? ' ...' : ''}` : '',
                        ].filter(Boolean);
                        return { range, contents: [{ value: lines.join('\n\n') }] };
                    }
                }

                const qualifier = chain[0];
                const colName = chain[chain.length - 1];
                const matchedSource = scopeAnalysis.activeSources.find(
                    (s) => s.alias?.toLowerCase() === qualifier.toLowerCase() || s.tableName.toLowerCase() === qualifier.toLowerCase(),
                ) ?? scopeAnalysis.outerSources.find(
                    (s) => s.alias?.toLowerCase() === qualifier.toLowerCase() || s.tableName.toLowerCase() === qualifier.toLowerCase(),
                );

                if (matchedSource) {
                    const cols = await resolveScopedSourceColumns(matchedSource, resolutionContext);
                    const col = cols.find((c) => c.name.toLowerCase() === colName.toLowerCase());
                    if (col) {
                        return {
                            range,
                            contents: [{
                                value: formatColumnHover(
                                    col.name,
                                    col.type,
                                    col.nullable,
                                    col.primaryKey,
                                    col.originLabel,
                                    col.remarks,
                                ),
                            }],
                        };
                    }
                }
                return null;
            }

            // 3. 单个标识符 hover
            const ident = chain[0];
            const lowerIdent = ident.toLowerCase();

            // 3a. CTE
            const matchedCte = scopeAnalysis.ctes.find((cte) => cte.name.toLowerCase() === lowerIdent);
            if (matchedCte) {
                if (skipTableAndCteHover) {
                    return null;
                }
                const cteCols = await resolveScopedSourceColumns({
                    kind: 'cte',
                    tableName: matchedCte.name,
                    explicitColumns: matchedCte.explicitColumns,
                    projectedColumns: matchedCte.projectedColumns,
                    hasWildcard: matchedCte.hasWildcard,
                    wildcardAliases: matchedCte.wildcardAliases,
                    innerSources: matchedCte.sources,
                    scopeStart: 0,
                    scopeEnd: 0,
                }, resolutionContext);
                const colSummary = cteCols.slice(0, 8).map((c) => `\`${c.name}\``).join('、');
                const lines = [
                    `**CTE** \`${matchedCte.name}\``,
                    colSummary ? `输出列：${colSummary}${cteCols.length > 8 ? ' ...' : ''}` : '',
                ].filter(Boolean);
                return { range, contents: [{ value: lines.join('\n\n') }] };
            }

            // 3b. 当前库或语句中的表
            const matchedTable = findMatchingTable(snapshot.tables, ident);
            if (matchedTable && snapshot.activeDb) {
                if (skipTableAndCteHover) {
                    return null;
                }
                const { columns } = await resolvePhysicalTableColumns(snapshot.activeDb, matchedTable.name, resolutionContext);
                const colPreview = columns.slice(0, 8).map((c) => `\`${c.name}\` (${c.type})`).join('、');
                const lines = [
                    `**表** \`${snapshot.activeDb}.${matchedTable.name}\` (${matchedTable.type})`,
                    matchedTable.remarks ? matchedTable.remarks : '',
                    colPreview ? `字段（共 ${columns.length} 列）：${colPreview}${columns.length > 8 ? ' ...' : ''}` : '',
                ].filter(Boolean);
                return { range, contents: [{ value: lines.join('\n\n') }] };
            }

            // 3c. 语句作用域源表的列
            for (const src of scopeAnalysis.activeSources) {
                const cols = await resolveScopedSourceColumns(src, resolutionContext);
                const col = cols.find((c) => c.name.toLowerCase() === lowerIdent);
                if (col) {
                    return {
                        range,
                        contents: [{
                            value: formatColumnHover(
                                col.name,
                                col.type,
                                col.nullable,
                                col.primaryKey,
                                col.originLabel,
                                col.remarks,
                            ),
                        }],
                    };
                }
            }

            // 3d. 方言函数
            const matchedFunc = snapshot.dialectMetadata?.functions.find(
                (fn) => fn.name.toLowerCase() === lowerIdent,
            );
            if (matchedFunc) {
                const cleanSig = matchedFunc.signature.replace(/\$\{\d+:([^}]+)\}/g, '$1').replace(/\$\d+/g, '');
                const lines = [
                    `**函数** \`${cleanSig || matchedFunc.name}\``,
                    matchedFunc.description,
                ].filter(Boolean);
                return { range, contents: [{ value: lines.join('\n\n') }] };
            }

            return null;
        },
    });
}
