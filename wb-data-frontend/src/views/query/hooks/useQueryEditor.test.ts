import { act, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useQueryEditor } from './useQueryEditor';

describe('useQueryEditor draft persistence', () => {
    beforeEach(() => {
        localStorage.clear();
        vi.useFakeTimers();
    });

    afterEach(() => {
        vi.useRealTimers();
    });

    it('flushes sql immediately on unmount so switching routes and returning preserves draft sql', () => {
        const firstRender = renderHook(
            ({ userId, groupId }: { userId?: number; groupId?: number }) =>
                useQueryEditor({ userId, groupId }),
            { initialProps: { userId: 7, groupId: 100 } },
        );

        act(() => {
            firstRender.result.current.setSql('SELECT 1;');
        });

        // Simulate user immediately navigating to 离线开发 before 300ms debounce expires
        firstRender.unmount();

        const secondRender = renderHook(() => useQueryEditor({ userId: 7, groupId: 100 }));
        expect(secondRender.result.current.sql).toBe('SELECT 1;');
    });

    it('isolates and switches sql drafts across project groups', () => {
        const { result, rerender } = renderHook(
            ({ userId, groupId }: { userId?: number; groupId?: number }) =>
                useQueryEditor({ userId, groupId }),
            { initialProps: { userId: 7, groupId: 100 } },
        );

        act(() => {
            result.current.setSql('SELECT * FROM orders;');
        });

        rerender({ userId: 7, groupId: 200 });
        expect(result.current.sql).toBe('');

        act(() => {
            result.current.setSql('SELECT * FROM users;');
        });

        rerender({ userId: 7, groupId: 100 });
        expect(result.current.sql).toBe('SELECT * FROM orders;');

        rerender({ userId: 7, groupId: 200 });
        expect(result.current.sql).toBe('SELECT * FROM users;');
    });
});
