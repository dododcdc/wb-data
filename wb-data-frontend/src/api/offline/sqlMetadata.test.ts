import { beforeEach, describe, expect, it, vi } from 'vitest';

const requestMock = vi.hoisted(() => ({
    get: vi.fn(),
}));

vi.mock('../../utils/request', () => ({
    default: requestMock,
}));

import {
    getOfflineSqlColumns,
    getOfflineSqlDatabases,
    getOfflineSqlDialect,
    getOfflineSqlDialectByType,
    getOfflineSqlTableDdl,
    getOfflineSqlTables,
} from './sqlMetadata';

describe('offline sql metadata API', () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    it('calls group-scoped offline SQL metadata endpoints with encoded parameters', async () => {
        await getOfflineSqlDatabases(4, 10);
        await getOfflineSqlTables(4, 10, { databaseName: 'ods', keyword: 'order', page: 1, size: 500 });
        await getOfflineSqlColumns(4, 10, 'analytics', 'dwd.orders');
        await getOfflineSqlTableDdl(4, 10, 'analytics', 'dwd.orders');
        await getOfflineSqlDialect(4, 10);
        await getOfflineSqlDialectByType(4, 'HIVE_SQL');

        expect(requestMock.get).toHaveBeenNthCalledWith(
            1,
            '/api/v1/groups/4/offline/sql/datasources/10/databases',
        );
        expect(requestMock.get).toHaveBeenNthCalledWith(
            2,
            '/api/v1/groups/4/offline/sql/datasources/10/tables',
            { params: { databaseName: 'ods', keyword: 'order', page: 1, size: 500 } },
        );
        expect(requestMock.get).toHaveBeenNthCalledWith(
            3,
            '/api/v1/groups/4/offline/sql/datasources/10/columns',
            { params: { databaseName: 'analytics', tableName: 'dwd.orders' } },
        );
        expect(requestMock.get).toHaveBeenNthCalledWith(
            4,
            '/api/v1/groups/4/offline/sql/datasources/10/ddl',
            { params: { databaseName: 'analytics', tableName: 'dwd.orders' } },
        );
        expect(requestMock.get).toHaveBeenNthCalledWith(
            5,
            '/api/v1/groups/4/offline/sql/datasources/10/dialect',
        );
        expect(requestMock.get).toHaveBeenNthCalledWith(
            6,
            '/api/v1/groups/4/offline/sql/dialects/HIVE_SQL',
        );
    });
});
