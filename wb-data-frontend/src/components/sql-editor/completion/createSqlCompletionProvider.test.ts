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
        parameters: [
            { key: 'bizdate', detail: '系统时间 (yyyy-MM-dd)' },
            { key: 'region', detail: '固定值 (cn)' },
        ],
        getTargetModelUri: () => 'inmemory://model/1',
        loadTablesForDatabase: vi.fn(async (db: string) => {
            if (db === 'ods') {
                return [{ name: 'orders', type: 'TABLE', remarks: 'ODS Orders' }];
            }
            return [{ name: 'users', type: 'TABLE', remarks: 'Users table' }];
        }),
        loadColumnsForTable: vi.fn(async (db: string, table: string) => {
            if (db === 'ods' && table === 'orders') {
                return [{ name: 'order_id', type: 'BIGINT', size: 20, nullable: false, remarks: 'Order ID', primaryKey: true }];
            }
            if (db === 'app' && table === 'users') {
                return [{ name: 'user_id', type: 'BIGINT', size: 20, nullable: false, remarks: 'User ID', primaryKey: true }];
            }
            return [];
        }),
        getCachedColumns: vi.fn(() => undefined),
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
        expect(aliasDot.map((item) => item.label)).toEqual(['order_id']);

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
});
