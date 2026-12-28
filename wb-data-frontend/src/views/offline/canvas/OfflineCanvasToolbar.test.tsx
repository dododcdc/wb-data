import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { TooltipProvider } from '../../../components/ui/tooltip';
import { OfflineCanvasToolbar } from './OfflineCanvasToolbar';

afterEach(cleanup);

function renderToolbar(overrides: Partial<Parameters<typeof OfflineCanvasToolbar>[0]> = {}) {
    const props: Parameters<typeof OfflineCanvasToolbar>[0] = {
        activeFlowPath: '_flows/example/flow.yaml',
        groupId: 1,
        branch: 'main',
        canWrite: true,
        canConfigureParameters: true,
        parameterBindingStatus: null,
        timezone: 'Asia/Shanghai',
        nodeCount: 2,
        selectedNodeCount: 0,
        dirty: false,
        commitDirty: false,
        committing: false,
        draftSaveState: 'idle',
        draftSavedAt: null,
        draftSaveError: null,
        onSelectAll: vi.fn(),
        onCommit: vi.fn(),
        onOpenSchedule: vi.fn(),
        onOpenDependencies: vi.fn(),
        onOpenParameters: vi.fn(),
        onExecute: vi.fn(),
        onOpenExecutions: vi.fn(),
        onOpenVersions: vi.fn(),
        ...overrides,
    };

    return render(
        <TooltipProvider delayDuration={0}>
            <OfflineCanvasToolbar {...props} />
        </TooltipProvider>,
    );
}

describe('OfflineCanvasToolbar flow push status/stale separation', () => {
    it('stale=true and ahead=false shows no push dot and keeps 推送当前任务 enabled; stale=false ahead=true shows dot; ahead=false stale=false disables', () => {
        const view1 = renderToolbar({
            flowAhead: false,
            flowCommitStatusStale: true,
            dirty: false,
            commitDirty: false,
            onPushFlow: vi.fn(),
        });
        const pushBtn1 = screen.getByRole('button', { name: '推送当前任务' }) as HTMLButtonElement;
        expect(pushBtn1.disabled).toBe(false);
        expect(pushBtn1.querySelector('.offline-toolbar-dot')).toBeNull();
        view1.unmount();

        const view2 = renderToolbar({
            flowAhead: true,
            flowCommitStatusStale: false,
            dirty: false,
            commitDirty: false,
            onPushFlow: vi.fn(),
        });
        const pushBtn2 = screen.getByRole('button', { name: '推送当前任务' }) as HTMLButtonElement;
        expect(pushBtn2.disabled).toBe(false);
        expect(pushBtn2.querySelector('.offline-toolbar-dot')).not.toBeNull();
        view2.unmount();

        renderToolbar({
            flowAhead: false,
            flowCommitStatusStale: false,
            dirty: false,
            commitDirty: false,
            onPushFlow: vi.fn(),
        });
        const pushBtn3 = screen.getByRole('button', { name: '推送当前任务' }) as HTMLButtonElement;
        expect(pushBtn3.disabled).toBe(true);
        expect(pushBtn3.querySelector('.offline-toolbar-dot')).toBeNull();
    });
});

describe('OfflineCanvasToolbar status and timezone metadata', () => {
    it('renders timezone quietly in the right metadata cluster without an orphan divider when draft status is idle', () => {
        const view = renderToolbar({
            draftSaveState: 'idle',
            dirty: false,
            timezone: 'Asia/Shanghai',
        });

        const meta = view.container.querySelector('.offline-canvas-toolbar-meta');
        expect(meta).not.toBeNull();
        expect(meta?.querySelector('.offline-canvas-timezone-icon')).not.toBeNull();
        expect(meta?.querySelector('.offline-canvas-timezone-text')?.textContent).toBe('Asia/Shanghai');
        expect(meta?.querySelector('.offline-canvas-meta-sep')).toBeNull();
    });

    it('groups draft save status and timezone together on the right with a subtle separator', () => {
        const savedAt = new Date(2026, 9, 31, 14, 8).getTime();
        const view = renderToolbar({
            draftSaveState: 'saved',
            draftSavedAt: savedAt,
            timezone: 'Asia/Shanghai',
        });

        const meta = view.container.querySelector('.offline-canvas-toolbar-meta');
        expect(meta).not.toBeNull();
        expect(screen.getByRole('status').textContent).toContain('已保存 14:08');
        expect(meta?.contains(screen.getByRole('status'))).toBe(true);
        expect(meta?.querySelector('.offline-canvas-meta-sep')).not.toBeNull();
        expect(meta?.querySelector('.offline-canvas-timezone-text')?.textContent).toBe('Asia/Shanghai');
    });

    it('omits the metadata container entirely when draft status is idle and timezone is absent', () => {
        const view = renderToolbar({
            draftSaveState: 'idle',
            dirty: false,
            timezone: null,
            branch: null,
        });

        expect(view.container.querySelector('.offline-canvas-toolbar-meta')).toBeNull();
    });

    it('renders save error detail via Radix Tooltip with wrapping support', async () => {
        renderToolbar({
            draftSaveState: 'error',
            draftSaveError: '任务依赖图存在环，无法保存当前草稿',
            timezone: 'Asia/Shanghai',
        });

        const badge = screen.getByRole('status');
        expect(badge.textContent).toContain('保存失败');
        expect(badge.getAttribute('title')).toBeNull();

        fireEvent.pointerMove(badge, { pointerType: 'mouse' });
        const tooltip = await screen.findByRole('tooltip');
        expect(tooltip.textContent).toContain('任务依赖图存在环，无法保存当前草稿');
    });

    it('renders mode tabs on the left and hides mutating controls in online mode', () => {
        const onCanvasModeChange = vi.fn();
        const onOpenSchedule = vi.fn();
        const onOpenDependencies = vi.fn();
        const onOpenParameters = vi.fn();
        const onOpenVersions = vi.fn();
        const onOpenExecutions = vi.fn();

        const { rerender } = render(
            <TooltipProvider delayDuration={0}>
                <OfflineCanvasToolbar
                    activeFlowPath="_flows/example/flow.yaml"
                    groupId={1}
                    branch="main"
                    canvasMode="dev"
                    onCanvasModeChange={onCanvasModeChange}
                    deploymentConfig={{
                        id: 1,
                        groupId: 1,
                        branch: 'main',
                        namespace: 'pg-1',
                        syncFlowId: 'git-sync-main',
                        enabled: true,
                        lastSyncAt: '2026-11-14T10:00:00Z',
                        lastSyncStatus: 'SUCCESS',
                        lastSyncMessage: null,
                        lastDeployedSha: 'abcdef1234567890abcdef1234567890abcdef12',
                        lastDeployedAt: '2026-11-14T10:00:05Z',
                        deploymentEvidence: 'CONFIRMED',
                    }}
                    hasOnlineDocument={false}
                    canWrite
                    canConfigureParameters
                    parameterBindingStatus={null}
                    timezone="Asia/Shanghai"
                    nodeCount={2}
                    selectedNodeCount={0}
                    dirty={false}
                    commitDirty={false}
                    committing={false}
                    draftSaveState="idle"
                    draftSavedAt={null}
                    draftSaveError={null}
                    onSelectAll={vi.fn()}
                    onCommit={vi.fn()}
                    onOpenSchedule={onOpenSchedule}
                    onOpenDependencies={onOpenDependencies}
                    onOpenParameters={onOpenParameters}
                    onExecute={vi.fn()}
                    onOpenExecutions={onOpenExecutions}
                    onOpenVersions={onOpenVersions}
                />
            </TooltipProvider>,
        );

        const devTab = screen.getByRole('tab', { name: '开发模式' });
        const onlineTab = screen.getByRole('tab', { name: '线上模式' });
        expect(devTab.getAttribute('aria-selected')).toBe('true');
        expect(onlineTab.getAttribute('aria-selected')).toBe('false');
        expect(screen.getByText('当前线上 abcdef1')).toBeTruthy();

        fireEvent.click(onlineTab);
        expect(onCanvasModeChange).toHaveBeenCalledWith('online');

        rerender(
            <TooltipProvider delayDuration={0}>
                <OfflineCanvasToolbar
                    activeFlowPath="_flows/example/flow.yaml"
                    groupId={1}
                    branch="main"
                    canvasMode="online"
                    onCanvasModeChange={onCanvasModeChange}
                    deploymentConfig={{
                        id: 1,
                        groupId: 1,
                        branch: 'main',
                        namespace: 'pg-1',
                        syncFlowId: 'git-sync-main',
                        enabled: true,
                        lastSyncAt: '2026-11-14T10:00:00Z',
                        lastSyncStatus: 'SUCCESS',
                        lastSyncMessage: null,
                        lastDeployedSha: 'abcdef1234567890abcdef1234567890abcdef12',
                        lastDeployedAt: '2026-11-14T10:00:05Z',
                        deploymentEvidence: 'CONFIRMED',
                    }}
                    hasOnlineDocument={false}
                    canWrite
                    canConfigureParameters
                    parameterBindingStatus={null}
                    timezone="Asia/Shanghai"
                    nodeCount={2}
                    selectedNodeCount={0}
                    dirty
                    commitDirty
                    committing={false}
                    draftSaveState="saving"
                    draftSavedAt={null}
                    draftSaveError={null}
                    onSelectAll={vi.fn()}
                    onCommit={vi.fn()}
                    onOpenSchedule={onOpenSchedule}
                    onOpenDependencies={onOpenDependencies}
                    onOpenParameters={onOpenParameters}
                    onExecute={vi.fn()}
                    onOpenExecutions={onOpenExecutions}
                    onOpenVersions={onOpenVersions}
                />
            </TooltipProvider>,
        );

        expect(screen.queryByRole('checkbox')).toBeNull();
        expect(screen.queryByRole('button', { name: '提交当前任务' })).toBeNull();
        expect(screen.queryByRole('button', { name: '执行' })).toBeNull();
        expect(screen.queryByText('保存中')).toBeNull();
        expect(screen.getByText('线上快照 · 只读')).toBeTruthy();

        expect((screen.getByRole('button', { name: '调度' }) as HTMLButtonElement).disabled).toBe(true);
        expect((screen.getByRole('button', { name: '依赖' }) as HTMLButtonElement).disabled).toBe(true);
        expect((screen.getByRole('button', { name: '参数' }) as HTMLButtonElement).disabled).toBe(true);
        expect((screen.getByRole('button', { name: '版本' }) as HTMLButtonElement).disabled).toBe(false);
        expect((screen.getByRole('button', { name: '执行结果' }) as HTMLButtonElement).disabled).toBe(false);

        rerender(
            <TooltipProvider delayDuration={0}>
                <OfflineCanvasToolbar
                    activeFlowPath="_flows/example/flow.yaml"
                    groupId={1}
                    branch="main"
                    canvasMode="online"
                    onCanvasModeChange={onCanvasModeChange}
                    deploymentConfig={null}
                    hasOnlineDocument
                    canWrite={false}
                    canConfigureParameters={false}
                    parameterBindingStatus={null}
                    timezone="Asia/Shanghai"
                    nodeCount={2}
                    selectedNodeCount={0}
                    dirty={false}
                    commitDirty={false}
                    committing={false}
                    draftSaveState="idle"
                    draftSavedAt={null}
                    draftSaveError={null}
                    onSelectAll={vi.fn()}
                    onCommit={vi.fn()}
                    onOpenSchedule={onOpenSchedule}
                    onOpenDependencies={onOpenDependencies}
                    onOpenParameters={onOpenParameters}
                    onExecute={vi.fn()}
                    onOpenExecutions={onOpenExecutions}
                    onOpenVersions={onOpenVersions}
                />
            </TooltipProvider>,
        );

        fireEvent.click(screen.getByRole('button', { name: '调度' }));
        fireEvent.click(screen.getByRole('button', { name: '依赖' }));
        fireEvent.click(screen.getByRole('button', { name: '参数' }));
        fireEvent.click(screen.getByRole('button', { name: '版本' }));
        fireEvent.click(screen.getByRole('button', { name: '执行结果' }));
        expect(onOpenSchedule).toHaveBeenCalledOnce();
        expect(onOpenDependencies).toHaveBeenCalledOnce();
        expect(onOpenParameters).toHaveBeenCalledOnce();
        expect(onOpenVersions).toHaveBeenCalledOnce();
        expect(onOpenExecutions).toHaveBeenCalledOnce();
    });

    it('renders single-flow push button enabled only when flowAhead and hides it in online mode', () => {
        const onPushFlow = vi.fn();
        const { rerender } = render(
            <TooltipProvider delayDuration={0}>
                <OfflineCanvasToolbar
                    activeFlowPath="_flows/example/flow.yaml"
                    groupId={1}
                    branch="main"
                    canvasMode="dev"
                    canWrite
                    canConfigureParameters
                    timezone="Asia/Shanghai"
                    nodeCount={2}
                    selectedNodeCount={0}
                    dirty={false}
                    commitDirty={false}
                    flowAhead={false}
                    committing={false}
                    draftSaveState="idle"
                    draftSavedAt={null}
                    draftSaveError={null}
                    onSelectAll={vi.fn()}
                    onCommit={vi.fn()}
                    onPushFlow={onPushFlow}
                    onOpenSchedule={vi.fn()}
                    onOpenDependencies={vi.fn()}
                    onOpenParameters={vi.fn()}
                    onExecute={vi.fn()}
                    onOpenExecutions={vi.fn()}
                    onOpenVersions={vi.fn()}
                />
            </TooltipProvider>,
        );

        const pushBtn = screen.getByRole('button', { name: '推送当前任务' }) as HTMLButtonElement;
        expect(pushBtn.disabled).toBe(true);

        rerender(
            <TooltipProvider delayDuration={0}>
                <OfflineCanvasToolbar
                    activeFlowPath="_flows/example/flow.yaml"
                    groupId={1}
                    branch="main"
                    canvasMode="dev"
                    canWrite
                    canConfigureParameters
                    timezone="Asia/Shanghai"
                    nodeCount={2}
                    selectedNodeCount={0}
                    dirty={false}
                    commitDirty={false}
                    flowAhead
                    committing={false}
                    draftSaveState="idle"
                    draftSavedAt={null}
                    draftSaveError={null}
                    onSelectAll={vi.fn()}
                    onCommit={vi.fn()}
                    onPushFlow={onPushFlow}
                    onOpenSchedule={vi.fn()}
                    onOpenDependencies={vi.fn()}
                    onOpenParameters={vi.fn()}
                    onExecute={vi.fn()}
                    onOpenExecutions={vi.fn()}
                    onOpenVersions={vi.fn()}
                />
            </TooltipProvider>,
        );

        expect((screen.getByRole('button', { name: '推送当前任务' }) as HTMLButtonElement).disabled).toBe(false);
        fireEvent.click(screen.getByRole('button', { name: '推送当前任务' }));
        expect(onPushFlow).toHaveBeenCalledOnce();
    });

    it('renders 运维记录 button in both dev and online modes and triggers onOpenOperations', () => {
        const onOpenOperations = vi.fn();
        const { rerender } = render(
            <TooltipProvider delayDuration={0}>
                <OfflineCanvasToolbar
                    activeFlowPath="_flows/example/flow.yaml"
                    groupId={1}
                    branch="feature/demo"
                    canvasMode="dev"
                    canWrite
                    canConfigureParameters
                    nodeCount={2}
                    selectedNodeCount={0}
                    dirty={false}
                    commitDirty={false}
                    committing={false}
                    draftSaveState="idle"
                    draftSavedAt={null}
                    draftSaveError={null}
                    onSelectAll={vi.fn()}
                    onCommit={vi.fn()}
                    onOpenSchedule={vi.fn()}
                    onOpenDependencies={vi.fn()}
                    onOpenParameters={vi.fn()}
                    onExecute={vi.fn()}
                    onOpenExecutions={vi.fn()}
                    onOpenOperations={onOpenOperations}
                    onOpenVersions={vi.fn()}
                />
            </TooltipProvider>,
        );

        const opsBtn = screen.getByRole('button', { name: '运维记录' }) as HTMLButtonElement;
        expect(opsBtn.disabled).toBe(false);
        fireEvent.click(opsBtn);
        expect(onOpenOperations).toHaveBeenCalledTimes(1);

        rerender(
            <TooltipProvider delayDuration={0}>
                <OfflineCanvasToolbar
                    activeFlowPath="_flows/example/flow.yaml"
                    groupId={1}
                    branch="feature/demo"
                    canvasMode="online"
                    hasOnlineDocument
                    canWrite
                    canConfigureParameters
                    nodeCount={0}
                    selectedNodeCount={0}
                    dirty={false}
                    commitDirty={false}
                    committing={false}
                    draftSaveState="idle"
                    draftSavedAt={null}
                    draftSaveError={null}
                    onSelectAll={vi.fn()}
                    onCommit={vi.fn()}
                    onOpenSchedule={vi.fn()}
                    onOpenDependencies={vi.fn()}
                    onOpenParameters={vi.fn()}
                    onExecute={vi.fn()}
                    onOpenExecutions={vi.fn()}
                    onOpenOperations={onOpenOperations}
                    onOpenVersions={vi.fn()}
                />
            </TooltipProvider>,
        );

        fireEvent.click(screen.getByRole('button', { name: '运维记录' }));
        expect(onOpenOperations).toHaveBeenCalledTimes(2);
    });

    it('displays the current flow name in the toolbar with full path tooltip (SIM-005)', async () => {
        const { rerender } = render(
            <TooltipProvider delayDuration={0}>
                <OfflineCanvasToolbar
                    activeFlowPath="_flows/policy/demo_ops_walkthrough/flow.yaml"
                    flowName="demo_ops_walkthrough"
                    groupId={1}
                    branch="feature/policy-review"
                    canWrite
                    canConfigureParameters
                    timezone="Asia/Singapore"
                    nodeCount={1}
                    selectedNodeCount={0}
                    dirty={false}
                    commitDirty={false}
                    committing={false}
                    draftSaveState="idle"
                    draftSavedAt={null}
                    draftSaveError={null}
                    onSelectAll={vi.fn()}
                    onCommit={vi.fn()}
                    onOpenSchedule={vi.fn()}
                    onOpenDependencies={vi.fn()}
                    onOpenParameters={vi.fn()}
                    onExecute={vi.fn()}
                    onOpenExecutions={vi.fn()}
                    onOpenVersions={vi.fn()}
                />
            </TooltipProvider>,
        );

        const title = screen.getByTestId('offline-canvas-flow-name');
        expect(title.textContent).toBe('demo_ops_walkthrough');
        fireEvent.pointerMove(title, { pointerType: 'mouse' });
        const tooltip = await screen.findByRole('tooltip');
        expect(tooltip.textContent).toContain('_flows/policy/demo_ops_walkthrough/flow.yaml');

        rerender(
            <TooltipProvider delayDuration={0}>
                <OfflineCanvasToolbar
                    activeFlowPath="_flows/example/flow.yaml"
                    groupId={1}
                    branch="main"
                    canWrite
                    canConfigureParameters
                    nodeCount={1}
                    selectedNodeCount={0}
                    dirty={false}
                    commitDirty={false}
                    committing={false}
                    draftSaveState="idle"
                    draftSavedAt={null}
                    draftSaveError={null}
                    onSelectAll={vi.fn()}
                    onCommit={vi.fn()}
                    onOpenSchedule={vi.fn()}
                    onOpenDependencies={vi.fn()}
                    onOpenParameters={vi.fn()}
                    onExecute={vi.fn()}
                    onOpenExecutions={vi.fn()}
                    onOpenVersions={vi.fn()}
                />
            </TooltipProvider>,
        );

        expect(screen.getByTestId('offline-canvas-flow-name').textContent).toBe('example');
    });
});
