import request from '../utils/request';

export interface ColumnMetadata {
    name: string;
    type: string;
    size: number;
    nullable: boolean;
    remarks: string;
    primaryKey: boolean;
}

export interface TableMetadata {
    name: string;
    type: string;
    remarks: string;
    columns: ColumnMetadata[];
}

export interface TableSummary {
    name: string;
    type: string;
    remarks: string;
}

export interface PageResult<T> {
    data: T[];
    total: number;
    page: number;
    size: number;
}

export interface QueryResult {
    resultId?: string | null;
    columns: ColumnMetadata[];
    rows: Record<string, unknown>[];
    executionTimeMs: number;
    message: string;
    truncated: boolean;
    rowLimit: number;
    page?: number;
    pageSize?: number;
    totalRows?: number;
    totalPages?: number;
    hasNextPage?: boolean;
    hasPreviousPage?: boolean;
}

export type QueryExportTaskStatus = 'PENDING' | 'RUNNING' | 'SUCCESS' | 'FAILED';

export interface QueryExportTask {
    taskId: string;
    format: string;
    status: QueryExportTaskStatus;
    fileName: string | null;
    exportedRows: number | null;
    rowLimit: number | null;
    truncated: boolean;
    errorMessage: string | null;
    createdAt: string;
    updatedAt: string;
}

export type QueryHistoryStatus = 'SUCCESS' | 'FAILED';

export interface QueryHistoryItem {
    id: number;
    dataSourceId: number | null;
    dataSourceName: string;
    dataSourceType: string | null;
    databaseName: string | null;
    sql: string;
    status: QueryHistoryStatus;
    executionTimeMs: number;
    rowCount: number | null;
    errorMessage: string | null;
    executedAt: string;
}

export interface QueryHistoryPage {
    records: QueryHistoryItem[];
    total: number;
    size: number;
    current: number;
    pages: number;
}

export interface GetQueryHistoryParams {
    groupId: number;
    dataSourceId?: number;
    status?: QueryHistoryStatus;
    keyword?: string;
    page?: number;
    size?: number;
}

export interface FunctionMetadata {
    name: string;
    description: string;
    signature: string;
}

export interface DialectMetadata {
    keywords: string[];
    functions: FunctionMetadata[];
    dataTypes: string[];
}

export const getMetadataDatabases = (dataSourceId: number) => {
    return request.get<unknown, string[]>(`/api/v1/query/metadata/${dataSourceId}/databases`);
};

export const getMetadataTables = (dataSourceId: number, databaseName: string, keyword?: string, page?: number, size?: number) => {
    const params = new URLSearchParams();
    if (keyword) params.set('keyword', keyword);
    if (page !== undefined) params.set('page', String(page));
    if (size !== undefined) params.set('size', String(size));
    const qs = params.toString();
    return request.get<unknown, PageResult<TableSummary>>(
        `/api/v1/query/metadata/${dataSourceId}/${encodeURIComponent(databaseName)}/tables${qs ? '?' + qs : ''}`,
    );
};

export const getMetadataColumns = (dataSourceId: number, databaseName: string, tableName: string) => {
    return request.get<unknown, ColumnMetadata[]>(
        `/api/v1/query/metadata/${dataSourceId}/${encodeURIComponent(databaseName)}/tables/${encodeURIComponent(tableName)}/columns`,
    );
};

export const getMetadataTableDdl = (dataSourceId: number, databaseName: string, tableName: string) => {
    return request.get<unknown, string>(
        `/api/v1/query/metadata/${dataSourceId}/${encodeURIComponent(databaseName)}/tables/${encodeURIComponent(tableName)}/ddl`,
    );
};

export interface HighRiskConfirmationPayload {
    code: 'HIGH_RISK_SQL_CONFIRMATION_REQUIRED';
    kind: 'DROP' | 'TRUNCATE' | 'DELETE_NO_WHERE' | 'UPDATE_NO_WHERE';
    label: string;
    summary: string;
    dataSourceName?: string;
    databaseName?: string;
}

export interface ExecuteQueryOptions {
    page?: number;
    pageSize?: number;
    signal?: AbortSignal;
    confirmHighRisk?: boolean;
    queryId?: string;
}

export interface QueryCancelResponse {
    queryId: string;
    cancelled: boolean;
    status: string;
}

export const executeQuery = (
    dataSourceId: number,
    sql: string,
    database?: string,
    signalOrOptions?: AbortSignal | ExecuteQueryOptions,
) => {
    const isSignal = Boolean(signalOrOptions && 'aborted' in signalOrOptions);
    const options: ExecuteQueryOptions = isSignal
        ? { signal: signalOrOptions as AbortSignal }
        : ((signalOrOptions as ExecuteQueryOptions | undefined) ?? {});
    return request.post<unknown, QueryResult>(`/api/v1/query/execute/${dataSourceId}`, {
        sql,
        database,
        ...(options.page !== undefined ? { page: options.page } : {}),
        ...(options.pageSize !== undefined ? { pageSize: options.pageSize } : {}),
        ...(options.confirmHighRisk ? { confirmHighRisk: true } : {}),
        ...(options.queryId ? { queryId: options.queryId } : {}),
    }, {
        timeout: 65_000,
        ...(options.signal ? { signal: options.signal } : {}),
        headers: {
            'Content-Type': 'application/json',
        },
    });
};

export const cancelQueryExecution = (queryId: string) => {
    return request.post<unknown, QueryCancelResponse>(
        `/api/v1/query/cancel/${encodeURIComponent(queryId)}`,
    );
};

export const getQueryResultPage = (
    resultId: string,
    page: number,
    pageSize: number,
    signal?: AbortSignal,
) => {
    const params = new URLSearchParams({
        page: String(page),
        pageSize: String(pageSize),
    });
    return request.get<unknown, QueryResult>(
        `/api/v1/query/results/${encodeURIComponent(resultId)}?${params.toString()}`,
        signal ? { signal } : undefined,
    );
};

export const getDialectMetadata = (dataSourceId: number) => {
    return request.get<unknown, DialectMetadata>(`/api/v1/query/metadata/${dataSourceId}/dialect`);
};

export const createQueryExportTask = (dataSourceId: number, sql: string, database?: string, format = 'csv') => {
    return request.post<unknown, QueryExportTask>(`/api/v1/query/export/${dataSourceId}/tasks`, {
        sql,
        database,
        format,
    }, {
        headers: {
            'Content-Type': 'application/json',
        },
    });
};

export const listQueryExportTasks = () => {
    return request.get<unknown, QueryExportTask[]>(`/api/v1/query/export/tasks`);
};

export const cancelQueryExportTask = (taskId: string) => {
    return request.post<unknown, QueryExportTask>(
        `/api/v1/query/export/tasks/${encodeURIComponent(taskId)}/cancel`,
    );
};

export const getQueryExportTaskDownloadUrl = (taskId: string) => {
    return `/api/v1/query/export/tasks/${encodeURIComponent(taskId)}/download`;
};

export const getQueryHistory = ({
    groupId,
    dataSourceId,
    status,
    keyword,
    page = 1,
    size = 30,
}: GetQueryHistoryParams) => {
    const params = new URLSearchParams({
        groupId: String(groupId),
        page: String(page),
        size: String(size),
    });
    if (dataSourceId !== undefined) {
        params.set('dataSourceId', String(dataSourceId));
    }
    if (status) {
        params.set('status', status);
    }
    if (keyword && keyword.trim()) {
        params.set('keyword', keyword.trim());
    }
    return request.get<unknown, QueryHistoryPage>(`/api/v1/query/history?${params.toString()}`);
};

export const deleteQueryHistory = (historyId: number, groupId: number) => {
    const params = new URLSearchParams({ groupId: String(groupId) });
    return request.delete<unknown, null>(`/api/v1/query/history/${historyId}?${params.toString()}`);
};

export const clearQueryHistory = (groupId: number) => {
    const params = new URLSearchParams({ groupId: String(groupId) });
    return request.delete<unknown, number>(`/api/v1/query/history?${params.toString()}`);
};
