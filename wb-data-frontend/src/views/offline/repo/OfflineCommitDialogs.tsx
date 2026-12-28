import { useId } from 'react';
import { AlertCircle, LoaderCircle } from 'lucide-react';
import { Button } from '../../../components/ui/button';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '../../../components/ui/dialog';

export type CommitMode = 'save-and-commit' | 'saved-only';
export type FlowCommitPhase = 'idle' | 'committing' | 'pushing' | 'commit-error' | 'push-error' | 'remote-deleted' | 'blocked';
export type FlowCommitRetryTarget = 'commit' | 'commit-and-push';
export type FlowDeletionProbeState = 'loading' | 'ready' | 'unknown';

export interface OfflineCommitDialogsProps {
    flowCommitOpen: boolean;
    repoCommitOpen: boolean;
    commitMessage: string;
    committing: boolean;
    flowDraftDirty: boolean;
    flowCommitDirty: boolean;
    repoDraftDirty: boolean;
    repoDirty: boolean;
    onFlowCommitOpenChange: (open: boolean) => void;
    onRepoCommitOpenChange: (open: boolean) => void;
    onCommitMessageChange: (message: string) => void;
    onCommitFlow: (mode: CommitMode) => void;
    onCommitAndPushFlow?: (mode: CommitMode) => void;
    onCommitRepo: (mode: CommitMode) => void;
    flowCommitPhase?: FlowCommitPhase;
    flowCommitError?: string | null;
    flowCommitPushError?: string | null;
    flowCommitRetryTarget?: FlowCommitRetryTarget;
    flowPendingDeletions?: string[];
    flowIncludePendingDeletions?: boolean;
    onFlowIncludePendingDeletionsChange?: (checked: boolean) => void;
    onRetryFlowPush?: () => void;
    flowDeletionProbeState?: FlowDeletionProbeState;
    onRetryDeletionProbe?: () => void;
    flowRetryBlockedReason?: string | null;
    onRetryFlowCommit?: () => void;
    flowFrozenIncludeDeletions?: boolean | null;
    flowInFlightBusy?: boolean;
    isFlowBusyLive?: () => boolean;
}

const DELETION_CRON_RISK_NOTE = '未包含这些删除文件时，远端仍保留已删除的任务文件；若该任务已开启定时调度，推送和同步成功后仍可能继续在远端定时运行。';

interface CommitDialogShellProps {
    kind: 'flow' | 'repo';
    open: boolean;
    title: string;
    description: string;
    commitMessage: string;
    committing: boolean;
    draftDirty: boolean;
    savedDirty: boolean;
    onOpenChange: (open: boolean) => void;
    onCommitMessageChange: (message: string) => void;
    onCommit: (mode: CommitMode) => void;
    onCommitAndPush?: (mode: CommitMode) => void;
    phase?: FlowCommitPhase;
    commitError?: string | null;
    pushError?: string | null;
    retryTarget?: FlowCommitRetryTarget;
    pendingDeletions?: string[];
    includePendingDeletions?: boolean;
    onIncludePendingDeletionsChange?: (checked: boolean) => void;
    onRetryPush?: () => void;
    deletionProbeState?: FlowDeletionProbeState;
    onRetryDeletionProbe?: () => void;
    retryBlockedReason?: string | null;
    onRetryCommit?: () => void;
    frozenIncludeDeletions?: boolean | null;
    inFlightBusy?: boolean;
    isBusyLive?: () => boolean;
}

function CommitDialogShell(props: CommitDialogShellProps) {
    const {
        kind,
        open,
        title,
        description,
        commitMessage,
        committing,
        draftDirty,
        savedDirty,
        onOpenChange,
        onCommitMessageChange,
        onCommit,
        onCommitAndPush,
        phase = 'idle',
        commitError = null,
        pushError = null,
        retryTarget = 'commit-and-push',
        pendingDeletions = [],
        includePendingDeletions = true,
        onIncludePendingDeletionsChange,
        onRetryPush,
        deletionProbeState = 'unknown',
        onRetryDeletionProbe,
        retryBlockedReason = null,
        onRetryCommit,
        frozenIncludeDeletions = null,
        inFlightBusy,
        isBusyLive,
    } = props;
    const deletionCheckboxId = useId();
    const isFlow = kind === 'flow';
    const busy = isFlow && inFlightBusy !== undefined
        ? inFlightBusy
        : (isFlow ? (phase === 'committing' || phase === 'pushing') : committing);
    const checkBusyNow = () => (isFlow && isBusyLive ? isBusyLive() : busy);
    const probeLoading = isFlow && deletionProbeState === 'loading';
    const canCommit = !!commitMessage.trim() && !committing && !busy && !probeLoading;
    const showSavedOnlyAction = draftDirty && savedDirty && phase === 'idle';
    const primaryMode: CommitMode = draftDirty ? 'save-and-commit' : 'saved-only';
    const displayedIncludeChecked = frozenIncludeDeletions !== null && phase !== 'idle'
        ? frozenIncludeDeletions
        : includePendingDeletions;

    return (
        <Dialog
            open={open}
            onOpenChange={(nextOpen) => {
                if (!nextOpen && checkBusyNow()) return;
                onOpenChange(nextOpen);
            }}
        >
            <DialogContent
                style={{ maxWidth: '500px' }}
                hideClose={busy}
                onEscapeKeyDown={(event) => {
                    if (checkBusyNow()) event.preventDefault();
                }}
                onPointerDownOutside={(event) => {
                    if (checkBusyNow()) event.preventDefault();
                }}
                onInteractOutside={(event) => {
                    if (checkBusyNow()) event.preventDefault();
                }}
            >
                <DialogHeader>
                    <DialogTitle>{title}</DialogTitle>
                    <DialogDescription className="sr-only">
                        {description}
                    </DialogDescription>
                </DialogHeader>
                <div className="dialog-body">
                    <label style={{ display: 'block', marginBottom: 6, fontSize: '0.84rem', color: 'var(--color-text-secondary)' }}>
                        提交说明
                    </label>
                    <textarea
                        value={commitMessage}
                        onChange={(event) => onCommitMessageChange(event.target.value)}
                        placeholder={'简要描述本次修改\n\n详细说明修改原因和影响（可选）'}
                        autoFocus
                        rows={4}
                        className="offline-commit-textarea"
                        disabled={busy || (isFlow && phase === 'push-error')}
                    />

                    {isFlow && (phase === 'committing' || phase === 'pushing') ? (
                        <div className="offline-push-stage" role="status" aria-live="polite">
                            <LoaderCircle size={14} className="offline-spin" aria-hidden="true" />
                            <span>{phase === 'pushing' ? '本地提交已完成，正在推送到远端…' : '正在提交当前任务…'}</span>
                        </div>
                    ) : null}

                    {isFlow && probeLoading ? (
                        <div className="offline-push-stage" role="status" aria-live="polite">
                            <LoaderCircle size={14} className="offline-spin" aria-hidden="true" />
                            <span>正在检查未提交的删除文件…</span>
                        </div>
                    ) : null}

                    {isFlow && deletionProbeState === 'unknown' ? (
                        <div className="offline-deletion-probe-unknown">
                            {!busy ? (
                                <>
                                    <p className="offline-deletion-probe-title">未能获取当前未提交的删除文件清单</p>
                                    <p className="offline-deletion-probe-note">
                                        未确认清单时，本次仅提交当前任务内容（不包含其他删除）。
                                    </p>
                                    {phase === 'idle' ? (
                                        <Button
                                            type="button"
                                            variant="outline"
                                            size="sm"
                                            onClick={() => onRetryDeletionProbe?.()}
                                        >
                                            重新检查
                                        </Button>
                                    ) : (
                                        <p className="offline-deletion-probe-note">
                                            本次重试将沿用提交时的范围选择；如需修改删除文件包含范围，请关闭弹窗后重新确认。
                                        </p>
                                    )}
                                </>
                            ) : null}
                            <p className="offline-pending-deletions-risk-note" role="note">{DELETION_CRON_RISK_NOTE}</p>
                        </div>
                    ) : null}

                    {isFlow && phase === 'blocked' && commitError ? (
                        <div className="offline-push-inline-error" role="alert">
                            <AlertCircle size={16} className="offline-push-inline-error-icon" aria-hidden="true" />
                            <div className="offline-push-inline-error-copy">
                                <strong>已阻止本次操作</strong>
                                <p>{commitError}</p>
                            </div>
                        </div>
                    ) : null}

                    {isFlow && phase === 'commit-error' && commitError ? (
                        <div className="offline-push-inline-error" role="alert">
                            <AlertCircle size={16} className="offline-push-inline-error-icon" aria-hidden="true" />
                            <div className="offline-push-inline-error-copy">
                                <strong>
                                    {commitError.startsWith('当前仓库分支') || commitError.startsWith('当前打开的任务') || commitError.startsWith('当前分支或任务已切换')
                                        ? '已阻止本次操作'
                                        : '提交失败'}
                                </strong>
                                <p>{commitError}</p>
                            </div>
                        </div>
                    ) : null}

                    {isFlow && phase === 'remote-deleted' ? (
                        <div className="offline-push-stage" role="status" aria-live="polite">
                            <AlertCircle size={14} aria-hidden="true" />
                            <span>远程仓库已不存在，请先在仓库管理中重建远程仓库</span>
                        </div>
                    ) : null}

                    {isFlow && phase === 'push-error' && pushError ? (
                        <div className="offline-push-inline-error" role="alert">
                            <AlertCircle size={16} className="offline-push-inline-error-icon" aria-hidden="true" />
                            <div className="offline-push-inline-error-copy">
                                <strong>已提交，但推送失败</strong>
                                <p>{pushError}</p>
                            </div>
                        </div>
                    ) : null}

                    {isFlow && phase === 'push-error' && retryBlockedReason ? (
                        <p className="offline-retry-blocked-hint" role="status">{retryBlockedReason}</p>
                    ) : null}

                    {isFlow && deletionProbeState === 'ready' && pendingDeletions.length > 0 ? (
                        <div className="offline-pending-deletions">
                            <div className="offline-pending-deletions-title">
                                检测到本地有 {pendingDeletions.length} 个已删除文件
                            </div>
                            <div className="offline-pending-deletions-label">涉及文件路径详情</div>
                            <ul className="offline-pending-deletions-list" aria-label="本地已删除文件列表">
                                {pendingDeletions.map((path) => (
                                    <li key={path} title={path}>{path}</li>
                                ))}
                            </ul>
                            <label className="offline-pending-deletions-check" htmlFor={deletionCheckboxId}>
                                <input
                                    id={deletionCheckboxId}
                                    type="checkbox"
                                    checked={displayedIncludeChecked}
                                    disabled={busy || phase !== 'idle'}
                                    onChange={(event) => onIncludePendingDeletionsChange?.(event.target.checked)}
                                />
                                <span>一并提交这些已删除的文件</span>
                            </label>
                            {!displayedIncludeChecked ? (
                                <p className="offline-pending-deletions-risk-note" role="note">{DELETION_CRON_RISK_NOTE}</p>
                            ) : null}
                            <p className="offline-pending-deletions-note">
                                勾选后推送会同步删除远端对应文件；不勾选这些删除会留在本地。
                            </p>
                        </div>
                    ) : null}
                </div>
                <DialogFooter>
                    {isFlow && phase === 'blocked' ? (
                        <Button
                            type="button"
                            variant="default"
                            size="sm"
                            onClick={() => onOpenChange(false)}
                        >
                            关闭
                        </Button>
                    ) : isFlow && phase === 'remote-deleted' ? (
                        <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            onClick={() => onOpenChange(false)}
                        >
                            关闭
                        </Button>
                    ) : isFlow && phase === 'push-error' ? (
                        <>
                            <Button
                                type="button"
                                variant="outline"
                                size="sm"
                                onClick={() => onOpenChange(false)}
                            >
                                关闭
                            </Button>
                            <Button
                                type="button"
                                variant="default"
                                size="sm"
                                disabled={Boolean(retryBlockedReason)}
                                onClick={() => onRetryPush?.()}
                            >
                                重试推送
                            </Button>
                        </>
                    ) : isFlow && busy ? (
                        <>
                            <Button type="button" variant="outline" size="sm" disabled>
                                取消
                            </Button>
                            <Button type="button" variant="default" size="sm" disabled>
                                <LoaderCircle size={14} className="offline-spin" />
                                {phase === 'pushing' ? '推送中…' : '提交中…'}
                            </Button>
                        </>
                    ) : isFlow ? (
                        <>
                            <Button
                                type="button"
                                variant="outline"
                                size="sm"
                                onClick={() => onOpenChange(false)}
                                disabled={committing}
                            >
                                取消
                            </Button>
                            {phase === 'commit-error' ? (
                                <Button
                                    type="button"
                                    variant="default"
                                    size="sm"
                                    onClick={() => {
                                        if (onRetryCommit) {
                                            onRetryCommit();
                                        } else if (retryTarget === 'commit') {
                                            onCommit(primaryMode);
                                        } else {
                                            onCommitAndPush?.(primaryMode);
                                        }
                                    }}
                                    disabled={!canCommit}
                                >
                                    {retryTarget === 'commit' ? '重新提交' : '重新提交并推送'}
                                </Button>
                            ) : (
                                <>
                                    {showSavedOnlyAction ? (
                                        <Button
                                            type="button"
                                            variant="outline"
                                            size="sm"
                                            onClick={() => onCommit('saved-only')}
                                            disabled={!canCommit}
                                        >
                                            仅提交已保存内容
                                        </Button>
                                    ) : null}
                                    <Button
                                        type="button"
                                        variant={onCommitAndPush ? 'outline' : 'default'}
                                        size="sm"
                                        onClick={() => onCommit(primaryMode)}
                                        disabled={!canCommit}
                                    >
                                        {draftDirty ? '保存并提交' : '提交'}
                                    </Button>
                                    {onCommitAndPush ? (
                                        <Button
                                            type="button"
                                            variant="default"
                                            size="sm"
                                            onClick={() => onCommitAndPush(primaryMode)}
                                            disabled={!canCommit}
                                        >
                                            {draftDirty ? '保存、提交并推送' : '提交并推送'}
                                        </Button>
                                    ) : null}
                                </>
                            )}
                        </>
                    ) : (
                        <>
                            <Button
                                type="button"
                                variant="outline"
                                size="sm"
                                onClick={() => onOpenChange(false)}
                                disabled={committing}
                            >
                                取消
                            </Button>
                            {showSavedOnlyAction && (
                                <Button
                                    type="button"
                                    variant="outline"
                                    size="sm"
                                    onClick={() => onCommit('saved-only')}
                                    disabled={!canCommit}
                                >
                                    {committing ? <LoaderCircle size={14} className="offline-spin" /> : null}
                                    仅提交已保存内容
                                </Button>
                            )}
                            <Button
                                type="button"
                                variant={onCommitAndPush ? 'outline' : 'default'}
                                size="sm"
                                onClick={() => onCommit(primaryMode)}
                                disabled={!canCommit}
                            >
                                {committing ? <LoaderCircle size={14} className="offline-spin" /> : null}
                                {committing ? '提交中…' : draftDirty ? '保存并提交' : '提交'}
                            </Button>
                        </>
                    )}
                </DialogFooter>
            </DialogContent>
        </Dialog>
    );
}

export function OfflineCommitDialogs(props: OfflineCommitDialogsProps) {
    const {
        flowCommitOpen,
        repoCommitOpen,
        commitMessage,
        committing,
        flowDraftDirty,
        flowCommitDirty,
        repoDraftDirty,
        repoDirty,
        onFlowCommitOpenChange,
        onRepoCommitOpenChange,
        onCommitMessageChange,
        onCommitFlow,
        onCommitAndPushFlow,
        onCommitRepo,
        flowCommitPhase = 'idle',
        flowCommitError = null,
        flowCommitPushError = null,
        flowCommitRetryTarget = 'commit-and-push',
        flowPendingDeletions = [],
        flowIncludePendingDeletions = true,
        onFlowIncludePendingDeletionsChange,
        onRetryFlowPush,
        flowDeletionProbeState = 'unknown',
        onRetryDeletionProbe,
        flowRetryBlockedReason = null,
        onRetryFlowCommit,
        flowFrozenIncludeDeletions = null,
        flowInFlightBusy,
        isFlowBusyLive,
    } = props;

    return (
        <>
            <CommitDialogShell
                kind="flow"
                open={flowCommitOpen}
                title="提交改动"
                description="提交当前任务：仅提交已保存内容，或先保存画布改动再提交。"
                commitMessage={commitMessage}
                committing={committing}
                draftDirty={flowDraftDirty}
                savedDirty={flowCommitDirty}
                onOpenChange={onFlowCommitOpenChange}
                onCommitMessageChange={onCommitMessageChange}
                onCommit={onCommitFlow}
                onCommitAndPush={onCommitAndPushFlow}
                phase={flowCommitPhase}
                commitError={flowCommitError}
                pushError={flowCommitPushError}
                retryTarget={flowCommitRetryTarget}
                pendingDeletions={flowPendingDeletions}
                includePendingDeletions={flowIncludePendingDeletions}
                onIncludePendingDeletionsChange={onFlowIncludePendingDeletionsChange}
                onRetryPush={onRetryFlowPush}
                deletionProbeState={flowDeletionProbeState}
                onRetryDeletionProbe={onRetryDeletionProbe}
                retryBlockedReason={flowRetryBlockedReason}
                onRetryCommit={onRetryFlowCommit}
                frozenIncludeDeletions={flowFrozenIncludeDeletions}
                inFlightBusy={flowInFlightBusy}
                isBusyLive={isFlowBusyLive}
            />
            <CommitDialogShell
                kind="repo"
                open={repoCommitOpen}
                title="提交仓库"
                description="提交当前项目组离线仓库中的已保存改动，或先保存画布改动再提交。"
                commitMessage={commitMessage}
                committing={committing}
                draftDirty={repoDraftDirty}
                savedDirty={repoDirty}
                onOpenChange={onRepoCommitOpenChange}
                onCommitMessageChange={onCommitMessageChange}
                onCommit={onCommitRepo}
            />
        </>
    );
}
