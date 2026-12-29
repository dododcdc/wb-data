import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { AxiosError, AxiosHeaders } from 'axios';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom';
import type { ReactNode } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import Layout from './Layout';
import { useAuthStore } from '../../utils/auth';
import { logout, selectGroupContext } from '../../api/auth';
import { getOfflineRepoStatus, listBranches, switchBranch } from '../../api/offline';
import {
    loadDashboardModule,
    loadGroupSettingsModule,
    loadOfflineWorkbenchModule,
} from '../../router/routeModules';

const showFeedbackSpy = vi.fn();
const showErrorSpy = vi.fn();

vi.mock('../../components/loading/TopProgressBar', () => ({
    TopProgressBar: () => null,
}));

vi.mock('../../components/OperationFeedback', () => ({
    OperationFeedback: () => null,
}));

vi.mock('../../components/ui/tooltip', () => ({
    TooltipProvider: ({ children }: { children: ReactNode }) => <>{children}</>,
    Tooltip: ({ children }: { children: ReactNode }) => <>{children}</>,
    TooltipTrigger: ({ children }: { children: ReactNode }) => <>{children}</>,
    TooltipContent: ({ children }: { children: ReactNode }) => <>{children}</>,
}));

vi.mock('../../router/routeModules', () => ({
    loadDashboardModule: vi.fn(),
    loadDataSourceListModule: vi.fn(),
    loadGroupListModule: vi.fn(),
    loadGroupSettingsModule: vi.fn(),
    loadOfflineWorkbenchModule: vi.fn(),
    loadOperationsCenterModule: vi.fn(),
    loadParameterGroupPageModule: vi.fn(),
    loadQueryModule: vi.fn(),
    loadUserListModule: vi.fn(),
    loadSystemEnvironmentPageModule: vi.fn(),
    loadSystemParameterGroupPageModule: vi.fn(),
    loadSystemAuditLogPageModule: vi.fn(),
}));

vi.mock('../../components/sql-editor/sqlEditorModule', () => ({
    loadSqlEditorModule: vi.fn(),
}));

vi.mock('../../hooks/useOperationFeedback', () => ({
    useOperationFeedback: () => ({
        showFeedback: showFeedbackSpy,
        showError: showErrorSpy,
    }),
}));

vi.mock('../../api/auth', () => ({
    getAuthContext: vi.fn(),
    selectGroupContext: vi.fn(),
    logout: vi.fn(),
    changePassword: vi.fn(),
}));

vi.mock('../../components/ui/select', () => ({
    Select: ({ value, onValueChange, disabled, items }: { value: number; onValueChange: (value: number) => void; disabled: boolean; items: { value: number; label: string }[] }) => (
        <select aria-label="项目组" value={value} disabled={disabled} onChange={(event) => onValueChange(Number(event.target.value))}>
            {items.map((item) => <option key={item.value} value={item.value}>{item.label}</option>)}
        </select>
    ),
    SelectContent: () => null,
    SelectItem: () => null,
    SelectTrigger: () => null,
    SelectValue: () => null,
}));

vi.mock('../../api/offline', () => ({
    getOfflineRepoStatus: vi.fn().mockResolvedValue({
        groupId: 4,
        repoPath: '/tmp/wb-data-4',
        exists: true,
        gitInitialized: true,
        dirty: false,
        ahead: false,
        hasRemote: true,
        hasUpstream: true,
        branch: 'feature/policy-etl',
        headCommitId: 'abc',
        headCommitMessage: 'init',
        headCommitAt: null,
    }),
    listBranches: vi.fn().mockResolvedValue({
        branches: [
            { name: 'feature/policy-etl', current: true, local: true, remote: false, remoteName: null, trackingBranch: null },
            { name: 'main', current: false, local: true, remote: true, remoteName: 'origin/main', trackingBranch: 'origin/main' },
        ],
    }),
    switchBranch: vi.fn(),
}));

function httpError(status: number) {
    return new AxiosError('Request failed', undefined, undefined, undefined, {
        status,
        statusText: 'Error',
        data: {},
        headers: {},
        config: { headers: new AxiosHeaders() },
    });
}

describe('Layout', () => {
    beforeEach(() => {
        vi.mocked(logout).mockReset();
        useAuthStore.getState().setToken('token');
        useAuthStore.setState({
            token: 'token',
            userInfo: { id: 1, username: 'alice', displayName: 'Alice', systemRole: 'USER' },
            systemAdmin: false,
            currentGroup: { id: 4, name: 'policy', description: '', role: 'GROUP_ADMIN' },
            accessibleGroups: [
                { id: 4, name: 'policy', description: '', role: 'GROUP_ADMIN' },
            ],
            permissions: ['offline.read', 'offline.write', 'group.settings'],
            contextLoaded: true,
        });
    });

    afterEach(() => {
        cleanup();
        useAuthStore.getState().clearAuth();
        vi.clearAllMocks();
    });

    function renderOfflineLayout(initialEntry = '/offline') {
        let loginLocation: { pathname: string; state: unknown } | null = null;
        function LoginProbe() {
            const loc = useLocation();
            loginLocation = { pathname: loc.pathname, state: loc.state };
            return <div>login page</div>;
        }

        const queryClient = new QueryClient({
            defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
        });

        render(
            <QueryClientProvider client={queryClient}>
                <MemoryRouter initialEntries={[initialEntry]}>
                    <Routes>
                        <Route path="/login" element={<LoginProbe />} />
                        <Route path="/" element={<Layout />}>
                            <Route path="offline" element={<div>offline page</div>} />
                            <Route path="users" element={<div>users page</div>} />
                        </Route>
                    </Routes>
                </MemoryRouter>
            </QueryClientProvider>,
        );
        return { getLoginLocation: () => loginLocation };
    }

    it('renders the brand mark as a home link without a heading and prefetches dashboard on intent', () => {
        renderOfflineLayout();

        const brandLink = screen.getByRole('link', { name: 'WB Data 首页' });
        expect(brandLink.getAttribute('href')).toBe('/');
        expect(screen.queryByRole('heading', { level: 2, name: 'WB Data' })).toBeNull();

        fireEvent.mouseEnter(brandLink);
        expect(loadDashboardModule).toHaveBeenCalledTimes(1);

        fireEvent.focus(brandLink);
        expect(loadDashboardModule).toHaveBeenCalledTimes(2);
    });

    it('keeps the navbar context focused on project group switching', async () => {
        renderOfflineLayout();
        expect(await screen.findByText('policy')).toBeTruthy();
        expect(screen.queryByText('feature/policy-etl')).toBeNull();
        expect(screen.queryByRole('button', { name: /切换分支，当前/ })).toBeNull();
    });

    it('shows operations center entry when offline read permission is available', async () => {
        renderOfflineLayout();

        expect(await screen.findByText('policy')).toBeTruthy();
        expect(screen.getByRole('link', { name: /运维中心/ }).getAttribute('href')).toBe('/operations');
    });

    it('shows parameter group entry when parameter read permission is available', async () => {
        useAuthStore.setState({ permissions: ['offline.read', 'parameter.read'] });
        renderOfflineLayout();

        expect(await screen.findByText('policy')).toBeTruthy();
        expect(screen.getByRole('link', { name: /参数组/ }).getAttribute('href')).toBe('/parameters');
    });

    it('leaves branch lookup and switching to the offline workbench', async () => {
        renderOfflineLayout();

        expect(await screen.findByText('policy')).toBeTruthy();
        expect(getOfflineRepoStatus).not.toHaveBeenCalled();
        expect(screen.queryByRole('combobox', { name: /切换工作分支/ })).toBeNull();
        expect(listBranches).not.toHaveBeenCalled();
        expect(switchBranch).not.toHaveBeenCalled();
    });

    it('does not react to workbench branch change events in the navbar', async () => {
        renderOfflineLayout();
        expect(await screen.findByText('policy')).toBeTruthy();

        window.dispatchEvent(new CustomEvent('wbdata:offline-branch-changed', {
            detail: { groupId: 4, branch: 'main' },
        }));

        expect(screen.queryByText('main')).toBeNull();
        expect(getOfflineRepoStatus).not.toHaveBeenCalled();
    });

    it('preserves the current group and shows existing feedback when selecting another group fails', async () => {
        useAuthStore.setState((state) => ({ accessibleGroups: [...state.accessibleGroups, { id: 5, name: 'Beta', description: '', role: 'DEVELOPER' }] }));
        vi.mocked(selectGroupContext).mockRejectedValueOnce(new Error('目标项目组已禁用'));
        renderOfflineLayout();
        fireEvent.change(screen.getByRole('combobox', { name: '项目组' }), { target: { value: '5' } });
        await waitFor(() => expect(showErrorSpy).toHaveBeenCalledWith(expect.any(Error), '切换项目组失败'));
        expect(selectGroupContext).toHaveBeenCalledWith(5);
        expect(useAuthStore.getState().currentGroup?.id).toBe(4);
        expect(screen.getByRole<HTMLSelectElement>('combobox', { name: '项目组' }).disabled).toBe(false);
    });

    it('swallows speculative route prefetch rejections on nav hover and focus', async () => {
        useAuthStore.setState({ permissions: ['offline.read', 'offline.write', 'member.read'] });
        vi.mocked(loadGroupSettingsModule).mockRejectedValueOnce(
            new TypeError('Failed to fetch dynamically imported module: http://localhost:5173/src/views/group-settings/GroupSettingsPage.tsx'),
        );
        const unhandledSpy = vi.fn();
        window.addEventListener('unhandledrejection', unhandledSpy);

        try {
            renderOfflineLayout();
            const groupSettingsLink = await screen.findByRole('link', { name: /项目组设置/ });

            fireEvent.mouseEnter(groupSettingsLink);
            fireEvent.focus(groupSettingsLink);

            await act(async () => {
                await Promise.resolve();
                await Promise.resolve();
            });

            expect(loadGroupSettingsModule).toHaveBeenCalledTimes(2);
            expect(unhandledSpy).not.toHaveBeenCalled();
        } finally {
            window.removeEventListener('unhandledrejection', unhandledSpy);
        }
    });

    it('skips redundant route prefetch when hovering or focusing the active nav link', async () => {
        renderOfflineLayout();
        const offlineLink = await screen.findByRole('link', { name: /离线开发/ });

        fireEvent.mouseEnter(offlineLink);
        fireEvent.focus(offlineLink);

        expect(loadOfflineWorkbenchModule).not.toHaveBeenCalled();
    });

    describe('logout', () => {
        function openAccountMenu() {
            fireEvent.click(screen.getByRole('button', { name: '打开账户菜单' }));
            return screen.getByRole<HTMLButtonElement>('menuitem', { name: '退出登录' });
        }

        it('displays user display name, role badge and username handle in user menu header', () => {
            useAuthStore.setState({
                userInfo: { id: 2, username: 'sys_admin', displayName: '系统管理员', systemRole: 'SYSTEM_ADMIN' },
                systemAdmin: true,
            });
            renderOfflineLayout();
            openAccountMenu();

            expect(screen.getByText('@sys_admin')).toBeTruthy();
            const badge = screen.getByText('系统管理员', { selector: '.user-menu-role-badge' });
            expect(badge.className).toContain('is-admin');
        });

        it('preserves auth while pending and prevents duplicate requests even after reopening the menu', async () => {
            let resolveLogout!: () => void;
            const pending = new Promise<void>((resolve) => { resolveLogout = resolve; });
            vi.mocked(logout).mockReturnValueOnce(pending);
            const authBeforeLogout = useAuthStore.getState();
            renderOfflineLayout();
            const logoutButton = openAccountMenu();

            act(() => {
                logoutButton.click();
                logoutButton.click();
            });

            expect(logout).toHaveBeenCalledTimes(1);
            expect(useAuthStore.getState()).toEqual(authBeforeLogout);
            expect(localStorage.getItem('wb_access_token')).toBe('token');
            expect(showFeedbackSpy).not.toHaveBeenCalled();

            const pendingButton = openAccountMenu();
            expect(pendingButton.disabled).toBe(true);
            fireEvent.click(pendingButton);
            expect(logout).toHaveBeenCalledTimes(1);

            await act(async () => { resolveLogout(); await pending; });
            expect(useAuthStore.getState().token).toBeNull();
        });

        it('clears the token, persisted login and auth context only after a successful logout', async () => {
            vi.mocked(logout).mockImplementationOnce(async () => {
                expect(useAuthStore.getState().token).toBe('token');
                expect(localStorage.getItem('wb_access_token')).toBe('token');
            });
            renderOfflineLayout();
            fireEvent.click(openAccountMenu());

            await waitFor(() => expect(useAuthStore.getState().token).toBeNull());
            expect(logout).toHaveBeenCalledTimes(1);
            expect(localStorage.getItem('wb_access_token')).toBeNull();
            expect(useAuthStore.getState()).toMatchObject({
                userInfo: null,
                systemAdmin: false,
                currentGroup: null,
                accessibleGroups: [],
                permissions: [],
                contextLoaded: false,
            });
            expect(showFeedbackSpy).not.toHaveBeenCalled();
        });

        it('navigates to /login with null state on logout so the next user does not inherit the previous page', async () => {
            vi.mocked(logout).mockResolvedValueOnce(undefined);
            const { getLoginLocation } = renderOfflineLayout('/users');
            fireEvent.click(openAccountMenu());

            await screen.findByText('login page');
            expect(getLoginLocation()).toEqual({ pathname: '/login', state: null });
            expect(useAuthStore.getState().token).toBeNull();
        });

        it.each([
            ['network failure', new AxiosError('Network Error', 'ERR_NETWORK')],
            ['HTTP server failure', httpError(500)],
            ['application failure', new Error('注销失败')],
        ])('preserves login and offers a retry after %s', async (_label, error) => {
            vi.mocked(logout).mockRejectedValueOnce(error);
            const authBeforeLogout = useAuthStore.getState();
            renderOfflineLayout();
            fireEvent.click(openAccountMenu());

            await waitFor(() => expect(showFeedbackSpy).toHaveBeenCalledWith({
                tone: 'error',
                title: '退出失败',
                detail: '请稍后重试',
            }));
            expect(showFeedbackSpy).toHaveBeenCalledTimes(1);
            expect(logout).toHaveBeenCalledTimes(1);
            expect(useAuthStore.getState()).toEqual(authBeforeLogout);
            expect(localStorage.getItem('wb_access_token')).toBe('token');
            expect(openAccountMenu().disabled).toBe(false);
        });

        it('allows reopening the menu and successfully retrying a failed logout', async () => {
            vi.mocked(logout)
                .mockRejectedValueOnce(new AxiosError('Network Error', 'ERR_NETWORK'))
                .mockResolvedValueOnce(undefined);
            renderOfflineLayout();
            fireEvent.click(openAccountMenu());
            await waitFor(() => expect(showFeedbackSpy).toHaveBeenCalledTimes(1));

            const retryButton = openAccountMenu();
            expect(retryButton.disabled).toBe(false);
            fireEvent.click(retryButton);

            await waitFor(() => expect(useAuthStore.getState().token).toBeNull());
            expect(logout).toHaveBeenCalledTimes(2);
            expect(localStorage.getItem('wb_access_token')).toBeNull();
            expect(showFeedbackSpy).toHaveBeenCalledTimes(1);
        });

        it('leaves 401 handling to the shared interceptor without misleading failure feedback', async () => {
            vi.mocked(logout).mockImplementationOnce(async () => {
                // Simulate the interceptor clearing auth before rejecting the request.
                useAuthStore.getState().clearAuth();
                throw httpError(401);
            });
            renderOfflineLayout();

            await act(async () => { fireEvent.click(openAccountMenu()); });

            expect(logout).toHaveBeenCalledTimes(1);
            expect(useAuthStore.getState().token).toBeNull();
            expect(localStorage.getItem('wb_access_token')).toBeNull();
            expect(showFeedbackSpy).not.toHaveBeenCalled();
        });

        it('opens the self-service change password dialog from the account menu', () => {
            renderOfflineLayout();
            fireEvent.click(screen.getByRole('button', { name: '打开账户菜单' }));
            fireEvent.click(screen.getByRole('menuitem', { name: '修改密码' }));
            expect(screen.getByRole('heading', { name: '修改密码' })).toBeTruthy();
        });

        it('forces password change dialog and pauses outlet rendering when mustChangePassword is true', () => {
            useAuthStore.setState({
                userInfo: { id: 1, username: 'alice', displayName: 'Alice', systemRole: 'USER', mustChangePassword: true },
            });
            renderOfflineLayout();
            expect(screen.getByRole('heading', { name: '请先修改初始密码' })).toBeTruthy();
            expect(screen.queryByText('offline page')).toBeNull();
        });
    });
});
