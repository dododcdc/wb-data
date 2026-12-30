import { AxiosError, AxiosHeaders } from 'axios';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { getAuthProviders, login, startSsoLogin } from '@/api/auth';
import { useAuthStore } from '@/utils/auth';
import Login from './Login';
import { SSO_PENDING_PROVIDER_KEY } from './SsoCallback';

vi.mock('@/api/auth', () => ({
    login: vi.fn(),
    logout: vi.fn(),
    getAuthContext: vi.fn(),
    selectGroupContext: vi.fn(),
    getAuthProviders: vi.fn(),
    startSsoLogin: vi.fn(),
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
        vi.mocked(getAuthProviders).mockReset().mockResolvedValue({ localLoginEnabled: true, providers: [] });
        vi.mocked(startSsoLogin).mockReset();
        window.sessionStorage.clear();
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

    it('clears the inline server error once the user edits the credentials', async () => {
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

    it('renders credential errors in the reserved slot below the button and maps empty 401 responses to invalid credentials', async () => {
        const axios401 = new AxiosError(
            'Request failed with status code 401',
            'ERR_BAD_REQUEST',
            undefined,
            undefined,
            {
                data: {},
                status: 401,
                statusText: 'Unauthorized',
                headers: {},
                config: { headers: new AxiosHeaders() },
            },
        );
        vi.mocked(login).mockRejectedValue(axios401);

        const { container } = renderLogin();

        const passwordInput = screen.getByLabelText('密码');
        const submitButton = screen.getByRole('button', { name: '登录' });
        fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'sys_admin' } });
        fireEvent.change(passwordInput, { target: { value: 'wrong-pass' } });
        fireEvent.click(submitButton);

        const alert = await screen.findByRole('alert');
        expect(alert.textContent).toBe('用户名或密码错误');
        expect(container.querySelector('.login-alert')).toBeNull();
        expect(container.querySelector('.login-feedback-slot')?.contains(alert)).toBe(true);
        expect(
            Boolean(submitButton.compareDocumentPosition(alert) & Node.DOCUMENT_POSITION_FOLLOWING),
        ).toBe(true);
        expect(passwordInput.getAttribute('aria-invalid')).toBe('true');
        expect(passwordInput.getAttribute('aria-describedby')).toContain('login-server-error');
        expect(passwordInput.closest('.login-input-wrap')?.classList.contains('is-error')).toBe(true);
        expect(screen.queryByRole('button', { name: '重试' })).toBeNull();
    });

    it('shows an inline retry action for 5xx errors and re-submits without flagging the password field', async () => {
        const axios500 = new AxiosError(
            'Request failed with status code 500',
            'ERR_BAD_RESPONSE',
            undefined,
            undefined,
            {
                data: { message: 'Internal Server Error' },
                status: 500,
                statusText: 'Internal Server Error',
                headers: {},
                config: { headers: new AxiosHeaders() },
            },
        );
        vi.mocked(login)
            .mockRejectedValueOnce(axios500)
            .mockResolvedValueOnce({
                accessToken: 'recovered-token',
                tokenType: 'Bearer',
                expiresAt: '2099-01-01T00:00:00Z',
                user: { id: 1, username: 'sys_admin', displayName: 'Admin', systemRole: 'SYSTEM_ADMIN' },
            });

        renderLogin();

        const passwordInput = screen.getByLabelText('密码');
        fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'sys_admin' } });
        fireEvent.change(passwordInput, { target: { value: 'password123' } });
        fireEvent.click(screen.getByRole('button', { name: '登录' }));

        expect(await screen.findByText('登录失败，请稍后重试')).toBeTruthy();
        expect(passwordInput.getAttribute('aria-invalid')).toBe('false');
        expect(passwordInput.closest('.login-input-wrap')?.classList.contains('is-error')).toBe(false);

        fireEvent.click(screen.getByRole('button', { name: '重试' }));

        await waitFor(() => {
            expect(login).toHaveBeenCalledTimes(2);
        });
        expect((await screen.findByTestId('location-path')).textContent).toBe('/');
    });

    it('omits the retry action for non-retryable 403 login errors', async () => {
        const axios403 = new AxiosError(
            'Request failed with status code 403',
            'ERR_BAD_REQUEST',
            undefined,
            undefined,
            {
                data: { message: '账号已被停用，请联系管理员' },
                status: 403,
                statusText: 'Forbidden',
                headers: {},
                config: { headers: new AxiosHeaders() },
            },
        );
        vi.mocked(login).mockRejectedValue(axios403);

        renderLogin();

        fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'sys_admin' } });
        fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'password123' } });
        fireEvent.click(screen.getByRole('button', { name: '登录' }));

        expect(await screen.findByText('账号已被停用，请联系管理员')).toBeTruthy();
        expect(screen.queryByRole('button', { name: '重试' })).toBeNull();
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

    it('renders SSO provider button when enabled and starts authorize flow with return path', async () => {
        vi.mocked(getAuthProviders).mockResolvedValue({
            localLoginEnabled: true,
            providers: [{ id: 'oidc', displayName: '企业单点登录 (OIDC)', protocol: 'OIDC' }],
        });
        vi.mocked(startSsoLogin).mockResolvedValue({
            providerId: 'oidc',
            authorizationUrl: 'https://idp.example.com/authorize?state=s1',
            state: 's1',
        });

        const assignSpy = vi.fn();
        const originalLocation = window.location;
        Object.defineProperty(window, 'location', {
            configurable: true,
            value: { ...originalLocation, assign: assignSpy },
        });
        try {
            renderLogin([{ pathname: '/login', state: { from: { pathname: '/target-page' } } }]);
            const ssoButton = await screen.findByRole('button', { name: '企业单点登录 (OIDC)' });
            fireEvent.click(ssoButton);

            await waitFor(() => {
                expect(startSsoLogin).toHaveBeenCalledWith('oidc', '/target-page');
            });
            expect(window.sessionStorage.getItem(SSO_PENDING_PROVIDER_KEY)).toBe('oidc');
            expect(assignSpy).toHaveBeenCalledWith('https://idp.example.com/authorize?state=s1');
        } finally {
            Object.defineProperty(window, 'location', {
                configurable: true,
                value: originalLocation,
            });
        }
    });

    it('hides local username/password form when localLoginEnabled is false and an SSO provider is active', async () => {
        vi.mocked(getAuthProviders).mockResolvedValue({
            localLoginEnabled: false,
            providers: [{ id: 'oidc', displayName: '飞书单点登录', protocol: 'OIDC' }],
        });

        renderLogin();

        expect(await screen.findByRole('button', { name: '飞书单点登录' })).toBeTruthy();
        expect(screen.queryByLabelText('用户名')).toBeNull();
        expect(screen.queryByLabelText('密码')).toBeNull();
    });

    it('retries SSO authorize rather than submitting local password form and blocks non-http authorizationUrl', async () => {
        vi.mocked(getAuthProviders).mockResolvedValue({
            localLoginEnabled: true,
            providers: [{ id: 'oidc', displayName: '企业单点登录 (OIDC)', protocol: 'OIDC' }],
        });
        const axios502 = new AxiosError(
            'Bad Gateway',
            'ERR_BAD_RESPONSE',
            undefined,
            undefined,
            {
                data: { message: '连接认证源失败，请稍后重试' },
                status: 502,
                statusText: 'Bad Gateway',
                headers: {},
                config: { headers: new AxiosHeaders() },
            },
        );
        vi.mocked(startSsoLogin)
            .mockRejectedValueOnce(axios502)
            .mockResolvedValueOnce({
                providerId: 'oidc',
                authorizationUrl: 'javascript:alert(1)',
                state: 's2',
            });

        const assignSpy = vi.fn();
        const originalLocation = window.location;
        Object.defineProperty(window, 'location', {
            configurable: true,
            value: { ...originalLocation, assign: assignSpy },
        });
        try {
            renderLogin();
            fireEvent.click(await screen.findByRole('button', { name: '企业单点登录 (OIDC)' }));

            expect(await screen.findByText('登录失败，请稍后重试')).toBeTruthy();
            fireEvent.click(screen.getByRole('button', { name: '重试' }));

            expect(await screen.findByText('外部认证跳转地址无效，请联系系统管理员')).toBeTruthy();
            expect(startSsoLogin).toHaveBeenCalledTimes(2);
            expect(login).not.toHaveBeenCalled();
            expect(assignSpy).not.toHaveBeenCalled();
        } finally {
            Object.defineProperty(window, 'location', {
                configurable: true,
                value: originalLocation,
            });
        }
    });
});
