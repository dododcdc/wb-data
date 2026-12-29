import { lazy } from 'react';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider, focusManager } from '@tanstack/react-query';
import { AxiosError } from 'axios';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { changePassword, getAuthContext, logout } from '../api/auth';
import type { AuthContextResponse } from '../types/auth';
import { useAuthStore } from '../utils/auth';
import { AuthGuard, withRouteSuspense } from './AuthGuard';

vi.mock('../api/auth', () => ({
    getAuthContext: vi.fn(),
    selectGroupContext: vi.fn(),
    logout: vi.fn(),
    changePassword: vi.fn(),
}));

const group = { id: 1, name: 'Alpha', role: 'GROUP_ADMIN', description: '' };
const context: AuthContextResponse = {
    user: { id: 1, username: 'alice', displayName: 'Alice', systemRole: 'USER' },
    systemAdmin: false, currentGroup: group, accessibleGroups: [group], permissions: ['member.manage'],
};

function deferred<T>() {
    let resolve!: (value: T) => void;
    const promise = new Promise<T>((done) => { resolve = done; });
    return { promise, resolve };
}

function Workspace() {
    const permissions = useAuthStore((s) => s.permissions);
    return <div>workspace {permissions.includes('member.manage') && <button>管理成员</button>}</div>;
}

let client: QueryClient;
function renderGuard() {
    client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    return render(
        <QueryClientProvider client={client}>
            <MemoryRouter>
                <Routes>
                    <Route path="/login" element={<div>login</div>} />
                    <Route element={<AuthGuard />}>
                        <Route index element={<Workspace />} />
                    </Route>
                </Routes>
            </MemoryRouter>
        </QueryClientProvider>,
    );
}

describe('AuthGuard', () => {
    beforeEach(() => {
        useAuthStore.getState().clearAuth();
        useAuthStore.getState().setToken('token');
        vi.mocked(getAuthContext).mockReset().mockImplementation(() => new Promise(() => {}));
    });

    afterEach(() => {
        cleanup();
        client?.clear();
        focusManager.setFocused(undefined);
        vi.useRealTimers();
    });

    it('does not show a full-page loading card while auth context is pending', () => {
        renderGuard();
        expect(screen.queryByText('页面加载中')).toBeNull();
        expect(screen.queryByText('正在按需加载当前页面资源')).toBeNull();
        expect(screen.queryByText('workspace')).toBeNull();
    });

    it('refreshes already loaded permissions on mount without hiding the workspace', async () => {
        useAuthStore.getState().setAuthContext(context);
        vi.mocked(getAuthContext).mockResolvedValue({ ...context, permissions: [] });
        renderGuard();
        expect(screen.getByText('workspace')).toBeTruthy();
        await waitFor(() => expect(screen.queryByRole('button', { name: '管理成员' })).toBeNull());
        expect(getAuthContext).toHaveBeenCalled();
    });

    it('refreshes on window reactivation and periodically in the background', async () => {
        useAuthStore.getState().setAuthContext(context);
        vi.mocked(getAuthContext).mockResolvedValue(context);
        renderGuard();
        await waitFor(() => expect(getAuthContext).toHaveBeenCalledTimes(1));
        await act(async () => { fireEvent.focus(window); });
        await waitFor(() => expect(getAuthContext).toHaveBeenCalledTimes(2));
        vi.useFakeTimers();
        // Re-render the observer under fake timers so its interval is controlled.
        cleanup();
        client.clear();
        renderGuard();
        await act(async () => { await vi.advanceTimersByTimeAsync(1); });
        const count = vi.mocked(getAuthContext).mock.calls.length;
        focusManager.setFocused(false);
        await act(async () => { await vi.advanceTimersByTimeAsync(60_000); });
        expect(vi.mocked(getAuthContext).mock.calls.length).toBeGreaterThan(count);
    });

    it.each(['new-token', 'token'])('ignores a previous login session response when the next token is %s', async (token) => {
        const old = deferred<AuthContextResponse>();
        vi.mocked(getAuthContext).mockReturnValueOnce(old.promise).mockResolvedValue({ ...context, permissions: [] });
        renderGuard();
        await waitFor(() => expect(getAuthContext).toHaveBeenCalledTimes(1));
        act(() => {
            useAuthStore.getState().clearAuth();
            useAuthStore.getState().setToken(token);
        });
        await waitFor(() => expect(useAuthStore.getState().contextLoaded).toBe(true));
        await act(async () => { old.resolve(context); });
        expect(useAuthStore.getState().permissions).toEqual([]);
        expect(useAuthStore.getState().token).toBe(token);
    });

    it.each([null, { ...group, id: 2, name: 'Beta' }])('clears a removed group and accepts the server fallback %j without logging out', async (fallback) => {
        useAuthStore.getState().setAuthContext(context);
        const forbidden = new AxiosError('Forbidden');
        forbidden.response = { status: 403 } as AxiosError['response'];
        const next = deferred<AuthContextResponse>();
        vi.mocked(getAuthContext).mockRejectedValueOnce(forbidden).mockReturnValue(next.promise);
        renderGuard();
        await waitFor(() => expect(useAuthStore.getState().currentGroup).toBeNull());
        expect(useAuthStore.getState().permissions).toEqual([]);
        expect(useAuthStore.getState().token).toBe('token');
        await act(async () => {
            next.resolve({ ...context, currentGroup: fallback, accessibleGroups: fallback ? [fallback] : [], permissions: [] });
        });
        await waitFor(() => expect(useAuthStore.getState().currentGroup).toEqual(fallback));
        expect(screen.queryByText('login')).toBeNull();
    });

    it('offers retry without logging out when the initial context request is forbidden', async () => {
        const forbidden = new AxiosError('Forbidden');
        forbidden.response = { status: 403 } as AxiosError['response'];
        vi.mocked(getAuthContext).mockRejectedValueOnce(forbidden).mockResolvedValue(context);
        renderGuard();
        fireEvent.click(await screen.findByRole('button', { name: '重试' }));
        await screen.findByText('workspace');
        expect(useAuthStore.getState().token).toBe('token');
    });

    it('renders structured error card on 500 failure and clears auth on clicking 重新登录', async () => {
        const serverError = new AxiosError('Request failed with status code 500');
        serverError.response = { status: 500 } as AxiosError['response'];
        vi.mocked(getAuthContext).mockRejectedValueOnce(serverError);
        renderGuard();

        expect(await screen.findByText('服务暂时不可用')).toBeTruthy();
        expect(screen.getByText('500')).toBeTruthy();
        expect(screen.getByText('未能获取用户权限上下文，请确认后端服务已正常启动。')).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: '重新登录' }));
        await screen.findByText('login');
        expect(useAuthStore.getState().token).toBeNull();
    });

    it('redirects to /login and preserves current location in state when unauthenticated', () => {
        useAuthStore.getState().clearAuth();
        let stateLocation: unknown;
        function LoginTarget() {
            const loc = useLocation();
            stateLocation = loc.state;
            return <div>login</div>;
        }
        client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
        render(
            <QueryClientProvider client={client}>
                <MemoryRouter initialEntries={['/workspace/subpath']}>
                    <Routes>
                        <Route path="/login" element={<LoginTarget />} />
                        <Route element={<AuthGuard />}>
                            <Route path="/workspace/subpath" element={<Workspace />} />
                        </Route>
                    </Routes>
                </MemoryRouter>
            </QueryClientProvider>,
        );
        expect(screen.getByText('login')).toBeTruthy();
        expect(stateLocation).toEqual({ from: expect.objectContaining({ pathname: '/workspace/subpath' }) });
    });

    it('blocks standalone routes with forced password change dialog until password is updated', async () => {
        const mustChangeContext: AuthContextResponse = {
            ...context,
            user: { ...context.user, mustChangePassword: true },
        };
        useAuthStore.getState().setAuthContext(mustChangeContext);
        vi.mocked(getAuthContext)
            .mockResolvedValueOnce(mustChangeContext)
            .mockResolvedValue({ ...context, user: { ...context.user, mustChangePassword: false } });
        vi.mocked(changePassword).mockResolvedValueOnce({
            accessToken: 'rotated-token',
            tokenType: 'Bearer',
            expiresAt: '2099-01-01T00:00:00Z',
            user: { ...context.user, mustChangePassword: false },
        });

        client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
        render(
            <QueryClientProvider client={client}>
                <MemoryRouter initialEntries={['/operations/instances']}>
                    <Routes>
                        <Route path="/login" element={<div>login</div>} />
                        <Route element={<AuthGuard />}>
                            <Route path="/operations/instances" element={<div>standalone instances page</div>} />
                        </Route>
                    </Routes>
                </MemoryRouter>
            </QueryClientProvider>,
        );

        expect(screen.getByRole('heading', { name: '请先修改初始密码' })).toBeTruthy();
        expect(screen.queryByText('standalone instances page')).toBeNull();

        fireEvent.change(screen.getByLabelText(/^当前密码/), { target: { value: 'OldPass1!' } });
        fireEvent.change(screen.getByLabelText(/^新密码/), { target: { value: 'NewStrongPass9!' } });
        fireEvent.change(screen.getByLabelText(/^确认新密码/), { target: { value: 'NewStrongPass9!' } });
        fireEvent.click(screen.getByRole('button', { name: '确认修改' }));

        expect(await screen.findByText('standalone instances page')).toBeTruthy();
        expect(useAuthStore.getState().userInfo?.mustChangePassword).toBe(false);
    });

    it('allows logging out from forced password change gate', async () => {
        const mustChangeContext: AuthContextResponse = {
            ...context,
            user: { ...context.user, mustChangePassword: true },
        };
        useAuthStore.getState().setAuthContext(mustChangeContext);
        vi.mocked(getAuthContext).mockResolvedValue(mustChangeContext);
        vi.mocked(logout).mockResolvedValueOnce(undefined);

        renderGuard();

        fireEvent.click(screen.getByRole('button', { name: '退出登录' }));
        expect(await screen.findByText('login')).toBeTruthy();
        expect(logout).toHaveBeenCalledTimes(1);
    });
});

describe('withRouteSuspense', () => {
    afterEach(cleanup);
    it('does not fall back to a full-page loading card', () => {
        const Never = lazy(() => new Promise<{ default: () => null }>(() => {}));
        render(withRouteSuspense(<Never />));
        expect(screen.queryByText('页面加载中')).toBeNull();
        expect(screen.queryByText('正在按需加载当前页面资源')).toBeNull();
    });
});
