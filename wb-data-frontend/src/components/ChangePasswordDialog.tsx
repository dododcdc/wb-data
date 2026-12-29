import { useEffect, useState } from 'react';
import { AlertCircle, Eye, EyeOff, ShieldAlert } from 'lucide-react';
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
    forced?: boolean;
    onLogout?: () => void;
}

type FormField = 'currentPassword' | 'newPassword' | 'confirmPassword';

const PASSWORD_PATTERN = /^(?=.*[a-zA-Z])(?=.*\d).{8,64}$/;

interface PasswordFieldProps {
    id: string;
    label: string;
    value: string;
    visible: boolean;
    autoComplete: string;
    placeholder?: string;
    toggleLabel: string;
    error?: string;
    onChange: (value: string) => void;
    onToggleVisible: () => void;
}

function PasswordField({
    id,
    label,
    value,
    visible,
    autoComplete,
    placeholder,
    toggleLabel,
    error,
    onChange,
    onToggleVisible,
}: PasswordFieldProps) {
    return (
        <div className="space-y-1.5">
            <label htmlFor={id} className="block text-sm font-medium text-foreground">
                {label} <span className="text-destructive">*</span>
            </label>
            <div className="relative flex items-center">
                <Input
                    id={id}
                    type={visible ? 'text' : 'password'}
                    autoComplete={autoComplete}
                    value={value}
                    placeholder={placeholder}
                    onChange={(e) => onChange(e.target.value)}
                    aria-invalid={Boolean(error)}
                    className="pr-9"
                />
                <button
                    type="button"
                    className="absolute right-2.5 inline-flex items-center justify-center text-muted-foreground hover:text-foreground"
                    aria-label={visible ? `隐藏${toggleLabel}` : `显示${toggleLabel}`}
                    onClick={onToggleVisible}
                >
                    {visible ? <EyeOff size={16} /> : <Eye size={16} />}
                </button>
            </div>
            {error ? <p className="text-xs text-destructive">{error}</p> : null}
        </div>
    );
}

export function ChangePasswordDialog({
    open,
    onOpenChange,
    forced = false,
    onLogout,
}: ChangePasswordDialogProps) {
    const userInfo = useAuthStore((s) => s.userInfo);
    const username = userInfo?.username;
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
                const updatedUser = response.user
                    ? { ...response.user, mustChangePassword: Boolean(response.user.mustChangePassword) }
                    : (userInfo ? { ...userInfo, mustChangePassword: false } : undefined);
                replaceToken(response.accessToken, updatedUser);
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
        <Dialog
            open={open}
            onOpenChange={(nextOpen) => {
                if (forced && !nextOpen) return;
                if (!saving) onOpenChange(nextOpen);
            }}
        >
            <DialogContent
                style={{ maxWidth: '460px' }}
                hideClose={forced}
                onEscapeKeyDown={(e) => {
                    if (forced) e.preventDefault();
                }}
                onPointerDownOutside={(e) => {
                    if (forced) e.preventDefault();
                }}
                onInteractOutside={(e) => {
                    if (forced) e.preventDefault();
                }}
            >
                <DialogHeader>
                    <DialogTitle>{forced ? '请先修改初始密码' : '修改密码'}</DialogTitle>
                    <DialogDescription>
                        为账号 <strong>{username ?? '--'}</strong> 设置新密码。修改后其他设备将自动退出登录。
                    </DialogDescription>
                </DialogHeader>

                <form onSubmit={(e) => { void handleSubmit(e); }} noValidate>
                    <div className="px-6 py-4 space-y-4">
                        {forced ? (
                            <div
                                role="status"
                                className="flex items-start gap-2 rounded-md border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-300"
                            >
                                <ShieldAlert size={15} className="mt-0.5 shrink-0" aria-hidden="true" />
                                <span>首次登录或密码已被管理员重置，完成密码修改后即可继续使用平台功能。</span>
                            </div>
                        ) : null}

                        <PasswordField
                            id="self-current-password"
                            label="当前密码"
                            toggleLabel="当前密码"
                            autoComplete="current-password"
                            value={currentPassword}
                            visible={currentVisible}
                            error={fieldErrors.currentPassword}
                            onChange={(v) => handleFieldChange('currentPassword', v)}
                            onToggleVisible={() => setCurrentVisible((v) => !v)}
                        />
                        <PasswordField
                            id="self-new-password"
                            label="新密码"
                            toggleLabel="新密码"
                            autoComplete="new-password"
                            placeholder="8-64 位，至少包含字母和数字"
                            value={newPassword}
                            visible={newVisible}
                            error={fieldErrors.newPassword}
                            onChange={(v) => handleFieldChange('newPassword', v)}
                            onToggleVisible={() => setNewVisible((v) => !v)}
                        />
                        <PasswordField
                            id="self-confirm-password"
                            label="确认新密码"
                            toggleLabel="确认密码"
                            autoComplete="new-password"
                            value={confirmPassword}
                            visible={confirmVisible}
                            error={fieldErrors.confirmPassword}
                            onChange={(v) => handleFieldChange('confirmPassword', v)}
                            onToggleVisible={() => setConfirmVisible((v) => !v)}
                        />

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
                        {forced ? (
                            onLogout ? (
                                <Button
                                    type="button"
                                    variant="outline"
                                    onClick={onLogout}
                                    disabled={saving}
                                >
                                    退出登录
                                </Button>
                            ) : null
                        ) : (
                            <Button
                                type="button"
                                variant="outline"
                                onClick={() => onOpenChange(false)}
                                disabled={saving}
                            >
                                取消
                            </Button>
                        )}
                        <Button type="submit" disabled={saving}>
                            {saving ? '保存中...' : '确认修改'}
                        </Button>
                    </DialogFooter>
                </form>
            </DialogContent>
        </Dialog>
    );
}
