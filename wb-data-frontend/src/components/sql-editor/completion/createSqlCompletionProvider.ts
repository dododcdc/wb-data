/**
 * 共享 SQL Monaco 智能补全 Provider（自助查询 & 离线 SQL 节点共用）
 * 集成：AST 方言上下文引导（Web Worker）、CTE/派生表作用域解析、智能 JOIN ON 推荐、跨库与参数补全
 */

import type * as Monaco from 'monaco-editor';
import type { ColumnMetadata, DialectMetadata, TableSummary } from '../../../api/query';
import { sqlAnalysisClient } from '../analysis/sqlAnalysisClient';
import type { SqlAnalysisDialect } from '../analysis/sqlDialect';
import type { SqlParserSuggestion } from '../analysis/sqlParserCore';
import { analyzeSqlScopes } from '../analysis/sqlScopeAnalyzer';
import { createCompletionCollector } from './sqlCompletionRanking';
import {
    buildParameterTriggerSuggestions,
    collectDdlAndRelationSuggestions,
    collectDotQualifierSuggestions,
    collectExpressionColumnSuggestions,
    collectFallbackSuggestions,
    collectJoinOnSuggestions,
    type SqlCompletionRuntimeContext,
} from './sqlCompletionStrategies';
import {
    getCurrentStatement,
    getCursorLexState,
    parseDotQualifier,
    parseParameterTrigger,
} from './sqlContextParser';
import type { ColumnResolutionContext } from './sqlSourceColumnResolver';

export interface SqlCompletionParameter {
    key: string;
    detail?: string;
    documentation?: string;
}

export interface SqlCompletionContextSnapshot {
    scopeKey: string;
    activeDb: string;
    databases: string[];
    tables: TableSummary[];
    dialectMetadata: DialectMetadata | null;
    dialect?: SqlAnalysisDialect;
    parameters?: SqlCompletionParameter[];
    getTargetModelUri?: () => string | null;
    loadTablesForDatabase: (databaseName: string, keyword?: string) => Promise<TableSummary[]>;
    loadColumnsForTable: (databaseName: string, tableName: string) => Promise<ColumnMetadata[] | null>;
    getCachedColumns: (databaseName: string, tableName: string) => ColumnMetadata[] | undefined;
    loadTableDdl?: (databaseName: string, tableName: string) => Promise<string | null>;
    analyzeCompletion?: (
        sql: string,
        lineNumber: number,
        column: number,
        dialect: SqlAnalysisDialect,
    ) => Promise<SqlParserSuggestion>;
}

export function registerSqlCompletionProvider(
    monaco: typeof Monaco,
    getSnapshot: () => SqlCompletionContextSnapshot,
): Monaco.IDisposable {
    return monaco.languages.registerCompletionItemProvider('sql', {
        triggerCharacters: ['.', ' ', '^', '['],
        provideCompletionItems: async (model, position) => {
            const snapshot = getSnapshot();
            const targetModelUri = snapshot.getTargetModelUri?.();
            if (targetModelUri && model.uri?.toString() !== targetModelUri) {
                return { suggestions: [] };
            }

            const word = model.getWordUntilPosition(position);
            const fullText = model.getValue();
            const cursorOffset = model.getOffsetAt(position);
            const currentStatement = getCurrentStatement(fullText, cursorOffset);
            const textBeforeCursor = currentStatement.textBeforeCursor;

            const lexState = getCursorLexState(textBeforeCursor);
            if (lexState === 'comment') {
                return { suggestions: [] };
            }

            // 1. 离线任务参数 `^[param]`（允许在普通 SQL 与单引号字符串内触发）
            const paramTrigger = parseParameterTrigger(textBeforeCursor, currentStatement.textAfterCursor);
            if (paramTrigger) {
                return {
                    suggestions: buildParameterTriggerSuggestions(
                        monaco,
                        position,
                        paramTrigger,
                        snapshot.parameters ?? [],
                    ),
                };
            }

            if (lexState === 'single_quote') {
                return { suggestions: [] };
            }

            const scopeAnalysis = analyzeSqlScopes(currentStatement.text, textBeforeCursor.length);
            const resolutionContext: ColumnResolutionContext = {
                activeDb: snapshot.activeDb,
                databases: snapshot.databases,
                tables: snapshot.tables,
                loadTablesForDatabase: snapshot.loadTablesForDatabase,
                loadColumnsForTable: snapshot.loadColumnsForTable,
                getCachedColumns: snapshot.getCachedColumns,
            };
            const collector = createCompletionCollector((word.word || '').toLowerCase());
            const ctx: SqlCompletionRuntimeContext = {
                monaco,
                baseRange: {
                    startLineNumber: position.lineNumber,
                    endLineNumber: position.lineNumber,
                    startColumn: word.startColumn,
                    endColumn: word.endColumn,
                },
                word,
                currentStatement,
                snapshot,
                scopeAnalysis,
                resolutionContext,
                collector,
            };

            // 2. 点号限定补全（db. / db.table. / alias. / cte. / subquery. / table.）
            const dotMatch = parseDotQualifier(textBeforeCursor);
            if (dotMatch) {
                await collectDotQualifierSuggestions(ctx, dotMatch);
                return { suggestions: collector.suggestions };
            }

            // 3. 拉取 dt-sql-parser 的语法/实体上下文建议（Web Worker）
            const analyzerFn = snapshot.analyzeCompletion ?? sqlAnalysisClient.suggest.bind(sqlAnalysisClient);
            const parserSuggestion = await analyzerFn(
                fullText,
                position.lineNumber,
                position.column,
                snapshot.dialect ?? 'generic',
            ).catch((): SqlParserSuggestion => ({ entityTypes: [], keywords: [] }));

            const parserEntityTypes = new Set(parserSuggestion.entityTypes.map((e) => e.toLowerCase()));
            const parserKeywords = new Set(parserSuggestion.keywords.map((k) => k.toUpperCase()));

            // 4. 智能 JOIN ... ON 条件推荐
            await collectJoinOnSuggestions(ctx);

            // 5. DDL 存在性子句 / 关系表 / 数据库上下文
            if (await collectDdlAndRelationSuggestions(ctx, parserEntityTypes, parserKeywords)) {
                return { suggestions: collector.suggestions };
            }

            // 6. SELECT 列表与表达式子句列补全
            await collectExpressionColumnSuggestions(ctx, parserEntityTypes);

            // 7. 通用兜底（关键字、数据类型、函数、参数、CTE、库、表、已缓存列）
            await collectFallbackSuggestions(ctx, parserEntityTypes, parserKeywords);

            return { suggestions: collector.suggestions };
        },
    });
}
