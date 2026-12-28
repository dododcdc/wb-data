import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import { TooltipProvider } from '../../components/ui/tooltip';
import { AlertDeliveriesPanel } from './AlertDeliveriesPanel';
import { AlertRulesPanel } from './AlertRulesPanel';
import * as alertApi from '../../api/alert';

vi.mock('../../api/alert', async (importOriginal) => {
    const actual = await importOriginal<typeof import('../../api/alert')>();
    return {
        ...actual,
        listAlertChannels: vi.fn(),
        listAlertRules: vi.fn(),
        listAlertFlowCandidates: vi.fn(),
        createAlertRule: vi.fn(),
        updateAlertRule: vi.fn(),
        toggleAlertRuleEnabled: vi.fn(),
        deleteAlertRule: vi.fn(),
        listAlertDeliveries: vi.fn(),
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

function wrap(ui: React.ReactNode) {
    const queryClient = new QueryClient({
        defaultOptions: { queries: { retry: false } },
    });
    return render(
        <TooltipProvider>
            <MemoryRouter>
                <QueryClientProvider client={queryClient}>
                    {ui}
                </QueryClientProvider>
            </MemoryRouter>
        </TooltipProvider>,
    );
}

describe('Operations Alert Panels', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        vi.mocked(alertApi.listAlertChannels).mockResolvedValue([
            {
                id: 10,
                groupId: 1,
                name: '数仓飞书群',
                channelType: 'FEISHU',
                endpointUrlMasked: 'https://open.feishu.cn/.../****abcd',
                hasSecret: true,
                enabled: true,
                referencedRuleCount: 1,
                createdAt: '2026-12-24T10:00:00',
                updatedAt: '2026-12-24T10:00:00',
            },
        ]);
        vi.mocked(alertApi.listAlertRules).mockResolvedValue([
            {
                id: 5,
                groupId: 1,
                name: '核心订单失败与超时告警',
                enabled: true,
                scopeType: 'SELECTED_FLOWS',
                branch: 'main',
                flowPaths: ['_flows/ods/ods_orders/flow.yaml'],
                onFailed: true,
                excludeGateFailed: true,
                onTimeout: true,
                timeoutMinutes: 45,
                onSlaBreach: true,
                slaDeadlineTime: '08:30',
                onGitSyncFailed: true,
                onRecovery: true,
                onKilled: false,
                channelIds: [10],
                channels: [{ id: 10, name: '数仓飞书群', channelType: 'FEISHU', enabled: true }],
                mentionOwner: true,
                cooldownMinutes: 30,
                quietHoursStart: '23:00',
                quietHoursEnd: '08:00',
                quietHoursTimezone: 'Asia/Shanghai',
                createdAt: '2026-12-24T10:00:00',
                updatedAt: '2026-12-24T10:00:00',
            },
        ]);
        vi.mocked(alertApi.listAlertFlowCandidates).mockResolvedValue([
            {
                flowPath: '_flows/ods/ods_orders/flow.yaml',
                flowId: 'ods-orders',
                branch: 'main',
                ownerUserId: 7,
                ownerName: '张三',
            },
        ]);
    });

    it('renders alert rules and toggles enabled state', async () => {
        vi.mocked(alertApi.toggleAlertRuleEnabled).mockResolvedValue({
            id: 5,
            groupId: 1,
            name: '核心订单失败与超时告警',
            enabled: false,
            scopeType: 'SELECTED_FLOWS',
            branch: 'main',
            flowPaths: ['_flows/ods/ods_orders/flow.yaml'],
            onFailed: true,
            excludeGateFailed: true,
            onTimeout: true,
            timeoutMinutes: 45,
            onSlaBreach: true,
            slaDeadlineTime: '08:30',
            onGitSyncFailed: true,
            onRecovery: true,
            onKilled: false,
            channelIds: [10],
            channels: [{ id: 10, name: '数仓飞书群', channelType: 'FEISHU', enabled: true }],
            mentionOwner: true,
            cooldownMinutes: 30,
            quietHoursStart: '23:00',
            quietHoursEnd: '08:00',
            quietHoursTimezone: 'Asia/Shanghai',
            createdAt: '2026-12-24T10:00:00',
            updatedAt: '2026-12-24T10:00:00',
        });

        wrap(<AlertRulesPanel groupId={1} canEdit={true} syncedBranches={['main']} />);

        expect(await screen.findByText('核心订单失败与超时告警')).toBeTruthy();
        expect(screen.getByText('指定 1 个任务')).toBeTruthy();
        expect(screen.getByText('超时 45m')).toBeTruthy();
        expect(screen.getByText('SLA 08:30')).toBeTruthy();
        expect(screen.getByText('同步失败')).toBeTruthy();
        expect(screen.getByText('冷却 30m')).toBeTruthy();
        expect(screen.getByText('免打扰 23:00-08:00')).toBeTruthy();
        expect(screen.getByText('恢复通知')).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: '已启用' }));
        await waitFor(() => {
            expect(alertApi.toggleAlertRuleEnabled).toHaveBeenCalledWith(1, 5, false);
        });
    });

    it('creates a rule with selected flow and timeout threshold', async () => {
        vi.mocked(alertApi.createAlertRule).mockResolvedValue({
            id: 6,
            groupId: 1,
            name: '新建超时规则',
            enabled: true,
            scopeType: 'SELECTED_FLOWS',
            branch: 'main',
            flowPaths: ['_flows/ods/ods_orders/flow.yaml'],
            onFailed: true,
            excludeGateFailed: false,
            onTimeout: true,
            timeoutMinutes: 20,
            onSlaBreach: true,
            slaDeadlineTime: '08:30',
            onGitSyncFailed: true,
            onRecovery: false,
            onKilled: false,
            channelIds: [10],
            channels: [{ id: 10, name: '数仓飞书群', channelType: 'FEISHU', enabled: true }],
            mentionOwner: true,
            cooldownMinutes: 15,
            quietHoursStart: '23:00',
            quietHoursEnd: '08:00',
            quietHoursTimezone: 'Asia/Shanghai',
            createdAt: '2026-12-24T12:00:00',
            updatedAt: '2026-12-24T12:00:00',
        });

        wrap(<AlertRulesPanel groupId={1} canEdit={true} syncedBranches={['main']} />);
        await screen.findByText('核心订单失败与超时告警');

        fireEvent.click(screen.getByRole('button', { name: /新建告警规则/ }));
        fireEvent.change(screen.getByLabelText(/规则名称/), { target: { value: '新建超时规则' } });

        const flowCheckbox = await screen.findByLabelText(/ods-orders/);
        fireEvent.click(flowCheckbox);
        fireEvent.click(screen.getByLabelText(/任务运行超时/));
        fireEvent.change(screen.getByLabelText('运行超时分钟数'), { target: { value: '20' } });
        fireEvent.click(screen.getByRole('checkbox', { name: /SLA 截止时间未完成/ }));
        fireEvent.click(screen.getByRole('checkbox', { name: /Git 同步调度失败/ }));
        fireEvent.click(screen.getByRole('checkbox', { name: /冷却静默/ }));
        fireEvent.change(screen.getByLabelText('冷却静默分钟数'), { target: { value: '15' } });
        fireEvent.click(screen.getByRole('checkbox', { name: /免打扰时段/ }));
        fireEvent.click(screen.getByRole('button', { name: '保存规则' }));

        await waitFor(() => {
            expect(alertApi.createAlertRule).toHaveBeenCalledWith(1, expect.objectContaining({
                name: '新建超时规则',
                scopeType: 'SELECTED_FLOWS',
                flowPaths: ['_flows/ods/ods_orders/flow.yaml'],
                onFailed: true,
                onTimeout: true,
                timeoutMinutes: 20,
                onSlaBreach: true,
                slaDeadlineTime: '08:30',
                onGitSyncFailed: true,
                cooldownMinutes: 15,
                quietHoursStart: '23:00',
                quietHoursEnd: '08:00',
                quietHoursTimezone: 'Asia/Shanghai',
                channelIds: [10],
            }));
        });
    });

    it('renders delivery logs and navigates to execution detail', async () => {
        vi.mocked(alertApi.listAlertDeliveries).mockResolvedValue({
            records: [
                {
                    id: 101,
                    groupId: 1,
                    ruleId: 5,
                    ruleName: '核心订单失败与超时告警',
                    channelId: 10,
                    channelName: '数仓飞书群',
                    channelType: 'FEISHU',
                    eventType: 'GATE_FAILED',
                    branch: 'main',
                    flowId: 'ods-orders',
                    flowPath: '_flows/ods/ods_orders/flow.yaml',
                    flowName: 'ods_orders',
                    executionId: 'exec-999',
                    ownerName: '张三',
                    status: 'SUCCESS',
                    retryCount: 0,
                    httpStatus: 200,
                    errorMessage: null,
                    payloadSummary: '摘要',
                    triggeredAt: '2026-12-24T10:30:00',
                    sentAt: '2026-12-24T10:30:01',
                },
            ],
            total: 1,
            page: 1,
            pageSize: 20,
        });

        const onOpenExecution = vi.fn();
        wrap(<AlertDeliveriesPanel groupId={1} onOpenExecution={onOpenExecution} />);

        expect(await screen.findByText('ods_orders')).toBeTruthy();
        expect(screen.getByText('门禁阻断')).toBeTruthy();
        expect(screen.getByText('发送成功')).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: 'exec-999' }));
        expect(onOpenExecution).toHaveBeenCalledWith('exec-999');
    });

    it('guides admins and non-admins appropriately when no notification channels exist (SIM-022)', async () => {
        const { useAuthStore } = await import('../../utils/auth');
        vi.mocked(alertApi.listAlertChannels).mockResolvedValue([]);
        useAuthStore.setState({ systemAdmin: false, permissions: ['offline.read', 'offline.execute'] } as never);

        const nonAdmin = wrap(<AlertRulesPanel groupId={1} canEdit syncedBranches={['main']} />);
        expect(await screen.findByText(/请联系项目组管理员/)).toBeTruthy();
        expect(screen.queryByRole('button', { name: '前往配置通知渠道' })).toBeNull();
        fireEvent.click(screen.getByRole('button', { name: '新建告警规则' }));
        expect(await screen.findByText(/暂无可用渠道，请联系项目组管理员/)).toBeTruthy();
        nonAdmin.unmount();

        useAuthStore.setState({ systemAdmin: false, permissions: ['group.settings', 'offline.execute'] } as never);
        wrap(<AlertRulesPanel groupId={1} canEdit syncedBranches={['main']} />);
        expect(await screen.findAllByRole('button', { name: '前往配置通知渠道' })).toHaveLength(1);
        fireEvent.click(screen.getByRole('button', { name: '新建告警规则' }));
        const dialog = await screen.findByRole('dialog');
        expect(within(dialog).getByRole('button', { name: '前往配置通知渠道' })).toBeTruthy();
    });
});
