/**
 * SQL 补全上下文解析工具（引号/注释感知）
 */

import { SQL_ALIAS_RESERVED_WORDS } from './sqlCompletionConstants';

export interface CurrentStatement {
    text: string;
    textBeforeCursor: string;
    textAfterCursor: string;
}

export interface SqlSourceTable {
    databaseName?: string;
    tableName: string;
    alias?: string;
}

export type CursorLexState = 'code' | 'single_quote' | 'comment';

export interface ParameterTriggerMatch {
    triggerLength: number;
    prefix: string;
    hasOpenBracket: boolean;
    consumeClosingBracket: boolean;
}

export interface DotQualifierMatch {
    parts: string[];
    currentPrefix: string;
}

type LexMode = 'code' | 'single_quote' | 'double_quote' | 'backtick' | 'line_comment' | 'block_comment';

function scanSql(
    text: string,
    onChar?: (index: number, ch: string, mode: LexMode) => void,
): LexMode {
    let mode: LexMode = 'code';

    for (let i = 0; i < text.length; i += 1) {
        const ch = text[i];
        const next = i + 1 < text.length ? text[i + 1] : '';

        if (mode === 'line_comment') {
            onChar?.(i, ch, mode);
            if (ch === '\n') {
                mode = 'code';
            }
            continue;
        }

        if (mode === 'block_comment') {
            onChar?.(i, ch, mode);
            if (ch === '*' && next === '/') {
                onChar?.(i + 1, next, mode);
                i += 1;
                mode = 'code';
            }
            continue;
        }

        if (mode === 'single_quote') {
            onChar?.(i, ch, mode);
            if (ch === '\\' && next) {
                onChar?.(i + 1, next, mode);
                i += 1;
            } else if (ch === '\'' && next === '\'') {
                onChar?.(i + 1, next, mode);
                i += 1;
            } else if (ch === '\'') {
                mode = 'code';
            }
            continue;
        }

        if (mode === 'double_quote') {
            onChar?.(i, ch, mode);
            if (ch === '\\' && next) {
                onChar?.(i + 1, next, mode);
                i += 1;
            } else if (ch === '"' && next === '"') {
                onChar?.(i + 1, next, mode);
                i += 1;
            } else if (ch === '"') {
                mode = 'code';
            }
            continue;
        }

        if (mode === 'backtick') {
            onChar?.(i, ch, mode);
            if (ch === '`' && next === '`') {
                onChar?.(i + 1, next, mode);
                i += 1;
            } else if (ch === '`') {
                mode = 'code';
            }
            continue;
        }

        // mode === 'code'
        if (ch === '-' && next === '-') {
            mode = 'line_comment';
            onChar?.(i, ch, mode);
            onChar?.(i + 1, next, mode);
            i += 1;
            continue;
        }
        if (ch === '/' && next === '*') {
            mode = 'block_comment';
            onChar?.(i, ch, mode);
            onChar?.(i + 1, next, mode);
            i += 1;
            continue;
        }
        if (ch === '\'') {
            mode = 'single_quote';
            onChar?.(i, ch, mode);
            continue;
        }
        if (ch === '"') {
            mode = 'double_quote';
            onChar?.(i, ch, mode);
            continue;
        }
        if (ch === '`') {
            mode = 'backtick';
            onChar?.(i, ch, mode);
            continue;
        }

        onChar?.(i, ch, mode);
    }

    return mode;
}

/**
 * 截取光标所在的单条 SQL 语句，跳过引号与注释中的分号。
 */
export function getCurrentStatement(fullText: string, cursorOffset: number): CurrentStatement {
    const safeOffset = Math.max(0, Math.min(cursorOffset, fullText.length));
    const semicolonPositions: number[] = [];

    scanSql(fullText, (index, ch, mode) => {
        if (mode === 'code' && ch === ';') {
            semicolonPositions.push(index);
        }
    });

    let statementStart = 0;
    let statementEnd = fullText.length;

    for (const pos of semicolonPositions) {
        if (pos < safeOffset) {
            statementStart = pos + 1;
        } else {
            statementEnd = pos;
            break;
        }
    }

    return {
        text: fullText.slice(statementStart, statementEnd),
        textBeforeCursor: fullText.slice(statementStart, safeOffset),
        textAfterCursor: fullText.slice(safeOffset, statementEnd),
    };
}

/**
 * 判断光标当前是否处于注释、单引号字面量或普通 SQL 代码中。
 */
export function getCursorLexState(textBeforeCursor: string): CursorLexState {
    const mode = scanSql(textBeforeCursor);
    if (mode === 'line_comment' || mode === 'block_comment') {
        return 'comment';
    }
    if (mode === 'single_quote') {
        return 'single_quote';
    }
    return 'code';
}

/**
 * 检测离线任务参数触发词 `^` 或 `^[prefix`（兼容右侧已有闭合 `]`）。
 */
export function parseParameterTrigger(
    textBeforeCursor: string,
    textAfterCursor: string,
): ParameterTriggerMatch | null {
    const match = /\^(\[)?([a-zA-Z0-9_]*)$/.exec(textBeforeCursor);
    if (!match) {
        return null;
    }
    const hasOpenBracket = Boolean(match[1]);
    return {
        triggerLength: match[0].length,
        prefix: match[2] ?? '',
        hasOpenBracket,
        consumeClosingBracket: hasOpenBracket && textAfterCursor.startsWith(']'),
    };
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

/**
 * 解析光标前连续的 `a.b.` 或 `a.b.prefix` 限定符链路。
 */
export function parseDotQualifier(textBeforeCursor: string): DotQualifierMatch | null {
    const match = /((?:(?:`[^`]*`|"[^"]*"|[a-zA-Z0-9_$]+)\.)+)(`[^`]*`|"[^"]*"|[a-zA-Z0-9_$]*)$/.exec(
        textBeforeCursor,
    );
    if (!match) {
        return null;
    }

    const matchStart = match.index;
    if (matchStart > 0 && /[a-zA-Z0-9_$]/.test(textBeforeCursor[matchStart - 1])) {
        return null;
    }

    const prefixChain = match[1].slice(0, -1); // 去掉最后一个 '.'
    const parts = prefixChain.split('.').map(unquoteIdentifier).filter(Boolean);
    if (parts.length === 0) {
        return null;
    }
    if (parts.length === 1 && /^\d+$/.test(parts[0])) {
        return null;
    }

    return {
        parts,
        currentPrefix: unquoteIdentifier(match[2] ?? ''),
    };
}

/**
 * 将注释和单引号字符串替换为等长空格，保留关键词位置偏移。
 */
export function maskCommentsAndStrings(sql: string): string {
    const chars = Array.from(sql);
    scanSql(sql, (index, ch, mode) => {
        if (mode === 'line_comment' || mode === 'block_comment' || mode === 'single_quote') {
            chars[index] = ch === '\n' ? '\n' : ' ';
        }
    });
    return chars.join('');
}

/**
 * 从当前语句中提取源表与别名映射（跳过注释和字符串）。
 */
export function parseSqlSourceTables(statement: string): SqlSourceTable[] {
    const masked = maskCommentsAndStrings(statement);
    const sourceTables: SqlSourceTable[] = [];
    const sourceKeys = new Set<string>();

    const addSource = (rawDb: string | undefined, rawTable: string, rawAlias: string | undefined) => {
        const tableName = unquoteIdentifier(rawTable);
        if (!tableName || SQL_ALIAS_RESERVED_WORDS.has(tableName.toUpperCase())) {
            return;
        }
        const databaseName = rawDb ? unquoteIdentifier(rawDb) : undefined;
        const cleanedAlias = rawAlias ? unquoteIdentifier(rawAlias) : undefined;
        const alias = cleanedAlias && !SQL_ALIAS_RESERVED_WORDS.has(cleanedAlias.toUpperCase())
            ? cleanedAlias
            : undefined;
        const sourceKey = `${databaseName?.toLowerCase() || ''}:${tableName.toLowerCase()}:${alias?.toLowerCase() || ''}`;
        if (sourceKeys.has(sourceKey)) {
            return;
        }
        sourceKeys.add(sourceKey);
        sourceTables.push({
            databaseName,
            tableName,
            alias,
        });
    };

    // 1. UPDATE / INSERT INTO / INSERT OVERWRITE TABLE 目标表
    const dmlRegex = /\b(?:UPDATE|INTO(?:\s+TABLE)?|OVERWRITE\s+TABLE)\s+(?:(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)\.)?(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)(?:\s+(?:AS\s+)?(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+))?/gi;
    let match: RegExpExecArray | null;
    while ((match = dmlRegex.exec(masked)) !== null) {
        addSource(match[1], match[2], match[3]);
    }

    // 2. FROM / JOIN / 逗号分隔的源表（限定在 FROM 子句片段中，避免把 SELECT a, b 误判为表）
    const fromClauseTerminator = /\b(?:WHERE|PREWHERE|GROUP\s+BY|HAVING|QUALIFY|ORDER\s+BY|DISTRIBUTE\s+BY|CLUSTER\s+BY|SORT\s+BY|LIMIT|OFFSET|UNION|INTERSECT|EXCEPT|SET|VALUES|WINDOW)\b|[;)]/gi;
    const fromKeywordRegex = /\bFROM\b/gi;
    let fromMatch: RegExpExecArray | null;

    while ((fromMatch = fromKeywordRegex.exec(masked)) !== null) {
        const segmentStart = fromMatch.index;
        fromClauseTerminator.lastIndex = segmentStart + fromMatch[0].length;
        const endMatch = fromClauseTerminator.exec(masked);
        const segmentEnd = endMatch ? endMatch.index : masked.length;
        const fromSegment = masked.slice(segmentStart, segmentEnd);

        const relationRegex = /(?:\bFROM\b|\bJOIN\b|,)\s+(?:(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)\.)?(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+)(?:\s+(?:AS\s+)?(`[^`]+`|"[^"]+"|[a-zA-Z0-9_$]+))?/gi;
        let relMatch: RegExpExecArray | null;
        while ((relMatch = relationRegex.exec(fromSegment)) !== null) {
            addSource(relMatch[1], relMatch[2], relMatch[3]);
        }
    }

    return sourceTables;
}

export function isSelectListContext(statement: string, textBeforeCursor: string): boolean {
    const maskedStatement = maskCommentsAndStrings(statement);
    const selectMatch = /^\s*SELECT\b/i.exec(maskedStatement);
    const fromMatch = /\bFROM\b/i.exec(maskedStatement);
    if (!selectMatch || !fromMatch) {
        return false;
    }

    const cursorIndex = textBeforeCursor.length;
    return cursorIndex >= selectMatch[0].length && cursorIndex <= fromMatch.index;
}

export function isExpressionClauseContext(textBeforeCursor: string): boolean {
    const maskedBefore = maskCommentsAndStrings(textBeforeCursor);
    return (
        /\b(WHERE|PREWHERE|AND|OR|ON|HAVING|QUALIFY|SET)\s+(?:[a-zA-Z0-9_$,\s()=<>!+\-*/]*?)$/i.test(maskedBefore) &&
        /(?:\b(WHERE|PREWHERE|AND|OR|ON|HAVING|QUALIFY|SET)\s+|[,=<>!(+\-*/]\s*)[a-zA-Z0-9_$]*$/i.test(maskedBefore)
    ) || /\b(GROUP\s+BY|ORDER\s+BY|DISTRIBUTE\s+BY|CLUSTER\s+BY|SORT\s+BY)\s+(?:[a-zA-Z0-9_$,\s]*,\s*)?[a-zA-Z0-9_$]*$/i.test(maskedBefore);
}

const CREATE_MODIFIERS_PATTERN = '(?:OR\\s+REPLACE\\s+)?(?:(?:EXTERNAL|TEMPORARY|TEMP|GLOBAL\\s+TEMPORARY|LOCAL\\s+TEMPORARY)\\s+)*';
const DROP_MODIFIERS_PATTERN = '(?:(?:TEMPORARY|TEMP)\\s+)*';
const RELATION_OBJECT_PATTERN = '(?:TABLE|VIEW|MATERIALIZED\\s+VIEW)';
const DDL_OBJECT_PATTERN = '(?:TABLE|VIEW|MATERIALIZED\\s+VIEW|DATABASE|SCHEMA)';

const CREATE_IF_NOT_REGEX = new RegExp(
    `\\bCREATE\\s+${CREATE_MODIFIERS_PATTERN}${DDL_OBJECT_PATTERN}\\s+IF\\s+NOT\\s+[a-zA-Z0-9_$]*$`,
    'i',
);
const CREATE_IF_REGEX = new RegExp(
    `\\bCREATE\\s+${CREATE_MODIFIERS_PATTERN}${DDL_OBJECT_PATTERN}\\s+IF\\s+[a-zA-Z0-9_$]*$`,
    'i',
);
const CREATE_START_REGEX = new RegExp(
    `\\bCREATE\\s+${CREATE_MODIFIERS_PATTERN}${DDL_OBJECT_PATTERN}\\s+[a-zA-Z0-9_$]*$`,
    'i',
);
const DROP_IF_REGEX = new RegExp(
    `\\bDROP\\s+${DROP_MODIFIERS_PATTERN}${DDL_OBJECT_PATTERN}\\s+IF\\s+[a-zA-Z0-9_$]*$`,
    'i',
);
const DROP_START_REGEX = new RegExp(
    `\\bDROP\\s+${DROP_MODIFIERS_PATTERN}${DDL_OBJECT_PATTERN}\\s+[a-zA-Z0-9_$]*$`,
    'i',
);
const CREATE_RELATION_TARGET_REGEX = new RegExp(
    `\\bCREATE\\s+${CREATE_MODIFIERS_PATTERN}${RELATION_OBJECT_PATTERN}\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?[a-zA-Z0-9_$]*$`,
    'i',
);
const DROP_RELATION_TARGET_REGEX = new RegExp(
    `\\bDROP\\s+${DROP_MODIFIERS_PATTERN}${RELATION_OBJECT_PATTERN}\\s+(?:IF\\s+EXISTS\\s+)?[a-zA-Z0-9_$]*$`,
    'i',
);

export function getDdlClauseKeywords(textBeforeCursor: string): string[] {
    const maskedBefore = maskCommentsAndStrings(textBeforeCursor);
    if (CREATE_IF_NOT_REGEX.test(maskedBefore)) {
        return ['EXISTS'];
    }
    if (CREATE_IF_REGEX.test(maskedBefore)) {
        return ['NOT EXISTS', 'NOT'];
    }
    if (CREATE_START_REGEX.test(maskedBefore)) {
        return ['IF NOT EXISTS', 'IF'];
    }
    if (DROP_IF_REGEX.test(maskedBefore)) {
        return ['EXISTS'];
    }
    if (DROP_START_REGEX.test(maskedBefore)) {
        return ['IF EXISTS', 'IF'];
    }
    return [];
}

export function isDdlExistenceContinuation(textBeforeCursor: string): boolean {
    const maskedBefore = maskCommentsAndStrings(textBeforeCursor);
    return (
        CREATE_IF_NOT_REGEX.test(maskedBefore)
        || CREATE_IF_REGEX.test(maskedBefore)
        || DROP_IF_REGEX.test(maskedBefore)
    );
}

export function isCreateRelationContext(textBeforeCursor: string): boolean {
    const maskedBefore = maskCommentsAndStrings(textBeforeCursor);
    return CREATE_RELATION_TARGET_REGEX.test(maskedBefore);
}

export function isRelationContext(textBeforeCursor: string): boolean {
    const maskedBefore = maskCommentsAndStrings(textBeforeCursor);
    if (
        /\b(?:FROM|JOIN|INTO(?:\s+TABLE)?|OVERWRITE\s+TABLE|UPDATE|TABLE|DESCRIBE(?:\s+FORMATTED)?|DESC|TRUNCATE)\s+[a-zA-Z0-9_$]*$/i.test(maskedBefore)
        || DROP_RELATION_TARGET_REGEX.test(maskedBefore)
    ) {
        return true;
    }
    // 处理 FROM table1, [table2] 逗号连接场景
    const lastFromIndex = maskedBefore.search(/\bFROM\b(?![\s\S]*\bFROM\b)/i);
    if (lastFromIndex !== -1) {
        const afterFrom = maskedBefore.slice(lastFromIndex);
        if (!/\b(?:WHERE|PREWHERE|GROUP\s+BY|HAVING|ORDER\s+BY|LIMIT|SET|VALUES|SELECT)\b/i.test(afterFrom)) {
            return /,\s*[a-zA-Z0-9_$]*$/.test(afterFrom);
        }
    }
    return false;
}

export function isDatabaseContext(textBeforeCursor: string): boolean {
    const maskedBefore = maskCommentsAndStrings(textBeforeCursor);
    return /\b(?:(?:USE|DATABASE|SCHEMA|SHOW\s+TABLES\s+(?:IN|FROM))\s+|(?:CREATE|DROP)\s+(?:DATABASE|SCHEMA)\s+(?:IF\s+(?:NOT\s+)?EXISTS\s+)?)[a-zA-Z0-9_$]*$/i.test(maskedBefore);
}
