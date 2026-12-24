import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, renderHook, waitFor } from '@testing-library/react';
import { AxiosError, AxiosHeaders } from 'axios';
import type { ReactNode } from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import * as queryApi from '../../../api/query';
import { useQueryHistory } from './useQueryHistory';

vi.mock('../../../api/query', async (importOriginal) => {
    const actual = await importOriginal<typeof import('../../../api/query')>();
    return {
        ...actual,
        getQueryHistory: vi.fn(),
        deleteQueryHistory: vi.fn(),
        clearQueryHistory: vi.fn(),
    };
});

function createWrapper() {
    const queryClient = new QueryClient({
        defaultOptions: { queries: { retry: false } },
    });
    return function Wrapper({ children }: { children: ReactNode }) {
        return <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>;
    };
}

describe('useQueryHistory', () => {
    const showFeedback = vi.fn();

    beforeEach(() => {
        vi.clearAllMocks();
        vi.mocked(queryApi.getQueryHistory).mockResolvedValue({
            records: [],
            total: 0,
            current: 1,
            size: 30,
            pages: 0,
        });
    });

    it('treats onlyCurrentDataSource as inactive when no datasource is selected', async () => {
        const { result } = renderHook(
            () => useQueryHistory({
                groupId: 1,
                selectedDsId: null,
                enabled: true,
                showFeedback,
            }),
            { wrapper: createWrapper() },
        );

        act(() => {
            result.current.setOnlyCurrentDataSource(true);
        });

        expect(result.current.hasActiveFilters).toBe(false);
    });

    it('resets filters when switching project group', async () => {
        const { result, rerender } = renderHook(
            ({ groupId }: { groupId: number }) => useQueryHistory({
                groupId,
                selectedDsId: '10',
                enabled: true,
                showFeedback,
            }),
            {
                initialProps: { groupId: 1 },
                wrapper: createWrapper(),
            },
        );

        act(() => {
            result.current.setKeyword('orders');
            result.current.setKeywordCommitted('orders');
            result.current.setStatusFilter('FAILED');
            result.current.setOnlyCurrentDataSource(true);
        });
        expect(result.current.hasActiveFilters).toBe(true);

        rerender({ groupId: 2 });

        await waitFor(() => {
            expect(result.current.keyword).toBe('');
            expect(result.current.statusFilter).toBe('ALL');
            expect(result.current.onlyCurrentDataSource).toBe(false);
            expect(result.current.hasActiveFilters).toBe(false);
        });
    });

    it('uses localized fallback message instead of raw English AxiosError text', async () => {
        const axios500 = new AxiosError(
            'Request failed with status code 500',
            'ERR_BAD_RESPONSE',
            undefined,
            undefined,
            {
                status: 500,
                statusText: 'Internal Server Error',
                headers: {},
                config: { headers: new AxiosHeaders() },
                data: {},
            },
        );
        vi.mocked(queryApi.deleteQueryHistory).mockRejectedValueOnce(axios500);
        vi.mocked(queryApi.clearQueryHistory).mockRejectedValueOnce(axios500);

        const { result } = renderHook(
            () => useQueryHistory({
                groupId: 1,
                selectedDsId: '10',
                enabled: true,
                showFeedback,
            }),
            { wrapper: createWrapper() },
        );

        await act(async () => {
            await result.current.handleDeleteItem(42);
        });
        expect(showFeedback).toHaveBeenCalledWith(expect.objectContaining({
            tone: 'error',
            title: '删除历史失败',
            detail: expect.not.stringContaining('Request failed with status code'),
        }));

        await act(async () => {
            await result.current.handleClearAll();
        });
        expect(showFeedback).toHaveBeenCalledWith(expect.objectContaining({
            tone: 'error',
            title: '清空历史失败',
            detail: expect.not.stringContaining('Request failed with status code'),
        }));
    });
});
