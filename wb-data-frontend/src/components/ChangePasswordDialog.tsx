import { useEffect, useState } from 'react';
import { AlertCircle, Eye, EyeOff } from 'lucide-react';
import { changePassword } from '../api/auth';
import { useAuthStore } from '../utils/auth';
import { getErrorMessage } from '../utils/error';
import { useOperationFeedback } from '../hooks/useOperationFeedback';
import { Button } from './ui/button';
import { Input } from './ui/input';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from './ui/dialog';

interface ChangePasswordDialogProps {
    open: boolean;
    onOpenChange: (open: boolean) => void;
}

type FormField = 'currentPassword' | 'newPassword' | 'confirmPassword';

const PASSWORD_PATTERN = /^(?=.*[a-zA-Z])(?=.*\d).{8,64}$/;

export function ChangePasswordDialog({ open, onOpenChange }: ChangePasswordDialogProps) {
    const username = useAuthStore((s) => s.userInfo?.username);
    const replaceToken = useAuthStore((s) => s.replaceToken);
    const { showFeedback } = useOperationFeedback();

    const [currentPassword, setCurrentPassword] = useState('');
    const [newPassword, setNewPassword] = useState('');
    const [confirmPassword, setConfirmPassword] = useState('');
    const [fieldErrors, setFieldErrors] = useState<Partial<Record<FormField, string>>>({});
    const [saveError, setSaveError] = useState('');
    const [saving, setSaving] = useState(false);

    const [currentVisible, setCurrentVisible] = useState(false);
    const [newVisible, setNewVisible] = useState(false);
    const [confirmVisible, setConfirmVisible] = useState(false);

    useEffect(() => {
        if (!open) return;
        setCurrentPassword('');
        setNewPassword('');
        setConfirmPassword('');
        setFieldErrors({});
        setSaveError('');
        setSaving(false);
        setCurrentVisible(false);
        setNewVisible(false);
        setConfirmVisible(false);
    }, [open]);

    const handleFieldChange = (field: FormField, value: string) => {
        setSaveError('');
        setFieldErrors((prev) => {
            if (!prev[field]) return prev;
            const next = { ...prev };
            delete next[field];
            return next;
        });
        if (field === 'currentPassword') {
            setCurrentPassword(value);
        } else if (field === 'newPassword') {
            setNewPassword(value);
        } else {
            setConfirmPassword(value);
        }
    };

    const validate = () => {
        const errors: Partial<Record<FormField, string>> = {};
        if (!currentPassword) {
            errors.currentPassword = '请输入当前密码';
        }
        if (!newPassword) {
            errors.newPassword = '请输入新密码';
        } else if (!PASSWORD_PATTERN.test(newPassword)) {
            errors.newPassword = '新密码需 8-64 位，至少包含字母和数字';
        } else if (newPassword === currentPassword) {
            errors.newPassword = '新密码不能与当前密码相同';
        }
        if (!confirmPassword) {
            errors.confirmPassword = '请再次输入新密码';
        } else if (confirmPassword !== newPassword) {
            errors.confirmPassword = '两次输入的新密码不一致';
        }
        setFieldErrors(errors);
        return Object.keys(errors).length === 0;
    };

    const handleSubmit = async (event?: React.FormEvent) => {
        event?.preventDefault();
        if (saving || !validate()) return;

        setSaving(true);
        setSaveError('');
        try {
            const response = await changePassword({ currentPassword, newPassword });
            if (response?.accessToken) {
                replaceToken(response.accessToken);
            }
            onOpenChange(false);
            showFeedback({
                tone: 'success',
                title: '密码修改成功',
                detail: '当前会话已自动更新，其他设备的登录状态已失效。',
            });
        } catch (error) {
            setSaveError(getErrorMessage(error, '修改密码失败，请稍后重试'));
        } finally {
            setSaving(false);
        }
    };

    return (
        <Dialog open={open} onOpenChange={(nextOpen) => { if (!saving) onOpenChange(nextOpen); }}>
            <DialogContent style={{ maxWidth: '460px' }}>
                <DialogHeader>
                    <DialogTitle>修改密码</DialogTitle>
                    <DialogDescription>
                        为账号 <strong>{username ?? '--'}</strong> 设置新密码。修改后其他设备将自动退出登录。
                    </DialogDescription>
                </DialogHeader>

                <form onSubmit={(e) => { void handleSubmit(e); }} noValidate>
                    <div className="px-6 py-4 space-y-4">
                        <div className="space-y-1.5">
                            <label htmlFor="self-current-password" className="block text-sm font-medium text-foreground">
                                当前密码 <span className="text-destructive">*</span>
                            </label>
                            <div className="relative flex items-center">
                                <Input
                                    id="self-current-password"
                                    type={currentVisible ? 'text' : 'password'}
                                    autoComplete="current-password"
                                    value={currentPassword}
                                    onChange={(e) => handleFieldChange('currentPassword', e.target.value)}
                                    aria-invalid={Boolean(fieldErrors.currentPassword)}
                                    className="pr-9"
                                />
                                <button
                                    type="button"
                                    className="absolute right-2.5 inline-flex items-center justify-center text-muted-foreground hover:text-foreground"
                                    aria-label={currentVisible ? '隐藏当前密码' : '显示当前密码'}
                                    onClick={() => setCurrentVisible((v) => !v)}
                                >
                                    {currentVisible ? <EyeOff size={16} /> : <Eye size={16} />}
                                </button>
                            </div>
                            {fieldErrors.currentPassword ? (
                                <p className="text-xs text-destructive">{fieldErrors.currentPassword}</p>
                            ) : null}
                        </div>

                        <div className="space-y-1.5">
                            <label htmlFor="self-new-password" className="block text-sm font-medium text-foreground">
                                新密码 <span className="text-destructive">*</span>
                            </label>
                            <div className="relative flex items-center">
                                <Input
                                    id="self-new-password"
                                    type={newVisible ? 'text' : 'password'}
                                    autoComplete="new-password"
                                    value={newPassword}
                                    placeholder="8-64 位，至少包含字母和数字"
                                    onChange={(e) => handleFieldChange('newPassword', e.target.value)}
                                    aria-invalid={Boolean(fieldErrors.newPassword)}
                                    className="pr-9"
                                />
                                <button
                                    type="button"
                                    className="absolute right-2.5 inline-flex items-center justify-center text-muted-foreground hover:text-foreground"
                                    aria-label={newVisible ? '隐藏新密码' : '显示新密码'}
                                    onClick={() => setNewVisible((v) => !v)}
                                >
                                    {newVisible ? <EyeOff size={16} /> : <Eye size={16} />}
                                </button>
                            </div>
                            {fieldErrors.newPassword ? (
                                <p className="text-xs text-destructive">{fieldErrors.newPassword}</p>
                            ) : null}
                        </div>

                        <div className="space-y-1.5">
                            <label htmlFor="self-confirm-password" className="block text-sm font-medium text-foreground">
                                确认新密码 <span className="text-destructive">*</span>
                            </label>
                            <div className="relative flex items-center">
                                <Input
                                    id="self-confirm-password"
                                    type={confirmVisible ? 'text' : 'password'}
                                    autoComplete="new-password"
                                    value={confirmPassword}
                                    onChange={(e) => handleFieldChange('confirmPassword', e.target.value)}
                                    aria-invalid={Boolean(fieldErrors.confirmPassword)}
                                    className="pr-9"
                                />
                                <button
                                    type="button"
                                    className="absolute right-2.5 inline-flex items-center justify-center text-muted-foreground hover:text-foreground"
                                    aria-label={confirmVisible ? '隐藏确认密码' : '显示确认密码'}
                                    onClick={() => setConfirmVisible((v) => !v)}
                                >
                                    {confirmVisible ? <EyeOff size={16} /> : <Eye size={16} />}
                                </button>
                            </div>
                            {fieldErrors.confirmPassword ? (
                                <p className="text-xs text-destructive">{fieldErrors.confirmPassword}</p>
                            ) : null}
                        </div>

                        {saveError ? (
                            <div
                                role="alert"
                                className="flex items-center gap-2 rounded-md border border-destructive/30 bg-destructive/10 px-3 py-2 text-xs text-destructive"
                            >
                                <AlertCircle size={14} className="shrink-0" />
                                <span>{saveError}</span>
                            </div>
                        ) : null}
                    </div>

                    <DialogFooter>
                        <Button
                            type="button"
                            variant="outline"
                            onClick={() => onOpenChange(false)}
                            disabled={saving}
                        >
                            取消
                        </Button>
                        <Button type="submit" disabled={saving}>
                            {saving ? '保存中...' : '确认修改'}
                        </Button>
                    </DialogFooter>
                </form>
            </DialogContent>
        </Dialog>
    );
}
