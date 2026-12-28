import { fireEvent, render, screen, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { OfflineRepositoryDialogs } from './OfflineRepositoryDialogs';

function renderPushDialog(overrides: Partial<Parameters<typeof OfflineRepositoryDialogs>[0]> = {}) {
    const props: Parameters<typeof OfflineRepositoryDialogs>[0] = {
        pushDialogOpen: true,
        pushLoading: false,
        pushError: null,
        onPushDialogOpenChange: vi.fn(),
        onPush: vi.fn(),
        discardBranchSwitchOpen: false,
        branchSwitching: false,
        pendingBranchSwitch: null,
        onDiscardBranchSwitchOpenChange: vi.fn(),
        onConfirmDiscardDraftAndSwitchBranch: vi.fn(),
        currentBranchLabel: 'feature/demo',
        branchDirtyDialogOpen: false,
        branchDirtyState: null,
        onBranchDirtyDialogOpenChange: vi.fn(),
        onOpenRepoCommitFromDirtyDialog: vi.fn(),
        rebuildDialogOpen: false,
        rebuildLoading: false,
        onRebuildDialogOpenChange: vi.fn(),
        onRebuildRemote: vi.fn(),
        ...overrides,
    };
    render(<OfflineRepositoryDialogs {...props} />);
    return props;
}

describe('OfflineRepositoryDialogs repo push dialog', () => {
    it('renders persistent inline error reason inside dialog and offers 重试推送 primary action', () => {
        const props = renderPushDialog({
            pushError: '远端仓库连接失败：Codeberg 504，推送未完成',
        });

        const dialog = screen.getByRole('dialog', { name: '推送' });
        const alertBlock = within(dialog).getByRole('alert');
        expect(alertBlock.textContent).toContain('推送失败');
        expect(alertBlock.textContent).toContain('远端仓库连接失败：Codeberg 504，推送未完成');

        const retryButton = within(dialog).getByRole('button', { name: '重试推送' }) as HTMLButtonElement;
        expect(retryButton.disabled).toBe(false);
        fireEvent.click(retryButton);
        expect(props.onPush).toHaveBeenCalledTimes(1);
    });

    it('disables duplicate submit and close during push and ignores Esc', () => {
        const props = renderPushDialog({ pushLoading: true });

        const dialog = screen.getByRole('dialog', { name: '推送' });
        expect((within(dialog).getByRole('button', { name: '推送中…' }) as HTMLButtonElement).disabled).toBe(true);
        expect((within(dialog).getByRole('button', { name: '取消' }) as HTMLButtonElement).disabled).toBe(true);
        expect(within(dialog).queryByRole('button', { name: '关闭' })).toBeNull();
        expect(dialog.textContent).not.toContain('Flow');

        fireEvent.keyDown(document.body, { key: 'Escape', code: 'Escape' });
        expect(props.onPushDialogOpenChange).not.toHaveBeenCalled();
        expect(props.onPush).not.toHaveBeenCalled();
    });
});
