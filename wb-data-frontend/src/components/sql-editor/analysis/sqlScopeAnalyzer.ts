/**
 * SQL 词法作用域树分析器：支持 CTE (WITH ... AS)、派生表子查询作用域隔离、投影列提取与 JOIN ON 识别
 */

import { SQL_ALIAS_RESERVED_WORDS } from '../completion/sqlCompletionConstants';
import { maskCommentsAndStrings } from '../completion/sqlContextParser';

export interface ProjectedColumn {
    name: string;
    sourceAlias?: string;
    sourceColumn?: string;
}

export interface ScopedTableRef {
    kind: 'table' | 'cte' | 'subquery';
    databaseName?: string;
    tableName: string;
    alias?: string;
    explicitColumns?: string[];
    projectedColumns?: ProjectedColumn[];
    hasWildcard?: boolean;
    wildcardAliases?: string[];
    innerSources?: ScopedTableRef[];
    scopeStart: number;
    scopeEnd: number;
}

export interface CteDefinition {
    name: string;
    explicitColumns: string[];
    projectedColumns: ProjectedColumn[];
    hasWildcard: boolean;
    wildcardAliases: string[];
    sources: ScopedTableRef[];
    bodyStart: number;
    bodyEnd: number;
}

export interface JoinOnContext {
    joinedSource: ScopedTableRef;
    existingSources: ScopedTableRef[];
}

export interface SqlScopeAnalysis {
    ctes: CteDefinition[];
    activeSources: ScopedTableRef[];
    outerSources: ScopedTableRef[];
    activeJoinContext?: JoinOnContext;
}

interface ParenSpan {
    openIndex: number;
    closeIndex: number;
    isSubquery: boolean;
}

function unquoteIdentifier(raw: string): string {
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

function collectParenSpans(masked: string): {
    spans: ParenSpan[];
    matchByOpen: Map<number, ParenSpan>;
} {
    const stack: number[] = [];
    const spans: ParenSpan[] = [];
    const matchByOpen = new Map<number, ParenSpan>();

    for (let i = 0; i < masked.length; i += 1) {
        const ch = masked[i];
        if (ch === '(') {
            stack.push(i);
        } else if (ch === ')' && stack.length > 0) {
            const openIndex = stack.pop()!;
            const inner = masked.slice(openIndex + 1, i);
            const span: ParenSpan = {
                openIndex,
                closeIndex: i,
                isSubquery: /^\s*(?:SELECT|WITH)\b/i.test(inner),
            };
            spans.push(span);
            matchByOpen.set(openIndex, span);
        }
    }

    // 处理用户正在输入且尚未闭合的 '('
    while (stack.length > 0) {
        const openIndex = stack.pop()!;
        const inner = masked.slice(openIndex + 1);
        const span: ParenSpan = {
            openIndex,
            closeIndex: masked.length,
            isSubquery: /^\s*(?:SELECT|WITH)\b/i.test(inner),
        };
        spans.push(span);
        matchByOpen.set(openIndex, span);
    }

    return { spans, matchByOpen };
}

/**
 * 将作用域内的嵌套括号内容替为空格（保留长度和偏移），仅保留当前层级的顶层 SQL 文本。
 */
function flattenNestedParens(
    masked: string,
    scopeStart: number,
    scopeEnd: number,
    spans: ParenSpan[],
): string {
    const chars = Array.from(masked.slice(scopeStart, scopeEnd));
    for (const span of spans) {
        if (span.openIndex >= scopeStart && span.closeIndex <= scopeEnd) {
            for (let i = span.openIndex; i <= span.closeIndex && i < scopeEnd; i += 1) {
                const localIdx = i - scopeStart;
                if (localIdx >= 0 && localIdx < chars.length && chars[localIdx] !== '\n') {
                    chars[localIdx] = i === span.openIndex ? '(' : i === span.closeIndex ? ')' : ' ';
                }
            }
        }
    }
    return chars.join('');
}

function splitTopLevelByComma(text: string): string[] {
    const parts: string[] = [];
    let depth = 0;
    let start = 0;

    for (let i = 0; i < text.length; i += 1) {
        const ch = text[i];
        if (ch === '(') {
            depth += 1;
        } else if (ch === ')' && depth > 0) {
            depth -= 1;
        } else if (ch === ',' && depth === 0) {
            parts.push(text.slice(start, i));
            start = i + 1;
        }
    }
    parts.push(text.slice(start));
    return parts;
}

export function extractSelectProjection(
    masked: string,
    scopeStart: number,
    scopeEnd: number,
    spans: ParenSpan[],
): {
    projectedColumns: ProjectedColumn[];
    hasWildcard: boolean;
    wildcardAliases: string[];
} {
    const flattened = flattenNestedParens(masked, scopeStart, scopeEnd, spans);
    const selectMatch = /\bSELECT\s+(?:DISTINCT\s+|ALL\s+)?/i.exec(flattened);
    if (!selectMatch) {
        return { projectedColumns: [], hasWildcard: false, wildcardAliases: [] };
    }

    const listStart = selectMatch.index + selectMatch[0].length;
    const afterSelect = flattened.slice(listStart);
    const terminator = /\b(?:FROM|WHERE|GROUP\s+BY|HAVING|ORDER\s+BY|LIMIT|UNION|INTERSECT|EXCEPT)\b|;/i.exec(afterSelect);
    const rawSelectList = masked.slice(
        scopeStart + listStart,
        scopeStart + listStart + (terminator ? terminator.index : afterSelect.length),
    );

    const items = splitTopLevelByComma(rawSelectList);
    const projectedColumns: ProjectedColumn[] = [];
    const seen = new Set<string>();
    let hasWildcard = false;
    const wildcardAliases: string[] = [];

    const pushColumn = (col: ProjectedColumn) => {
        const key = col.name.toLowerCase();
        if (!key || SQL_ALIAS_RESERVED_WORDS.has(col.name.toUpperCase()) || seen.has(key)) {
            return;
        }
        seen.add(key);
        projectedColumns.push(col);
    };

    for (const rawItem of items) {
        const item = rawItem.trim();
        if (!item) continue;

        if (item === '*') {
            hasWildcard = true;
            continue;
        }

        const aliasWildcard = /^(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)\.\*$/.exec(item);
        if (aliasWildcard) {
            const qualifier = unquoteIdentifier(aliasWildcard[1]);
            if (qualifier && !wildcardAliases.includes(qualifier)) {
                wildcardAliases.push(qualifier);
            }
            continue;
        }

        // 1. 显式 AS alias
        const explicitAs = /^([\s\S]+?)\s+AS\s+(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)$/i.exec(item);
        if (explicitAs) {
            const expr = explicitAs[1].trim();
            const alias = unquoteIdentifier(explicitAs[2]);
            const colRef = /^(?:(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)\.)?(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)$/.exec(expr);
            pushColumn({
                name: alias,
                sourceAlias: colRef?.[1] ? unquoteIdentifier(colRef[1]) : undefined,
                sourceColumn: colRef?.[2] ? unquoteIdentifier(colRef[2]) : undefined,
            });
            continue;
        }

        // 2. 简单列引用 a.col 或 col
        const simpleRef = /^(?:(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)\.)?(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)$/.exec(item);
        if (simpleRef) {
            const colName = unquoteIdentifier(simpleRef[2]);
            pushColumn({
                name: colName,
                sourceAlias: simpleRef[1] ? unquoteIdentifier(simpleRef[1]) : undefined,
                sourceColumn: colName,
            });
            continue;
        }

        // 3. 隐式别名，如 `COUNT(*) cnt` 或 `a.amount amt`
        const implicitAlias = /^([\s\S]+?)\s+(`[^`]+`|"[^"]+"|[a-zA-Z_][a-zA-Z0-9_$]*)$/.exec(item);
        if (implicitAlias) {
            const expr = implicitAlias[1].trim();
            const alias = unquoteIdentifier(implicitAlias[2]);
            if (!SQL_ALIAS_RESERVED_WORDS.has(alias.toUpperCase())) {
                const colRef = /^(?:(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)\.)?(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)$/.exec(expr);
                pushColumn({
                    name: alias,
                    sourceAlias: colRef?.[1] ? unquoteIdentifier(colRef[1]) : undefined,
                    sourceColumn: colRef?.[2] ? unquoteIdentifier(colRef[2]) : undefined,
                });
            }
        }
    }

    return { projectedColumns, hasWildcard, wildcardAliases };
}

function skipWhitespace(text: string, idx: number): number {
    let cursor = idx;
    while (cursor < text.length && /\s/.test(text[cursor])) {
        cursor += 1;
    }
    return cursor;
}

function readIdentifierAt(text: string, idx: number): { value: string; nextIndex: number } | null {
    const start = skipWhitespace(text, idx);
    if (start >= text.length) return null;

    if (text[start] === '`' || text[start] === '"') {
        const quote = text[start];
        let end = start + 1;
        while (end < text.length) {
            if (text[end] === quote) {
                if (text[end + 1] === quote) {
                    end += 2;
                    continue;
                }
                return {
                    value: unquoteIdentifier(text.slice(start, end + 1)),
                    nextIndex: end + 1,
                };
            }
            end += 1;
        }
        return null;
    }

    const match = /^[a-zA-Z0-9_$]+/.exec(text.slice(start));
    if (!match) return null;
    return {
        value: match[0],
        nextIndex: start + match[0].length,
    };
}

function parseSourcesInScope(
    masked: string,
    scopeStart: number,
    scopeEnd: number,
    spans: ParenSpan[],
    matchByOpen: Map<number, ParenSpan>,
    cteMap: Map<string, CteDefinition>,
): { sources: ScopedTableRef[]; activeJoinContext?: JoinOnContext } {
    const flattened = flattenNestedParens(masked, scopeStart, scopeEnd, spans);
    const sources: ScopedTableRef[] = [];
    const seenKeys = new Set<string>();

    const fromTerminator = /\b(?:WHERE|PREWHERE|GROUP\s+BY|HAVING|QUALIFY|ORDER\s+BY|DISTRIBUTE\s+BY|CLUSTER\s+BY|SORT\s+BY|LIMIT|OFFSET|UNION|INTERSECT|EXCEPT|SET|VALUES|WINDOW)\b|;/gi;
    const fromKeywordRegex = /\bFROM\b/gi;
    let fromMatch: RegExpExecArray | null;

    const addTableOrCte = (
        dbName: string | undefined,
        tableName: string,
        alias: string | undefined,
    ): ScopedTableRef | null => {
        if (!tableName || SQL_ALIAS_RESERVED_WORDS.has(tableName.toUpperCase())) {
            return null;
        }
        const cleanedAlias = alias && !SQL_ALIAS_RESERVED_WORDS.has(alias.toUpperCase()) ? alias : undefined;
        const matchedCte = !dbName ? cteMap.get(tableName.toLowerCase()) : undefined;
        const ref: ScopedTableRef = matchedCte
            ? {
                kind: 'cte',
                tableName: matchedCte.name,
                alias: cleanedAlias,
                explicitColumns: matchedCte.explicitColumns,
                projectedColumns: matchedCte.projectedColumns,
                hasWildcard: matchedCte.hasWildcard,
                wildcardAliases: matchedCte.wildcardAliases,
                innerSources: matchedCte.sources,
                scopeStart,
                scopeEnd,
            }
            : {
                kind: 'table',
                databaseName: dbName,
                tableName,
                alias: cleanedAlias,
                scopeStart,
                scopeEnd,
            };

        const dedupeKey = `${ref.kind}:${dbName?.toLowerCase() || ''}:${tableName.toLowerCase()}:${cleanedAlias?.toLowerCase() || ''}`;
        if (seenKeys.has(dedupeKey)) {
            return null;
        }
        seenKeys.add(dedupeKey);
        sources.push(ref);
        return ref;
    };

    // 1. UPDATE / INTO 目标表
    const dmlRegex = /\b(?:UPDATE|INTO(?:\s+TABLE)?|OVERWRITE\s+TABLE)\s+(?:(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)\.)?(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)(?:\s+(?:AS\s+)?(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+))?/gi;
    let dmlMatch: RegExpExecArray | null;
    while ((dmlMatch = dmlRegex.exec(flattened)) !== null) {
        addTableOrCte(
            dmlMatch[1] ? unquoteIdentifier(dmlMatch[1]) : undefined,
            unquoteIdentifier(dmlMatch[2]),
            dmlMatch[3] ? unquoteIdentifier(dmlMatch[3]) : undefined,
        );
    }

    // 2. FROM / JOIN / 逗号派生表与普通表
    let activeJoinContext: JoinOnContext | undefined;

    while ((fromMatch = fromKeywordRegex.exec(flattened)) !== null) {
        const segStart = fromMatch.index;
        fromTerminator.lastIndex = segStart + fromMatch[0].length;
        const endMatch = fromTerminator.exec(flattened);
        const segEnd = endMatch ? endMatch.index : flattened.length;
        const segment = flattened.slice(segStart, segEnd);

        const segEntries: Array<{ index: number; isJoin: boolean; ref: ScopedTableRef }> = [];
        const clauseRegex = /\b(?:FROM|(?:LEFT|RIGHT|FULL|INNER|CROSS|NATURAL|STRAIGHT|SEMI|ANTI|ANY|ALL|ASOF|GLOBAL)?\s*(?:OUTER\s+)?JOIN)\b|,/gi;
        let clauseMatch: RegExpExecArray | null;

        while ((clauseMatch = clauseRegex.exec(segment)) !== null) {
            const isJoin = /JOIN/i.test(clauseMatch[0]);
            const afterKeywordOffset = segStart + clauseMatch.index + clauseMatch[0].length;
            const firstTokenPos = skipWhitespace(flattened, afterKeywordOffset);
            if (firstTokenPos >= segEnd) continue;

            const globalPos = scopeStart + firstTokenPos;
            if (flattened[firstTokenPos] === '(') {
                const span = matchByOpen.get(globalPos);
                if (!span) continue;
                const afterClose = skipWhitespace(flattened, span.closeIndex - scopeStart + 1);
                let alias: string | undefined;
                if (afterClose < segEnd) {
                    const asCheck = /^AS\b\s*/i.exec(flattened.slice(afterClose, segEnd));
                    const aliasRead = readIdentifierAt(flattened, afterClose + (asCheck ? asCheck[0].length : 0));
                    if (aliasRead && !SQL_ALIAS_RESERVED_WORDS.has(aliasRead.value.toUpperCase())) {
                        alias = aliasRead.value;
                    }
                }

                const subProjection = extractSelectProjection(masked, span.openIndex + 1, span.closeIndex, spans);
                const subSources = parseSourcesInScope(
                    masked,
                    span.openIndex + 1,
                    span.closeIndex,
                    spans,
                    matchByOpen,
                    cteMap,
                ).sources;
                const subRef: ScopedTableRef = {
                    kind: 'subquery',
                    tableName: alias ?? '__subquery',
                    alias,
                    projectedColumns: subProjection.projectedColumns,
                    hasWildcard: subProjection.hasWildcard,
                    wildcardAliases: subProjection.wildcardAliases,
                    innerSources: subSources,
                    scopeStart,
                    scopeEnd,
                };
                sources.push(subRef);
                segEntries.push({ index: clauseMatch.index, isJoin, ref: subRef });
                continue;
            }

            const slice = flattened.slice(firstTokenPos, segEnd);
            const relMatch = /^(?:(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)\.)?(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)(?:\s+(?:AS\s+)?(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+))?/i.exec(
                slice,
            );
            if (!relMatch) continue;
            // 若匹配到的标识符紧跟 '.'（说明正在输入 `db.`），不将其误判为表名
            if (!relMatch[1] && slice[relMatch[0].length] === '.') {
                continue;
            }

            const added = addTableOrCte(
                relMatch[1] ? unquoteIdentifier(relMatch[1]) : undefined,
                unquoteIdentifier(relMatch[2]),
                relMatch[3] ? unquoteIdentifier(relMatch[3]) : undefined,
            );
            if (added) {
                segEntries.push({ index: clauseMatch.index, isJoin, ref: added });
            }
        }

        // 检测光标是否正处于当前 FROM 片段末尾的 `JOIN ... ON ` 条件位置
        if (segEnd === flattened.length && segEntries.length >= 2) {
            const lastEntry = segEntries[segEntries.length - 1];
            if (lastEntry.isJoin) {
                const tailAfterLastJoin = segment.slice(lastEntry.index);
                const onMatch = /\bON\s+([^=<>!]*)$/i.exec(tailAfterLastJoin);
                if (onMatch && !/\b(?:WHERE|GROUP\s+BY|HAVING|ORDER\s+BY|LIMIT)\b/i.test(onMatch[1])) {
                    activeJoinContext = {
                        joinedSource: lastEntry.ref,
                        existingSources: segEntries.slice(0, -1).map((entry) => entry.ref),
                    };
                }
            }
        }
    }

    return { sources, activeJoinContext };
}

function parseCtes(
    masked: string,
    spans: ParenSpan[],
    matchByOpen: Map<number, ParenSpan>,
): { ctes: CteDefinition[]; mainScopeStart: number } {
    const withMatch = /^\s*WITH(?:\s+RECURSIVE)?\b/i.exec(masked);
    if (!withMatch) {
        return { ctes: [], mainScopeStart: 0 };
    }

    const ctes: CteDefinition[] = [];
    const cteMap = new Map<string, CteDefinition>();
    let cursor = withMatch.index + withMatch[0].length;

    while (cursor < masked.length) {
        const nameIdent = readIdentifierAt(masked, cursor);
        if (!nameIdent) break;
        cursor = skipWhitespace(masked, nameIdent.nextIndex);

        const explicitColumns: string[] = [];
        if (masked[cursor] === '(') {
            const colSpan = matchByOpen.get(cursor);
            if (!colSpan) break;
            const colText = masked.slice(colSpan.openIndex + 1, colSpan.closeIndex);
            colText.split(',').forEach((rawCol) => {
                const cleaned = unquoteIdentifier(rawCol);
                if (cleaned) explicitColumns.push(cleaned);
            });
            cursor = skipWhitespace(masked, colSpan.closeIndex + 1);
        }

        const asMatch = /^AS\b/i.exec(masked.slice(cursor));
        if (!asMatch) break;
        cursor = skipWhitespace(masked, cursor + asMatch[0].length);
        if (masked[cursor] !== '(') break;

        const bodySpan = matchByOpen.get(cursor);
        if (!bodySpan) break;

        const bodyStart = bodySpan.openIndex + 1;
        const bodyEnd = bodySpan.closeIndex;
        const projection = extractSelectProjection(masked, bodyStart, bodyEnd, spans);
        const bodySources = parseSourcesInScope(
            masked,
            bodyStart,
            bodyEnd,
            spans,
            matchByOpen,
            cteMap,
        ).sources;

        const cteDef: CteDefinition = {
            name: nameIdent.value,
            explicitColumns,
            projectedColumns: explicitColumns.length > 0
                ? explicitColumns.map((colName) => ({ name: colName }))
                : projection.projectedColumns,
            hasWildcard: explicitColumns.length === 0 && projection.hasWildcard,
            wildcardAliases: explicitColumns.length === 0 ? projection.wildcardAliases : [],
            sources: bodySources,
            bodyStart,
            bodyEnd,
        };
        ctes.push(cteDef);
        cteMap.set(cteDef.name.toLowerCase(), cteDef);

        cursor = skipWhitespace(masked, bodySpan.closeIndex + 1);
        if (masked[cursor] === ',') {
            cursor += 1;
            continue;
        }
        return { ctes, mainScopeStart: cursor };
    }

    return { ctes, mainScopeStart: 0 };
}

export function analyzeSqlScopes(statement: string, cursorOffset: number): SqlScopeAnalysis {
    const safeCursor = Math.max(0, Math.min(cursorOffset, statement.length));
    const masked = maskCommentsAndStrings(statement);
    const { spans, matchByOpen } = collectParenSpans(masked);
    const { ctes, mainScopeStart } = parseCtes(masked, spans, matchByOpen);

    // 找出包含光标的所有查询作用域（CTE 体 + 子查询括号 + 主查询），由外向内排列
    interface QueryScopeRange {
        start: number;
        end: number;
        visibleCtes: CteDefinition[];
    }

    const candidateScopes: QueryScopeRange[] = [];

    // 主查询作用域（若光标在某个 CTE 之后，所有 CTE 都可见；若在某个 CTE 内部，仅前面的 CTE 可见）
    const cteIndexAtCursor = ctes.findIndex((cte) => safeCursor >= cte.bodyStart && safeCursor <= cte.bodyEnd);
    if (cteIndexAtCursor !== -1) {
        const activeCte = ctes[cteIndexAtCursor];
        candidateScopes.push({
            start: activeCte.bodyStart,
            end: activeCte.bodyEnd,
            visibleCtes: ctes.slice(0, cteIndexAtCursor),
        });
    } else {
        candidateScopes.push({
            start: mainScopeStart,
            end: statement.length,
            visibleCtes: ctes,
        });
    }

    // 光标所在的所有子查询括号（按长度从大到小，即从外到内）
    const enclosingSubqueries = spans
        .filter((span) => span.isSubquery && safeCursor > span.openIndex && safeCursor <= span.closeIndex)
        .filter((span) => {
            if (cteIndexAtCursor !== -1) {
                return span.openIndex >= ctes[cteIndexAtCursor].bodyStart && span.closeIndex <= ctes[cteIndexAtCursor].bodyEnd;
            }
            return span.openIndex >= mainScopeStart;
        })
        .sort((a, b) => (b.closeIndex - b.openIndex) - (a.closeIndex - a.openIndex));

    const baseVisibleCtes = candidateScopes[0].visibleCtes;
    for (const sub of enclosingSubqueries) {
        candidateScopes.push({
            start: sub.openIndex + 1,
            end: sub.closeIndex,
            visibleCtes: baseVisibleCtes,
        });
    }

    const cteMap = new Map<string, CteDefinition>();
    baseVisibleCtes.forEach((cte) => cteMap.set(cte.name.toLowerCase(), cte));

    const innermost = candidateScopes[candidateScopes.length - 1];
    const innermostParsed = parseSourcesInScope(
        masked,
        innermost.start,
        Math.min(innermost.end, safeCursor === innermost.end ? innermost.end : innermost.end),
        spans,
        matchByOpen,
        cteMap,
    );

    // 针对 JOIN ON 仅看光标之前的切片，避免语句后半段干扰
    const joinContextParsed = safeCursor > innermost.start
        ? parseSourcesInScope(masked, innermost.start, safeCursor, spans, matchByOpen, cteMap)
        : undefined;

    const outerSources: ScopedTableRef[] = [];
    for (let i = 0; i < candidateScopes.length - 1; i += 1) {
        const outerScope = candidateScopes[i];
        const parsed = parseSourcesInScope(masked, outerScope.start, outerScope.end, spans, matchByOpen, cteMap);
        outerSources.push(...parsed.sources);
    }

    return {
        ctes: baseVisibleCtes,
        activeSources: innermostParsed.sources,
        outerSources,
        activeJoinContext: joinContextParsed?.activeJoinContext,
    };
}
