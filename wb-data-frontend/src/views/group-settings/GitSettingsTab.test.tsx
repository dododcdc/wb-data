import { act, fireEvent, render, screen, waitFor, within, cleanup } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import React from 'react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';

import GitSettingsTab from './GitSettingsTab';

const {
  getGitConfig,
  saveGitConfig,
  deleteGitConfig,
  testGitConnection,
} = vi.hoisted(() => ({
  getGitConfig: vi.fn(),
  saveGitConfig: vi.fn(),
  deleteGitConfig: vi.fn(),
  testGitConnection: vi.fn(),
}));

vi.mock('../../api/gitSettings', () => ({
  getGitConfig,
  saveGitConfig,
  deleteGitConfig,
  testGitConnection,
}));

getGitConfig.mockResolvedValue({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });

function createDeferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (error?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
  vi.useRealTimers();
});

function renderWithQuery(ui: React.ReactElement) {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter>
        {ui}
      </MemoryRouter>
    </QueryClientProvider>
  );
}

async function enterConfigEdit() {
  fireEvent.click(await screen.findByRole('button', { name: /编辑配置/ }));
}

describe('GitSettingsTab - permission control', () => {
  it('shows read-only view without action buttons when canEdit is false', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={false} />);

    // Should show config data as text
    expect(await screen.findByText('GitHub')).toBeTruthy();
    expect(screen.getByText('alice')).toBeTruthy();

    // No action buttons
    expect(screen.queryByRole('button', { name: /测试连接/ })).toBeNull();
    expect(screen.queryByRole('button', { name: /保存配置/ })).toBeNull();
    expect(screen.queryByRole('button', { name: /删除配置/ })).toBeNull();
  });

  it('shows empty state when canEdit is false and no config', async () => {
    getGitConfig.mockResolvedValueOnce(null);

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={false} />);

    expect(await screen.findByText('尚未配置远程仓库')).toBeTruthy();
  });

  it('shows read-only config summary first when canEdit is true and config exists', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    expect(await screen.findByRole('button', { name: /编辑配置/ })).toBeTruthy();
    expect(screen.getByText('已配置')).toBeTruthy();
    expect(screen.queryByRole('button', { name: /保存配置/ })).toBeNull();
    expect(screen.queryByRole('button', { name: /删除配置/ })).toBeNull();
  });

  it('enters edit mode from the config summary', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    await enterConfigEdit();

    expect(screen.getByRole('button', { name: /测试连接/ })).toBeTruthy();
    expect(screen.getByRole('button', { name: /保存配置/ })).toBeTruthy();
    expect(screen.getByRole('button', { name: /取消/ })).toBeTruthy();
    expect(screen.getByRole('button', { name: /删除配置/ })).toBeTruthy();
  });

  it('fetches git config when canEdit is false', () => {
    getGitConfig.mockResolvedValueOnce(null);
    renderWithQuery(<GitSettingsTab groupId={1} canEdit={false} />);
    expect(getGitConfig).toHaveBeenCalledWith(1);
  });
});

describe('GitSettingsTab - test connection', () => {
  it('calls testGitConnection with groupId when test button is clicked', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });
    testGitConnection.mockResolvedValueOnce('连接成功');

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    await enterConfigEdit();
    const testBtn = await screen.findByRole('button', { name: /测试连接/ });

    // Fill token field (required by validation in handleTest)
    const tokenInput = screen.getByPlaceholderText(/已保存|填入新的 Token/);
    fireEvent.change(tokenInput, { target: { value: 'test-token' } });

    fireEvent.click(testBtn);

    await waitFor(() => {
      expect(testGitConnection).toHaveBeenCalledWith(1, {
        provider: 'github',
        username: 'alice',
        token: 'test-token',
        baseUrl: 'https://github.com',
      });
    });
  });

  it('shows connection failure feedback without login redirect', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });
    testGitConnection.mockRejectedValueOnce(new Error('Token 无效'));

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    await enterConfigEdit();
    const testBtn = await screen.findByRole('button', { name: /测试连接/ });
    fireEvent.click(testBtn);

    // Button should become enabled again after failure (not stuck loading)
    await waitFor(() => {
      expect(testBtn.hasAttribute('disabled')).toBeFalsy();
    });

    // No dialog or redirect should have occurred - the error is shown as feedback
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('shows success feedback on successful connection test', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });
    testGitConnection.mockResolvedValueOnce('连接成功');

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    await enterConfigEdit();
    const testBtn = await screen.findByRole('button', { name: /测试连接/ });
    fireEvent.click(testBtn);

    await waitFor(() => {
      expect(testBtn.hasAttribute('disabled')).toBeFalsy();
    });
  });
});

describe('GitSettingsTab - provider options', () => {
  it('lists GitHub, GitLab, Codeberg, Forgejo, and Gitea in provider dropdown', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    await enterConfigEdit();
    fireEvent.click(screen.getByRole('combobox'));

    const listbox = await screen.findByRole('listbox');
    expect(within(listbox).getByRole('option', { name: 'GitHub' })).toBeTruthy();
    expect(within(listbox).getByRole('option', { name: 'GitLab' })).toBeTruthy();
    expect(within(listbox).getByRole('option', { name: 'Codeberg' })).toBeTruthy();
    expect(within(listbox).getByRole('option', { name: 'Forgejo' })).toBeTruthy();
    expect(within(listbox).getByRole('option', { name: 'Gitea' })).toBeTruthy();
    expect(within(listbox).queryByRole('option', { name: 'Gitee' })).toBeNull();
  });

  it('saves Codeberg with default baseUrl and hides custom instance input', async () => {
    getGitConfig.mockResolvedValueOnce(null);
    saveGitConfig.mockResolvedValueOnce(undefined);

    const { container } = renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    await screen.findByRole('button', { name: /保存配置/ });
    fireEvent.click(screen.getByRole('combobox'));
    const listbox = await screen.findByRole('listbox');
    fireEvent.click(within(listbox).getByRole('option', { name: 'Codeberg' }));

    expect(screen.queryByText('实例地址')).toBeNull();

    const textInputs = container.querySelectorAll('input');
    fireEvent.change(textInputs[0], { target: { value: 'alice' } });
    fireEvent.change(textInputs[1], { target: { value: 'cb-token' } });
    fireEvent.click(screen.getByRole('button', { name: /保存配置/ }));

    await waitFor(() => {
      expect(saveGitConfig).toHaveBeenCalledWith(1, {
        provider: 'codeberg',
        username: 'alice',
        token: 'cb-token',
        baseUrl: 'https://codeberg.org',
      });
    });
  });

  it('requires instance URL for Forgejo and Gitea and submits trimmed baseUrl', async () => {
    getGitConfig.mockResolvedValueOnce(null);
    saveGitConfig.mockResolvedValueOnce(undefined);
    testGitConnection.mockResolvedValueOnce('连接成功');

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    await screen.findByRole('button', { name: /保存配置/ });
    fireEvent.click(screen.getByRole('combobox'));
    fireEvent.click(within(await screen.findByRole('listbox')).getByRole('option', { name: 'Forgejo' }));

    const urlInput = await screen.findByPlaceholderText('https://forgejo.example.com');
    const allInputs = urlInput.closest('.git-settings-fields')!.querySelectorAll('input');
    fireEvent.change(allInputs[1], { target: { value: 'alice' } });
    fireEvent.change(allInputs[2], { target: { value: 'fj-token' } });

    fireEvent.click(screen.getByRole('button', { name: /测试连接/ }));
    fireEvent.click(screen.getByRole('button', { name: /保存配置/ }));
    expect(testGitConnection).not.toHaveBeenCalled();
    expect(saveGitConfig).not.toHaveBeenCalled();

    fireEvent.change(urlInput, { target: { value: '  https://forgejo.internal.org  ' } });
    fireEvent.click(screen.getByRole('button', { name: /测试连接/ }));

    await waitFor(() => {
      expect(testGitConnection).toHaveBeenCalledWith(1, {
        provider: 'forgejo',
        username: 'alice',
        token: 'fj-token',
        baseUrl: 'https://forgejo.internal.org',
      });
    });

    fireEvent.click(screen.getByRole('combobox'));
    fireEvent.click(within(await screen.findByRole('listbox')).getByRole('option', { name: 'Gitea' }));

    const giteaUrlInput = await screen.findByPlaceholderText('https://gitea.example.com');
    const giteaInputs = giteaUrlInput.closest('.git-settings-fields')!.querySelectorAll('input');
    fireEvent.change(giteaUrlInput, { target: { value: ' https://gitea.internal.org ' } });
    fireEvent.change(giteaInputs[1], { target: { value: 'bob' } });
    fireEvent.change(giteaInputs[2], { target: { value: 'gt-token' } });
    fireEvent.click(screen.getByRole('button', { name: /保存配置/ }));

    await waitFor(() => {
      expect(saveGitConfig).toHaveBeenCalledWith(1, {
        provider: 'gitea',
        username: 'bob',
        token: 'gt-token',
        baseUrl: 'https://gitea.internal.org',
      });
    });
  });

  it('renders read-only summary cleanly for Codeberg and Forgejo', async () => {
    getGitConfig.mockResolvedValueOnce({
      provider: 'codeberg',
      username: 'alice',
      baseUrl: 'https://codeberg.org',
      tokenMasked: true,
    });

    const { unmount } = renderWithQuery(<GitSettingsTab groupId={1} canEdit={false} />);
    expect(await screen.findByText('Codeberg')).toBeTruthy();
    expect(screen.queryByText('实例地址')).toBeNull();
    unmount();

    getGitConfig.mockResolvedValueOnce({
      provider: 'forgejo',
      username: 'bob',
      baseUrl: 'https://forgejo.internal.org',
      tokenMasked: true,
    });

    renderWithQuery(<GitSettingsTab groupId={2} canEdit={false} />);
    expect(await screen.findByText('Forgejo')).toBeTruthy();
    expect(screen.getByText('实例地址')).toBeTruthy();
    expect(screen.getByText('https://forgejo.internal.org')).toBeTruthy();
  });
});

describe('GitSettingsTab - tab scope', () => {
  it('keeps the remote repository tab focused on connection configuration', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    expect(await screen.findByText('连接配置')).toBeTruthy();
    expect(screen.queryByText('自动同步')).toBeNull();
    expect(screen.queryByText('分支维护')).toBeNull();
  });
});

describe('GitSettingsTab - confirm dialog behavior', () => {
  it('opens a confirm dialog when delete is triggered', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    await enterConfigEdit();
    const deleteBtn = await screen.findByRole('button', { name: /删除配置/ });
    fireEvent.click(deleteBtn);

    expect(await screen.findByRole('dialog')).toBeTruthy();
  });

  it('clicking confirm disables actions and keeps dialog open while delete is pending', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });

    const deferred = createDeferred<void>();
    deleteGitConfig.mockReturnValueOnce(deferred.promise);

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    await enterConfigEdit();
    const deleteBtn = await screen.findByRole('button', { name: /删除配置/ });
    fireEvent.click(deleteBtn);

    const dialog = await screen.findByRole('dialog');
    const confirmBtn = within(dialog).getByRole('button', { name: /确认/ });
    const cancelBtn = within(dialog).getByRole('button', { name: /取消/ });

    fireEvent.click(confirmBtn);

    await waitFor(() => expect(confirmBtn.hasAttribute('disabled')).toBeTruthy());
    expect(cancelBtn.hasAttribute('disabled')).toBeTruthy();
    expect(screen.getByRole('dialog')).toBeTruthy();

    fireEvent.keyDown(document, { key: 'Escape', code: 'Escape', keyCode: 27 });
    expect(screen.getByRole('dialog')).toBeTruthy();

    const backdrop = dialog.parentElement;
    if (backdrop && backdrop !== document.body) {
      fireEvent.mouseDown(backdrop);
      fireEvent.click(backdrop);
      expect(screen.getByRole('dialog')).toBeTruthy();
    }

    act(() => {
      deferred.resolve();
    });

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  });

  it('retries delete via the dialog confirm button after failure', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });

    const first = createDeferred<void>();
    const second = createDeferred<void>();
    deleteGitConfig
      .mockReturnValueOnce(first.promise)
      .mockReturnValueOnce(second.promise);

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    await enterConfigEdit();
    const deleteBtn = await screen.findByRole('button', { name: /删除配置/ });
    fireEvent.click(deleteBtn);

    const dialog = await screen.findByRole('dialog');
    const confirmBtn = within(dialog).getByRole('button', { name: /确认/ });

    fireEvent.click(confirmBtn);
    await waitFor(() => expect(confirmBtn.hasAttribute('disabled')).toBeTruthy());

    act(() => {
      first.reject(new Error('delete failed'));
    });

    await waitFor(() => expect(confirmBtn.hasAttribute('disabled')).toBeFalsy());
    expect(screen.getByRole('dialog')).toBeTruthy();

    fireEvent.click(confirmBtn);
    await waitFor(() => expect(confirmBtn.hasAttribute('disabled')).toBeTruthy());

    act(() => {
      second.resolve();
    });

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  });

  it('shows delete config button only when config exists and canEdit is true', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    await enterConfigEdit();
    expect(await screen.findByRole('button', { name: /删除配置/ })).toBeTruthy();
  });
});

describe('GitSettingsTab - save config', () => {
  it('calls saveGitConfig with groupId when save button is clicked', async () => {
    getGitConfig.mockResolvedValueOnce({ provider: 'github', username: 'alice', baseUrl: 'https://github.com', tokenMasked: true });
    saveGitConfig.mockResolvedValueOnce(undefined);

    renderWithQuery(<GitSettingsTab groupId={1} canEdit={true} />);

    await enterConfigEdit();
    const saveBtn = await screen.findByRole('button', { name: /保存配置/ });
    fireEvent.click(saveBtn);

    await waitFor(() => {
      expect(saveGitConfig).toHaveBeenCalledWith(1, {
        provider: 'github',
        username: 'alice',
        token: '',
        baseUrl: 'https://github.com',
      });
    });
  });
});
