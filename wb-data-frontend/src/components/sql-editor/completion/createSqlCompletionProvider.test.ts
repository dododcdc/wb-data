import { describe, expect, it, vi } from 'vitest';
import type * as Monaco from 'monaco-editor';
import {
    registerSqlCompletionProvider,
    type SqlCompletionContextSnapshot,
} from './createSqlCompletionProvider';

interface RegisteredProviderHarness {
    provide: (
        fullText: string,
        lineNumber: number,
        column: number,
        modelUri?: string,
    ) => Promise<Monaco.languages.CompletionItem[]>;
}

function createFakeMonaco(): {
    monaco: typeof Monaco;
    getProvider: () => RegisteredProviderHarness;
} {
    let capturedProvider: Monaco.languages.CompletionItemProvider | null = null;

    const monaco = {
        languages: {
            CompletionItemKind: {
                Field: 4,
                Variable: 5,
                Struct: 21,
                Module: 8,
                Keyword: 17,
                TypeParameter: 24,
                Function: 1,
            },
            CompletionItemInsertTextRule: {
                InsertAsSnippet: 4,
            },
            registerCompletionItemProvider: vi.fn((_lang: string, provider: Monaco.languages.CompletionItemProvider) => {
                capturedProvider = provider;
                return { dispose: vi.fn() };
            }),
        },
    } as unknown as typeof Monaco;

    return {
        monaco,
        getProvider: () => ({
            provide: async (fullText: string, lineNumber: number, column: number, modelUri = 'inmemory://model/1') => {
                if (!capturedProvider) {
                    throw new Error('Provider not registered');
                }
                const lines = fullText.split('\n');
                const getOffsetAt = (pos: { lineNumber: number; column: number }) => {
                    let offset = 0;
                    for (let i = 0; i < pos.lineNumber - 1; i += 1) {
                        offset += lines[i].length + 1;
                    }
                    return offset + pos.column - 1;
                };
                const lineText = lines[lineNumber - 1] ?? '';
                const beforeLine = lineText.slice(0, column - 1);
                const wordMatch = /([a-zA-Z0-9_$]+)$/.exec(beforeLine);
                const word = wordMatch ? wordMatch[1] : '';
                const startColumn = column - word.length;

                const fakeModel = {
                    uri: { toString: () => modelUri },
                    getValue: () => fullText,
                    getOffsetAt,
                    getWordUntilPosition: () => ({
                        word,
                        startColumn,
                        endColumn: column,
                    }),
                } as unknown as Monaco.editor.ITextModel;

                const result = await capturedProvider.provideCompletionItems(
                    fakeModel,
                    { lineNumber, column } as Monaco.Position,
                    {} as Monaco.languages.CompletionContext,
                    {} as Monaco.CancellationToken,
                );
                return result?.suggestions ?? [];
            },
        }),
    };
}

function createBaseSnapshot(overrides?: Partial<SqlCompletionContextSnapshot>): SqlCompletionContextSnapshot {
    return {
        scopeKey: 'test:1',
        activeDb: 'app',
        databases: ['app', 'ods'],
        tables: [{ name: 'users', type: 'TABLE', remarks: 'Users table' }],
        dialectMetadata: {
            keywords: ['SELECT', 'FROM', 'WHERE'],
            functions: [
                {
                    name: 'DATE_FORMAT',
                    description: '格式化日期',
                    signature: "DATE_FORMAT(${1:date}, '${2:%Y-%m-%d}')",
                },
            ],
            dataTypes: ['BIGINT', 'VARCHAR'],
        },
        dialect: 'mysql',
        parameters: [
            { key: 'bizdate', detail: '系统时间 (yyyy-MM-dd)' },
            { key: 'region', detail: '固定值 (cn)' },
        ],
        getTargetModelUri: () => 'inmemory://model/1',
        loadTablesForDatabase: vi.fn(async (db: string) => {
            if (db === 'ods') {
                return [{ name: 'orders', type: 'TABLE', remarks: 'ODS Orders' }];
            }
            return [
                { name: 'users', type: 'TABLE', remarks: 'Users table' },
                { name: 'orders', type: 'TABLE', remarks: 'App Orders' },
            ];
        }),
        loadColumnsForTable: vi.fn(async (db: string, table: string) => {
            if (table === 'orders') {
                return [
                    { name: 'order_id', type: 'BIGINT', size: 20, nullable: false, remarks: 'Order ID', primaryKey: true },
                    { name: 'user_id', type: 'BIGINT', size: 20, nullable: false, remarks: 'User FK', primaryKey: false },
                    { name: 'amount', type: 'DECIMAL', size: 10, nullable: false, remarks: 'Amount', primaryKey: false },
                ];
            }
            if (db === 'app' && table === 'users') {
                return [
                    { name: 'id', type: 'BIGINT', size: 20, nullable: false, remarks: 'PK', primaryKey: true },
                    { name: 'user_id', type: 'BIGINT', size: 20, nullable: false, remarks: 'User ID', primaryKey: true },
                    { name: 'email', type: 'VARCHAR', size: 128, nullable: true, remarks: 'Email', primaryKey: false },
                ];
            }
            return [];
        }),
        getCachedColumns: vi.fn(() => undefined),
        analyzeCompletion: vi.fn(async () => ({ entityTypes: [], keywords: [] })),
        ...overrides,
    };
}

describe('registerSqlCompletionProvider', () => {
    it('supports cross-database table and column dot completion', async () => {
        const { monaco, getProvider } = createFakeMonaco();
        const snapshot = createBaseSnapshot();
        registerSqlCompletionProvider(monaco, () => snapshot);
        const provider = getProvider();

        const dbTables = await provider.provide('SELECT * FROM ods.', 1, 19);
        expect(dbTables.map((item) => item.label)).toContain('orders');

        const crossDbCols = await provider.provide('SELECT ods.orders. FROM ods.orders', 1, 19);
        expect(crossDbCols.map((item) => item.label)).toContain('order_id');
    });

    it('resolves aliases pointing to cross-database tables in SELECT and dot contexts', async () => {
        const { monaco, getProvider } = createFakeMonaco();
        const snapshot = createBaseSnapshot();
        registerSqlCompletionProvider(monaco, () => snapshot);
        const provider = getProvider();

        const aliasDot = await provider.provide('SELECT o. FROM ods.orders o', 1, 10);
        expect(aliasDot.map((item) => item.label)).toEqual(['order_id', 'user_id', 'amount']);

        const selectCols = await provider.provide('SELECT  FROM ods.orders o', 1, 8);
        expect(selectCols.some((item) => item.insertText === 'o.order_id')).toBe(true);
    });

    it('completes offline ^[param] inside strings and normal SQL while suppressing SQL in comments', async () => {
        const { monaco, getProvider } = createFakeMonaco();
        const snapshot = createBaseSnapshot();
        registerSqlCompletionProvider(monaco, () => snapshot);
        const provider = getProvider();

        const paramSuggestions = await provider.provide("SELECT * FROM users WHERE dt = '^[biz'", 1, 38);
        expect(paramSuggestions.map((item) => item.label)).toEqual(['^[bizdate]', '^[region]']);
        expect(paramSuggestions[0].range).toEqual({
            startLineNumber: 1,
            endLineNumber: 1,
            startColumn: 33,
            endColumn: 38,
        });

        const normalStringSuggestions = await provider.provide("SELECT * FROM users WHERE dt = '2026'", 1, 36);
        expect(normalStringSuggestions).toEqual([]);

        const commentSuggestions = await provider.provide('-- SELECT ^[biz', 1, 16);
        expect(commentSuggestions).toEqual([]);
    });

    it('scopes suggestions to target model URI and includes dialect function snippets', async () => {
        const { monaco, getProvider } = createFakeMonaco();
        const snapshot = createBaseSnapshot();
        registerSqlCompletionProvider(monaco, () => snapshot);
        const provider = getProvider();

        const otherModelSuggestions = await provider.provide('SELECT ', 1, 8, 'inmemory://model/other');
        expect(otherModelSuggestions).toEqual([]);

        const generalSuggestions = await provider.provide('DATE_', 1, 6);
        const dateFormat = generalSuggestions.find((item) => item.label === 'DATE_FORMAT');
        expect(dateFormat).toBeDefined();
        expect(dateFormat?.insertText).toBe("DATE_FORMAT(${1:date}, '${2:%Y-%m-%d}')");
        expect(dateFormat?.insertTextRules).toBe(4);
    });

    it('resolves CTE columns, derived subquery columns, and recommends JOIN ON conditions', async () => {
        const { monaco, getProvider } = createFakeMonaco();
        const snapshot = createBaseSnapshot();
        registerSqlCompletionProvider(monaco, () => snapshot);
        const provider = getProvider();

        const cteSql = 'WITH order_totals AS (SELECT o.user_id, SUM(o.amount) AS total_amt FROM ods.orders o GROUP BY o.user_id) SELECT ot. FROM order_totals ot';
        const cteDot = await provider.provide(cteSql, 1, cteSql.indexOf('ot.') + 4);
        expect(cteDot.map((item) => item.label)).toEqual(['user_id', 'total_amt']);

        const fromCteSql = 'WITH order_totals AS (SELECT 1 AS a) SELECT * FROM ';
        const relationWithCte = await provider.provide(fromCteSql, 1, fromCteSql.length + 1);
        expect(relationWithCte.map((item) => item.label)).toContain('order_totals');

        const subSql = 'SELECT s. FROM (SELECT u.email AS user_email FROM users u) s';
        const subDot = await provider.provide(subSql, 1, subSql.indexOf('s.') + 3);
        expect(subDot.map((item) => item.label)).toEqual(['user_email']);

        const joinSql = 'SELECT * FROM app.users u JOIN ods.orders o ON ';
        const joinRecs = await provider.provide(joinSql, 1, joinSql.length + 1);
        expect(joinRecs.map((item) => item.label)).toContain('o.user_id = u.user_id');
        expect(joinRecs.map((item) => item.label)).toContain('o.user_id = u.id');
    });

    it('boosts grammatically valid keywords from AST parser analysis', async () => {
        const { monaco, getProvider } = createFakeMonaco();
        const snapshot = createBaseSnapshot({
            analyzeCompletion: vi.fn(async () => ({
                entityTypes: [],
                keywords: ['HAVING', 'ORDER BY'],
            })),
        });
        registerSqlCompletionProvider(monaco, () => snapshot);
        const provider = getProvider();

        const suggestions = await provider.provide('SELECT id FROM users ', 1, 22);
        const having = suggestions.find((item) => item.label === 'HAVING');
        const where = suggestions.find((item) => item.label === 'WHERE');

        expect(having?.sortText?.startsWith('45')).toBe(true);
        expect(where?.sortText?.startsWith('70')).toBe(true);
    });

    it('suggests IF / IF NOT EXISTS / NOT / EXISTS in CREATE and DROP DDL contexts without leaking noisy relation keywords', async () => {
        const { monaco, getProvider } = createFakeMonaco();
        const snapshot = createBaseSnapshot({
            dialect: 'hive',
            analyzeCompletion: vi.fn(async (sql) => {
                if (sql.startsWith('SELECT * FROM')) {
                    return { entityTypes: ['table', 'view'], keywords: ['UNIQUEJOIN', 'LATERAL'] };
                }
                return { entityTypes: [], keywords: [] };
            }),
        });
        registerSqlCompletionProvider(monaco, () => snapshot);
        const provider = getProvider();

        const createTableI = await provider.provide('CREATE TABLE i', 1, 15);
        expect(createTableI.map((item) => item.label)).toEqual(expect.arrayContaining(['IF', 'IF NOT EXISTS', 'app', 'ods']));
        expect(createTableI.some((item) => item.label === 'users')).toBe(false);
        expect(createTableI.find((item) => item.label === 'IF')?.sortText?.startsWith('02')).toBe(true);

        const createExternalTableI = await provider.provide('CREATE EXTERNAL TABLE i', 1, 24);
        expect(createExternalTableI.map((item) => item.label)).toEqual(expect.arrayContaining(['IF', 'IF NOT EXISTS']));

        const createTableIfN = await provider.provide('CREATE TABLE IF n', 1, 18);
        expect(createTableIfN.map((item) => item.label)).toEqual(['NOT EXISTS', 'NOT']);

        const createTableIfNotE = await provider.provide('CREATE TABLE IF NOT e', 1, 22);
        expect(createTableIfNotE.map((item) => item.label)).toEqual(['EXISTS']);

        const afterIfNotExists = await provider.provide('CREATE TABLE IF NOT EXISTS ', 1, 28);
        expect(afterIfNotExists.map((item) => item.label)).toEqual(['app', 'ods']);

        const dropTableI = await provider.provide('DROP TABLE i', 1, 13);
        expect(dropTableI.map((item) => item.label)).toEqual(expect.arrayContaining(['IF', 'IF EXISTS', 'app', 'ods', 'users', 'orders']));

        const dropTableIfExists = await provider.provide('DROP TABLE IF EXISTS ', 1, 22);
        expect(dropTableIfExists.map((item) => item.label)).toEqual(expect.arrayContaining(['app', 'ods', 'users', 'orders']));

        const createDbI = await provider.provide('CREATE DATABASE i', 1, 18);
        expect(createDbI.map((item) => item.label)).toEqual(['IF NOT EXISTS', 'IF', 'app', 'ods']);
        expect(createDbI.find((item) => item.label === 'IF')?.sortText?.startsWith('02')).toBe(true);

        const dropDbI = await provider.provide('DROP DATABASE i', 1, 16);
        expect(dropDbI.map((item) => item.label)).toEqual(['IF EXISTS', 'IF', 'app', 'ods']);

        const selectFrom = await provider.provide('SELECT * FROM ', 1, 15);
        expect(selectFrom.some((item) => item.label === 'UNIQUEJOIN' || item.label === 'LATERAL')).toBe(false);
        expect(selectFrom.map((item) => item.label)).toContain('users');
    });

    it('suggests all matching tables in target database even after an unterminated CREATE TABLE statement above', async () => {
        const { monaco, getProvider } = createFakeMonaco();
        const snapshot = createBaseSnapshot({
            dialect: 'hive',
            activeDb: 'default',
            databases: ['default', 'dm_crm'],
            tables: [],
            loadTablesForDatabase: vi.fn(async (db: string) => {
                if (db === 'dm_crm') {
                    return [
                        { name: 'dm_store_product_sales_d', type: 'TABLE', remarks: '' },
                        { name: 'dwd_article_code_all_d', type: 'TABLE', remarks: '' },
                        { name: 'dwd_series_code_all_d', type: 'TABLE', remarks: '' },
                    ];
                }
                return [];
            }),
        });
        registerSqlCompletionProvider(monaco, () => snapshot);
        const provider = getProvider();

        const editorSql = [
            'CREATE TABLE if NOT EXISTS dm_crm.dwd_article_code_all_d',
            '(',
            "  id string COMMENT 'id'",
            ') PARTITIONED by (dayno int )',
            'stored as orc',
            '',
            'select * from dm_crm.dwd',
        ].join('\n');

        const suggestions = await provider.provide(editorSql, 7, 'select * from dm_crm.dwd'.length + 1);
        expect(suggestions.map((item) => item.label)).toEqual([
            'dm_store_product_sales_d',
            'dwd_article_code_all_d',
            'dwd_series_code_all_d',
        ]);
    });
});
