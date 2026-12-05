import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { renderHook } from '@testing-library/react';
import type * as Monaco from 'monaco-editor';
import type { ReactNode } from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import {
    getMetadataColumns,
    getMetadataTableDdl,
    getMetadataTables,
    type ColumnMetadata,
} from '../../../api/query';
import type { SqlCompletionContextSnapshot } from '../../../components/sql-editor/completion/createSqlCompletionProvider';
import { useSqlCompletion } from './useSqlCompletion';

const capturedGetSnapshot = vi.hoisted(() => ({ current: null as (() => SqlCompletionContextSnapshot) | null }));

vi.mock('../../../api/query', async () => {
    const actual = await vi.importActual<typeof import('../../../api/query')>('../../../api/query');
    return {
        ...actual,
        getMetadataTables: vi.fn(),
        getMetadataColumns: vi.fn(),
        getMetadataTableDdl: vi.fn(),
    };
});

vi.mock('../../../components/sql-editor/completion/createSqlCompletionProvider', () => ({
    registerSqlCompletionProvider: vi.fn((_monaco: typeof Monaco, getSnapshot: () => SqlCompletionContextSnapshot) => {
        capturedGetSnapshot.current = getSnapshot;
        return { dispose: vi.fn() };
    }),
}));

vi.mock('../../../components/sql-editor/completion/createSqlHoverProvider', () => ({
    registerSqlHoverProvider: vi.fn(() => ({ dispose: vi.fn() })),
}));

vi.mock('../../../components/sql-editor/hover/useSqlTableHoverCard', () => ({
    useSqlTableHoverCard: () => ({
        tableHoverCardProps: {
            state: null,
            onClose: vi.fn(),
            onMouseEnter: vi.fn(),
            onMouseLeave: vi.fn(),
            onInteractionLockChange: vi.fn(),
            onLoadTableDdl: vi.fn(async () => null),
        },
        attachEditor: vi.fn(() => ({ dispose: vi.fn() })),
    }),
}));

vi.mock('../../../components/sql-editor/analysis/sqlDiagnosticsController', () => ({
    attachSqlDiagnostics: vi.fn(() => ({ dispose: vi.fn(), revalidate: vi.fn() })),
}));

function createWrapper() {
    const queryClient = new QueryClient({
        defaultOptions: {
            queries: {
                retry: false,
            },
        },
    });
    return {
        queryClient,
        wrapper: ({ children }: { children: ReactNode }) => (
            <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
        ),
    };
}

describe('useSqlCompletion', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        capturedGetSnapshot.current = null;
    });

    it('caches completion tables and columns in TanStack Query and drops stale data immediately on invalidation', async () => {
        vi.mocked(getMetadataTables)
            .mockResolvedValueOnce({
                data: [{ name: 'old_table', type: 'TABLE', remarks: '' }],
                total: 1,
                page: 1,
                size: 500,
            })
            .mockResolvedValueOnce({
                data: [
                    { name: 'old_table', type: 'TABLE', remarks: '' },
                    { name: 'dwd_series_code_all_d', type: 'TABLE', remarks: '' },
                ],
                total: 2,
                page: 1,
                size: 500,
            });

        const colsV1: ColumnMetadata[] = [
            { name: 'id', type: 'STRING', size: 0, nullable: true, remarks: '', primaryKey: false },
        ];
        const colsV2: ColumnMetadata[] = [
            ...colsV1,
            { name: 'code', type: 'STRING', size: 0, nullable: true, remarks: '', primaryKey: false },
        ];
        vi.mocked(getMetadataColumns)
            .mockResolvedValueOnce(colsV1)
            .mockResolvedValueOnce(colsV2);
        vi.mocked(getMetadataTableDdl).mockResolvedValue('CREATE TABLE dm_crm.old_table (id STRING)');

        const loadColumns = vi.fn(async () => colsV1);
        const { wrapper, queryClient } = createWrapper();
        const { result } = renderHook(
            () => useSqlCompletion({
                groupId: 10,
                tables: [{ name: 'fallback_default_tbl', type: 'TABLE', remarks: '' }],
                databases: ['default', 'dm_crm'],
                columnCache: new Map(),
                dialectMetadata: null,
                dataSourceType: 'HIVE',
                activeDsId: '1',
                activeDb: 'dm_crm',
                loadColumns,
            }),
            { wrapper },
        );

        result.current.registerCompletionProvider({} as typeof Monaco);
        expect(capturedGetSnapshot.current).not.toBeNull();

        // 1. Loads tables via queryClient and serves cached copy on second call
        const firstTables = await capturedGetSnapshot.current!().loadTablesForDatabase('dm_crm');
        expect(firstTables.map((t) => t.name)).toEqual(['old_table']);
        expect(getMetadataTables).toHaveBeenCalledTimes(1);

        const secondTables = await capturedGetSnapshot.current!().loadTablesForDatabase('dm_crm');
        expect(secondTables.map((t) => t.name)).toEqual(['old_table']);
        expect(getMetadataTables).toHaveBeenCalledTimes(1);
        expect(capturedGetSnapshot.current!().tables.map((t) => t.name)).toEqual(['old_table']);

        // 2. Loads cross-db columns via queryClient and caches synchronously
        const loadedCrossCols = await capturedGetSnapshot.current!().loadColumnsForTable('ods_crm', 'src_tbl');
        expect(loadedCrossCols?.map((c) => c.name)).toEqual(['id']);
        expect(capturedGetSnapshot.current!().getCachedColumns('ods_crm', 'src_tbl')?.map((c) => c.name)).toEqual(['id']);

        // 3. Invalidating ['query', 'tables'] and ['query', 'columns'] immediately drops stale snapshot reads
        await queryClient.invalidateQueries({ queryKey: ['query', 'tables'] });
        await queryClient.invalidateQueries({ queryKey: ['query', 'columns'] });

        expect(capturedGetSnapshot.current!().tables.map((t) => t.name)).toEqual(['fallback_default_tbl']);
        expect(capturedGetSnapshot.current!().getCachedColumns('ods_crm', 'src_tbl')).toBeUndefined();

        const refreshedTables = await capturedGetSnapshot.current!().loadTablesForDatabase('dm_crm');
        expect(refreshedTables.map((t) => t.name)).toEqual(['old_table', 'dwd_series_code_all_d']);

        const refreshedCrossCols = await capturedGetSnapshot.current!().loadColumnsForTable('ods_crm', 'src_tbl');
        expect(refreshedCrossCols?.map((c) => c.name)).toEqual(['id', 'code']);
    });
});
