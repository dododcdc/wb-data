import { describe, expect, it, vi } from 'vitest';
import type * as Monaco from 'monaco-editor';
import type { SqlCompletionContextSnapshot } from './createSqlCompletionProvider';
import { registerSqlHoverProvider } from './createSqlHoverProvider';

function createHoverHarness() {
    let capturedProvider: Monaco.languages.HoverProvider | null = null;

    const monaco = {
        languages: {
            registerHoverProvider: vi.fn((_lang: string, provider: Monaco.languages.HoverProvider) => {
                capturedProvider = provider;
                return { dispose: vi.fn() };
            }),
        },
    } as unknown as typeof Monaco;

    return {
        monaco,
        hover: async (fullText: string, lineNumber: number, column: number) => {
            if (!capturedProvider) throw new Error('HoverProvider not registered');
            const lines = fullText.split('\n');
            const model = {
                uri: { toString: () => 'inmemory://model/1' },
                getValue: () => fullText,
                getLineContent: (ln: number) => lines[ln - 1] ?? '',
                getOffsetAt: (pos: { lineNumber: number; column: number }) => {
                    let offset = 0;
                    for (let i = 0; i < pos.lineNumber - 1; i += 1) {
                        offset += lines[i].length + 1;
                    }
                    return offset + pos.column - 1;
                },
            } as unknown as Monaco.editor.ITextModel;

            return capturedProvider.provideHover(
                model,
                { lineNumber, column } as Monaco.Position,
                {} as Monaco.CancellationToken,
            );
        },
    };
}

describe('registerSqlHoverProvider', () => {
    it('renders hover markdown for ^[param], alias.column, CTE, and dialect functions', async () => {
        const { monaco, hover } = createHoverHarness();
        const snapshot: SqlCompletionContextSnapshot = {
            scopeKey: 'test:1',
            activeDb: 'app',
            databases: ['app'],
            tables: [{ name: 'users', type: 'TABLE', remarks: '用户信息表' }],
            dialectMetadata: {
                keywords: ['SELECT'],
                functions: [
                    { name: 'DATE_FORMAT', description: '按格式串格式化日期', signature: "DATE_FORMAT(${1:date}, '${2:%Y-%m-%d}')" },
                ],
                dataTypes: ['BIGINT'],
            },
            parameters: [
                { key: 'bizdate', detail: '系统时间 (yyyy-MM-dd)', documentation: '业务日期分区参数' },
            ],
            getTargetModelUri: () => 'inmemory://model/1',
            loadTablesForDatabase: vi.fn(async () => [{ name: 'users', type: 'TABLE', remarks: '用户信息表' }]),
            loadColumnsForTable: vi.fn(async () => [
                { name: 'id', type: 'BIGINT', size: 20, nullable: false, remarks: '用户主键', primaryKey: true },
            ]),
            getCachedColumns: vi.fn(() => undefined),
        };

        registerSqlHoverProvider(monaco, () => snapshot);

        const sql = "WITH u_cte AS (SELECT u.id FROM users u) SELECT DATE_FORMAT(u.id, '%Y-%m-%d') FROM u_cte WHERE dt = '^[bizdate]'";

        const paramHover = await hover(sql, 1, sql.indexOf('bizdate') + 2);
        expect(paramHover?.contents[0]).toMatchObject({
            value: expect.stringContaining('`^[bizdate]`'),
        });
        expect(paramHover?.contents[0]).toMatchObject({
            value: expect.stringContaining('业务日期分区参数'),
        });

        const funcHover = await hover(sql, 1, sql.indexOf('DATE_FORMAT') + 3);
        expect(funcHover?.contents[0]).toMatchObject({
            value: expect.stringContaining('按格式串格式化日期'),
        });

        const cteHover = await hover(sql, 1, sql.lastIndexOf('u_cte') + 2);
        expect(cteHover?.contents[0]).toMatchObject({
            value: expect.stringContaining('**CTE** `u_cte`'),
        });

        const colHover = await hover(sql, 1, sql.indexOf('u.id') + 4);
        expect(colHover?.contents[0]).toMatchObject({
            value: expect.stringContaining('用户主键'),
        });
    });

    it('skips table and CTE hover when skipTableAndCteHover is enabled while keeping column, param, and function hover', async () => {
        const { monaco, hover } = createHoverHarness();
        const snapshot: SqlCompletionContextSnapshot = {
            scopeKey: 'test:1',
            activeDb: 'app',
            databases: ['app'],
            tables: [{ name: 'users', type: 'TABLE', remarks: '用户信息表' }],
            dialectMetadata: {
                keywords: ['SELECT'],
                functions: [
                    { name: 'COUNT', description: '统计行数', signature: 'COUNT(${1:*})' },
                ],
                dataTypes: ['BIGINT'],
            },
            parameters: [{ key: 'bizdate', detail: '系统时间' }],
            getTargetModelUri: () => 'inmemory://model/1',
            loadTablesForDatabase: vi.fn(async () => [{ name: 'users', type: 'TABLE', remarks: '用户信息表' }]),
            loadColumnsForTable: vi.fn(async () => [
                { name: 'id', type: 'BIGINT', size: 20, nullable: false, remarks: '用户主键', primaryKey: true },
            ]),
            getCachedColumns: vi.fn(() => undefined),
        };

        registerSqlHoverProvider(monaco, () => snapshot, { skipTableAndCteHover: true });

        const sql = "WITH u_cte AS (SELECT id FROM app.users) SELECT COUNT(u.id) FROM u_cte u WHERE dt = '^[bizdate]'";

        expect(await hover(sql, 1, sql.indexOf('app.users') + 5)).toBeNull();
        expect(await hover(sql, 1, sql.lastIndexOf('u_cte') + 2)).toBeNull();
        expect(await hover(sql, 1, sql.indexOf('COUNT') + 2)).not.toBeNull();
        expect(await hover(sql, 1, sql.indexOf('bizdate') + 2)).not.toBeNull();
    });
});
