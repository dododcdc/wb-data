import { describe, expect, it, vi } from 'vitest';
import type { ColumnMetadata, DialectMetadata, TableSummary } from '../../../api/query';
import {
    createSqlCompletionMetadataStore,
    type SqlCompletionMetadataClient,
} from './sqlCompletionMetadataStore';

function createMockClient(overrides?: Partial<SqlCompletionMetadataClient>): SqlCompletionMetadataClient {
    const dialect: DialectMetadata = {
        keywords: ['SELECT', 'FROM'],
        functions: [],
        dataTypes: ['STRING'],
    };
    return {
        getDatabases: vi.fn(async () => ['default', 'dm_crm']),
        getTables: vi.fn(async () => ({
            data: [{ name: 'old_table', type: 'TABLE', remarks: '' }],
            total: 1,
            page: 1,
            size: 500,
        })),
        getColumns: vi.fn(async () => [
            { name: 'id', type: 'STRING', size: 0, nullable: true, remarks: '', primaryKey: false },
        ]),
        getDialect: vi.fn(async () => dialect),
        ...overrides,
    };
}

describe('sqlCompletionMetadataStore', () => {
    it('invalidates databases, tables, keyword search, and columns for target scope only while preserving dialect and other scopes', async () => {
        const store = createSqlCompletionMetadataStore();
        let tablesVersion = 1;
        let columnsVersion = 1;
        const clientA = createMockClient({
            getDatabases: vi.fn(async () => (tablesVersion === 1 ? ['default'] : ['default', 'dm_crm'])),
            getTables: vi.fn(async (_db, keyword) => {
                if (keyword) {
                    const matched: TableSummary[] = tablesVersion === 1
                        ? []
                        : [{ name: 'dwd_series_code_all_d', type: 'TABLE', remarks: '' }];
                    return { data: matched, total: matched.length, page: 1, size: 500 };
                }
                const base: TableSummary[] = [{ name: 't1', type: 'TABLE', remarks: '' }];
                if (tablesVersion > 1) {
                    base.push({ name: 'dwd_series_code_all_d', type: 'TABLE', remarks: '' });
                }
                return { data: base, total: 600, page: 1, size: 500 };
            }),
            getColumns: vi.fn(async (): Promise<ColumnMetadata[]> => (
                columnsVersion === 1
                    ? [{ name: 'id', type: 'STRING', size: 0, nullable: true, remarks: '', primaryKey: false }]
                    : [
                        { name: 'id', type: 'STRING', size: 0, nullable: true, remarks: '', primaryKey: false },
                        { name: 'code', type: 'STRING', size: 0, nullable: true, remarks: '', primaryKey: false },
                    ]
            )),
        });
        const clientB = createMockClient();

        await store.getDatabases('query:1', clientA);
        await store.getTablesForDatabase('query:1', 'dm_crm', clientA, 'dwd');
        await store.getColumnsForTable('query:1', 'dm_crm', 't1', clientA);
        await store.getDialect('query:1', clientA);

        await store.getDatabases('query:2', clientB);
        await store.getTablesForDatabase('query:2', 'dm_crm', clientB);
        await store.getColumnsForTable('query:2', 'dm_crm', 'old_table', clientB);

        tablesVersion = 2;
        columnsVersion = 2;
        store.invalidateScope('query:1');

        expect(store.getCachedDatabases('query:1')).toBeUndefined();
        expect(store.getCachedTables('query:1', 'dm_crm')).toBeUndefined();
        expect(store.getCachedColumns('query:1', 'dm_crm', 't1')).toBeUndefined();
        // Dialect metadata is static per datasource and preserved
        expect(store.getCachedDialect('query:1')).toBeDefined();

        // Other scopes are untouched
        expect(store.getCachedDatabases('query:2')).toEqual(['default', 'dm_crm']);
        expect(store.getCachedTables('query:2', 'dm_crm')?.map((t) => t.name)).toEqual(['old_table']);
        expect(store.getCachedColumns('query:2', 'dm_crm', 'old_table')?.map((c) => c.name)).toEqual(['id']);

        // Next reads for invalidated scope fetch fresh metadata including keyword search
        expect(await store.getDatabases('query:1', clientA)).toEqual(['default', 'dm_crm']);
        const refreshedTables = await store.getTablesForDatabase('query:1', 'dm_crm', clientA, 'dwd');
        expect(refreshedTables.map((t) => t.name)).toContain('dwd_series_code_all_d');
        const refreshedCols = await store.getColumnsForTable('query:1', 'dm_crm', 't1', clientA);
        expect(refreshedCols?.map((c) => c.name)).toEqual(['id', 'code']);
    });

    it('drops stale in-flight table fetches if invalidateScope runs before the request resolves', async () => {
        const store = createSqlCompletionMetadataStore();
        let resolveFirst!: (value: { data: TableSummary[]; total: number; page: number; size: number }) => void;
        const firstPromise = new Promise<{ data: TableSummary[]; total: number; page: number; size: number }>((resolve) => {
            resolveFirst = resolve;
        });

        const getTables = vi.fn()
            .mockReturnValueOnce(firstPromise)
            .mockResolvedValueOnce({
                data: [
                    { name: 'old_table', type: 'TABLE', remarks: '' },
                    { name: 'new_table', type: 'TABLE', remarks: '' },
                ],
                total: 2,
                page: 1,
                size: 500,
            });
        const client = createMockClient({ getTables });

        const inflightOld = store.getTablesForDatabase('query:1', 'dm_crm', client);
        store.invalidateScope('query:1');

        const freshPromise = store.getTablesForDatabase('query:1', 'dm_crm', client);

        resolveFirst({
            data: [{ name: 'old_table', type: 'TABLE', remarks: '' }],
            total: 1,
            page: 1,
            size: 500,
        });

        await inflightOld;
        const freshResult = await freshPromise;

        expect(freshResult.map((t) => t.name)).toEqual(['old_table', 'new_table']);
        expect(store.getCachedTables('query:1', 'dm_crm')?.map((t) => t.name)).toEqual(['old_table', 'new_table']);
    });
});
