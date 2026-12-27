import { AlertCircle, AlertTriangle, ArrowUpRight, LoaderCircle, X } from 'lucide-react';
import { Button } from '../../../components/ui/button';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '../../../components/ui/dialog';

interface OfflineFlowPushDialogProps {
    open: boolean;
    flowLabel: string;
    branchLabel: string;
    hasUncommittedChanges: boolean;
    pushing: boolean;
    isPushBusyLive?: () => boolean;
    errorMessage?: string | null;
    onClose: () => void;
    onConfirmPush: () => void;
}

export function OfflineFlowPushDialog({
    open,
    flowLabel,
    branchLabel,
    hasUncommittedChanges,
    pushing,
    isPushBusyLive,
    errorMessage = null,
    onClose,
    onConfirmPush,
}: OfflineFlowPushDialogProps) {
    const busyNow = () => isPushBusyLive ? isPushBusyLive() : pushing;
    const requestClose = () => {
        if (!busyNow()) onClose();
    };
    return (
        <Dialog
            open={open}
            onOpenChange={(nextOpen) => {
                if (!nextOpen) requestClose();
            }}
        >
            <DialogContent
                style={{ maxWidth: '460px' }}
                hideClose
                onEscapeKeyDown={(event) => {
                    if (busyNow()) event.preventDefault();
                }}
                onPointerDownOutside={(event) => {
                    if (busyNow()) event.preventDefault();
                }}
                onInteractOutside={(event) => {
                    if (busyNow()) event.preventDefault();
                }}
            >
                <div className="dialog-toolbar">
                    <DialogHeader className="flex-1" style={{ padding: 0, borderBottom: 'none' }}>
                        <DialogTitle className="flex items-center gap-2">
                            <ArrowUpRight size={16} aria-hidden="true" />
                            <span>推送当前任务</span>
                        </DialogTitle>
                        <DialogDescription>
                            仅将当前任务「{flowLabel}」在分支「{branchLabel}」上已提交的改动推送到远程仓库，不会带入其他任务尚未推送的提交。
                        </DialogDescription>
                    </DialogHeader>
                    <button
                        type="button"
                        data-slot="dialog-close"
                        className="dialog-close-button"
                        aria-label="关闭"
                        onClick={requestClose}
                        disabled={pushing && !isPushBusyLive}
                        aria-busy={pushing}
                    >
                        <X size={16} />
                    </button>
                </div>

                {hasUncommittedChanges || pushing || errorMessage ? (
                    <div className="dialog-body" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
                        {pushing ? (
                            <div className="offline-push-stage" role="status" style={{ marginTop: 0 }}>
                                <LoaderCircle size={14} className="offline-spin" aria-hidden="true" />
                                <span>正在推送到远端…</span>
                            </div>
                        ) : null}
                        {errorMessage ? (
                            <div className="offline-push-inline-error" role="alert" style={{ marginTop: 0 }}>
                                <AlertCircle size={16} className="offline-push-inline-error-icon" aria-hidden="true" />
                                <div className="offline-push-inline-error-copy">
                                    <strong>推送失败</strong>
                                    <p>{errorMessage}</p>
                                </div>
                            </div>
                        ) : null}
                        {hasUncommittedChanges ? (
                            <div className="offline-conflict-copy" role="alert">
                                <AlertTriangle size={16} />
                                <div>
                                    <strong>当前任务仍有未提交改动</strong>
                                    <p>本次推送仅发送已提交的历史版本，不会发送未提交改动；如需一起提交，请在“提交当前任务”中使用“提交并推送”。</p>
                                </div>
                            </div>
                        ) : null}
                    </div>
                ) : null}

                <DialogFooter className="dialog-footer">
                    <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        onClick={requestClose}
                        disabled={pushing && !isPushBusyLive}
                        aria-busy={pushing}
                    >
                        {errorMessage && !pushing ? '关闭' : '取消'}
                    </Button>
                    <Button
                        type="button"
                        variant="default"
                        size="sm"
                        onClick={onConfirmPush}
                        disabled={pushing}
                    >
                        {pushing ? <LoaderCircle size={14} className="offline-spin" aria-hidden="true" /> : null}
                        <span>{pushing ? '推送中…' : errorMessage ? '重试推送' : '确认推送'}</span>
                    </Button>
                </DialogFooter>
            </DialogContent>
        </Dialog>
    );
}
