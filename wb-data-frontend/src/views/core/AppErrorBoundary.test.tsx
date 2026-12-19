import { render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import AppErrorBoundary from './AppErrorBoundary';

function Boom({ message }: { message: string }): never {
    throw new Error(message);
}

describe('AppErrorBoundary', () => {
    afterEach(() => {
        sessionStorage.clear();
        vi.restoreAllMocks();
    });

    it('renders children when no error occurs', () => {
        render(
            <AppErrorBoundary>
                <div>normal content</div>
            </AppErrorBoundary>,
        );

        expect(screen.getByText('normal content')).toBeTruthy();
    });

    it('renders fallback error UI when a child throws', () => {
        vi.spyOn(console, 'error').mockImplementation(() => {});

        render(
            <AppErrorBoundary>
                <Boom message="boom failure" />
            </AppErrorBoundary>,
        );

        expect(screen.getByText('发生了运行时错误')).toBeTruthy();
        expect(screen.getByText('boom failure')).toBeTruthy();
        expect(screen.getByRole('button', { name: '刷新页面' })).toBeTruthy();
        expect(screen.getByRole('button', { name: '返回首页' })).toBeTruthy();
    });

    it('triggers one-shot reload on dynamic import chunk errors', () => {
        const reloadMock = vi.fn();
        const originalLocation = window.location;
        Object.defineProperty(window, 'location', {
            configurable: true,
            value: { ...originalLocation, reload: reloadMock },
        });
        vi.spyOn(console, 'error').mockImplementation(() => {});
        try {
            render(
                <AppErrorBoundary>
                    <Boom message="Failed to fetch dynamically imported module: /assets/page.js" />
                </AppErrorBoundary>,
            );
            expect(reloadMock).toHaveBeenCalledTimes(1);
        } finally {
            Object.defineProperty(window, 'location', {
                configurable: true,
                value: originalLocation,
            });
        }
    });
});
