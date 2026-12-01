/**
 * 基于 dt-sql-parser (ANTLR4 + antlr4-c3) 的 SQL 语法校验与上下文建议内核
 */

import { HiveSQL, MySQL, PostgreSQL, TrinoSQL, type Suggestions } from 'dt-sql-parser';
import { supportsStrictSyntaxDiagnostics, type SqlAnalysisDialect } from './sqlDialect';
import { sanitizeSqlParametersForParser } from './sqlParameterSanitizer';

export interface SqlSyntaxError {
    startLine: number;
    startColumn: number;
    endLine: number;
    endColumn: number;
    message: string;
}

export interface SqlParserSuggestion {
    entityTypes: string[];
    keywords: string[];
}

const MAX_SYNTAX_ERRORS = 20;

type SupportedParser = MySQL | PostgreSQL | HiveSQL | TrinoSQL;
const parserInstances = new Map<string, SupportedParser>();

function getParserInstance(dialect: SqlAnalysisDialect): SupportedParser {
    const key = dialect === 'clickhouse' || dialect === 'generic' ? 'trino' : dialect;
    const existing = parserInstances.get(key);
    if (existing) {
        return existing;
    }

    let instance: SupportedParser;
    switch (key) {
        case 'mysql':
            instance = new MySQL();
            break;
        case 'postgresql':
            instance = new PostgreSQL();
            break;
        case 'hive':
            instance = new HiveSQL();
            break;
        default:
            instance = new TrinoSQL();
            break;
    }
    instance.locale = 'zh_CN';
    parserInstances.set(key, instance);
    return instance;
}

export function validateSqlWithParser(sql: string, dialect: SqlAnalysisDialect): SqlSyntaxError[] {
    if (!supportsStrictSyntaxDiagnostics(dialect) || !sql.trim()) {
        return [];
    }

    try {
        const parser = getParserInstance(dialect);
        const sanitized = sanitizeSqlParametersForParser(sql);
        const errors = parser.validate(sanitized);
        if (!Array.isArray(errors) || errors.length === 0) {
            return [];
        }

        return errors.slice(0, MAX_SYNTAX_ERRORS).map((err) => {
            const startLine = Math.max(1, err.startLine || 1);
            const endLine = Math.max(startLine, err.endLine || startLine);
            const startColumn = Math.max(1, err.startColumn || 1);
            const endColumn = Math.max(
                startLine === endLine ? startColumn + 1 : 1,
                err.endColumn || startColumn + 1,
            );
            return {
                startLine,
                startColumn,
                endLine,
                endColumn,
                message: err.message || 'SQL 语法错误',
            };
        });
    } catch {
        return [];
    }
}

export function suggestSqlWithParser(
    sql: string,
    lineNumber: number,
    column: number,
    dialect: SqlAnalysisDialect,
): SqlParserSuggestion {
    if (!sql.trim()) {
        return { entityTypes: [], keywords: [] };
    }

    try {
        const parser = getParserInstance(dialect);
        const sanitized = sanitizeSqlParametersForParser(sql);
        const suggestions: Suggestions | null = parser.getSuggestionAtCaretPosition(sanitized, {
            lineNumber: Math.max(1, lineNumber),
            column: Math.max(1, column),
        });
        if (!suggestions) {
            return { entityTypes: [], keywords: [] };
        }

        const entitySet = new Set<string>();
        for (const item of suggestions.syntax ?? []) {
            if (item?.syntaxContextType) {
                entitySet.add(String(item.syntaxContextType));
            }
        }

        const keywordSet = new Set<string>();
        for (const kw of suggestions.keywords ?? []) {
            if (kw && kw.trim()) {
                keywordSet.add(kw.trim().toUpperCase());
            }
        }

        return {
            entityTypes: Array.from(entitySet),
            keywords: Array.from(keywordSet),
        };
    } catch {
        return { entityTypes: [], keywords: [] };
    }
}
