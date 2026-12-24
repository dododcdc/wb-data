import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import { TooltipProvider } from '../../components/ui/tooltip';
import AlertChannelsTab from './AlertChannelsTab';
import * as alertApi from '../../api/alert';

vi.mock('../../api/alert', async (importOriginal) => {
    const actual = await importOriginal<typeof import('../../api/alert')>();
    return {
        ...actual,
        listAlertChannels: vi.fn(),
        createAlertChannel: vi.fn(),
        updateAlertChannel: vi.fn(),
        deleteAlertChannel: vi.fn(),
        testAlertChannel: vi.fn(),
    };
});

const mockShowSuccess = vi.fn();
const mockShowError = vi.fn();

vi.mock('../../hooks/useOperationFeedback', () => ({
    useOperationFeedback: () => ({
        showSuccess: mockShowSuccess,
        showError: mockShowError,
        showFeedback: vi.fn(),
        feedback: null,
        clearFeedback: vi.fn(),
    }),
}));

function renderTab(canEdit = true) {
    const queryClient = new QueryClient({
        defaultOptions: { queries: { retry: false } },
    });
    return render(
        <TooltipProvider>
            <QueryClientProvider client={queryClient}>
                <AlertChannelsTab groupId={1} canEdit={canEdit} />
            </QueryClientProvider>
        </TooltipProvider>,
    );
}

describe('AlertChannelsTab', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        vi.mocked(alertApi.listAlertChannels).mockResolvedValue([
            {
                id: 10,
                groupId: 1,
                name: '数仓飞书告警群',
                channelType: 'FEISHU',
                endpointUrlMasked: 'https://open.feishu.cn/open-apis/bot/v2/hook/****abcd',
                hasSecret: true,
                enabled: true,
                referencedRuleCount: 2,
                createdAt: '2026-12-24T10:00:00',
                updatedAt: '2026-12-24T10:00:00',
            },
        ]);
    });

    it('renders masked channels and supports test send for admins', async () => {
        vi.mocked(alertApi.testAlertChannel).mockResolvedValue({
            success: true,
            httpStatus: 200,
            message: '测试消息已发送成功',
            deliveryLogId: 88,
        });

        renderTab(true);

        expect(await screen.findByText('数仓飞书告警群')).toBeTruthy();
        expect(screen.getByText('https://open.feishu.cn/open-apis/bot/v2/hook/****abcd')).toBeTruthy();
        expect(screen.getByText('2 条')).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: '测试发送 数仓飞书告警群' }));
        await waitFor(() => {
            expect(alertApi.testAlertChannel).toHaveBeenCalledWith(1, 10);
            expect(mockShowSuccess).toHaveBeenCalledWith('测试消息已发送成功');
        });
    });

    it('hides create and row action controls when read-only', async () => {
        renderTab(false);

        expect(await screen.findByText('数仓飞书告警群')).toBeTruthy();
        expect(screen.queryByRole('button', { name: /新建通知渠道/ })).toBeNull();
        expect(screen.queryByRole('button', { name: /测试发送/ })).toBeNull();
    });

    it('creates a new channel through dialog', async () => {
        vi.mocked(alertApi.createAlertChannel).mockResolvedValue({
            id: 11,
            groupId: 1,
            name: '企业微信值班群',
            channelType: 'FEISHU',
            endpointUrlMasked: 'https://open.feishu.cn/open-apis/bot/v2/hook/****9999',
            hasSecret: false,
            enabled: true,
            referencedRuleCount: 0,
            createdAt: '2026-12-24T11:00:00',
            updatedAt: '2026-12-24T11:00:00',
        });

        renderTab(true);
        await screen.findByText('数仓飞书告警群');

        fireEvent.click(screen.getByRole('button', { name: /新建通知渠道/ }));
        fireEvent.change(screen.getByLabelText(/渠道名称/), { target: { value: '企业微信值班群' } });
        fireEvent.change(screen.getByLabelText(/Webhook 地址/), {
            target: { value: 'https://open.feishu.cn/open-apis/bot/v2/hook/1234569999' },
        });
        fireEvent.click(screen.getByRole('button', { name: '保存' }));

        await waitFor(() => {
            expect(alertApi.createAlertChannel).toHaveBeenCalledWith(1, expect.objectContaining({
                name: '企业微信值班群',
                channelType: 'FEISHU',
                endpointUrl: 'https://open.feishu.cn/open-apis/bot/v2/hook/1234569999',
                enabled: true,
            }));
        });
    });
});
