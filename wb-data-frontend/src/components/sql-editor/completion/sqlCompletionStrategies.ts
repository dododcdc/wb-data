/**
 * SQL 补全分场景策略函数（参数、点号限定、JOIN ON、DDL/关系/库上下文、列与通用兜底）
 */

import type * as Monaco from 'monaco-editor';
import type { TableSummary } from '../../../api/query';
import type { CteDefinition, SqlScopeAnalysis } from '../analysis/sqlScopeAnalyzer';
import type {
    SqlCompletionContextSnapshot,
    SqlCompletionParameter,
} from './createSqlCompletionProvider';
import { FALLBACK_SQL_KEYWORDS } from './sqlCompletionConstants';
import {
    buildPrefixRank,
    COMPLETION_RANK,
    type CompletionCollector,
} from './sqlCompletionRanking';
import {
    getDdlClauseKeywords,
    isCreateRelationContext,
    isDatabaseContext,
    isDdlExistenceContinuation,
    isExpressionClauseContext,
    isRelationContext,
    isSelectListContext,
    type CurrentStatement,
    type DotQualifierMatch,
    type ParameterTriggerMatch,
} from './sqlContextParser';
import {
    buildJoinOnRecommendations,
    findMatchingDatabase,
    getSourceQualifier,
    resolvePhysicalTableColumns,
    resolveScopedSourceColumns,
    type ColumnResolutionContext,
} from './sqlSourceColumnResolver';

const DDL_GUARD_KEYWORDS = new Set(['IF', 'IF NOT EXISTS', 'IF EXISTS', 'NOT', 'NOT EXISTS', 'EXISTS']);

export interface SqlCompletionRuntimeContext {
    monaco: typeof Monaco;
    baseRange: Monaco.IRange;
    word: Monaco.editor.IWordAtPosition;
    currentStatement: CurrentStatement;
    snapshot: SqlCompletionContextSnapshot;
    scopeAnalysis: SqlScopeAnalysis;
    resolutionContext: ColumnResolutionContext;
    collector: CompletionCollector;
}

function pushDatabases(
    ctx: SqlCompletionRuntimeContext,
    databases: string[],
    rank: string,
) {
    databases.forEach((database) => {
        ctx.collector.push(
            {
                label: database,
                kind: ctx.monaco.languages.CompletionItemKind.Module,
                insertText: database,
                detail: 'Database',
                range: ctx.baseRange,
            },
            rank,
            `database:${database.toLowerCase()}`,
        );
    });
}

function pushCtes(
    ctx: SqlCompletionRuntimeContext,
    ctes: CteDefinition[],
    rank: string,
) {
    ctes.forEach((cte) => {
        ctx.collector.push(
            {
                label: cte.name,
                kind: ctx.monaco.languages.CompletionItemKind.Interface,
                insertText: cte.name,
                detail: 'CTE (WITH 临时表)',
                range: ctx.baseRange,
            },
            rank,
            `cte:${cte.name.toLowerCase()}`,
        );
    });
}

function pushTables(
    ctx: SqlCompletionRuntimeContext,
    tables: TableSummary[],
    rank: string,
) {
    tables.forEach((table) => {
        ctx.collector.push(
            {
                label: table.name,
                kind: ctx.monaco.languages.CompletionItemKind.Struct,
                insertText: table.name,
                detail: `Table (${table.type})`,
                documentation: table.remarks,
                range: ctx.baseRange,
            },
            rank,
            `table:${table.name.toLowerCase()}`,
        );
    });
}

export function buildParameterTriggerSuggestions(
    monaco: typeof Monaco,
    position: Monaco.IPosition,
    paramTrigger: ParameterTriggerMatch,
    parameters: SqlCompletionParameter[],
): Monaco.languages.CompletionItem[] {
    if (parameters.length === 0) {
        return [];
    }

    const paramRange: Monaco.IRange = {
        startLineNumber: position.lineNumber,
        endLineNumber: position.lineNumber,
        startColumn: Math.max(1, position.column - paramTrigger.triggerLength),
        endColumn: position.column + (paramTrigger.consumeClosingBracket ? 1 : 0),
    };
    const normalizedParamPrefix = paramTrigger.prefix.toLowerCase();

    return parameters.map((param) => {
        const token = `^[${param.key}]`;
        return {
            label: token,
            kind: monaco.languages.CompletionItemKind.Variable,
            insertText: token,
            filterText: `${token} ${param.key}`,
            detail: param.detail ?? '任务参数',
            documentation: param.documentation,
            range: paramRange,
            sortText: `${COMPLETION_RANK.EXACT_MEMBER}${buildPrefixRank(param.key, normalizedParamPrefix)}-${param.key.toLowerCase()}`,
        };
    });
}

export async function collectDotQualifierSuggestions(
    ctx: SqlCompletionRuntimeContext,
    dotMatch: DotQualifierMatch,
): Promise<void> {
    const dotParts = dotMatch.parts;
    const { monaco, baseRange, snapshot, scopeAnalysis, resolutionContext, collector } = ctx;

    if (dotParts.length >= 2) {
        const rawDb = dotParts[0];
        const resolvedDb = findMatchingDatabase(snapshot.databases, rawDb) ?? rawDb;
        const tableParts = dotParts.slice(1).join('.');
        const { columns, resolvedTableName } = await resolvePhysicalTableColumns(
            resolvedDb,
            tableParts,
            resolutionContext,
        );

        columns.forEach((col) => {
            collector.push(
                {
                    label: col.name,
                    kind: monaco.languages.CompletionItemKind.Field,
                    insertText: col.name,
                    detail: `${resolvedDb}.${resolvedTableName} Column (${col.type})`,
                    documentation: col.remarks,
                    range: baseRange,
                },
                COMPLETION_RANK.EXACT_MEMBER,
                `column:${resolvedDb.toLowerCase()}.${resolvedTableName.toLowerCase()}:${col.name.toLowerCase()}`,
            );
        });
        return;
    }

    // 单段限定符 `ident.`：优先匹配别名 / CTE / 子查询，再匹配数据库名，最后匹配当前表名
    const identifier = dotParts[0];
    const allScopeSources = [...scopeAnalysis.activeSources, ...scopeAnalysis.outerSources];
    const scopedAliasOrDerived = allScopeSources.find(
        (src) => src.alias?.toLowerCase() === identifier.toLowerCase(),
    ) ?? allScopeSources.find(
        (src) => (src.kind === 'cte' || src.kind === 'subquery') && src.tableName.toLowerCase() === identifier.toLowerCase(),
    );

    if (scopedAliasOrDerived) {
        const columns = await resolveScopedSourceColumns(scopedAliasOrDerived, resolutionContext);
        columns.forEach((col) => {
            collector.push(
                {
                    label: col.name,
                    kind: monaco.languages.CompletionItemKind.Field,
                    insertText: col.name,
                    detail: `${col.originLabel} Column (${col.type})`,
                    documentation: col.remarks,
                    range: baseRange,
                },
                COMPLETION_RANK.EXACT_MEMBER,
                `column:${scopedAliasOrDerived.tableName.toLowerCase()}:${col.name.toLowerCase()}`,
            );
        });
        return;
    }

    const matchedCte = scopeAnalysis.ctes.find((cte) => cte.name.toLowerCase() === identifier.toLowerCase());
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
            collector.push(
                {
                    label: col.name,
                    kind: monaco.languages.CompletionItemKind.Field,
                    insertText: col.name,
                    detail: `${col.originLabel} Column (${col.type})`,
                    documentation: col.remarks,
                    range: baseRange,
                },
                COMPLETION_RANK.EXACT_MEMBER,
                `cte-column:${matchedCte.name.toLowerCase()}:${col.name.toLowerCase()}`,
            );
        });
        return;
    }

    const matchedDb = findMatchingDatabase(snapshot.databases, identifier);
    if (matchedDb) {
        const dbTables = await snapshot.loadTablesForDatabase(matchedDb, dotMatch.currentPrefix);
        dbTables.forEach((table) => {
            collector.push(
                {
                    label: table.name,
                    kind: monaco.languages.CompletionItemKind.Struct,
                    insertText: table.name,
                    detail: `Table in ${matchedDb}`,
                    documentation: table.remarks,
                    range: baseRange,
                },
                COMPLETION_RANK.QUALIFIED_DB_TABLE,
                `db-table:${matchedDb.toLowerCase()}:${table.name.toLowerCase()}`,
            );
        });
        return;
    }

    const { columns, resolvedTableName } = await resolvePhysicalTableColumns(
        snapshot.activeDb,
        identifier,
        resolutionContext,
    );
    columns.forEach((col) => {
        collector.push(
            {
                label: col.name,
                kind: monaco.languages.CompletionItemKind.Field,
                insertText: col.name,
                detail: `${resolvedTableName} Column (${col.type})`,
                documentation: col.remarks,
                range: baseRange,
            },
            COMPLETION_RANK.EXACT_MEMBER,
            `column:${resolvedTableName.toLowerCase()}:${col.name.toLowerCase()}`,
        );
    });
}

export async function collectJoinOnSuggestions(ctx: SqlCompletionRuntimeContext): Promise<void> {
    const activeJoin = ctx.scopeAnalysis.activeJoinContext;
    if (!activeJoin) return;

    const recommendations = await buildJoinOnRecommendations(
        activeJoin.joinedSource,
        activeJoin.existingSources,
        ctx.resolutionContext,
    );
    recommendations.forEach((rec, index) => {
        ctx.collector.push(
            {
                label: rec.expression,
                kind: ctx.monaco.languages.CompletionItemKind.Snippet,
                insertText: rec.expression,
                filterText: `${rec.expression} ${rec.detail}`,
                detail: rec.detail,
                range: ctx.baseRange,
            },
            `${COMPLETION_RANK.EXACT_MEMBER}${index}`,
            `join-on:${rec.expression.toLowerCase()}`,
        );
    });
}

export async function collectDdlAndRelationSuggestions(
    ctx: SqlCompletionRuntimeContext,
    parserEntityTypes: Set<string>,
    parserKeywords: Set<string>,
): Promise<boolean> {
    const { monaco, baseRange, word, currentStatement, snapshot, scopeAnalysis, collector } = ctx;
    const textBeforeCursor = currentStatement.textBeforeCursor;

    const ddlGuardKeywords = Array.from(new Set([
        ...getDdlClauseKeywords(textBeforeCursor),
        ...Array.from(parserKeywords).filter((kw) => DDL_GUARD_KEYWORDS.has(kw)),
    ]));
    const pushDdlGuardKeywords = () => {
        ddlGuardKeywords.forEach((keyword) => {
            collector.push(
                {
                    label: keyword,
                    kind: monaco.languages.CompletionItemKind.Keyword,
                    insertText: keyword,
                    range: baseRange,
                },
                COMPLETION_RANK.CONTEXT_PRIMARY,
                `keyword:${keyword.toLowerCase()}`,
            );
        });
    };

    if (isDdlExistenceContinuation(textBeforeCursor) && ddlGuardKeywords.length > 0) {
        pushDdlGuardKeywords();
        return true;
    }

    const isCreateRelationTarget = (
        isCreateRelationContext(textBeforeCursor)
        || ((parserEntityTypes.has('tablecreate') || parserEntityTypes.has('viewcreate')) && !parserEntityTypes.has('column'))
    );
    const isRelationFromParser = (
        (parserEntityTypes.has('table') || parserEntityTypes.has('view'))
        && !parserEntityTypes.has('column')
    );

    if (isCreateRelationTarget || isRelationContext(textBeforeCursor) || isRelationFromParser) {
        pushDdlGuardKeywords();

        if (isCreateRelationTarget) {
            pushDatabases(ctx, snapshot.databases, COMPLETION_RANK.CONTEXT_DATABASE);
            return true;
        }

        pushCtes(ctx, scopeAnalysis.ctes, COMPLETION_RANK.CONTEXT_CTE);
        pushDatabases(ctx, snapshot.databases, COMPLETION_RANK.CONTEXT_DATABASE);

        const relationTables = snapshot.activeDb
            ? await snapshot.loadTablesForDatabase(snapshot.activeDb, word.word || undefined)
            : snapshot.tables;
        pushTables(ctx, relationTables, COMPLETION_RANK.CONTEXT_TABLE);
        return true;
    }

    const isDatabaseFromParser = (
        (parserEntityTypes.has('database') || parserEntityTypes.has('databasecreate'))
        && !parserEntityTypes.has('column')
    );
    if (isDatabaseContext(textBeforeCursor) || isDatabaseFromParser) {
        pushDdlGuardKeywords();
        pushDatabases(ctx, snapshot.databases, COMPLETION_RANK.CONTEXT_DATABASE);
        return true;
    }

    return false;
}

export async function collectExpressionColumnSuggestions(
    ctx: SqlCompletionRuntimeContext,
    parserEntityTypes: Set<string>,
): Promise<void> {
    const { monaco, baseRange, currentStatement, scopeAnalysis, resolutionContext, collector } = ctx;
    const statementSourceTables = scopeAnalysis.activeSources;
    if (statementSourceTables.length === 0) return;

    const textBeforeCursor = currentStatement.textBeforeCursor;
    const inSelectList = isSelectListContext(currentStatement.text, textBeforeCursor);
    const shouldSuggest = (
        inSelectList
        || isExpressionClauseContext(textBeforeCursor)
        || parserEntityTypes.has('column')
    );
    if (!shouldSuggest) return;

    if (!inSelectList) {
        statementSourceTables.forEach((sourceTable) => {
            if (!sourceTable.alias) return;
            collector.push(
                {
                    label: sourceTable.alias,
                    kind: monaco.languages.CompletionItemKind.Variable,
                    insertText: sourceTable.alias,
                    detail: `${sourceTable.alias} alias of ${sourceTable.tableName}`,
                    range: baseRange,
                },
                COMPLETION_RANK.CONTEXT_PRIMARY,
                `alias:${sourceTable.alias.toLowerCase()}`,
            );
        });
    }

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
            collector.push(
                {
                    label: col.name,
                    kind: monaco.languages.CompletionItemKind.Field,
                    insertText,
                    filterText: `${col.name} ${insertText} ${sourceTable.tableName}`,
                    detail: `${col.originLabel} Column (${col.type})`,
                    documentation: col.remarks,
                    range: baseRange,
                },
                COMPLETION_RANK.SOURCE_COLUMN,
                `source-column:${qualifier.toLowerCase()}:${col.name.toLowerCase()}`,
            );
        });
    });
}

export async function collectFallbackSuggestions(
    ctx: SqlCompletionRuntimeContext,
    parserEntityTypes: Set<string>,
    parserKeywords: Set<string>,
): Promise<void> {
    const { monaco, baseRange, word, snapshot, scopeAnalysis, collector } = ctx;
    const currentDialect = snapshot.dialectMetadata;

    const keywordSet = new Set<string>(
        currentDialect?.keywords?.length ? currentDialect.keywords : FALLBACK_SQL_KEYWORDS,
    );
    parserKeywords.forEach((kw) => keywordSet.add(kw));

    keywordSet.forEach((keyword) => {
        const isGrammarValid = parserKeywords.has(keyword.toUpperCase());
        collector.push(
            {
                label: keyword,
                kind: monaco.languages.CompletionItemKind.Keyword,
                insertText: keyword,
                range: baseRange,
            },
            isGrammarValid ? COMPLETION_RANK.GRAMMAR_KEYWORD : COMPLETION_RANK.FALLBACK_KEYWORD,
            `keyword:${keyword.toLowerCase()}`,
        );
    });

    if (currentDialect) {
        currentDialect.dataTypes.forEach((dt) => {
            collector.push(
                {
                    label: dt,
                    kind: monaco.languages.CompletionItemKind.TypeParameter,
                    insertText: dt,
                    detail: 'Data Type',
                    range: baseRange,
                },
                COMPLETION_RANK.DATA_TYPE,
                `datatype:${dt.toLowerCase()}`,
            );
        });

        currentDialect.functions.forEach((func) => {
            const insertText = func.signature || `${func.name}($0)`;
            collector.push(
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
                parserEntityTypes.has('function')
                    ? COMPLETION_RANK.GRAMMAR_FUNCTION
                    : COMPLETION_RANK.FALLBACK_FUNCTION,
                `function:${func.name.toLowerCase()}`,
            );
        });
    }

    if (snapshot.parameters?.length) {
        snapshot.parameters.forEach((param) => {
            const token = `^[${param.key}]`;
            collector.push(
                {
                    label: token,
                    kind: monaco.languages.CompletionItemKind.Variable,
                    insertText: token,
                    filterText: `${token} ${param.key}`,
                    detail: param.detail ?? '任务参数',
                    documentation: param.documentation,
                    range: baseRange,
                },
                COMPLETION_RANK.PARAMETER,
                `param:${param.key.toLowerCase()}`,
            );
        });
    }

    pushCtes(ctx, scopeAnalysis.ctes, COMPLETION_RANK.FALLBACK_CTE);
    pushDatabases(ctx, snapshot.databases, COMPLETION_RANK.FALLBACK_DATABASE);

    const fallbackTables = snapshot.activeDb
        ? (await snapshot.loadTablesForDatabase(snapshot.activeDb, word.word || undefined))
        : snapshot.tables;
    pushTables(ctx, fallbackTables, COMPLETION_RANK.FALLBACK_TABLE);

    if (snapshot.activeDb) {
        fallbackTables.forEach((table) => {
            const cachedCols = snapshot.getCachedColumns(snapshot.activeDb, table.name);
            if (!cachedCols) return;
            cachedCols.forEach((col) => {
                collector.push(
                    {
                        label: col.name,
                        kind: monaco.languages.CompletionItemKind.Field,
                        insertText: col.name,
                        detail: `Column of ${table.name} (${col.type})`,
                        documentation: col.remarks,
                        range: baseRange,
                    },
                    COMPLETION_RANK.FALLBACK_COLUMN,
                    `column:${table.name.toLowerCase()}:${col.name.toLowerCase()}`,
                );
            });
        });
    }
}
