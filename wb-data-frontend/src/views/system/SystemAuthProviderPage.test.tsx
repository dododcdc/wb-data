import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';

import SystemAuthProviderPage from './SystemAuthProviderPage';
import { TooltipProvider } from '@/components/ui/tooltip';
import * as authProvidersApi from '@/api/authProviders';

vi.mock('@/api/authProviders', async (importOriginal) => {
    const actual = await importOriginal<typeof import('@/api/authProviders')>();
    return {
        ...actual,
        getSystemAuthProviders: vi.fn(),
        createSystemAuthProvider: vi.fn(),
        updateSystemAuthProvider: vi.fn(),
        deleteSystemAuthProvider: vi.fn(),
        updateSystemAuthSettings: vi.fn(),
    };
});

vi.mock('@/hooks/useOperationFeedback', () => ({
    useOperationFeedback: () => ({
        showSuccess: vi.fn(),
        showError: vi.fn(),
        showFeedback: vi.fn(),
    }),
}));

function renderPage() {
    const queryClient = new QueryClient({
        defaultOptions: {
            queries: { retry: false },
            mutations: { retry: false },
        },
    });
    return render(
        <QueryClientProvider client={queryClient}>
            <TooltipProvider>
                <SystemAuthProviderPage />
            </TooltipProvider>
        </QueryClientProvider>,
    );
}

describe('SystemAuthProviderPage', () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    afterEach(() => {
        cleanup();
    });

    it('renders empty state quick-create buttons and disables turning off local login when no external provider is enabled', async () => {
        vi.mocked(authProvidersApi.getSystemAuthProviders).mockResolvedValue({
            allowLocalLogin: true,
            forceLocalLoginByEnv: false,
            effectiveLocalLogin: true,
            envFallbackProviders: [],
            providers: [],
        });

        renderPage();

        await waitFor(() => {
            expect(screen.getByText('尚未配置第三方登录方式')).toBeTruthy();
        });
        expect(screen.getByRole('button', { name: '配置飞书' })).toBeTruthy();
        expect(screen.getByRole('button', { name: '配置钉钉' })).toBeTruthy();
        expect(screen.getByRole('button', { name: '配置企业微信' })).toBeTruthy();
        expect(screen.getByRole('button', { name: '配置标准 OIDC' })).toBeTruthy();
        expect((screen.getByRole('button', { name: '关闭本地登录' }) as HTMLButtonElement).disabled).toBe(true);
    });

    it('submits a WeCom provider config with corpId, agentId, secret, and callback URL', async () => {
        vi.mocked(authProvidersApi.getSystemAuthProviders).mockResolvedValue({
            allowLocalLogin: true,
            forceLocalLoginByEnv: false,
            effectiveLocalLogin: true,
            envFallbackProviders: [],
            providers: [],
        });
        vi.mocked(authProvidersApi.createSystemAuthProvider).mockResolvedValue({
            id: 1,
            providerKey: 'wecom',
            protocol: 'WECOM',
            displayName: '使用企业微信登录',
            enabled: true,
            sortOrder: 30,
            clientId: 'ww_corp_01',
            hasClientSecret: true,
            redirectUri: 'http://localhost:3000/login/sso/callback/wecom',
            config: { agentId: '1000002' },
            autoLinkByUsername: true,
            autoCreateUser: false,
            updatedAt: null,
        });

        renderPage();

        await waitFor(() => {
            expect(screen.getByRole('button', { name: '配置企业微信' })).toBeTruthy();
        });
        fireEvent.click(screen.getByRole('button', { name: '配置企业微信' }));

        // 高级设置默认收起，主表单仅展示核心必填项
        expect(screen.queryByLabelText('认证源标识')).toBeNull();
        fireEvent.change(screen.getByLabelText('Client ID'), { target: { value: 'ww_corp_01' } });
        fireEvent.change(screen.getByLabelText('Client Secret'), { target: { value: 'wecom-secret' } });
        fireEvent.change(screen.getByLabelText('企业微信 AgentId'), { target: { value: '1000002' } });
        fireEvent.click(screen.getByRole('button', { name: '保存' }));

        await waitFor(() => {
            expect(authProvidersApi.createSystemAuthProvider).toHaveBeenCalledWith(expect.objectContaining({
                providerKey: 'wecom',
                protocol: 'WECOM',
                displayName: '使用企业微信登录',
                enabled: true,
                clientId: 'ww_corp_01',
                clientSecret: 'wecom-secret',
                config: { agentId: '1000002' },
            }));
        });
    });

    it('renders configured providers and allows disabling local login when at least one external provider is enabled', async () => {
        vi.mocked(authProvidersApi.getSystemAuthProviders).mockResolvedValue({
            allowLocalLogin: true,
            forceLocalLoginByEnv: false,
            effectiveLocalLogin: true,
            envFallbackProviders: [],
            providers: [
                {
                    id: 1,
                    providerKey: 'feishu',
                    protocol: 'FEISHU',
                    displayName: '使用飞书登录',
                    enabled: true,
                    sortOrder: 10,
                    clientId: 'cli_a1',
                    hasClientSecret: true,
                    redirectUri: 'http://localhost:5173/login/sso/callback/feishu',
                    config: { domain: 'feishu' },
                    autoLinkByUsername: true,
                    autoCreateUser: false,
                    updatedAt: '2027-01-01T10:00:00',
                },
            ],
        });

        renderPage();

        await waitFor(() => {
            expect(screen.getByText('使用飞书登录')).toBeTruthy();
        });
        expect((screen.getByRole('button', { name: '关闭本地登录' }) as HTMLButtonElement).disabled).toBe(false);
    });
});
