import { ChevronRight, Lock, X } from 'lucide-react';
import type { OperationsInstanceUpstreamItem } from '../../api/operations';
import { Dialog, DialogContent, DialogTitle } from '../../components/ui/dialog';
import { ListShell } from '../../components/ui/list/ListShell';
import { formatBrowserDateTime, formatDurationCompact as formatDuration } from '../../lib/dateTime';
import { InstanceStatusPill } from './OperationsInstanceStatusPill';

interface OperationsUpstreamDrawerProps {
    open: boolean;
    upstreams: OperationsInstanceUpstreamItem[];
    onClose: () => void;
    onDrillToUpstream: (upstream: OperationsInstanceUpstreamItem) => void;
}

export function OperationsUpstreamDrawer({
    open,
    upstreams,
    onClose,
    onDrillToUpstream,
}: OperationsUpstreamDrawerProps) {
    return (
        <Dialog open={open} onOpenChange={(next) => { if (!next) onClose(); }}>
            <DialogContent
                drawer
                hideClose
                className="operations-instance-drawer"
                aria-describedby={undefined}
            >
                <header className="operations-instance-drawer-header">
                    <div className="operations-instance-drawer-title">
                        <DialogTitle asChild>
                            <h2>上游实例</h2>
                        </DialogTitle>
                        {upstreams.length > 0 ? (
                            <span className="operations-execution-tasks-count">{upstreams.length}</span>
                        ) : null}
                    </div>
                    <button
                        type="button"
                        className="operations-execution-icon-button"
                        onClick={onClose}
                        aria-label="关闭上游实例"
                    >
                        <X size={15} />
                    </button>
                </header>
                <div className="operations-instance-drawer-body">
                    <ListShell
                        state={upstreams.length === 0 ? 'empty' : 'ready'}
                        className="operations-instance-list-shell"
                        emptyTitle="本任务没有配置上游依赖"
                    >
                        {upstreams.map((upstream) => {
                            const displayName = upstream.groupName
                                ? `${upstream.groupName} / ${upstream.flowId}`
                                : upstream.flowId;
                            return (
                                <button
                                    key={`${upstream.groupId}-${upstream.flowId}`}
                                    type="button"
                                    className="operations-instance-upstream-row"
                                    disabled={!upstream.accessible}
                                    title={upstream.accessible ? `查看 ${displayName} 实例详情` : '无该项目组权限'}
                                    onClick={() => onDrillToUpstream(upstream)}
                                >
                                    <div className="operations-instance-upstream-head">
                                        <div className="operations-instance-upstream-main">
                                            <span className="operations-instance-upstream-name" title={displayName}>
                                                {!upstream.accessible && <Lock size={13} aria-label="无权限" />}
                                                {displayName}
                                            </span>
                                            <div className="operations-instance-upstream-meta">
                                                <span className={`operations-instance-upstream-gate${upstream.satisfied ? ' is-satisfied' : ' is-waiting'}`}>
                                                    {upstream.satisfied ? '已就绪' : '未就绪'}
                                                </span>
                                                {upstream.scheduleKey ? (
                                                    <span className="operations-instance-upstream-period">
                                                        期次 {upstream.scheduleKey}
                                                    </span>
                                                ) : null}
                                            </div>
                                        </div>
                                        <div className="operations-instance-upstream-right">
                                            <InstanceStatusPill state={upstream.state} />
                                            {upstream.accessible ? (
                                                <ChevronRight size={14} className="operations-instance-upstream-arrow" aria-hidden="true" />
                                            ) : null}
                                        </div>
                                    </div>
                                    <dl className="operations-instance-upstream-times">
                                        <div>
                                            <dt>计划开始</dt>
                                            <dd>{formatBrowserDateTime(upstream.plannedAt)}</dd>
                                        </div>
                                        <div>
                                            <dt>实际开始</dt>
                                            <dd>{formatBrowserDateTime(upstream.startDate)}</dd>
                                        </div>
                                        <div>
                                            <dt>结束时间</dt>
                                            <dd>{formatBrowserDateTime(upstream.endDate)}</dd>
                                        </div>
                                        <div>
                                            <dt>耗时</dt>
                                            <dd>{formatDuration(upstream.durationMs)}</dd>
                                        </div>
                                    </dl>
                                </button>
                            );
                        })}
                    </ListShell>
                </div>
            </DialogContent>
        </Dialog>
    );
}
