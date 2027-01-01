import { StrictMode } from 'react';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { completeSsoLogin } from '@/api/auth';
import { useAuthStore } from '@/utils/auth';
import SsoCallback, { SSO_PENDING_PROVIDER_KEY } from './SsoCallback';

vi.mock('@/api/auth', () => ({
    completeSsoLogin: vi.fn(),
}));

function LocationEcho() {
    const loc = useLocation();
    return <div data-testid="dest">{`${loc.pathname}${loc.search}`}</div>;
}

function renderCallback(entry: string, strict = false) {
    const tree = (
        <MemoryRouter initialEntries={[entry]}>
            <Routes>
                <Route path="/login" element={<LocationEcho />} />
                <Route path="/login/sso/callback" element={<SsoCallback />} />
                <Route path="/login/sso/callback/:providerId" element={<SsoCallback />} />
                <Route path="/datasources" element={<LocationEcho />} />
                <Route path="/" element={<LocationEcho />} />
            </Routes>
        </MemoryRouter>
    );
    return render(strict ? <StrictMode>{tree}</StrictMode> : tree);
}

describe('SsoCallback', () => {
    beforeEach(() => {
        useAuthStore.getState().clearAuth();
        window.sessionStorage.clear();
        vi.mocked(completeSsoLogin).mockReset();
    });

    afterEach(() => {
        cleanup();
    });

    it('exchanges code once even in StrictMode, stores token, and navigates to returnTo', async () => {
        window.sessionStorage.setItem(SSO_PENDING_PROVIDER_KEY, 'oidc');
        vi.mocked(completeSsoLogin).mockResolvedValue({
            login: {
                accessToken: 'sso-access-token',
                tokenType: 'Bearer',
                expiresAt: '2099-01-01T00:00:00Z',
                user: { id: 12, username: 'alice', displayName: 'Alice', systemRole: 'USER', mustChangePassword: false },
            },
            returnTo: '/datasources?tab=mysql',
        });

        renderCallback('/login/sso/callback?code=auth-code-9&state=state-9', true);

        expect((await screen.findByTestId('dest')).textContent).toBe('/datasources?tab=mysql');
        expect(completeSsoLogin).toHaveBeenCalledTimes(1);
        expect(completeSsoLogin).toHaveBeenCalledWith('oidc', 'auth-code-9', 'state-9');
        expect(useAuthStore.getState().token).toBe('sso-access-token');
        expect(window.sessionStorage.getItem(SSO_PENDING_PROVIDER_KEY)).toBeNull();
    });

    it('shows error card when IdP returns error query parameter and returns to /login', async () => {
        renderCallback('/login/sso/callback?error=access_denied&error_description=User%20cancelled');

        expect(await screen.findByText('企业单点登录失败')).toBeTruthy();
        expect(screen.getByText(/access_denied/)).toBeTruthy();
        expect(completeSsoLogin).not.toHaveBeenCalled();

        fireEvent.click(screen.getByRole('button', { name: '返回登录页' }));
        expect((await screen.findByTestId('dest')).textContent).toBe('/login');
    });

    it('shows error card when code or state is missing', async () => {
        renderCallback('/login/sso/callback?state=only-state');

        expect(await screen.findByText('企业单点登录失败')).toBeTruthy();
        expect(screen.getByText(/缺少授权码或状态参数/)).toBeTruthy();
        expect(completeSsoLogin).not.toHaveBeenCalled();
    });

    it('supports DingTalk authCode callback query parameter', async () => {
        vi.mocked(completeSsoLogin).mockResolvedValue({
            login: {
                accessToken: 'ding-access-token',
                tokenType: 'Bearer',
                expiresAt: '2099-01-01T00:00:00Z',
                user: { id: 15, username: 'lisi', displayName: '李四', systemRole: 'USER', mustChangePassword: false },
            },
            returnTo: '/',
        });

        renderCallback('/login/sso/callback/dingtalk?authCode=dd-code-88&state=dd-state-88');

        expect((await screen.findByTestId('dest')).textContent).toBe('/');
        expect(completeSsoLogin).toHaveBeenCalledWith('dingtalk', 'dd-code-88', 'dd-state-88');
        expect(useAuthStore.getState().token).toBe('ding-access-token');
    });

    it('shows backend error message when callback exchange fails', async () => {
        vi.mocked(completeSsoLogin).mockRejectedValueOnce(new Error('该外部账号尚未在平台开通，请联系系统管理员'));

        renderCallback('/login/sso/callback/corp-oidc?code=c1&state=s1');

        expect(await screen.findByText('该外部账号尚未在平台开通，请联系系统管理员')).toBeTruthy();
        await waitFor(() => {
            expect(completeSsoLogin).toHaveBeenCalledWith('corp-oidc', 'c1', 's1');
        });
    });
});
