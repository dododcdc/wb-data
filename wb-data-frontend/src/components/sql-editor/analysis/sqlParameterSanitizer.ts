/**
 * 将未加引号的离线任务参数 `^[param_name]` 等长替换为合法 SQL 标识符，
 * 保持行号与列偏移完全不变，以便 AST 解析与语法错误定位精确映射回原 SQL。
 */

type ScanMode = 'code' | 'single_quote' | 'double_quote' | 'backtick' | 'line_comment' | 'block_comment';

function buildEqualLengthIdentifier(length: number): string {
    if (length <= 0) return '';
    if (length === 1) return 'p';
    if (length === 2) return 'p_';
    if (length === 3) return 'p_1';
    return `__p${'_'.repeat(length - 3)}`;
}

export function sanitizeSqlParametersForParser(sql: string): string {
    if (!sql || !sql.includes('^[')) {
        return sql;
    }

    const output: string[] = [];
    let mode: ScanMode = 'code';

    for (let i = 0; i < sql.length; i += 1) {
        const ch = sql[i];
        const next = i + 1 < sql.length ? sql[i + 1] : '';

        if (mode === 'line_comment') {
            output.push(ch);
            if (ch === '\n') mode = 'code';
            continue;
        }

        if (mode === 'block_comment') {
            output.push(ch);
            if (ch === '*' && next === '/') {
                output.push(next);
                i += 1;
                mode = 'code';
            }
            continue;
        }

        if (mode === 'single_quote') {
            output.push(ch);
            if (ch === '\\' && next) {
                output.push(next);
                i += 1;
            } else if (ch === '\'' && next === '\'') {
                output.push(next);
                i += 1;
            } else if (ch === '\'') {
                mode = 'code';
            }
            continue;
        }

        if (mode === 'double_quote') {
            output.push(ch);
            if (ch === '\\' && next) {
                output.push(next);
                i += 1;
            } else if (ch === '"' && next === '"') {
                output.push(next);
                i += 1;
            } else if (ch === '"') {
                mode = 'code';
            }
            continue;
        }

        if (mode === 'backtick') {
            output.push(ch);
            if (ch === '`' && next === '`') {
                output.push(next);
                i += 1;
            } else if (ch === '`') {
                mode = 'code';
            }
            continue;
        }

        // mode === 'code'
        if (ch === '-' && next === '-') {
            mode = 'line_comment';
            output.push(ch, next);
            i += 1;
            continue;
        }
        if (ch === '/' && next === '*') {
            mode = 'block_comment';
            output.push(ch, next);
            i += 1;
            continue;
        }
        if (ch === '\'') {
            mode = 'single_quote';
            output.push(ch);
            continue;
        }
        if (ch === '"') {
            mode = 'double_quote';
            output.push(ch);
            continue;
        }
        if (ch === '`') {
            mode = 'backtick';
            output.push(ch);
            continue;
        }

        if (ch === '^' && next === '[') {
            const closeIdx = sql.indexOf(']', i + 2);
            if (closeIdx !== -1) {
                const paramBody = sql.slice(i + 2, closeIdx);
                if (/^[a-zA-Z0-9_]+$/.test(paramBody)) {
                    const tokenLen = closeIdx - i + 1;
                    output.push(buildEqualLengthIdentifier(tokenLen));
                    i = closeIdx;
                    continue;
                }
            }
        }

        output.push(ch);
    }

    return output.join('');
}
