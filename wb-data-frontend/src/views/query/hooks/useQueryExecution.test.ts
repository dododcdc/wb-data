import { act, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { QueryResult } from '../../../api/query';

import { useQueryExecution } from './useQueryExecution';

const {
    executeQueryMock,
    cancelQueryExecutionMock,
    getQueryResultPageMock,
    createQueryExportTaskMock,
    listQueryExportTasksMock,
    cancelQueryExportTaskMock,
    getQueryExportTaskDownloadUrlMock,
    requestMock,
} = vi.hoisted(() => ({
    executeQueryMock: vi.fn(),
    cancelQueryExecutionMock: vi.fn().mockResolvedValue({ queryId: 'q', cancelled: true, status: 'CANCELLED' }),
    getQueryResultPageMock: vi.fn(),
    createQueryExportTaskMock: vi.fn(),
    listQueryExportTasksMock: vi.fn(),
    cancelQueryExportTaskMock: vi.fn(),
    getQueryExportTaskDownloadUrlMock: vi.fn((taskId: string) => `/download/${taskId}`),
    requestMock: { get: vi.fn() },
}));

vi.mock('../../../api/query', () => ({
    executeQuery: executeQueryMock,
    cancelQueryExecution: cancelQueryExecutionMock,
    getQueryResultPage: getQueryResultPageMock,
    createQueryExportTask: createQueryExportTaskMock,
    listQueryExportTasks: listQueryExportTasksMock,
    cancelQueryExportTask: cancelQueryExportTaskMock,
    getQueryExportTaskDownloadUrl: getQueryExportTaskDownloadUrlMock,
}));

vi.mock('../../../utils/request', () => ({
    default: requestMock,
}));

describe('useQueryExecution download feedback', () => {
    afterEach(() => {
        vi.restoreAllMocks();
    });

    function blobWithText(text: string) {
        const blob = new Blob([text]);
        blob.text = async () => text;
        return blob;
    }

    it('shows user-visible feedback when export download fails', async () => {
        listQueryExportTasksMock.mockResolvedValue([]);
        requestMock.get.mockRejectedValue({
            response: { data: blobWithText('{"message":"下载地址已失效"}') },
        });

        const showFeedback = vi.fn();
        const params = {
            sql: 'select 1',
            result: null,
            queryError: '',
            loadingQuery: false,
            setResult: vi.fn(),
            setQueryError: vi.fn(),
            setLoadingQuery: vi.fn(),
            setSql: vi.fn(),
            selectedDsId: '1',
            selectedDb: '',
            getActiveDataSource: () => null,
            resultAutoOpen: false,
            resultCollapsed: false,
            setResultPanelState: vi.fn(),
            editorRef: { current: null },
            monacoRef: { current: null },
            showFeedback,
        } as Parameters<typeof useQueryExecution>[0] & { showFeedback: typeof showFeedback };

        const { result } = renderHook(() => useQueryExecution(params));

        await act(async () => {
            await result.current.downloadExportTask('task-1');
        });

        expect(showFeedback).toHaveBeenCalledWith({
            tone: 'error',
            title: '下载失败',
            detail: '下载地址已失效',
        });
    });

    it('falls back to the default message when the server response has no usable text', async () => {
        listQueryExportTasksMock.mockResolvedValue([]);
        requestMock.get.mockRejectedValue({
            response: { data: blobWithText('{"message":"   "}') },
        });

        const showFeedback = vi.fn();
        const params = {
            sql: 'select 1',
            result: null,
            queryError: '',
            loadingQuery: false,
            setResult: vi.fn(),
            setQueryError: vi.fn(),
            setLoadingQuery: vi.fn(),
            setSql: vi.fn(),
            selectedDsId: '1',
            selectedDb: '',
            getActiveDataSource: () => null,
            resultAutoOpen: false,
            resultCollapsed: false,
            setResultPanelState: vi.fn(),
            editorRef: { current: null },
            monacoRef: { current: null },
            showFeedback,
        } as Parameters<typeof useQueryExecution>[0] & { showFeedback: typeof showFeedback };

        const { result } = renderHook(() => useQueryExecution(params));

        await act(async () => {
            await result.current.downloadExportTask('task-2');
        });

        expect(showFeedback).toHaveBeenCalledWith({
            tone: 'error',
            title: '下载失败',
            detail: '请稍后重试',
        });
    });

    function createHookParams(overrides: Partial<Parameters<typeof useQueryExecution>[0]> = {}) {
        return {
            sql: 'select 1',
            result: null,
            queryError: '',
            loadingQuery: false,
            setResult: vi.fn(),
            setQueryError: vi.fn(),
            setLoadingQuery: vi.fn(),
            setSql: vi.fn(),
            selectedDsId: '1',
            selectedDb: 'crm_demo',
            getActiveDataSource: () => null,
            resultAutoOpen: false,
            resultCollapsed: false,
            setResultPanelState: vi.fn(),
            editorRef: { current: null },
            monacoRef: { current: null },
            showFeedback: vi.fn(),
            ...overrides,
        };
    }

    it('requires confirmation before running DROP / TRUNCATE / un-filtered DELETE, and invalidates schema on DDL', async () => {
        listQueryExportTasksMock.mockResolvedValue([]);
        executeQueryMock.mockResolvedValue({
            columns: [],
            rows: [],
            executionTimeMs: 8,
            message: 'Affected rows: 0',
            truncated: false,
            rowLimit: 500,
        } satisfies QueryResult);
        const onSchemaChanged = vi.fn();

        const { result } = renderHook(() => useQueryExecution(createHookParams({ onSchemaChanged })));

        await act(async () => {
            await result.current.handleRunQuery('DROP TABLE orders');
        });

        expect(executeQueryMock).not.toHaveBeenCalled();
        expect(result.current.pendingDangerousExecution?.risk.kind).toBe('DROP');
        expect(result.current.pendingDangerousExecution?.sql).toBe('DROP TABLE orders');

        await act(async () => {
            await result.current.confirmDangerousExecution();
        });

        expect(executeQueryMock).toHaveBeenCalledWith(
            1,
            'DROP TABLE orders',
            'crm_demo',
            expect.objectContaining({
                page: 1,
                pageSize: 100,
                confirmHighRisk: true,
                signal: expect.any(AbortSignal),
            }),
        );
        expect(onSchemaChanged).toHaveBeenCalledWith('1');
        expect(result.current.pendingDangerousExecution).toBeNull();
    });

    it('opens confirmation dialog on backend 409 high-risk response, restores prior result, and skips confirm dialog for read-only datasources', async () => {
        listQueryExportTasksMock.mockResolvedValue([]);
        const onQuerySettled = vi.fn();
        const setResult = vi.fn();
        const setQueryError = vi.fn();
        const previousResult: QueryResult = {
            columns: [{ name: 'id', type: 'INT', size: 11, nullable: false, remarks: '', primaryKey: true }],
            rows: [{ id: 1 }],
            executionTimeMs: 4,
            message: 'OK',
            truncated: false,
            rowLimit: 5000,
        };
        // Simulate a backend-only 409 high-risk response on a statement the client guard did not pre-flag
        const backendFlaggedSql = 'CALL dangerous_cleanup()';
        executeQueryMock
            .mockRejectedValueOnce({
                response: {
                    status: 409,
                    data: {
                        code: 409,
                        message: '检测到高危 SQL',
                        data: {
                            code: 'HIGH_RISK_SQL_CONFIRMATION_REQUIRED',
                            kind: 'DELETE_NO_WHERE',
                            label: '无 WHERE 条件的 DELETE 语句',
                            summary: '未检测到 WHERE 过滤条件，将删除目标表中的全部数据。',
                            dataSourceName: 'CRM MySQL',
                            databaseName: 'crm_demo',
                        },
                    },
                },
            })
            .mockResolvedValueOnce({
                columns: [],
                rows: [],
                executionTimeMs: 9,
                message: 'Affected rows: 2',
                truncated: false,
                rowLimit: 5000,
            });

        const { result } = renderHook(() => useQueryExecution(createHookParams({
            result: previousResult,
            setResult,
            onQuerySettled,
            setQueryError,
        })));

        await act(async () => {
            await result.current.handleRunQuery(backendFlaggedSql);
        });

        expect(result.current.pendingDangerousExecution?.risk.kind).toBe('DELETE_NO_WHERE');
        expect(setResult).toHaveBeenLastCalledWith(previousResult);
        expect(onQuerySettled).not.toHaveBeenCalled();

        await act(async () => {
            await result.current.confirmDangerousExecution();
        });

        expect(executeQueryMock).toHaveBeenLastCalledWith(
            1,
            backendFlaggedSql,
            'crm_demo',
            expect.objectContaining({ confirmHighRisk: true }),
        );
        expect(onQuerySettled).toHaveBeenCalledTimes(1);

        // Read-only datasource skips client high-risk prompt and surfaces backend 403 directly
        const setRoError = vi.fn();
        executeQueryMock.mockRejectedValueOnce({
            response: {
                status: 403,
                data: { message: '数据源「Prod MySQL」已开启自助查询只读保护' },
            },
        });
        const { result: roResult } = renderHook(() => useQueryExecution(createHookParams({
            setQueryError: setRoError,
            getActiveDataSource: () => ({
                id: 1,
                name: 'Prod MySQL',
                type: 'MYSQL',
                description: '',
                connectionParams: {},
                status: 'ENABLED',
                queryReadOnly: true,
                owner: 'admin',
                createdAt: '',
                updatedAt: '',
            }),
        })));

        await act(async () => {
            await roResult.current.handleRunQuery('DROP TABLE orders');
        });

        expect(roResult.current.pendingDangerousExecution).toBeNull();
        expect(setRoError).toHaveBeenLastCalledWith('数据源「Prod MySQL」已开启自助查询只读保护');
    });

    it('ignores stale out-of-order query responses and preserves backend errors containing timeout', async () => {
        listQueryExportTasksMock.mockResolvedValue([]);
        let resolveFirst!: (value: QueryResult) => void;
        let resolveSecond!: (value: QueryResult) => void;
        const firstPromise = new Promise<QueryResult>((resolve) => { resolveFirst = resolve; });
        const secondPromise = new Promise<QueryResult>((resolve) => { resolveSecond = resolve; });
        executeQueryMock
            .mockReturnValueOnce(firstPromise)
            .mockReturnValueOnce(secondPromise);

        const setResult = vi.fn();
        const setQueryError = vi.fn();
        const { result } = renderHook(() => useQueryExecution(createHookParams({ setResult, setQueryError })));

        let run1!: Promise<void>;
        let run2!: Promise<void>;
        act(() => {
            run1 = result.current.handleRunQuery('SELECT 1');
            run2 = result.current.handleRunQuery('SELECT 2');
        });

        const freshResult: QueryResult = {
            columns: [{ name: 'c', type: 'INT', size: 11, nullable: false, remarks: '', primaryKey: false }],
            rows: [{ c: 2 }],
            executionTimeMs: 5,
            message: 'Success',
            truncated: false,
            rowLimit: 500,
        };
        const staleResult: QueryResult = {
            ...freshResult,
            rows: [{ c: 1 }],
        };

        await act(async () => {
            resolveSecond(freshResult);
            await run2;
        });
        await act(async () => {
            resolveFirst(staleResult);
            await run1;
        });

        expect(setResult).toHaveBeenLastCalledWith(freshResult);
        expect(setResult).not.toHaveBeenCalledWith(staleResult);

        executeQueryMock.mockRejectedValueOnce({
            response: { data: { message: "Unknown column 'timeout_ms' in 'field list'" } },
        });
        await act(async () => {
            await result.current.handleRunQuery('SELECT timeout_ms FROM orders');
        });
        expect(setQueryError).toHaveBeenLastCalledWith("Unknown column 'timeout_ms' in 'field list'");
    });

    it('downloads export files with a 120s timeout and explicit fileName', async () => {
        listQueryExportTasksMock.mockResolvedValue([]);
        requestMock.get.mockResolvedValue(new Blob(['a,b\n1,2\n']));
        const originalCreateObjectURL = window.URL.createObjectURL;
        const originalRevokeObjectURL = window.URL.revokeObjectURL;
        window.URL.createObjectURL = vi.fn(() => 'blob:test-url');
        window.URL.revokeObjectURL = vi.fn();
        let clickedDownloadAttr = '';
        const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
            clickedDownloadAttr = this.download;
        });

        const { result } = renderHook(() => useQueryExecution(createHookParams()));
        await act(async () => {
            await result.current.downloadExportTask('task-9', 'query-export-task-9.xlsx');
        });

        expect(requestMock.get).toHaveBeenCalledWith('/download/task-9', {
            responseType: 'blob',
            timeout: 120_000,
        });
        expect(clickSpy).toHaveBeenCalledTimes(1);
        expect(clickedDownloadAttr).toBe('query-export-task-9.xlsx');

        window.URL.createObjectURL = originalCreateObjectURL;
        window.URL.revokeObjectURL = originalRevokeObjectURL;
    });

    it('fetches pages for current and pinned tabs and warns without clearing rows on 404 expired cache', async () => {
        listQueryExportTasksMock.mockResolvedValue([]);
        const initialPage: QueryResult = {
            resultId: 'session-1',
            columns: [{ name: 'id', type: 'BIGINT', size: 20, nullable: false, remarks: '', primaryKey: true }],
            rows: [{ id: 1 }],
            executionTimeMs: 12,
            message: 'Success',
            truncated: false,
            rowLimit: 5000,
            page: 1,
            pageSize: 100,
            totalRows: 250,
            totalPages: 3,
            hasNextPage: true,
            hasPreviousPage: false,
        };
        const page2: QueryResult = {
            ...initialPage,
            rows: [{ id: 101 }],
            page: 2,
            hasPreviousPage: true,
        };
        const pageSize50: QueryResult = {
            ...initialPage,
            page: 1,
            pageSize: 50,
            totalPages: 5,
            rows: [{ id: 1 }],
        };
        getQueryResultPageMock
            .mockResolvedValueOnce(page2)
            .mockResolvedValueOnce(pageSize50)
            .mockRejectedValueOnce({ response: { status: 404, data: { message: 'expired' } } });

        const setResult = vi.fn();
        const showFeedback = vi.fn();
        const { result, rerender } = renderHook(
            (props: { res: QueryResult | null }) => useQueryExecution(createHookParams({
                result: props.res,
                setResult,
                showFeedback,
            })),
            { initialProps: { res: null as QueryResult | null } },
        );

        executeQueryMock.mockResolvedValueOnce(initialPage);
        await act(async () => {
            await result.current.handleRunQuery('SELECT id FROM orders');
        });
        rerender({ res: initialPage });

        await act(async () => {
            await result.current.handleResultPageChange(2);
        });
        expect(getQueryResultPageMock).toHaveBeenCalledWith('session-1', 2, 100, expect.any(AbortSignal));
        expect(setResult).toHaveBeenLastCalledWith(page2);

        // Pin current result, then change pageSize on the pinned tab
        act(() => {
            result.current.handlePinCurrentResult();
        });
        await act(async () => {
            await result.current.handleResultPageSizeChange(50);
        });
        expect(getQueryResultPageMock).toHaveBeenLastCalledWith('session-1', 1, 50, expect.any(AbortSignal));
        expect(result.current.activeSavedResult?.result.pageSize).toBe(50);

        // 404 keeps existing saved result untouched and warns user
        await act(async () => {
            await result.current.handleResultPageChange(3);
        });
        expect(result.current.activeSavedResult?.result.pageSize).toBe(50);
        expect(showFeedback).toHaveBeenCalledWith(expect.objectContaining({
            tone: 'info',
            title: '分页缓存已过期',
        }));
    });

    it('replaces oldest unpinned tab when pin limit is reached, and cancels active export tasks', async () => {
        listQueryExportTasksMock.mockResolvedValue([
            {
                taskId: 'exp-1',
                format: 'csv',
                status: 'RUNNING',
                fileName: null,
                exportedRows: null,
                rowLimit: 100000,
                truncated: false,
                errorMessage: null,
                createdAt: '2026-12-01T00:00:00Z',
                updatedAt: '2026-12-01T00:00:00Z',
            },
        ]);
        cancelQueryExportTaskMock.mockResolvedValue({
            taskId: 'exp-1',
            format: 'csv',
            status: 'FAILED',
            fileName: null,
            exportedRows: null,
            rowLimit: 100000,
            truncated: false,
            errorMessage: '导出任务已取消',
            createdAt: '2026-12-01T00:00:00Z',
            updatedAt: '2026-12-01T00:00:01Z',
        });

        const makeRes = (n: number): QueryResult => ({
            resultId: `r-${n}`,
            columns: [{ name: 'c', type: 'INT', size: 11, nullable: false, remarks: '', primaryKey: false }],
            rows: [{ c: n }],
            executionTimeMs: 4,
            message: 'Success',
            truncated: false,
            rowLimit: 5000,
            page: 1,
            pageSize: 100,
            totalRows: 1,
            totalPages: 1,
            hasNextPage: false,
            hasPreviousPage: false,
        });

        let currentRes: QueryResult | null = null;
        const setResult = vi.fn((next: QueryResult | null) => {
            currentRes = next;
        });

        const { result, rerender } = renderHook(() => useQueryExecution(createHookParams({
            result: currentRes,
            setResult,
        })));

        for (let i = 1; i <= 5; i++) {
            executeQueryMock.mockResolvedValueOnce(makeRes(i));
            await act(async () => {
                await result.current.handleRunQuery(`SELECT ${i}`);
            });
            rerender();
            act(() => {
                result.current.handlePinCurrentResult();
            });
            rerender();
        }
        expect(result.current.savedResults).toHaveLength(5);

        // Execute 6th query: all 5 are pinned, so cannot pin yet
        executeQueryMock.mockResolvedValueOnce(makeRes(6));
        await act(async () => {
            await result.current.handleRunQuery('SELECT 6');
        });
        rerender();
        expect(result.current.currentResultCanPin).toBe(false);

        // Unpin the 2nd saved tab -> slot becomes replaceable
        const secondTabId = result.current.savedResults[1].id;
        act(() => {
            result.current.handleToggleSavedResultPin(secondTabId);
        });
        rerender();
        expect(result.current.currentResultCanPin).toBe(true);

        act(() => {
            result.current.handlePinCurrentResult();
        });
        rerender();
        expect(result.current.savedResults).toHaveLength(5);
        expect(result.current.savedResults.some((item) => item.id === secondTabId)).toBe(false);
        expect(result.current.savedResults[4].sql).toBe('SELECT 6');

        // Export task cancel updates status cleanly
        await act(async () => {
            await result.current.cancelExportTask('exp-1');
        });
        expect(cancelQueryExportTaskMock).toHaveBeenCalledWith('exp-1');
        expect(result.current.exportTasks[0].status).toBe('FAILED');
        expect(result.current.exportTasks[0].errorMessage).toBe('导出任务已取消');
    });

    it('sends queryId and cancels both AbortController and backend execution via handleCancelQuery', async () => {
        listQueryExportTasksMock.mockResolvedValue([]);
        cancelQueryExecutionMock.mockReset().mockResolvedValue({
            queryId: 'q',
            cancelled: true,
            status: 'CANCELLED',
        });
        let capturedSignal: AbortSignal | undefined;
        let capturedQueryId: string | undefined;
        let resolveLate: ((value: QueryResult) => void) | undefined;

        executeQueryMock.mockImplementationOnce((_dsId, _sql, _db, options) => {
            capturedSignal = options?.signal;
            capturedQueryId = options?.queryId;
            return new Promise<QueryResult>((resolve) => {
                resolveLate = resolve;
            });
        });

        const setLoadingQuery = vi.fn();
        const setQueryError = vi.fn();
        const setResult = vi.fn();
        const { result } = renderHook(() => useQueryExecution(createHookParams({
            setLoadingQuery,
            setQueryError,
            setResult,
        })));

        let runPromise: Promise<void>;
        act(() => {
            runPromise = result.current.handleRunQuery('SELECT SLEEP(30)');
        });

        expect(capturedQueryId).toBeTruthy();
        expect(capturedSignal?.aborted).toBe(false);

        act(() => {
            result.current.handleCancelQuery();
        });

        expect(capturedSignal?.aborted).toBe(true);
        expect(cancelQueryExecutionMock).toHaveBeenCalledWith(capturedQueryId);
        expect(setLoadingQuery).toHaveBeenLastCalledWith(false);
        expect(setQueryError).toHaveBeenLastCalledWith('查询已手动停止。');

        // Late resolution after cancel must be ignored
        setResult.mockClear();
        await act(async () => {
            resolveLate?.({
                resultId: 'late',
                columns: [],
                rows: [],
                executionTimeMs: 5000,
                message: 'OK',
                truncated: false,
                rowLimit: 5000,
            });
            await runPromise!;
        });
        expect(setResult).not.toHaveBeenCalled();
    });
});
