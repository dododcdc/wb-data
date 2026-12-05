import { useMemo, useState } from 'react';
import { Clock } from 'lucide-react';
import { Link } from 'react-router-dom';
import type { DashboardTaskDurationRankItem } from '../../api/workspace';
import {
    formatCount,
    formatExecutionDuration,
    formatSignedPercentDelta,
} from './dashboardUtils';

interface DurationRankingPanelProps {
    selectedBranch: string | null;
    branchSynced: boolean;
    operationsAvailable: boolean;
    durationRanking: DashboardTaskDurationRankItem[];
}

type ViewMode = 'chart' | 'table';

function buildFlowOperationsHref(flowId: string, selectedBranch: string | null, branchSynced: boolean): string {
    const params = new URLSearchParams();
    params.set('flowId', flowId);
    if (selectedBranch && branchSynced) {
        params.set('branch', selectedBranch);
    }
    return `/operations?${params.toString()}`;
}

export function DurationRankingPanel({
    selectedBranch,
    branchSynced,
    operationsAvailable,
    durationRanking,
}: DurationRankingPanelProps) {
    const [viewMode, setViewMode] = useState<ViewMode>('chart');

    const topItems = useMemo(() => durationRanking.slice(0, 6), [durationRanking]);

    const maxP95 = useMemo(() => {
        const peak = topItems.reduce((acc, item) => Math.max(acc, item.p95DurationMs), 0);
        return Math.max(1, peak);
    }, [topItems]);

    const hasData = operationsAvailable && branchSynced && topItems.length > 0;

    return (
        <section className="wb-dash-panel" aria-label="任务耗时排行">
            <div className="wb-dash-panel-head">
                <div className="wb-dash-panel-head-left">
                    <h2 className="wb-dash-panel-title">任务耗时排行（P95）</h2>
                    <div className="wb-dash-legend" aria-label="图例">
                        <span className="wb-dash-legend-item">
                            <span className="wb-dash-swatch" style={{ background: 'var(--viz-series-2)' }} aria-hidden="true" />
                            <span>常规 P95</span>
                        </span>
                        <span className="wb-dash-legend-item">
                            <span className="wb-dash-swatch" style={{ background: 'var(--viz-series-1)' }} aria-hidden="true" />
                            <span>劣化 &gt;15%</span>
                        </span>
                        <span className="wb-dash-legend-item">
                            <span className="wb-dash-dot-swatch" aria-hidden="true" />
                            <span>中位耗时</span>
                        </span>
                    </div>
                </div>

                {hasData ? (
                    <div className="wb-dash-view-switch" role="tablist" aria-label="任务耗时视图切换">
                        <button
                            type="button"
                            role="tab"
                            aria-selected={viewMode === 'chart'}
                            className={`wb-dash-view-btn${viewMode === 'chart' ? ' is-active' : ''}`}
                            onClick={() => setViewMode('chart')}
                        >
                            图表
                        </button>
                        <button
                            type="button"
                            role="tab"
                            aria-selected={viewMode === 'table'}
                            className={`wb-dash-view-btn${viewMode === 'table' ? ' is-active' : ''}`}
                            onClick={() => setViewMode('table')}
                        >
                            数据表
                        </button>
                    </div>
                ) : null}
            </div>

            {!operationsAvailable ? (
                <div className="wb-dash-state-box">
                    <Clock size={22} aria-hidden="true" />
                    <div className="wb-dash-state-title">无法获取耗时统计</div>
                    <p className="wb-dash-state-desc">Kestra 调度服务暂不可用，耗时排行将在恢复连接后展示。</p>
                </div>
            ) : !branchSynced ? (
                <div className="wb-dash-state-box">
                    <Clock size={22} aria-hidden="true" />
                    <div className="wb-dash-state-title">当前分支未同步至 Kestra</div>
                    <p className="wb-dash-state-desc">切换至已同步分支后可对比各任务 P95 与中位耗时。</p>
                </div>
            ) : topItems.length === 0 ? (
                <div className="wb-dash-state-box">
                    <Clock size={22} aria-hidden="true" />
                    <div className="wb-dash-state-title">所选时间范围内暂无已完成任务</div>
                    <p className="wb-dash-state-desc">任务运行并完成后将按 P95 耗时降序展示。</p>
                </div>
            ) : viewMode === 'chart' ? (
                <div className="wb-dash-rank-list">
                    {topItems.map((item) => {
                        const p95Pct = Math.max(4, Math.min(100, Math.round((item.p95DurationMs / maxP95) * 1000) / 10));
                        const p50Clamped = Math.max(0, Math.min(item.p50DurationMs, item.p95DurationMs));
                        const p50Pct = Math.max(1.5, Math.min(98.5, Math.round((p50Clamped / maxP95) * 1000) / 10));
                        const deltaText = formatSignedPercentDelta(item.deltaPercent);
                        const href = buildFlowOperationsHref(item.flowId, selectedBranch, branchSynced);

                        return (
                            <Link
                                key={item.flowId}
                                to={href}
                                className="wb-dash-rank-row"
                                title={`${item.flowId} · 中位 ${formatExecutionDuration(item.p50DurationMs)} · P95 ${formatExecutionDuration(item.p95DurationMs)} · 执行 ${formatCount(item.runCount)} 次`}
                            >
                                <div className="wb-dash-rank-meta">
                                    <span className="wb-dash-rank-name">{item.flowId}</span>
                                    <span className="wb-dash-rank-val">
                                        <span className="wb-dash-rank-p95">{formatExecutionDuration(item.p95DurationMs)}</span>
                                        {deltaText ? (
                                            <span className={`wb-dash-rank-delta${item.degraded ? ' is-degraded' : ''}`}>
                                                {deltaText}
                                            </span>
                                        ) : null}
                                    </span>
                                </div>
                                <div className="wb-dash-bar-track">
                                    <div
                                        className="wb-dash-bar-fill"
                                        style={{
                                            width: `${p95Pct}%`,
                                            background: item.degraded ? 'var(--viz-series-1)' : 'var(--viz-series-2)',
                                        }}
                                    />
                                    <span
                                        className="wb-dash-median-dot"
                                        style={{ left: `${p50Pct}%` }}
                                        aria-hidden="true"
                                    />
                                </div>
                            </Link>
                        );
                    })}
                </div>
            ) : (
                <div className="wb-dash-table-scroll">
                    <table className="wb-dash-table" aria-label="任务耗时排行数据表">
                        <thead>
                            <tr>
                                <th>任务名称</th>
                                <th className="is-right">中位耗时</th>
                                <th className="is-right">P95 耗时</th>
                                <th className="is-right">较上周期</th>
                                <th className="is-right">执行次数</th>
                            </tr>
                        </thead>
                        <tbody>
                            {topItems.map((item) => {
                                const deltaText = formatSignedPercentDelta(item.deltaPercent);
                                const href = buildFlowOperationsHref(item.flowId, selectedBranch, branchSynced);
                                return (
                                    <tr key={item.flowId}>
                                        <td className="is-mono">
                                            <Link className="wb-dash-table-link" to={href}>
                                                {item.flowId}
                                            </Link>
                                        </td>
                                        <td className="is-right is-mono">{formatExecutionDuration(item.p50DurationMs)}</td>
                                        <td className="is-right is-mono is-strong">{formatExecutionDuration(item.p95DurationMs)}</td>
                                        <td className={`is-right is-mono${item.degraded ? ' is-degraded' : ''}`}>
                                            {deltaText ?? '—'}
                                        </td>
                                        <td className="is-right is-mono">{formatCount(item.runCount)}</td>
                                    </tr>
                                );
                            })}
                        </tbody>
                    </table>
                </div>
            )}
        </section>
    );
}
