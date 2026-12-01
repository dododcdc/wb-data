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
import { FALLBACK_SQL_KEYWORDS } from './sqlCompletionConstants';
import {
    getCurrentStatement,
    getCursorLexState,
    isDatabaseContext,
    isExpressionClauseContext,
    isRelationContext,
    isSelectListContext,
    parseDotQualifier,
    parseParameterTrigger,
} from './sqlContextParser';
import {
    buildJoinOnRecommendations,
    findMatchingDatabase,
    getSourceQualifier,
    resolvePhysicalTableColumns,
    resolveScopedSourceColumns,
    type ColumnResolutionContext,
} from './sqlSourceColumnResolver';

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

function buildPrefixRank(candidate: string, normalizedWord: string): string {
    const normalizedCandidate = candidate.toLowerCase();
    if (!normalizedWord) return '2';
    if (normalizedCandidate === normalizedWord) return '0';
    if (normalizedCandidate.startsWith(normalizedWord)) return '1';
    if (normalizedCandidate.includes(normalizedWord)) return '2';
    return '3';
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
            const textAfterCursor = currentStatement.textAfterCursor;

            const lexState = getCursorLexState(textBeforeCursor);
            if (lexState === 'comment') {
                return { suggestions: [] };
            }

            const baseRange: Monaco.IRange = {
                startLineNumber: position.lineNumber,
                endLineNumber: position.lineNumber,
                startColumn: word.startColumn,
                endColumn: word.endColumn,
            };

            // 1. 离线任务参数 `^[param]`（允许在普通 SQL 与单引号字符串内触发）
            const paramTrigger = parseParameterTrigger(textBeforeCursor, textAfterCursor);
            if (paramTrigger) {
                const parameters = snapshot.parameters ?? [];
                if (parameters.length === 0) {
                    return { suggestions: [] };
                }

                const paramRange: Monaco.IRange = {
                    startLineNumber: position.lineNumber,
                    endLineNumber: position.lineNumber,
                    startColumn: Math.max(1, position.column - paramTrigger.triggerLength),
                    endColumn: position.column + (paramTrigger.consumeClosingBracket ? 1 : 0),
                };
                const normalizedParamPrefix = paramTrigger.prefix.toLowerCase();

                const suggestions: Monaco.languages.CompletionItem[] = parameters.map((param) => {
                    const token = `^[${param.key}]`;
                    return {
                        label: token,
                        kind: monaco.languages.CompletionItemKind.Variable,
                        insertText: token,
                        filterText: `${token} ${param.key}`,
                        detail: param.detail ?? '任务参数',
                        documentation: param.documentation,
                        range: paramRange,
                        sortText: `00${buildPrefixRank(param.key, normalizedParamPrefix)}-${param.key.toLowerCase()}`,
                    };
                });

                return { suggestions };
            }

            if (lexState === 'single_quote') {
                return { suggestions: [] };
            }

            const scopeAnalysis = analyzeSqlScopes(currentStatement.text, textBeforeCursor.length);
            const statementSourceTables = scopeAnalysis.activeSources;
            const visibleCtes = scopeAnalysis.ctes;
            const currentDatabases = snapshot.databases;
            const currentTables = snapshot.tables;
            const currentDialect = snapshot.dialectMetadata;
            const activeDb = snapshot.activeDb;
            const normalizedWord = (word.word || '').toLowerCase();

            const resolutionContext: ColumnResolutionContext = {
                activeDb,
                databases: currentDatabases,
                tables: currentTables,
                loadTablesForDatabase: snapshot.loadTablesForDatabase,
                loadColumnsForTable: snapshot.loadColumnsForTable,
                getCachedColumns: snapshot.getCachedColumns,
            };

            const suggestions: Monaco.languages.CompletionItem[] = [];
            const suggestionKeys = new Set<string>();

            const pushSuggestion = (
                item: Monaco.languages.CompletionItem,
                categoryRank: string,
                dedupeKey?: string,
            ) => {
                const labelText = typeof item.label === 'string' ? item.label : item.label.label;
                const key = dedupeKey ?? `${item.kind}:${labelText.toLowerCase()}:${item.detail ?? ''}`;
                if (suggestionKeys.has(key)) return;

                suggestionKeys.add(key);
                suggestions.push({
                    ...item,
                    sortText: `${categoryRank}${buildPrefixRank(labelText, normalizedWord)}-${labelText.toLowerCase()}`,
                });
            };

            const pushSourceColumnSuggestions = async (categoryRank: string) => {
                const resolvedList = await Promise.all(
                    statementSourceTables.map(async (sourceTable) => ({
                        sourceTable,
                        columns: await resolveScopedSourceColumns(sourceTable, resolutionContext),
                    })),
                );

                resolvedList.forEach(({ sourceTable, columns }) => {
                    if (columns.length === 0) return;

                    const needsQualifiedInsert = Boolean(sourceTable.alias) || statementSourceTables.length > 1;
                    const qualifier = getSourceQualifier(sourceTable);

                    columns.forEach((col) => {
                        const insertText = needsQualifiedInsert ? `${qualifier}.${col.name}` : col.name;
                        pushSuggestion(
                            {
                                label: col.name,
                                kind: monaco.languages.CompletionItemKind.Field,
                                insertText,
                                filterText: `${col.name} ${insertText} ${sourceTable.tableName}`,
                                detail: `${col.originLabel} Column (${col.type})`,
                                documentation: col.remarks,
                                range: baseRange,
                            },
                            categoryRank,
                            `source-column:${qualifier.toLowerCase()}:${col.name.toLowerCase()}`,
                        );
                    });
                });
            };

            // 2. 点号限定补全（db. / db.table. / alias. / cte. / subquery. / table.）
            const dotMatch = parseDotQualifier(textBeforeCursor);
            if (dotMatch) {
                const dotParts = dotMatch.parts;

                if (dotParts.length >= 2) {
                    const rawDb = dotParts[0];
                    const resolvedDb = findMatchingDatabase(currentDatabases, rawDb) ?? rawDb;
                    const tableParts = dotParts.slice(1).join('.');
                    const { columns, resolvedTableName } = await resolvePhysicalTableColumns(
                        resolvedDb,
                        tableParts,
                        resolutionContext,
                    );

                    columns.forEach((col) => {
                        pushSuggestion(
                            {
                                label: col.name,
                                kind: monaco.languages.CompletionItemKind.Field,
                                insertText: col.name,
                                detail: `${resolvedDb}.${resolvedTableName} Column (${col.type})`,
                                documentation: col.remarks,
                                range: baseRange,
                            },
                            '00',
                            `column:${resolvedDb.toLowerCase()}.${resolvedTableName.toLowerCase()}:${col.name.toLowerCase()}`,
                        );
                    });
                    return { suggestions };
                }

                // 单段限定符 `ident.`：优先匹配别名 / CTE / 子查询，再匹配数据库名，最后匹配当前表名
                const identifier = dotParts[0];
                const allScopeSources = [...statementSourceTables, ...scopeAnalysis.outerSources];
                const scopedAliasOrDerived = allScopeSources.find(
                    (src) => src.alias?.toLowerCase() === identifier.toLowerCase(),
                ) ?? allScopeSources.find(
                    (src) => (src.kind === 'cte' || src.kind === 'subquery') && src.tableName.toLowerCase() === identifier.toLowerCase(),
                );

                if (scopedAliasOrDerived) {
                    const columns = await resolveScopedSourceColumns(scopedAliasOrDerived, resolutionContext);
                    columns.forEach((col) => {
                        pushSuggestion(
                            {
                                label: col.name,
                                kind: monaco.languages.CompletionItemKind.Field,
                                insertText: col.name,
                                detail: `${col.originLabel} Column (${col.type})`,
                                documentation: col.remarks,
                                range: baseRange,
                            },
                            '00',
                            `column:${scopedAliasOrDerived.tableName.toLowerCase()}:${col.name.toLowerCase()}`,
                        );
                    });
                    return { suggestions };
                }

                // 检查已定义的 CTE 名称（即便尚未写进当前 FROM）
                const matchedCte = visibleCtes.find((cte) => cte.name.toLowerCase() === identifier.toLowerCase());
                if (matchedCte) {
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
                    cteCols.forEach((col) => {
                        pushSuggestion(
                            {
                                label: col.name,
                                kind: monaco.languages.CompletionItemKind.Field,
                                insertText: col.name,
                                detail: `${col.originLabel} Column (${col.type})`,
                                documentation: col.remarks,
                                range: baseRange,
                            },
                            '00',
                            `cte-column:${matchedCte.name.toLowerCase()}:${col.name.toLowerCase()}`,
                        );
                    });
                    return { suggestions };
                }

                // 匹配数据库名 `other_db.`
                const matchedDb = findMatchingDatabase(currentDatabases, identifier);
                if (matchedDb) {
                    const dbTables = await snapshot.loadTablesForDatabase(matchedDb, dotMatch.currentPrefix);
                    dbTables.forEach((table) => {
                        pushSuggestion(
                            {
                                label: table.name,
                                kind: monaco.languages.CompletionItemKind.Struct,
                                insertText: table.name,
                                detail: `Table in ${matchedDb}`,
                                documentation: table.remarks,
                                range: baseRange,
                            },
                            '10',
                            `db-table:${matchedDb.toLowerCase()}:${table.name.toLowerCase()}`,
                        );
                    });
                    return { suggestions };
                }

                // 当作当前库的物理表名
                const { columns, resolvedTableName } = await resolvePhysicalTableColumns(
                    activeDb,
                    identifier,
                    resolutionContext,
                );
                columns.forEach((col) => {
                    pushSuggestion(
                        {
                            label: col.name,
                            kind: monaco.languages.CompletionItemKind.Field,
                            insertText: col.name,
                            detail: `${resolvedTableName} Column (${col.type})`,
                            documentation: col.remarks,
                            range: baseRange,
                        },
                        '00',
                        `column:${resolvedTableName.toLowerCase()}:${col.name.toLowerCase()}`,
                    );
                });
                return { suggestions };
            }

            // 3. 并行拉取 dt-sql-parser 的语法/实体上下文建议（Web Worker）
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
            if (scopeAnalysis.activeJoinContext) {
                const recommendations = await buildJoinOnRecommendations(
                    scopeAnalysis.activeJoinContext.joinedSource,
                    scopeAnalysis.activeJoinContext.existingSources,
                    resolutionContext,
                );
                recommendations.forEach((rec, index) => {
                    pushSuggestion(
                        {
                            label: rec.expression,
                            kind: monaco.languages.CompletionItemKind.Snippet,
                            insertText: rec.expression,
                            filterText: `${rec.expression} ${rec.detail}`,
                            detail: rec.detail,
                            range: baseRange,
                        },
                        `00${index}`,
                        `join-on:${rec.expression.toLowerCase()}`,
                    );
                });
            }

            // 5. 表/视图/关系上下文（正则或 AST 判定）
            const isRelationFromParser = (
                (parserEntityTypes.has('table') || parserEntityTypes.has('view'))
                && !parserEntityTypes.has('column')
            );
            if (isRelationContext(textBeforeCursor) || isRelationFromParser) {
                visibleCtes.forEach((cte) => {
                    pushSuggestion(
                        {
                            label: cte.name,
                            kind: monaco.languages.CompletionItemKind.Interface,
                            insertText: cte.name,
                            detail: 'CTE (WITH 临时表)',
                            range: baseRange,
                        },
                        '04',
                        `cte:${cte.name.toLowerCase()}`,
                    );
                });

                currentDatabases.forEach((database) => {
                    pushSuggestion(
                        {
                            label: database,
                            kind: monaco.languages.CompletionItemKind.Module,
                            insertText: database,
                            detail: 'Database',
                            range: baseRange,
                        },
                        '05',
                        `database:${database.toLowerCase()}`,
                    );
                });

                const relationTables = activeDb
                    ? await snapshot.loadTablesForDatabase(activeDb, word.word || undefined)
                    : currentTables;

                relationTables.forEach((table) => {
                    pushSuggestion(
                        {
                            label: table.name,
                            kind: monaco.languages.CompletionItemKind.Struct,
                            insertText: table.name,
                            detail: `Table (${table.type})`,
                            documentation: table.remarks,
                            range: baseRange,
                        },
                        '08',
                        `table:${table.name.toLowerCase()}`,
                    );
                });

                return { suggestions };
            }

            // 6. 数据库上下文（USE / DATABASE / SCHEMA / AST database）
            if (isDatabaseContext(textBeforeCursor) || (parserEntityTypes.has('database') && !parserEntityTypes.has('column'))) {
                currentDatabases.forEach((database) => {
                    pushSuggestion(
                        {
                            label: database,
                            kind: monaco.languages.CompletionItemKind.Module,
                            insertText: database,
                            detail: 'Database',
                            range: baseRange,
                        },
                        '02',
                        `database:${database.toLowerCase()}`,
                    );
                });
                return { suggestions };
            }

            // 7. SELECT 列表与表达式子句（或 AST 判定为 column 上下文）
            const shouldSuggestSourceColumns = statementSourceTables.length > 0 && (
                isSelectListContext(currentStatement.text, textBeforeCursor)
                || isExpressionClauseContext(textBeforeCursor)
                || parserEntityTypes.has('column')
            );

            if (shouldSuggestSourceColumns) {
                if (!isSelectListContext(currentStatement.text, textBeforeCursor)) {
                    statementSourceTables.forEach((sourceTable) => {
                        if (!sourceTable.alias) return;
                        pushSuggestion(
                            {
                                label: sourceTable.alias,
                                kind: monaco.languages.CompletionItemKind.Variable,
                                insertText: sourceTable.alias,
                                detail: `${sourceTable.alias} alias of ${sourceTable.tableName}`,
                                range: baseRange,
                            },
                            '02',
                            `alias:${sourceTable.alias.toLowerCase()}`,
                        );
                    });
                }

                await pushSourceColumnSuggestions('01');
            }

            // 8. 通用兜底（关键字：优先排序 AST 合法关键字，其次其他方言关键字）
            const keywordSet = new Set<string>(
                currentDialect?.keywords?.length ? currentDialect.keywords : FALLBACK_SQL_KEYWORDS,
            );
            parserKeywords.forEach((kw) => keywordSet.add(kw));

            keywordSet.forEach((keyword) => {
                const isGrammarValid = parserKeywords.has(keyword.toUpperCase());
                pushSuggestion(
                    {
                        label: keyword,
                        kind: monaco.languages.CompletionItemKind.Keyword,
                        insertText: keyword,
                        range: baseRange,
                    },
                    isGrammarValid ? '45' : '70',
                    `keyword:${keyword.toLowerCase()}`,
                );
            });

            if (currentDialect) {
                currentDialect.dataTypes.forEach((dt) => {
                    pushSuggestion(
                        {
                            label: dt,
                            kind: monaco.languages.CompletionItemKind.TypeParameter,
                            insertText: dt,
                            detail: 'Data Type',
                            range: baseRange,
                        },
                        '60',
                        `datatype:${dt.toLowerCase()}`,
                    );
                });

                currentDialect.functions.forEach((func) => {
                    const insertText = func.signature || `${func.name}($0)`;
                    pushSuggestion(
                        {
                            label: func.name,
                            kind: monaco.languages.CompletionItemKind.Function,
                            insertText,
                            insertTextRules: insertText.includes('$')
                                ? monaco.languages.CompletionItemInsertTextRule.InsertAsSnippet
                                : undefined,
                            detail: 'Function',
                            documentation: func.description,
                            range: baseRange,
                        },
                        parserEntityTypes.has('function') ? '35' : '50',
                        `function:${func.name.toLowerCase()}`,
                    );
                });
            }

            if (snapshot.parameters?.length) {
                snapshot.parameters.forEach((param) => {
                    const token = `^[${param.key}]`;
                    pushSuggestion(
                        {
                            label: token,
                            kind: monaco.languages.CompletionItemKind.Variable,
                            insertText: token,
                            filterText: `${token} ${param.key}`,
                            detail: param.detail ?? '任务参数',
                            documentation: param.documentation,
                            range: baseRange,
                        },
                        '55',
                        `param:${param.key.toLowerCase()}`,
                    );
                });
            }

            visibleCtes.forEach((cte) => {
                pushSuggestion(
                    {
                        label: cte.name,
                        kind: monaco.languages.CompletionItemKind.Interface,
                        insertText: cte.name,
                        detail: 'CTE (WITH 临时表)',
                        range: baseRange,
                    },
                    '18',
                    `cte:${cte.name.toLowerCase()}`,
                );
            });

            currentDatabases.forEach((database) => {
                pushSuggestion(
                    {
                        label: database,
                        kind: monaco.languages.CompletionItemKind.Module,
                        insertText: database,
                        detail: 'Database',
                        range: baseRange,
                    },
                    '20',
                    `database:${database.toLowerCase()}`,
                );
            });

            const fallbackTables = activeDb
                ? (await snapshot.loadTablesForDatabase(activeDb, word.word || undefined))
                : currentTables;

            fallbackTables.forEach((table) => {
                pushSuggestion(
                    {
                        label: table.name,
                        kind: monaco.languages.CompletionItemKind.Struct,
                        insertText: table.name,
                        detail: `Table (${table.type})`,
                        documentation: table.remarks,
                        range: baseRange,
                    },
                    '30',
                    `table:${table.name.toLowerCase()}`,
                );
            });

            if (activeDb) {
                fallbackTables.forEach((table) => {
                    const cachedCols = snapshot.getCachedColumns(activeDb, table.name);
                    if (!cachedCols) return;
                    cachedCols.forEach((col) => {
                        pushSuggestion(
                            {
                                label: col.name,
                                kind: monaco.languages.CompletionItemKind.Field,
                                insertText: col.name,
                                detail: `Column of ${table.name} (${col.type})`,
                                documentation: col.remarks,
                                range: baseRange,
                            },
                            '40',
                            `column:${table.name.toLowerCase()}:${col.name.toLowerCase()}`,
                        );
                    });
                });
            }

            return { suggestions };
        },
    });
}
