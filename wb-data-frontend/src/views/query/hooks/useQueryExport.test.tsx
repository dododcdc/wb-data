import { act, renderHook } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import * as queryApi from '../../../api/query';
import request from '../../../utils/request';
import { useQueryExport } from './useQueryExport';

vi.mock('../../../api/query', async (importOriginal) => {
    const actual = await importOriginal<typeof import('../../../api/query')>();
    return {
        ...actual,
        createQueryExportTask: vi.fn(),
        listQueryExportTasks: vi.fn(),
    };
});

describe('useQueryExport small result auto-download (SIM-004)', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        vi.spyOn(request, 'get').mockResolvedValue(new Blob(['id\n1\n'], { type: 'text/csv' }));
        Object.defineProperty(window.URL, 'createObjectURL', { value: vi.fn(() => 'blob:mock'), configurable: true });
        Object.defineProperty(window.URL, 'revokeObjectURL', { value: vi.fn(), configurable: true });
        vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});
    });

    it('automatically downloads once when a newly created small export finishes', async () => {
        const showFeedback = vi.fn();
        vi.mocked(queryApi.createQueryExportTask).mockResolvedValue({
            taskId: 'task-1',
            format: 'csv',
            status: 'PENDING',
            fileName: null,
            exportedRows: 0,
            rowLimit: 100000,
            truncated: false,
            errorMessage: null,
            createdAt: '2026-12-28T08:00:00Z',
            updatedAt: '2026-12-28T08:00:00Z',
        });
        vi.mocked(queryApi.listQueryExportTasks)
            .mockResolvedValue([])
            .mockResolvedValueOnce([])
            .mockResolvedValueOnce([
                {
                    taskId: 'task-1',
                    format: 'csv',
                    status: 'SUCCESS',
                    fileName: 'query-export-users-20261228-163000.csv',
                    exportedRows: 5,
                    rowLimit: 100000,
                    truncated: false,
                    errorMessage: null,
                    createdAt: '2026-12-28T08:00:00Z',
                    updatedAt: '2026-12-28T08:00:01Z',
                },
            ]);

        const { result } = renderHook(() =>
            useQueryExport({
                canExport: true,
                resultCollapsed: false,
                activeResultDataSourceId: '1',
                activeResultSql: 'SELECT id FROM users LIMIT 5',
                activeResultDatabase: 'db',
                showFeedback,
            }),
        );

        await act(async () => {
            await result.current.createAsyncExportTask('csv');
        });
        await act(async () => {
            await result.current.loadExportTasks({ silent: true });
        });

        expect(request.get).toHaveBeenCalledWith(
            queryApi.getQueryExportTaskDownloadUrl('task-1'),
            expect.objectContaining({ responseType: 'blob' }),
        );
        expect(showFeedback).toHaveBeenCalledWith(
            expect.objectContaining({
                tone: 'success',
                title: '导出完成，已开始下载',
                detail: 'query-export-users-20261228-163000.csv',
            }),
        );
    });
});
