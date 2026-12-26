export type HighRiskSqlKind = 'DROP' | 'TRUNCATE' | 'DELETE_NO_WHERE' | 'UPDATE_NO_WHERE';

export interface HighRiskSqlMatch {
    kind: HighRiskSqlKind;
    label: string;
    summary: string;
}

interface StatementSpan {
    rawStart: number;
    rawEnd: number;
    text: string;
}

const DDL_LEADING_KEYWORDS = new Set(['CREATE', 'DROP', 'ALTER', 'TRUNCATE', 'RENAME', 'COMMENT']);

function isIdentifierStart(ch: string): boolean {
    return (ch >= 'a' && ch <= 'z')
        || (ch >= 'A' && ch <= 'Z')
        || ch === '_'
        || ch.charCodeAt(0) >= 0x80;
}

function isIdentifierPart(ch: string): boolean {
    return isIdentifierStart(ch) || (ch >= '0' && ch <= '9') || ch === '$';
}

function isDigit(ch: string): boolean {
    return ch >= '0' && ch <= '9';
}

function dollarDelimiter(text: string, start: number): string | null {
    let i = start + 1;
    if (i < text.length && isIdentifierStart(text[i])) {
        do {
            i += 1;
        } while (i < text.length && (isIdentifierStart(text[i]) || isDigit(text[i])));
    }
    return i < text.length && text[i] === '$' ? text.slice(start, i + 1) : null;
}

function skipDollarQuoted(text: string, start: number): number | null {
    if (start > 0 && isIdentifierPart(text[start - 1])) {
        return null;
    }
    const delimiter = dollarDelimiter(text, start);
    if (!delimiter) {
        return null;
    }
    const end = text.indexOf(delimiter, start + delimiter.length);
    return end < 0 ? text.length : end + delimiter.length;
}

function isHashComment(dataSourceType: string | undefined, next: string): boolean {
    const upperType = dataSourceType?.trim().toUpperCase();
    if (upperType === 'POSTGRESQL') {
        return false;
    }
    if (upperType === 'MYSQL') {
        return true;
    }
    // Without an explicit dialect, avoid misclassifying PostgreSQL JSON operators (#>, #>>, #-)
    return next !== '>' && next !== '-';
}

function skipQuoted(text: string, start: number, quote: string, backslashEscape: boolean): number {
    let i = start + 1;
    while (i < text.length) {
        const ch = text[i];
        i += 1;
        if (ch === '\\' && backslashEscape) {
            if (i < text.length) i += 1;
        } else if (ch === quote) {
            if (i < text.length && text[i] === quote) {
                i += 1;
            } else {
                return i;
            }
        }
    }
    return text.length;
}

/**
 * 提取光标所在的单条 SQL 语句：
 * - 跳过字符串字面量（含 PostgreSQL $tag$...$tag$）、注释与 PG #>/#>> 中的 `;`
 * - 光标停在末尾空行时回退到最后一条非空语句，不会把整篇编辑器 SQL 全发出去
 */
export function extractStatementAtCursor(
    fullText: string,
    cursorOffset: number,
    dataSourceType?: string,
): string {
    const safeOffset = Math.max(0, Math.min(cursorOffset, fullText.length));
    const upperType = dataSourceType?.trim().toUpperCase();
    const isPostgres = upperType === 'POSTGRESQL';
    const spans: StatementSpan[] = [];

    let segmentStart = 0;
    let hasCodeToken = false;
    let i = 0;

    const pushSegment = (segmentEnd: number) => {
        if (hasCodeToken) {
            const text = fullText.slice(segmentStart, segmentEnd).trim();
            if (text) {
                spans.push({ rawStart: segmentStart, rawEnd: segmentEnd, text });
            }
        }
    };

    while (i < fullText.length) {
        const ch = fullText[i];
        const next = i + 1 < fullText.length ? fullText[i + 1] : '';

        if (ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r') {
            i += 1;
            continue;
        }
        if ((ch === '-' && next === '-') || (ch === '#' && isHashComment(dataSourceType, next))) {
            i += ch === '#' ? 1 : 2;
            while (i < fullText.length && fullText[i] !== '\n' && fullText[i] !== '\r') {
                i += 1;
            }
            continue;
        }
        if (ch === '/' && next === '*') {
            i += 2;
            while (i < fullText.length) {
                if (fullText[i] === '*' && fullText[i + 1] === '/') {
                    i += 2;
                    break;
                }
                i += 1;
            }
            continue;
        }
        if (ch === ';') {
            pushSegment(i);
            segmentStart = i + 1;
            hasCodeToken = false;
            i += 1;
            continue;
        }

        hasCodeToken = true;
        if (ch === '\'' || ch === '"' || (ch === '`' && !isPostgres)) {
            const backslashEscape = !isPostgres && ch !== '`';
            i = skipQuoted(fullText, i, ch, backslashEscape);
        } else if (ch === '$') {
            const nextPos = skipDollarQuoted(fullText, i);
            i = nextPos ?? i + 1;
        } else {
            i += 1;
        }
    }

    pushSegment(fullText.length);

    if (spans.length === 0) {
        return '';
    }

    const exact = spans.find((span) => safeOffset >= span.rawStart && safeOffset <= span.rawEnd);
    if (exact) {
        return exact.text;
    }

    for (let idx = spans.length - 1; idx >= 0; idx -= 1) {
        if (spans[idx].rawEnd < safeOffset) {
            return spans[idx].text;
        }
    }

    return spans[0].text;
}

interface CollectedKeywords {
    topLevelKeywords: string[];
    withMainVerb: string | null;
    withMainVerbIndex: number;
    nestedCteRisk: 'DELETE_NO_WHERE' | 'UPDATE_NO_WHERE' | null;
}

function collectSqlKeywords(sql: string, dataSourceType?: string): CollectedKeywords {
    const topLevelKeywords: string[] = [];
    const upperType = dataSourceType?.trim().toUpperCase();
    const isPostgres = upperType === 'POSTGRESQL';
    let parenDepth = 0;
    let lastTopLevelKeyword: string | null = null;
    let inCteBody = false;
    let cteLeadingKeyword: string | null = null;
    let cteSawWhere = false;
    let awaitingPostCteToken = false;
    let withMainVerb: string | null = null;
    let withMainVerbIndex = -1;
    let nestedCteRisk: 'DELETE_NO_WHERE' | 'UPDATE_NO_WHERE' | null = null;
    let i = 0;

    while (i < sql.length) {
        const ch = sql[i];
        const next = i + 1 < sql.length ? sql[i + 1] : '';

        if (ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r') {
            i += 1;
            continue;
        }
        if ((ch === '-' && next === '-') || (ch === '#' && isHashComment(dataSourceType, next))) {
            i += ch === '#' ? 1 : 2;
            while (i < sql.length && sql[i] !== '\n' && sql[i] !== '\r') {
                i += 1;
            }
            continue;
        }
        if (ch === '/' && next === '*') {
            i += 2;
            while (i < sql.length) {
                if (sql[i] === '*' && sql[i + 1] === '/') {
                    i += 2;
                    break;
                }
                i += 1;
            }
            continue;
        }
        if (ch === '\'' || ch === '"' || (ch === '`' && !isPostgres)) {
            const backslashEscape = !isPostgres && ch !== '`';
            i = skipQuoted(sql, i, ch, backslashEscape);
            continue;
        }
        if (ch === '$') {
            const nextPos = skipDollarQuoted(sql, i);
            if (nextPos !== null) {
                i = nextPos;
                continue;
            }
        }
        if (ch === '(') {
            if (
                parenDepth === 0
                && topLevelKeywords[0] === 'WITH'
                && withMainVerb === null
                && (lastTopLevelKeyword === 'AS' || lastTopLevelKeyword === 'MATERIALIZED')
            ) {
                inCteBody = true;
                cteLeadingKeyword = null;
                cteSawWhere = false;
            }
            parenDepth += 1;
            i += 1;
            continue;
        }
        if (ch === ')') {
            if (parenDepth > 0) {
                parenDepth -= 1;
                if (parenDepth === 0 && inCteBody) {
                    if (nestedCteRisk === null && !cteSawWhere) {
                        if (cteLeadingKeyword === 'DELETE') {
                            nestedCteRisk = 'DELETE_NO_WHERE';
                        } else if (cteLeadingKeyword === 'UPDATE') {
                            nestedCteRisk = 'UPDATE_NO_WHERE';
                        }
                    }
                    inCteBody = false;
                    awaitingPostCteToken = true;
                }
            }
            i += 1;
            continue;
        }
        if (ch === ',') {
            if (parenDepth === 0 && awaitingPostCteToken) {
                awaitingPostCteToken = false;
            }
            i += 1;
            continue;
        }
        if (isIdentifierStart(ch)) {
            const start = i;
            i += 1;
            while (i < sql.length && isIdentifierPart(sql[i])) {
                i += 1;
            }
            const word = sql.slice(start, i).toUpperCase();
            if (parenDepth === 0) {
                if (awaitingPostCteToken && withMainVerb === null) {
                    withMainVerb = word;
                    withMainVerbIndex = topLevelKeywords.length;
                    awaitingPostCteToken = false;
                }
                topLevelKeywords.push(word);
                lastTopLevelKeyword = word;
            } else if (parenDepth === 1 && inCteBody) {
                if (cteLeadingKeyword === null) {
                    cteLeadingKeyword = word;
                } else if (word === 'WHERE') {
                    cteSawWhere = true;
                }
            }
            continue;
        }
        i += 1;
    }

    return { topLevelKeywords, withMainVerb, withMainVerbIndex, nestedCteRisk };
}

/**
 * 识别需要弹窗二次确认的高危 SQL（DROP / TRUNCATE / 无 WHERE 的 DELETE 或 UPDATE，含 WITH CTE 前导）。
 */
export function detectHighRiskSql(sql: string, dataSourceType?: string): HighRiskSqlMatch | null {
    const { topLevelKeywords: tokens, withMainVerb, withMainVerbIndex, nestedCteRisk } = collectSqlKeywords(sql, dataSourceType);
    if (tokens.length === 0) {
        return null;
    }
    const leading = tokens[0];
    if (leading === 'DROP') {
        return {
            kind: 'DROP',
            label: 'DROP 删除对象语句',
            summary: '该语句将永久删除数据库对象，执行后不可撤销。',
        };
    }
    if (leading === 'TRUNCATE') {
        return {
            kind: 'TRUNCATE',
            label: 'TRUNCATE 清空表语句',
            summary: '该语句将清空整张表的数据，执行后不可撤销。',
        };
    }
    if (leading === 'DELETE' && !tokens.includes('WHERE')) {
        return {
            kind: 'DELETE_NO_WHERE',
            label: '无 WHERE 条件的 DELETE 语句',
            summary: '未检测到 WHERE 过滤条件，将删除目标表中的全部数据。',
        };
    }
    if (leading === 'UPDATE' && !tokens.includes('WHERE')) {
        return {
            kind: 'UPDATE_NO_WHERE',
            label: '无 WHERE 条件的 UPDATE 语句',
            summary: '未检测到 WHERE 过滤条件，将更新目标表中的全部数据。',
        };
    }
    if (leading === 'WITH') {
        if (withMainVerb === 'DELETE' && tokens.indexOf('WHERE', withMainVerbIndex + 1) === -1) {
            return {
                kind: 'DELETE_NO_WHERE',
                label: '无 WHERE 条件的 DELETE 语句',
                summary: '未检测到 WHERE 过滤条件，将删除目标表中的全部数据。',
            };
        }
        if (withMainVerb === 'UPDATE' && tokens.indexOf('WHERE', withMainVerbIndex + 1) === -1) {
            return {
                kind: 'UPDATE_NO_WHERE',
                label: '无 WHERE 条件的 UPDATE 语句',
                summary: '未检测到 WHERE 过滤条件，将更新目标表中的全部数据。',
            };
        }
        if (nestedCteRisk === 'DELETE_NO_WHERE') {
            return {
                kind: 'DELETE_NO_WHERE',
                label: '无 WHERE 条件的 DELETE 语句',
                summary: '未检测到 WHERE 过滤条件，将删除目标表中的全部数据。',
            };
        }
        if (nestedCteRisk === 'UPDATE_NO_WHERE') {
            return {
                kind: 'UPDATE_NO_WHERE',
                label: '无 WHERE 条件的 UPDATE 语句',
                summary: '未检测到 WHERE 过滤条件，将更新目标表中的全部数据。',
            };
        }
    }
    return null;
}

/**
 * 判断语句是否为可能变更库/表结构的 DDL，用于在执行成功后自动失效元数据缓存。
 */
export function isDdlSql(sql: string, dataSourceType?: string): boolean {
    const { topLevelKeywords: tokens } = collectSqlKeywords(sql, dataSourceType);
    return tokens.length > 0 && DDL_LEADING_KEYWORDS.has(tokens[0]);
}
