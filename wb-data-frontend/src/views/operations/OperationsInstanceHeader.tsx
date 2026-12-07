import {
    ArrowLeft,
    CheckCheck,
    ChevronRight,
    ExternalLink,
    GitBranch,
    RefreshCw,
    RotateCcw,
    Square,
} from 'lucide-react';
import type { OperationsInstanceDiagnosis } from '../../api/operations';
import { InstanceStatusPill, type InstanceTrailEntry } from './OperationsInstanceStatusPill';

interface OperationsInstanceHeaderProps {
    diagnosis: OperationsInstanceDiagnosis;
    trail: InstanceTrailEntry[];
    resolvedFlowPath: string | null;
    isCrossGroup: boolean;
    isLivePolling: boolean;
    autoRefresh: boolean;
    isRefreshing: boolean;
    canStop: boolean;
    canMarkSuccess: boolean;
    canRerun: boolean;
    stopPending: boolean;
    markSuccessPending: boolean;
    rerunPending: boolean;
    onBack: () => void;
    onJumpToTrail: (index: number) => void;
    onOpenInOffline: () => void;
    onOpenUpstreams: () => void;
    onToggleAutoRefresh: () => void;
    onRefreshAll: () => void;
    onOpenStopDialog: () => void;
    onOpenMarkSuccessDialog: () => void;
    onOpenRerunDialog: () => void;
}

export function OperationsInstanceHeader({
    diagnosis,
    trail,
    resolvedFlowPath,
    isCrossGroup,
    isLivePolling,
    autoRefresh,
    isRefreshing,
    canStop,
    canMarkSuccess,
    canRerun,
    stopPending,
    markSuccessPending,
    rerunPending,
    onBack,
    onJumpToTrail,
    onOpenInOffline,
    onOpenUpstreams,
    onToggleAutoRefresh,
    onRefreshAll,
    onOpenStopDialog,
    onOpenMarkSuccessDialog,
    onOpenRerunDialog,
}: OperationsInstanceHeaderProps) {
    return (
        <header className="operations-execution-detail-header">
            <div className="operations-instance-header-identity">
                <button
                    type="button"
                    className="operations-execution-detail-back"
                    onClick={onBack}
                    aria-label="返回运维中心"
                >
                    <ArrowLeft size={16} />
                    <span>返回列表</span>
                </button>

                <span className="operations-instance-header-divider" aria-hidden="true" />

                <div className="operations-execution-detail-heading">
                    {trail.length > 0 && (
                        <nav className="operations-instance-trail" aria-label="钻取路径">
                            {trail.map((entry, index) => (
                                <span key={`${entry.group}-${entry.flowId}-${entry.period}`} className="operations-instance-trail-item">
                                    <button
                                        type="button"
                                        className="operations-instance-trail-link"
                                        onClick={() => onJumpToTrail(index)}
                                    >
                                        {entry.flowId}
                                    </button>
                                    <ChevronRight size={13} aria-hidden="true" />
                                </span>
                            ))}
                            <span className="operations-instance-trail-current">{diagnosis.flowId}</span>
                        </nav>
                    )}
                    <div className="operations-execution-title-row">
                        <h1 title={diagnosis.flowId}>{diagnosis.flowId}</h1>
                        <InstanceStatusPill state={diagnosis.state} />
                    </div>
                    <div className="operations-instance-meta" aria-label="实例摘要">
                        <span className="operations-instance-meta__item">
                            <GitBranch size={12} aria-hidden="true" />
                            <code title={diagnosis.branch}>{diagnosis.branch}</code>
                        </span>
                        <span className="operations-instance-meta__sep" aria-hidden="true">·</span>
                        <span className="operations-instance-meta__item">
                            <span>Cron</span>
                            <code title={diagnosis.cron ?? ''}>{diagnosis.cron ?? '—'}</code>
                        </span>
                        <span className="operations-instance-meta__sep" aria-hidden="true">·</span>
                        <span className="operations-instance-meta__item">{diagnosis.timezone ?? '—'}</span>
                        <span className="operations-instance-meta__sep" aria-hidden="true">·</span>
                        <span className="operations-instance-meta__item">
                            <span>调度</span>
                            <span className={`operations-instance-schedule-flag${diagnosis.scheduleEnabled ? ' is-enabled' : ''}`}>
                                {diagnosis.scheduleEnabled ? '已启用' : '已停用'}
                            </span>
                        </span>
                    </div>
                </div>
            </div>

            <div className="operations-execution-detail-actions">
                {resolvedFlowPath ? (
                    <button
                        type="button"
                        className="operations-instance-upstream-button"
                        disabled={isCrossGroup}
                        title={isCrossGroup ? '跨项目组任务，请先切换至对应项目组' : '在离线开发中打开该任务'}
                        onClick={onOpenInOffline}
                    >
                        <ExternalLink size={15} />
                        在离线开发中打开
                    </button>
                ) : null}
                <button
                    type="button"
                    className="operations-instance-upstream-button"
                    onClick={onOpenUpstreams}
                >
                    <GitBranch size={15} />
                    上游实例{diagnosis.upstreams.length > 0 ? ` (${diagnosis.upstreams.length})` : ''}
                </button>
                {isLivePolling && (
                    <button
                        type="button"
                        className={`operations-execution-live-toggle${autoRefresh ? ' is-active' : ''}`}
                        aria-pressed={autoRefresh}
                        title={autoRefresh ? '每 5 秒自动刷新运行状态和日志，点击暂停' : '自动刷新已暂停，点击恢复'}
                        onClick={onToggleAutoRefresh}
                    >
                        <span className="operations-execution-live-toggle__dot" aria-hidden="true" />
                        {autoRefresh ? '自动刷新 5s' : '自动刷新已暂停'}
                    </button>
                )}
                <button
                    type="button"
                    className="operations-execution-icon-button"
                    onClick={onRefreshAll}
                    aria-label="刷新当前实例"
                    title="刷新当前实例"
                >
                    <RefreshCw size={15} className={isRefreshing ? 'operations-execution-spin' : undefined} />
                </button>
                {canStop && (
                    <button
                        type="button"
                        className="operations-execution-stop"
                        onClick={onOpenStopDialog}
                        disabled={stopPending}
                    >
                        <Square size={14} />
                        停止任务
                    </button>
                )}
                {canMarkSuccess && (
                    <button
                        type="button"
                        className="operations-execution-mark-success"
                        onClick={onOpenMarkSuccessDialog}
                        disabled={markSuccessPending}
                    >
                        <CheckCheck size={15} />
                        置成功
                    </button>
                )}
                {canRerun && (
                    <button
                        type="button"
                        className="operations-execution-rerun"
                        onClick={onOpenRerunDialog}
                        disabled={rerunPending}
                    >
                        <RotateCcw size={15} className={rerunPending ? 'operations-execution-spin' : undefined} />
                        重跑任务
                    </button>
                )}
            </div>
        </header>
    );
}
