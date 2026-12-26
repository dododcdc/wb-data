import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { login } from '@/api/auth';
import { useAuthStore } from '@/utils/auth';
import Login from './Login';

vi.mock('@/api/auth', () => ({
    login: vi.fn(),
    logout: vi.fn(),
    getAuthContext: vi.fn(),
    selectGroupContext: vi.fn(),
}));

function LocationDisplay() {
    const location = useLocation();
    return <div data-testid="location-path">{location.pathname}</div>;
}

function renderLogin(initialEntries: Array<string | { pathname: string; state?: unknown }> = ['/login']) {
    return render(
        <MemoryRouter initialEntries={initialEntries}>
            <Routes>
                <Route path="/login" element={<Login />} />
                <Route path="/" element={<LocationDisplay />} />
                <Route path="/target-page" element={<LocationDisplay />} />
            </Routes>
        </MemoryRouter>
    );
}

describe('Login Component', () => {
    beforeEach(() => {
        useAuthStore.getState().clearAuth();
        vi.mocked(login).mockReset();
        vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(null);
    });

    afterEach(() => {
        cleanup();
        vi.restoreAllMocks();
    });

    it('displays validation errors when submitting empty credentials', async () => {
        renderLogin();

        const submitBtn = screen.getByRole('button', { name: '登录' });
        fireEvent.click(submitBtn);

        expect(await screen.findByText('请输入用户名')).toBeTruthy();
        expect(await screen.findByText('请输入密码')).toBeTruthy();
        expect(login).not.toHaveBeenCalled();
    });

    it('rejects whitespace-only credentials without calling the API', async () => {
        renderLogin();

        fireEvent.change(screen.getByLabelText('用户名'), { target: { value: '   ' } });
        fireEvent.change(screen.getByLabelText('密码'), { target: { value: '   ' } });
        fireEvent.click(screen.getByRole('button', { name: '登录' }));

        expect(await screen.findByText('请输入用户名')).toBeTruthy();
        expect(await screen.findByText('请输入密码')).toBeTruthy();
        expect(login).not.toHaveBeenCalled();
    });

    it('submits form, saves credentials and redirects to root by default', async () => {
        vi.mocked(login).mockResolvedValue({
            accessToken: 'test-token',
            tokenType: 'Bearer',
            expiresAt: '2099-01-01T00:00:00Z',
            user: { id: 1, username: 'admin', displayName: 'Admin', systemRole: 'SYSTEM_ADMIN' },
        });

        renderLogin();

        fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'admin' } });
        fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'password123' } });
        fireEvent.click(screen.getByRole('button', { name: '登录' }));

        await waitFor(() => {
            expect(login).toHaveBeenCalledWith({ username: 'admin', password: 'password123' });
        });

        expect(useAuthStore.getState().token).toBe('test-token');
        expect(useAuthStore.getState().userInfo?.username).toBe('admin');
        expect((await screen.findByTestId('location-path')).textContent).toBe('/');
    });

    it('redirects to the original location when provided via location state', async () => {
        vi.mocked(login).mockResolvedValue({
            accessToken: 'test-token',
            tokenType: 'Bearer',
            expiresAt: '2099-01-01T00:00:00Z',
            user: { id: 1, username: 'admin', displayName: 'Admin', systemRole: 'SYSTEM_ADMIN' },
        });

        renderLogin([{ pathname: '/login', state: { from: { pathname: '/target-page' } } }]);

        fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'admin' } });
        fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'password123' } });
        fireEvent.click(screen.getByRole('button', { name: '登录' }));

        expect((await screen.findByTestId('location-path')).textContent).toBe('/target-page');
    });

    it('displays server error message on login failure', async () => {
        vi.mocked(login).mockRejectedValue(new Error('用户名或密码错误'));

        renderLogin();

        fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'admin' } });
        fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'wrong-pass' } });
        fireEvent.click(screen.getByRole('button', { name: '登录' }));

        expect(await screen.findByText('用户名或密码错误')).toBeTruthy();
        expect(useAuthStore.getState().token).toBeNull();
    });

    it('clears the server error banner once the user edits the credentials', async () => {
        vi.mocked(login).mockRejectedValue(new Error('用户名或密码错误'));

        renderLogin();

        fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'admin' } });
        fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'wrong-pass' } });
        fireEvent.click(screen.getByRole('button', { name: '登录' }));

        expect(await screen.findByText('用户名或密码错误')).toBeTruthy();

        fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'correct-pass' } });

        await waitFor(() => {
            expect(screen.queryByText('用户名或密码错误')).toBeNull();
        });
    });

    it('toggles password visibility without submitting the form', () => {
        renderLogin();

        const passwordInput = screen.getByLabelText('密码') as HTMLInputElement;
        expect(passwordInput.type).toBe('password');

        const showButton = screen.getByRole('button', { name: '显示密码' });
        expect(showButton.getAttribute('aria-pressed')).toBe('false');

        fireEvent.click(showButton);
        expect(passwordInput.type).toBe('text');

        const hideButton = screen.getByRole('button', { name: '隐藏密码' });
        expect(hideButton.getAttribute('aria-pressed')).toBe('true');

        fireEvent.click(hideButton);
        expect(passwordInput.type).toBe('password');
        expect(login).not.toHaveBeenCalled();
    });

    it('keeps form inputs unfocused on initial render', () => {
        renderLogin();

        expect(document.activeElement).not.toBe(screen.getByLabelText('用户名'));
        expect(document.activeElement).not.toBe(screen.getByLabelText('密码'));
    });

    it('toggles background visual motion without submitting the form', () => {
        renderLogin();

        const pauseButton = screen.getByRole('button', { name: '暂停背景动效' });
        expect(pauseButton.getAttribute('aria-pressed')).toBe('false');

        fireEvent.click(pauseButton);

        const playButton = screen.getByRole('button', { name: '播放背景动效' });
        expect(playButton.getAttribute('aria-pressed')).toBe('true');
        expect(login).not.toHaveBeenCalled();
    });

    it('starts paused when prefers-reduced-motion is enabled and responds to runtime changes', () => {
        const originalMatchMedia = window.matchMedia;
        let listener: ((event: MediaQueryListEvent) => void) | null = null;

        Object.defineProperty(window, 'matchMedia', {
            configurable: true,
            writable: true,
            value: vi.fn().mockImplementation((query: string) => ({
                matches: query === '(prefers-reduced-motion: reduce)',
                media: query,
                addEventListener: (_event: string, cb: (event: MediaQueryListEvent) => void) => {
                    listener = cb;
                },
                removeEventListener: vi.fn(),
            })),
        });

        try {
            renderLogin();

            const playButton = screen.getByRole('button', { name: '播放背景动效' });
            expect(playButton.getAttribute('aria-pressed')).toBe('true');

            act(() => {
                listener?.({ matches: false } as MediaQueryListEvent);
            });

            const pauseButton = screen.getByRole('button', { name: '暂停背景动效' });
            expect(pauseButton.getAttribute('aria-pressed')).toBe('false');
        } finally {
            Object.defineProperty(window, 'matchMedia', {
                configurable: true,
                writable: true,
                value: originalMatchMedia,
            });
        }
    });
});
