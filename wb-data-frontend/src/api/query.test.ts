import { beforeEach, describe, expect, it, vi } from 'vitest';

const { getMock, postMock, deleteMock } = vi.hoisted(() => ({
    getMock: vi.fn(),
    postMock: vi.fn(),
    deleteMock: vi.fn(),
}));

vi.mock('../utils/request', () => ({
    default: {
        get: getMock,
        post: postMock,
        delete: deleteMock,
        defaults: { baseURL: '' },
    },
}));

import {
    cancelQueryExportTask,
    clearQueryHistory,
    deleteQueryHistory,
    executeQuery,
    getMetadataColumns,
    getMetadataTables,
    getQueryHistory,
    getQueryResultPage,
} from './query';

describe('query api', () => {
    beforeEach(() => {
        getMock.mockReset();
        postMock.mockReset();
        deleteMock.mockReset();
    });

    it('encodes special characters in databaseName and tableName for metadata requests', async () => {
        getMock.mockResolvedValue({});

        await getMetadataTables(7, 'my/db#1 name', 'ord', 1, 50);
        expect(getMock).toHaveBeenCalledWith(
            '/api/v1/query/metadata/7/my%2Fdb%231%20name/tables?keyword=ord&page=1&size=50',
        );

        await getMetadataColumns(7, 'my/db#1 name', 't/a b#1');
        expect(getMock).toHaveBeenCalledWith(
            '/api/v1/query/metadata/7/my%2Fdb%231%20name/tables/t%2Fa%20b%231/columns',
        );
    });

    it('configures executeQuery with a 65 second timeout above the backend JDBC timeout', async () => {
        postMock.mockResolvedValue({ columns: [], rows: [] });

        await executeQuery(7, 'SELECT 1', 'analytics');

        expect(postMock).toHaveBeenCalledWith(
            '/api/v1/query/execute/7',
            { sql: 'SELECT 1', database: 'analytics' },
            {
                timeout: 65_000,
                headers: {
                    'Content-Type': 'application/json',
                },
            },
        );
    });

    it('sends pagination options in executeQuery and supports getQueryResultPage and cancelQueryExportTask', async () => {
        postMock.mockResolvedValue({ resultId: 'r-1', page: 1, pageSize: 200 });
        getMock.mockResolvedValue({ resultId: 'r-1', page: 3, pageSize: 200 });

        await executeQuery(7, 'SELECT * FROM orders', 'analytics', { page: 1, pageSize: 200 });
        expect(postMock).toHaveBeenCalledWith(
            '/api/v1/query/execute/7',
            { sql: 'SELECT * FROM orders', database: 'analytics', page: 1, pageSize: 200 },
            {
                timeout: 65_000,
                headers: {
                    'Content-Type': 'application/json',
                },
            },
        );

        await executeQuery(7, 'DROP TABLE tmp_x', 'analytics', { page: 1, pageSize: 100, confirmHighRisk: true });
        expect(postMock).toHaveBeenCalledWith(
            '/api/v1/query/execute/7',
            { sql: 'DROP TABLE tmp_x', database: 'analytics', page: 1, pageSize: 100, confirmHighRisk: true },
            {
                timeout: 65_000,
                headers: {
                    'Content-Type': 'application/json',
                },
            },
        );

        await getQueryResultPage('r/1#a', 3, 200);
        expect(getMock).toHaveBeenCalledWith(
            '/api/v1/query/results/r%2F1%23a?page=3&pageSize=200',
            undefined,
        );

        await cancelQueryExportTask('task/1#a');
        expect(postMock).toHaveBeenCalledWith('/api/v1/query/export/tasks/task%2F1%23a/cancel');
    });

    it('supports listing, deleting, and clearing query history with groupId scoping', async () => {
        getMock.mockResolvedValue({ records: [], total: 0, size: 20, current: 2, pages: 0 });
        deleteMock.mockResolvedValue(null);

        await getQueryHistory({
            groupId: 12,
            dataSourceId: 7,
            status: 'FAILED',
            keyword: '  orders  ',
            page: 2,
            size: 20,
        });
        expect(getMock).toHaveBeenCalledWith(
            '/api/v1/query/history?groupId=12&page=2&size=20&dataSourceId=7&status=FAILED&keyword=orders',
        );

        await deleteQueryHistory(88, 12);
        expect(deleteMock).toHaveBeenCalledWith('/api/v1/query/history/88?groupId=12');

        deleteMock.mockResolvedValue(5);
        await clearQueryHistory(12);
        expect(deleteMock).toHaveBeenCalledWith('/api/v1/query/history?groupId=12');
    });
});
