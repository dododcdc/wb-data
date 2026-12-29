import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ChangePasswordDialog } from './ChangePasswordDialog';
import { changePassword } from '../api/auth';
import { useAuthStore } from '../utils/auth';

const showFeedbackSpy = vi.fn();

vi.mock('../api/auth', () => ({
    changePassword: vi.fn(),
}));

vi.mock('../hooks/useOperationFeedback', () => ({
    useOperationFeedback: () => ({
        showFeedback: showFeedbackSpy,
        showError: vi.fn(),
    }),
}));

describe('ChangePasswordDialog', () => {
    beforeEach(() => {
        vi.mocked(changePassword).mockReset();
        showFeedbackSpy.mockReset();
        useAuthStore.setState({
            token: 'old-token',
            userInfo: { id: 7, username: 'alice', displayName: 'Alice', systemRole: 'USER' },
            systemAdmin: false,
            currentGroup: { id: 1, name: 'analytics', description: '', role: 'DEVELOPER' },
            accessibleGroups: [{ id: 1, name: 'analytics', description: '', role: 'DEVELOPER' }],
            permissions: ['query.use'],
            contextLoaded: true,
        });
    });

    afterEach(() => {
        cleanup();
        useAuthStore.getState().clearAuth();
    });

    it('validates password rules before submitting', () => {
        const onOpenChange = vi.fn();
        render(<ChangePasswordDialog open onOpenChange={onOpenChange} />);

        fireEvent.change(screen.getByLabelText(/^当前密码/, { selector: 'input' }), { target: { value: 'OldPass123' } });
        fireEvent.change(screen.getByLabelText(/^新密码/, { selector: 'input' }), { target: { value: 'weak' } });
        fireEvent.change(screen.getByLabelText(/^确认新密码/, { selector: 'input' }), { target: { value: 'other' } });
        fireEvent.click(screen.getByRole('button', { name: '确认修改' }));

        expect(screen.getByText('新密码需 8-64 位，至少包含字母和数字')).toBeTruthy();
        expect(screen.getByText('两次输入的新密码不一致')).toBeTruthy();
        expect(changePassword).not.toHaveBeenCalled();
    });

    it('submits password change, rotates token in place without dropping group context, and closes dialog', async () => {
        vi.mocked(changePassword).mockResolvedValueOnce({
            accessToken: 'fresh-token',
            tokenType: 'Bearer',
            expiresAt: '2026-12-30T00:00:00Z',
            user: { id: 7, username: 'alice', displayName: 'Alice', systemRole: 'USER' },
        });
        const onOpenChange = vi.fn();
        render(<ChangePasswordDialog open onOpenChange={onOpenChange} />);

        fireEvent.change(screen.getByLabelText(/^当前密码/, { selector: 'input' }), { target: { value: 'OldPass123' } });
        fireEvent.change(screen.getByLabelText(/^新密码/, { selector: 'input' }), { target: { value: 'NewPass456' } });
        fireEvent.change(screen.getByLabelText(/^确认新密码/, { selector: 'input' }), { target: { value: 'NewPass456' } });
        fireEvent.click(screen.getByRole('button', { name: '确认修改' }));

        await waitFor(() => expect(onOpenChange).toHaveBeenCalledWith(false));
        expect(changePassword).toHaveBeenCalledWith({
            currentPassword: 'OldPass123',
            newPassword: 'NewPass456',
        });
        expect(useAuthStore.getState().token).toBe('fresh-token');
        expect(localStorage.getItem('wb_access_token')).toBe('fresh-token');
        expect(useAuthStore.getState().currentGroup?.id).toBe(1);
        expect(useAuthStore.getState().contextLoaded).toBe(true);
        expect(showFeedbackSpy).toHaveBeenCalledWith(expect.objectContaining({
            tone: 'success',
            title: '密码修改成功',
        }));
    });

    it('shows backend error message when current password is wrong', async () => {
        vi.mocked(changePassword).mockRejectedValueOnce(new Error('当前密码不正确'));
        const onOpenChange = vi.fn();
        render(<ChangePasswordDialog open onOpenChange={onOpenChange} />);

        fireEvent.change(screen.getByLabelText(/^当前密码/, { selector: 'input' }), { target: { value: 'Wrong1234' } });
        fireEvent.change(screen.getByLabelText(/^新密码/, { selector: 'input' }), { target: { value: 'NewPass456' } });
        fireEvent.change(screen.getByLabelText(/^确认新密码/, { selector: 'input' }), { target: { value: 'NewPass456' } });
        fireEvent.click(screen.getByRole('button', { name: '确认修改' }));

        expect((await screen.findByRole('alert')).textContent).toContain('当前密码不正确');
        expect(onOpenChange).not.toHaveBeenCalledWith(false);
    });

    it('renders non-dismissible forced mode and clears mustChangePassword on success', async () => {
        useAuthStore.setState({
            token: 'old-token',
            userInfo: { id: 7, username: 'alice', displayName: 'Alice', systemRole: 'USER', mustChangePassword: true },
        });
        vi.mocked(changePassword).mockResolvedValueOnce({
            accessToken: 'fresh-token',
            tokenType: 'Bearer',
            expiresAt: '2026-12-30T00:00:00Z',
            user: { id: 7, username: 'alice', displayName: 'Alice', systemRole: 'USER', mustChangePassword: false },
        });
        const onOpenChange = vi.fn();
        const onLogout = vi.fn();
        render(<ChangePasswordDialog open forced onOpenChange={onOpenChange} onLogout={onLogout} />);

        expect(screen.getByRole('heading', { name: '请先修改初始密码' })).toBeTruthy();
        expect(screen.queryByRole('button', { name: '取消' })).toBeNull();
        expect(screen.queryByRole('button', { name: '关闭' })).toBeNull();
        expect(screen.getByRole('button', { name: '退出登录' })).toBeTruthy();

        fireEvent.change(screen.getByLabelText(/^当前密码/, { selector: 'input' }), { target: { value: 'TempPass123' } });
        fireEvent.change(screen.getByLabelText(/^新密码/, { selector: 'input' }), { target: { value: 'MyStrongPass9' } });
        fireEvent.change(screen.getByLabelText(/^确认新密码/, { selector: 'input' }), { target: { value: 'MyStrongPass9' } });
        fireEvent.click(screen.getByRole('button', { name: '确认修改' }));

        await waitFor(() => expect(useAuthStore.getState().userInfo?.mustChangePassword).toBe(false));
        expect(useAuthStore.getState().token).toBe('fresh-token');
    });
});
