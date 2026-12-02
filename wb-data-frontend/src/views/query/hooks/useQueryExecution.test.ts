import { act, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { QueryResult } from '../../../api/query';

import { useQueryExecution } from './useQueryExecution';

const {
    executeQueryMock,
    createQueryExportTaskMock,
    listQueryExportTasksMock,
    getQueryExportTaskDownloadUrlMock,
    requestMock,
} = vi.hoisted(() => ({
    executeQueryMock: vi.fn(),
    createQueryExportTaskMock: vi.fn(),
    listQueryExportTasksMock: vi.fn(),
    getQueryExportTaskDownloadUrlMock: vi.fn((taskId: string) => `/download/${taskId}`),
    requestMock: { get: vi.fn() },
}));

vi.mock('../../../api/query', () => ({
    executeQuery: executeQueryMock,
    createQueryExportTask: createQueryExportTaskMock,
    listQueryExportTasks: listQueryExportTasksMock,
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

        expect(executeQueryMock).toHaveBeenCalledWith(1, 'DROP TABLE orders', 'crm_demo', expect.any(AbortSignal));
        expect(onSchemaChanged).toHaveBeenCalledWith('1');
        expect(result.current.pendingDangerousExecution).toBeNull();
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
});
