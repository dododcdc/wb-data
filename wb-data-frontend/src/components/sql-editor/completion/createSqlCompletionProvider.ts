/**
 * 共享 SQL Monaco 智能补全 Provider（自助查询 & 离线 SQL 节点共用）
 */

import type * as Monaco from 'monaco-editor';
import type { ColumnMetadata, DialectMetadata, TableSummary } from '../../../api/query';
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
    parseSqlSourceTables,
} from './sqlContextParser';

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
    parameters?: SqlCompletionParameter[];
    getTargetModelUri?: () => string | null;
    loadTablesForDatabase: (databaseName: string, keyword?: string) => Promise<TableSummary[]>;
    loadColumnsForTable: (databaseName: string, tableName: string) => Promise<ColumnMetadata[] | null>;
    getCachedColumns: (databaseName: string, tableName: string) => ColumnMetadata[] | undefined;
}

function buildPrefixRank(candidate: string, normalizedWord: string): string {
    const normalizedCandidate = candidate.toLowerCase();
    if (!normalizedWord) return '2';
    if (normalizedCandidate === normalizedWord) return '0';
    if (normalizedCandidate.startsWith(normalizedWord)) return '1';
    if (normalizedCandidate.includes(normalizedWord)) return '2';
    return '3';
}

function findMatchingDatabase(databases: string[], candidate: string): string | undefined {
    const target = candidate.toLowerCase();
    return databases.find((db) => db.toLowerCase() === target);
}

function findMatchingTable(tables: TableSummary[], candidate: string): TableSummary | undefined {
    const target = candidate.toLowerCase();
    return tables.find((table) => table.name.toLowerCase() === target);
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

            const statementSourceTables = parseSqlSourceTables(currentStatement.text);
            const currentDatabases = snapshot.databases;
            const currentTables = snapshot.tables;
            const currentDialect = snapshot.dialectMetadata;
            const activeDb = snapshot.activeDb;
            const normalizedWord = (word.word || '').toLowerCase();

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

            const resolveSourceColumns = async (
                source: { databaseName?: string; tableName: string; alias?: string },
            ): Promise<{ columns: ColumnMetadata[] | null; resolvedTableName: string; targetDb: string }> => {
                const targetDb = (source.databaseName
                    ? findMatchingDatabase(currentDatabases, source.databaseName) ?? source.databaseName
                    : activeDb);
                if (!targetDb) {
                    return { columns: null, resolvedTableName: source.tableName, targetDb: '' };
                }

                const knownTables = targetDb.toLowerCase() === activeDb.toLowerCase()
                    ? currentTables
                    : await snapshot.loadTablesForDatabase(targetDb);
                const matchedTable = findMatchingTable(knownTables, source.tableName);
                const resolvedTableName = matchedTable?.name || source.tableName;

                let columns = snapshot.getCachedColumns(targetDb, resolvedTableName)
                    ?? snapshot.getCachedColumns(targetDb, source.tableName);
                if (!columns) {
                    columns = (await snapshot.loadColumnsForTable(targetDb, resolvedTableName)) ?? undefined;
                }

                return {
                    columns: columns ?? null,
                    resolvedTableName,
                    targetDb,
                };
            };

            const pushSourceColumnSuggestions = async (categoryRank: string) => {
                const resolvedList = await Promise.all(
                    statementSourceTables.map(async (sourceTable) => ({
                        sourceTable,
                        ...(await resolveSourceColumns(sourceTable)),
                    })),
                );

                resolvedList.forEach(({ sourceTable, columns, resolvedTableName }) => {
                    if (!columns) return;

                    const needsQualifiedInsert = Boolean(sourceTable.alias) || statementSourceTables.length > 1;
                    const qualifier = sourceTable.alias || resolvedTableName;
                    const sourceLabel = sourceTable.alias
                        ? `${sourceTable.alias} (${resolvedTableName})`
                        : resolvedTableName;

                    columns.forEach((col) => {
                        const insertText = needsQualifiedInsert ? `${qualifier}.${col.name}` : col.name;
                        pushSuggestion(
                            {
                                label: col.name,
                                kind: monaco.languages.CompletionItemKind.Field,
                                insertText,
                                filterText: `${col.name} ${insertText} ${resolvedTableName}`,
                                detail: `${sourceLabel} Column (${col.type})`,
                                documentation: col.remarks,
                                range: baseRange,
                            },
                            categoryRank,
                            `source-column:${sourceLabel.toLowerCase()}:${col.name.toLowerCase()}`,
                        );
                    });
                });
            };

            // 2. 点号限定补全（db. / db.table. / alias. / table.）
            const dotMatch = parseDotQualifier(textBeforeCursor);
            if (dotMatch) {
                const dotParts = dotMatch.parts;

                if (dotParts.length >= 2) {
                    const rawDb = dotParts[0];
                    const resolvedDb = findMatchingDatabase(currentDatabases, rawDb) ?? rawDb;
                    const tableParts = dotParts.slice(1).join('.');
                    const dbTables = await snapshot.loadTablesForDatabase(resolvedDb);
                    const matchedTable = findMatchingTable(dbTables, tableParts);
                    const resolvedTableName = matchedTable?.name || tableParts;
                    const columns = snapshot.getCachedColumns(resolvedDb, resolvedTableName)
                        ?? (await snapshot.loadColumnsForTable(resolvedDb, resolvedTableName));

                    if (columns) {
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
                    }
                    return { suggestions };
                }

                // 单段限定符 `ident.`
                const identifier = dotParts[0];
                const aliasSource = statementSourceTables.find(
                    (source) => source.alias?.toLowerCase() === identifier.toLowerCase(),
                );
                if (aliasSource) {
                    const { columns, resolvedTableName } = await resolveSourceColumns(aliasSource);
                    if (columns) {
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
                    }
                    return { suggestions };
                }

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

                // 视为当前库（或语句中已引用的表）的表名
                const matchingSource = statementSourceTables.find(
                    (source) => source.tableName.toLowerCase() === identifier.toLowerCase(),
                );
                const targetDb = matchingSource?.databaseName
                    ? (findMatchingDatabase(currentDatabases, matchingSource.databaseName) ?? matchingSource.databaseName)
                    : activeDb;

                if (targetDb) {
                    const dbTables = targetDb.toLowerCase() === activeDb.toLowerCase()
                        ? currentTables
                        : await snapshot.loadTablesForDatabase(targetDb);
                    const matchedTable = findMatchingTable(dbTables, identifier);
                    const resolvedTableName = matchedTable?.name || matchingSource?.tableName || identifier;
                    const columns = snapshot.getCachedColumns(targetDb, resolvedTableName)
                        ?? (await snapshot.loadColumnsForTable(targetDb, resolvedTableName));

                    if (columns) {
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
                    }
                }
                return { suggestions };
            }

            // 3. SELECT 列表上下文
            if (isSelectListContext(currentStatement.text, textBeforeCursor) && statementSourceTables.length > 0) {
                await pushSourceColumnSuggestions('01');
            }

            // 4. WHERE / ON / HAVING / GROUP BY / ORDER BY 等表达式上下文
            if (isExpressionClauseContext(textBeforeCursor) && statementSourceTables.length > 0) {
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

                await pushSourceColumnSuggestions('01');
            }

            // 5. FROM / JOIN / INTO / UPDATE / TABLE 表上下文
            if (isRelationContext(textBeforeCursor)) {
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

            // 6. USE / DATABASE / SCHEMA 数据库上下文
            if (isDatabaseContext(textBeforeCursor)) {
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

            // 7. 通用兜底建议（关键字、类型、函数、库、表、已缓存字段、离线参数）
            const keywordSuggestions = currentDialect?.keywords?.length
                ? currentDialect.keywords
                : FALLBACK_SQL_KEYWORDS;

            keywordSuggestions.forEach((keyword) => {
                pushSuggestion(
                    {
                        label: keyword,
                        kind: monaco.languages.CompletionItemKind.Keyword,
                        insertText: keyword,
                        range: baseRange,
                    },
                    '70',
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
                        '50',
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
