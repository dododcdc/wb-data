import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import React from 'react';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import KestraSyncSettingsTab from './KestraSyncSettingsTab';
import { TooltipProvider } from '../../components/ui/tooltip';

const {
  getGitConfig,
  getGitSyncConfigs,
  createGitSyncConfig,
  triggerGitSyncConfig,
  deleteGitSyncConfig,
  updateGitSyncConfigStatus,
  updateGitSyncConfigEnv,
  listEnvironments,
} = vi.hoisted(() => ({
  getGitConfig: vi.fn(),
  getGitSyncConfigs: vi.fn(),
  createGitSyncConfig: vi.fn(),
  triggerGitSyncConfig: vi.fn(),
  deleteGitSyncConfig: vi.fn(),
  updateGitSyncConfigStatus: vi.fn(),
  updateGitSyncConfigEnv: vi.fn(),
  listEnvironments: vi.fn(),
}));

vi.mock('../../api/environments', () => ({
  listEnvironments,
}));

vi.mock('../../api/gitSettings', () => ({
  getGitConfig,
  getGitSyncConfigs,
  createGitSyncConfig,
  triggerGitSyncConfig,
  deleteGitSyncConfig,
  updateGitSyncConfigStatus,
  updateGitSyncConfigEnv,
}));

beforeEach(() => {
  globalThis.ResizeObserver = class ResizeObserver {
    observe() {}
    unobserve() {}
    disconnect() {}
  } as unknown as typeof ResizeObserver;
  getGitConfig.mockResolvedValue({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });
  listEnvironments.mockResolvedValue([
    { id: 1, code: 'prod', name: '生产环境', description: null, isProd: true, isDefaultDebug: false, isBuiltin: true, status: 'ACTIVE', sortOrder: 0 },
    { id: 2, code: 'dev', name: '测试环境', description: null, isProd: false, isDefaultDebug: true, isBuiltin: true, status: 'ACTIVE', sortOrder: 10 },
    { id: 3, code: 'uat', name: '验收环境', description: null, isProd: false, isDefaultDebug: false, isBuiltin: false, status: 'ACTIVE', sortOrder: 20 },
  ]);
  getGitSyncConfigs.mockResolvedValue({
    configs: [],
    availableBranches: ['main', 'feature/policy-review'],
    syncCron: '*/5 * * * *',
  });
});

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

function renderWithQuery(ui: React.ReactElement) {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <TooltipProvider><QueryClientProvider client={qc}>
      <MemoryRouter>
        {ui}
      </MemoryRouter>
    </QueryClientProvider></TooltipProvider>
  );
}

describe('KestraSyncSettingsTab', () => {
  it('renders sync configs and exposes admin actions', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });
    getGitSyncConfigs.mockResolvedValueOnce({
      configs: [
        {
          id: 7,
          groupId: 1,
          branch: 'main',
          namespace: 'g1-main',
          syncFlowId: 'sync-flows-g1-main',
          enabled: true,
          lastSyncAt: null,
          lastSyncStatus: null,
          lastSyncMessage: null,
          lastDeployedSha: null,
          lastDeployedAt: null,
          deploymentEvidence: 'UNCONFIRMED',
        },
        {
          id: 8,
          groupId: 1,
          branch: 'feature/policy-review',
          namespace: 'g1-feature-policy-review',
          syncFlowId: 'sync-flows-g1-feature-policy-review',
          enabled: false,
          lastSyncAt: null,
          lastSyncStatus: null,
          lastSyncMessage: null,
          lastDeployedSha: null,
          lastDeployedAt: null,
          deploymentEvidence: 'UNCONFIRMED',
        },
      ],
      availableBranches: ['main', 'feature/policy-review'],
      syncCron: '*/5 * * * *',
    });

    renderWithQuery(<KestraSyncSettingsTab groupId={1} canEdit={true} />);

    expect(await screen.findByText('main')).toBeTruthy();
    expect(screen.queryByText('g1-main')).toBeNull();
    expect(screen.queryByText('自动检查：开启')).toBeNull();
    expect(screen.queryByText('上次同步：未执行')).toBeNull();
    expect(screen.getByRole('button', { name: '同步一次 main' })).toBeTruthy();
    expect(screen.queryByRole('button', { name: '移出同步 main' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'feature/policy-review的更多操作' }));
    expect(screen.getByRole('menuitem', { name: '移出同步 feature/policy-review' })).toBeTruthy();
  });

  it('does not expose sync bookkeeping statuses in the branch list', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });
    getGitSyncConfigs.mockResolvedValueOnce({
      configs: [
        {
          id: 7,
          groupId: 1,
          branch: 'main',
          namespace: 'g1-main',
          syncFlowId: 'sync-flows-g1-main',
          enabled: true,
          lastSyncAt: null,
          lastSyncStatus: 'CREATED',
          lastSyncMessage: null,
          lastDeployedSha: null,
          lastDeployedAt: null,
          deploymentEvidence: 'UNCONFIRMED',
        },
      ],
      availableBranches: ['main'],
      syncCron: '*/5 * * * *',
    });

    renderWithQuery(<KestraSyncSettingsTab groupId={1} canEdit={true} />);

    expect(await screen.findByText('main')).toBeTruthy();
    expect(screen.queryByText('CREATED')).toBeNull();
    expect(screen.queryByText('上次同步：等待执行')).toBeNull();
  });

  it('shows remote repository setup entry when git config is missing', async () => {
    const onConfigureGit = vi.fn();
    getGitConfig.mockResolvedValueOnce(null);

    renderWithQuery(<KestraSyncSettingsTab groupId={1} canEdit={true} onConfigureGit={onConfigureGit} />);

    expect(await screen.findByText('先连接远程仓库，再选择需要自动同步的分支。')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '配置远程仓库' }));

    expect(onConfigureGit).toHaveBeenCalled();
    expect(getGitSyncConfigs).not.toHaveBeenCalled();
  });

  it('toggles switch ON for a branch that is not enabled to create sync config', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });
    getGitSyncConfigs.mockResolvedValue({
      configs: [],
      availableBranches: ['main'],
      syncCron: '*/5 * * * *',
    });
    createGitSyncConfig.mockResolvedValueOnce({
      id: 7,
      groupId: 1,
      branch: 'main',
      namespace: 'g1-main',
      syncFlowId: 'sync-flows-g1-main',
      enabled: true,
      lastSyncAt: null,
      lastSyncStatus: null,
      lastSyncMessage: null,
    });

    renderWithQuery(<KestraSyncSettingsTab groupId={1} canEdit={true} />);

    const checkbox = await screen.findByRole('checkbox', { name: '启用/禁用自动同步' });
    expect((checkbox as HTMLInputElement).checked).toBe(false);

    fireEvent.click(checkbox);
    await waitFor(() => {
      expect(createGitSyncConfig).toHaveBeenCalledWith(1, 'main');
    });
  });

  it('routes sync row actions to the API', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });
    getGitSyncConfigs.mockResolvedValue({
      configs: [
        {
          id: 7,
          groupId: 1,
          branch: 'main',
          namespace: 'g1-main',
          syncFlowId: 'sync-flows-g1-main',
          enabled: true,
          lastSyncAt: null,
          lastSyncStatus: null,
          lastSyncMessage: null,
          lastDeployedSha: null,
          lastDeployedAt: null,
          deploymentEvidence: 'UNCONFIRMED',
        },
        {
          id: 8,
          groupId: 1,
          branch: 'feature/policy-review',
          namespace: 'g1-feature-policy-review',
          syncFlowId: 'sync-flows-g1-feature-policy-review',
          enabled: false,
          lastSyncAt: null,
          lastSyncStatus: null,
          lastSyncMessage: null,
          lastDeployedSha: null,
          lastDeployedAt: null,
          deploymentEvidence: 'UNCONFIRMED',
        },
      ],
      availableBranches: ['main', 'feature/policy-review'],
      syncCron: '*/5 * * * *',
    });
    triggerGitSyncConfig.mockResolvedValueOnce({ id: 7, executionId: 'exec-1', status: 'CREATED', triggeredAt: null });
    deleteGitSyncConfig.mockResolvedValueOnce(undefined);

    renderWithQuery(<KestraSyncSettingsTab groupId={1} canEdit={true} />);

    fireEvent.click(await screen.findByRole('button', { name: '同步一次 main' }));
    await waitFor(() => expect(triggerGitSyncConfig).toHaveBeenCalledWith(1, 7));

    fireEvent.click(screen.getByRole('button', { name: 'feature/policy-review的更多操作' }));
    fireEvent.click(screen.getByRole('menuitem', { name: '移出同步 feature/policy-review' }));
    await waitFor(() => expect(deleteGitSyncConfig).toHaveBeenCalledWith(1, 8));
  });

  it('toggles the auto-sync status of a branch', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });
    getGitSyncConfigs.mockResolvedValue({
      configs: [
        {
          id: 7,
          groupId: 1,
          branch: 'main',
          namespace: 'g1-main',
          syncFlowId: 'sync-flows-g1-main',
          enabled: true,
          lastSyncAt: null,
          lastSyncStatus: null,
          lastSyncMessage: null,
          lastDeployedSha: null,
          lastDeployedAt: null,
          deploymentEvidence: 'UNCONFIRMED',
        },
      ],
      availableBranches: ['main'],
      syncCron: '*/5 * * * *',
    });
    updateGitSyncConfigStatus.mockResolvedValueOnce({
      id: 7,
      groupId: 1,
      branch: 'main',
      namespace: 'g1-main',
      syncFlowId: 'sync-flows-g1-main',
      enabled: false,
      lastSyncAt: null,
      lastSyncStatus: null,
      lastSyncMessage: null,
    });

    renderWithQuery(<KestraSyncSettingsTab groupId={1} canEdit={true} />);

    const checkbox = await screen.findByRole('checkbox', { name: '启用/禁用自动同步' });
    expect((checkbox as HTMLInputElement).checked).toBe(true);

    fireEvent.click(checkbox);
    await waitFor(() => {
      expect(updateGitSyncConfigStatus).toHaveBeenCalledWith(1, 7, false);
    });
  });

  it('hides sync mutation controls for read-only users', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });
    getGitSyncConfigs.mockResolvedValueOnce({
      configs: [
        {
          id: 7,
          groupId: 1,
          branch: 'main',
          namespace: 'g1-main',
          syncFlowId: 'sync-flows-g1-main',
          enabled: true,
          lastSyncAt: null,
          lastSyncStatus: null,
          lastSyncMessage: null,
          lastDeployedSha: null,
          lastDeployedAt: null,
          deploymentEvidence: 'UNCONFIRMED',
        },
      ],
      availableBranches: ['main'],
      syncCron: '*/5 * * * *',
    });

    renderWithQuery(<KestraSyncSettingsTab groupId={1} canEdit={false} />);

    expect(await screen.findByText('自动同步')).toBeTruthy();
    expect(screen.queryByRole('button', { name: '同步一次 main' })).toBeNull();
    expect(screen.queryByRole('button', { name: '移出同步 main' })).toBeNull();
  });

  it('locks main to prod, switches non-main branch env, and handles 409 replacement confirm', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });
    getGitSyncConfigs.mockResolvedValueOnce({
      configs: [
        {
          id: 7,
          groupId: 1,
          branch: 'main',
          envCode: 'prod',
          namespace: 'g1-main',
          syncFlowId: 'sync-flows-g1-main',
          enabled: true,
          lastSyncAt: null,
          lastSyncStatus: null,
          lastSyncMessage: null,
          lastDeployedSha: null,
          lastDeployedAt: null,
          deploymentEvidence: 'UNCONFIRMED',
        },
        {
          id: 8,
          groupId: 1,
          branch: 'dev',
          envCode: 'dev',
          namespace: 'g1-dev',
          syncFlowId: 'sync-flows-g1-dev',
          enabled: true,
          lastSyncAt: null,
          lastSyncStatus: null,
          lastSyncMessage: null,
          lastDeployedSha: null,
          lastDeployedAt: null,
          deploymentEvidence: 'UNCONFIRMED',
        },
      ],
      availableBranches: ['main', 'dev'],
      syncCron: '*/5 * * * *',
    });

    updateGitSyncConfigEnv.mockRejectedValueOnce({
      response: { status: 409, data: { message: '环境 uat 已被分支 release-1 占用，请确认是否停用并切换' } },
    });
    updateGitSyncConfigEnv.mockResolvedValueOnce({
      id: 8,
      groupId: 1,
      branch: 'dev',
      envCode: 'uat',
      namespace: 'g1-dev',
      syncFlowId: 'sync-flows-g1-dev',
      enabled: true,
      lastSyncAt: null,
      lastSyncStatus: null,
      lastSyncMessage: null,
      lastDeployedSha: null,
      lastDeployedAt: null,
      deploymentEvidence: 'UNCONFIRMED',
    });

    renderWithQuery(<KestraSyncSettingsTab groupId={1} canEdit={true} />);

    expect(await screen.findByText('生产环境 (prod)')).toBeTruthy();
    const devEnvSelect = screen.getByRole('combobox', { name: 'dev 运行环境' });
    fireEvent.click(devEnvSelect);
    const uatOption = await screen.findByRole('option', { name: '验收环境 (uat)' });
    fireEvent.click(uatOption);

    await waitFor(() => {
      expect(updateGitSyncConfigEnv).toHaveBeenCalledWith(1, 8, 'uat');
    });

    expect(await screen.findByRole('dialog', { name: '运行环境占用确认' })).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '停用原分支并切换' }));

    await waitFor(() => {
      expect(updateGitSyncConfigEnv).toHaveBeenCalledWith(1, 8, 'uat', true);
    });
  });

  it('never fakes empty state when DB config query fails and supports retry (SIM-030)', async () => {
    getGitSyncConfigs.mockImplementation((_groupId: number, options?: { includeBranches?: boolean }) => {
      if (options?.includeBranches === false) {
        return Promise.reject(new Error('timeout of 10000ms exceeded'));
      }
      return Promise.resolve({ configs: [], availableBranches: ['main'], syncCron: '*/5 * * * *' });
    });

    renderWithQuery(<KestraSyncSettingsTab groupId={1} canEdit={true} />);

    expect(await screen.findByText('同步配置加载失败')).toBeTruthy();
    expect(screen.queryByText('尚未添加同步分支')).toBeNull();

    getGitSyncConfigs.mockImplementation((_groupId: number, options?: { includeBranches?: boolean }) => Promise.resolve({
      configs: [
        {
          id: 9,
          groupId: 1,
          branch: 'feature/daily-user-stats',
          envCode: 'dev',
          namespace: 'g1-feature',
          syncFlowId: 'sync-flows-g1-feature',
          enabled: true,
          lastSyncAt: null,
          lastSyncStatus: 'FAILED',
          lastSyncMessage: '失败节点：sync_incremental｜504 Gateway Time-out（执行 ID：exec-1）',
          lastDeployedSha: null,
          lastDeployedAt: null,
          deploymentEvidence: 'UNKNOWN',
        },
      ],
      availableBranches: options?.includeBranches === false ? [] : ['feature/daily-user-stats', 'main'],
      syncCron: '*/5 * * * *',
    }));

    fireEvent.click(screen.getByRole('button', { name: '重试' }));
    expect(await screen.findByText('feature/daily-user-stats')).toBeTruthy();
    expect(screen.queryByText('尚未添加同步分支')).toBeNull();
  });

  it('keeps configured branches usable with a warning when remote branch probe fails (SIM-030)', async () => {
    getGitSyncConfigs.mockImplementation((_groupId: number, options?: { includeBranches?: boolean }) => {
      if (options?.includeBranches === false) {
        return Promise.resolve({
          configs: [
            {
              id: 9,
              groupId: 1,
              branch: 'feature/daily-user-stats',
              envCode: 'dev',
              namespace: 'g1-feature',
              syncFlowId: 'sync-flows-g1-feature',
              enabled: true,
              lastSyncAt: null,
              lastSyncStatus: 'FAILED',
              lastSyncMessage: '失败节点：sync_incremental｜504 Gateway Time-out（执行 ID：exec-1）',
              lastDeployedSha: null,
              lastDeployedAt: null,
              deploymentEvidence: 'UNKNOWN',
            },
          ],
          availableBranches: [],
          syncCron: '*/5 * * * *',
        });
      }
      return Promise.reject(new Error('remote git timeout'));
    });

    renderWithQuery(<KestraSyncSettingsTab groupId={1} canEdit={true} />);

    expect(await screen.findByText('feature/daily-user-stats')).toBeTruthy();
    expect(await screen.findByText(/远端分支列表加载失败/)).toBeTruthy();
    expect(screen.getByRole('button', { name: '同步一次 feature/daily-user-stats' })).toBeTruthy();
    expect(screen.queryByText('尚未添加同步分支')).toBeNull();
  });

  it('shows optimistic 同步中 status after trigger and renders readable failure details (SIM-026 / SIM-027)', async () => {
    getGitSyncConfigs.mockImplementation((_groupId: number, options?: { includeBranches?: boolean }) => Promise.resolve({
      configs: [
        {
          id: 7,
          groupId: 1,
          branch: 'main',
          envCode: 'prod',
          namespace: 'g1-main',
          syncFlowId: 'sync-flows-g1-main',
          enabled: true,
          lastSyncAt: '2026-12-27T13:16:58Z',
          lastSyncStatus: 'FAILED',
          lastSyncMessage: '失败节点：sync_incremental｜504 Gateway Time-out（执行 ID：exec-old）',
          lastDeployedSha: null,
          lastDeployedAt: null,
          deploymentEvidence: 'UNKNOWN',
        },
        {
          id: 8,
          groupId: 1,
          branch: 'dev',
          envCode: 'dev',
          namespace: 'g1-dev',
          syncFlowId: 'sync-flows-g1-dev',
          enabled: true,
          lastSyncAt: '2026-12-27T13:16:58Z',
          lastSyncStatus: 'FAILED_TO_TRIGGER',
          lastSyncMessage: 'Kestra 不可达',
          lastDeployedSha: null,
          lastDeployedAt: null,
          deploymentEvidence: 'UNKNOWN',
        },
      ],
      availableBranches: options?.includeBranches === false ? [] : ['main', 'dev'],
      syncCron: '*/5 * * * *',
    }));
    triggerGitSyncConfig.mockResolvedValueOnce({
      id: 7,
      executionId: 'exec-new',
      status: 'RUNNING',
      triggeredAt: '2026-12-27T13:27:12Z',
    });

    renderWithQuery(<KestraSyncSettingsTab groupId={1} canEdit={true} />);

    expect(await screen.findByText('触发失败')).toBeTruthy();
    const toggles = screen.getAllByRole('button', { name: '查看同步报错详情' });
    fireEvent.click(toggles[0]);
    expect(await screen.findByText(/504 Gateway Time-out/)).toBeTruthy();

    fireEvent.click(screen.getByRole('button', { name: '同步一次 main' }));
    expect(await screen.findByText('同步中')).toBeTruthy();
  });
});
