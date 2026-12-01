import request from '../../utils/request';
import type { ColumnMetadata, DialectMetadata, PageResult, TableSummary } from '../query';
import { offlinePath } from './shared';

export interface OfflineSqlTableQuery {
    databaseName: string;
    keyword?: string;
    page?: number;
    size?: number;
}

export const getOfflineSqlDatabases = (groupId: number, dataSourceId: number) => {
    return request.get<unknown, string[]>(
        offlinePath(groupId, `/sql/datasources/${dataSourceId}/databases`),
    );
};

export const getOfflineSqlTables = (
    groupId: number,
    dataSourceId: number,
    params: OfflineSqlTableQuery,
) => {
    return request.get<unknown, PageResult<TableSummary>>(
        offlinePath(groupId, `/sql/datasources/${dataSourceId}/tables`),
        { params },
    );
};

export const getOfflineSqlColumns = (
    groupId: number,
    dataSourceId: number,
    databaseName: string,
    tableName: string,
) => {
    return request.get<unknown, ColumnMetadata[]>(
        offlinePath(groupId, `/sql/datasources/${dataSourceId}/columns`),
        { params: { databaseName, tableName } },
    );
};

export const getOfflineSqlTableDdl = (
    groupId: number,
    dataSourceId: number,
    databaseName: string,
    tableName: string,
) => {
    return request.get<unknown, string>(
        offlinePath(groupId, `/sql/datasources/${dataSourceId}/ddl`),
        { params: { databaseName, tableName } },
    );
};

export const getOfflineSqlDialect = (groupId: number, dataSourceId: number) => {
    return request.get<unknown, DialectMetadata>(
        offlinePath(groupId, `/sql/datasources/${dataSourceId}/dialect`),
    );
};

export const getOfflineSqlDialectByType = (groupId: number, dataSourceType: string) => {
    return request.get<unknown, DialectMetadata>(
        offlinePath(groupId, `/sql/dialects/${encodeURIComponent(dataSourceType)}`),
    );
};
