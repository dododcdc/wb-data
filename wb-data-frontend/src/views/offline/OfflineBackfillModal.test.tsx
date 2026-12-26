import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const apiMocks = vi.hoisted(() => ({
    listBackfillCandidates: vi.fn(),
    previewBackfill: vi.fn(),
    createBackfillBatch: vi.fn(),
    getGitSyncConfigs: vi.fn(),
}));

vi.mock('../../api/backfill', () => ({
    listBackfillCandidates: apiMocks.listBackfillCandidates,
    previewBackfill: apiMocks.previewBackfill,
    createBackfillBatch: apiMocks.createBackfillBatch,
}));

vi.mock('../../api/gitSettings', () => ({
    getGitSyncConfigs: apiMocks.getGitSyncConfigs,
}));

import { TooltipProvider } from '../../components/ui/tooltip';
import { OfflineBackfillModal } from './OfflineBackfillModal';

beforeEach(() => {
    vi.clearAllMocks();
});

afterEach(() => {
    cleanup();
});

describe('OfflineBackfillModal', () => {
    it('submits backfill in-place and lets user open operations batch detail in a new tab', async () => {
        apiMocks.getGitSyncConfigs.mockResolvedValue({
            configs: [
                {
                    id: 1,
                    groupId: 4,
                    branch: 'main',
                    namespace: 'wb.g4',
                    syncFlowId: 'sync-main',
                    enabled: true,
                    lastSyncAt: null,
                    lastSyncStatus: 'SUCCESS',
                    lastSyncMessage: null,
                    lastDeployedSha: null,
                    lastDeployedAt: null,
                    deploymentEvidence: 'CONFIRMED',
                },
            ],
            availableBranches: ['main'],
            syncCron: '*/5 * * * *',
        });

        apiMocks.listBackfillCandidates.mockResolvedValue([
            {
                flowId: 'dwd_orders_d',
                flowPath: '_flows/dwd_orders_d/flow.yaml',
                branch: 'main',
                namespace: 'wb.g4',
                hasSchedule: true,
                scheduleEnabled: true,
                schedulePeriod: 'DAILY',
                scheduleCron: '0 2 * * *',
                scheduleTimezone: 'Asia/Shanghai',
                downstreamCount: 0,
            },
        ]);

        apiMocks.previewBackfill.mockResolvedValue({
            branch: 'main',
            namespace: 'wb.g4',
            rootFlowId: 'dwd_orders_d',
            rootFlowPath: '_flows/dwd_orders_d/flow.yaml',
            rootFlowIds: ['dwd_orders_d'],
            schedulePeriod: 'DAILY',
            scheduleCron: '0 2 * * *',
            timezone: 'Asia/Shanghai',
            fallbackManualDaily: false,
            supportsIntradayFilter: false,
            dailyTimeSlots: ['02:00'],
            maxPeriods: 366,
            maxTotalInstances: 2000,
            flows: [
                {
                    flowId: 'dwd_orders_d',
                    flowPath: '_flows/dwd_orders_d/flow.yaml',
                    topoOrder: 0,
                    depth: 0,
                    root: true,
                    selected: true,
                    schedulePeriod: 'DAILY',
                    scheduleCron: '0 2 * * *',
                    timezone: 'Asia/Shanghai',
                    instanceCount: 2,
                    upstreamFlowIds: [],
                },
            ],
            edges: [],
            timePoints: [
                { periodIndex: 0, scheduleKey: '2026-12-23', plannedTime: '2026-12-22T18:00:00Z' },
                { periodIndex: 1, scheduleKey: '2026-12-24', plannedTime: '2026-12-23T18:00:00Z' },
            ],
            instances: [
                {
                    itemKey: 'dwd_orders_d@2026-12-22T18:00:00Z',
                    flowId: 'dwd_orders_d',
                    periodIndex: 0,
                    topoOrder: 0,
                    scheduleKey: '2026-12-23',
                    plannedTime: '2026-12-22T18:00:00Z',
                    upstreamItemKeys: [],
                },
                {
                    itemKey: 'dwd_orders_d@2026-12-23T18:00:00Z',
                    flowId: 'dwd_orders_d',
                    periodIndex: 1,
                    topoOrder: 0,
                    scheduleKey: '2026-12-24',
                    plannedTime: '2026-12-23T18:00:00Z',
                    upstreamItemKeys: [],
                },
            ],
            totalInstances: 2,
            warnings: [],
        });

        apiMocks.createBackfillBatch.mockResolvedValue({
            batch: {
                id: 88,
                name: 'dwd_orders_d 补数 (2026-12-23 ~ 2026-12-24)',
                branch: 'main',
                namespace: 'wb.g4',
                rootFlowId: 'dwd_orders_d',
                rootFlowPath: '_flows/dwd_orders_d/flow.yaml',
                rootFlowIds: ['dwd_orders_d'],
                includeDownstream: false,
                selectedFlowIds: ['dwd_orders_d'],
                schedulePeriod: 'DAILY',
                timezone: 'Asia/Shanghai',
                startTime: '2026-12-23',
                endTime: '2026-12-24',
                periodCount: 2,
                runOrder: 'ASC',
                maxConcurrency: 1,
                failurePolicy: 'STOP_ON_FAILURE',
                bypassExternalGate: true,
                status: 'RUNNING',
                totalItems: 2,
                pendingItems: 2,
                runningItems: 0,
                successItems: 0,
                failedItems: 0,
                skippedItems: 0,
                cancelledItems: 0,
                createdBy: 1,
                createdByName: 'Alice',
                createdAt: '2026-12-26T12:00:00',
                startedAt: '2026-12-26T12:00:01',
                finishedAt: null,
            },
            items: [],
        });

        const openSpy = vi.spyOn(window, 'open').mockImplementation(() => null);
        const onOpenChange = vi.fn();
        const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });

        const { rerender } = render(
            <TooltipProvider>
                <QueryClientProvider client={queryClient}>
                    <OfflineBackfillModal
                        open
                        groupId={4}
                        branch="main"
                        flowId="dwd_orders_d"
                        onOpenChange={onOpenChange}
                    />
                </QueryClientProvider>
            </TooltipProvider>,
        );

        await waitFor(() => {
            expect(screen.getByText('新建批量补数批次')).toBeTruthy();
            expect(screen.getByText('补数计划预览')).toBeTruthy();
        });

        fireEvent.click(screen.getByRole('button', { name: '创建并启动补数' }));

        await waitFor(() => {
            expect(apiMocks.createBackfillBatch).toHaveBeenCalledTimes(1);
            expect(onOpenChange).toHaveBeenCalledWith(false);
        });

        // Simulate parent closing the create modal while confirmation dialog stays visible
        rerender(
            <TooltipProvider>
                <QueryClientProvider client={queryClient}>
                    <OfflineBackfillModal
                        open={false}
                        groupId={4}
                        branch="main"
                        flowId="dwd_orders_d"
                        onOpenChange={onOpenChange}
                    />
                </QueryClientProvider>
            </TooltipProvider>,
        );

        await waitFor(() => {
            expect(screen.getByText('补数批次已启动')).toBeTruthy();
            expect(screen.getByText('dwd_orders_d 补数 (2026-12-23 ~ 2026-12-24)')).toBeTruthy();
        });

        fireEvent.click(screen.getByRole('button', { name: /前往运维中心查看/ }));
        expect(openSpy).toHaveBeenCalledWith(
            '/operations?tab=backfills&batchId=88',
            '_blank',
            'noopener,noreferrer',
        );
        openSpy.mockRestore();
    });
});
