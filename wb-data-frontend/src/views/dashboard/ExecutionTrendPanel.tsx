import { useMemo, useState } from 'react';
import { Activity } from 'lucide-react';
import { Link } from 'react-router-dom';
import type { DashboardDailyExecutionPoint, DashboardRange } from '../../api/workspace';
import { Button } from '../../components/ui/button';
import { formatCount } from './dashboardUtils';

interface ExecutionTrendPanelProps {
    range: DashboardRange;
    selectedBranch: string | null;
    branchSynced: boolean;
    operationsAvailable: boolean;
    operationsErrorMessage: string | null;
    dailyTrend: DashboardDailyExecutionPoint[];
    primarySyncedBranch: string | null;
    onSelectBranch: (branch: string) => void;
    onRetry: () => void;
}

type ViewMode = 'chart' | 'table';

export function ExecutionTrendPanel({
    range,
    selectedBranch,
    branchSynced,
    operationsAvailable,
    operationsErrorMessage,
    dailyTrend,
    primarySyncedBranch,
    onSelectBranch,
    onRetry,
}: ExecutionTrendPanelProps) {
    const [viewMode, setViewMode] = useState<ViewMode>('chart');
    const [selectedDate, setSelectedDate] = useState<string | null>(null);

    const activeDayIndex = useMemo(() => {
        if (dailyTrend.length === 0) return -1;
        if (selectedDate) {
            const idx = dailyTrend.findIndex((item) => item.date === selectedDate);
            if (idx >= 0) return idx;
        }
        return dailyTrend.length - 1;
    }, [dailyTrend, selectedDate]);

    const activeDay = activeDayIndex >= 0 ? dailyTrend[activeDayIndex] : null;

    const maxDailyTotal = useMemo(() => {
        const peak = dailyTrend.reduce((acc, item) => Math.max(acc, item.total), 0);
        if (peak <= 10) return 10;
        if (peak <= 50) return Math.ceil(peak / 10) * 10;
        return Math.ceil(peak / 50) * 50;
    }, [dailyTrend]);

    const hasAnyExecutions = useMemo(
        () => dailyTrend.some((item) => item.total > 0),
        [dailyTrend],
    );

    const rateGeometry = useMemo(() => {
        const width = 680;
        const height = 84;
        const padTop = 4;
        const padBottom = 4;
        const plotHeight = height - padTop - padBottom;
        const validPoints: Array<{ x: number; y: number; rate: number; label: string }> = [];

        const rates = dailyTrend
            .map((item) => item.successRate)
            .filter((rate): rate is number => rate != null);
        const rawMin = rates.length > 0 ? Math.min(...rates) : 90;
        const minAxis = rawMin < 90 ? Math.max(0, Math.floor(rawMin / 10) * 10) : 90;
        const span = Math.max(10, 100 - minAxis);

        dailyTrend.forEach((item, idx) => {
            if (item.successRate == null) return;
            const x = dailyTrend.length <= 1
                ? width / 2
                : Math.round((idx / (dailyTrend.length - 1)) * (width - 20)) + 10;
            const clamped = Math.max(minAxis, Math.min(100, item.successRate));
            const y = Math.round(height - padBottom - ((clamped - minAxis) / span) * plotHeight);
            validPoints.push({ x, y, rate: item.successRate, label: item.label });
        });

        if (validPoints.length === 0) {
            return null;
        }

        const linePath = validPoints
            .map((pt, index) => `${index === 0 ? 'M' : 'L'} ${pt.x} ${pt.y}`)
            .join(' ');
        const first = validPoints[0];
        const last = validPoints[validPoints.length - 1];
        const areaPath = validPoints.length > 1
            ? `${linePath} L ${last.x} ${height - padBottom} L ${first.x} ${height - padBottom} Z`
            : '';

        let minPoint = validPoints[0];
        for (const pt of validPoints) {
            if (pt.rate < minPoint.rate) {
                minPoint = pt;
            }
        }

        const midAxis = Math.round((100 + minAxis) / 2);

        return {
            minAxis,
            midAxis,
            linePath,
            areaPath,
            last,
            minPoint,
            minLeftPct: `${Math.round((minPoint.x / width) * 100)}%`,
            minTopPx: `${Math.max(2, minPoint.y - 20)}px`,
        };
    }, [dailyTrend]);

    const xTicks = useMemo(() => {
        if (dailyTrend.length === 0) return [];
        if (dailyTrend.length <= 4) {
            return dailyTrend.map((item) => item.label);
        }
        return [
            dailyTrend[0].label,
            dailyTrend[Math.floor(dailyTrend.length / 3)].label,
            dailyTrend[Math.floor((dailyTrend.length * 2) / 3)].label,
            dailyTrend[dailyTrend.length - 1].label,
        ];
    }, [dailyTrend]);

    const operationsHref = useMemo(() => {
        const params = new URLSearchParams();
        if (selectedBranch && branchSynced) {
            params.set('branch', selectedBranch);
        }
        const qs = params.toString();
        return qs ? `/operations?${qs}` : '/operations';
    }, [branchSynced, selectedBranch]);

    const barGap = range === '30d' ? '3px' : range === '7d' ? '14px' : '8px';
    const barMaxWidth = range === '30d' ? '12px' : '20px';

    return (
        <section className="wb-dash-panel" aria-label="任务运行趋势">
            <div className="wb-dash-panel-head">
                <div className="wb-dash-panel-head-left">
                    <h2 className="wb-dash-panel-title">任务运行趋势</h2>
                    <div className="wb-dash-legend" aria-label="图例">
                        <span className="wb-dash-legend-item">
                            <span className="wb-dash-swatch" style={{ background: 'var(--viz-series-1)' }} aria-hidden="true" />
                            <span>成功率</span>
                        </span>
                        <span className="wb-dash-legend-item">
                            <span className="wb-dash-swatch" style={{ background: 'var(--viz-status-ok)' }} aria-hidden="true" />
                            <span>成功</span>
                        </span>
                        <span className="wb-dash-legend-item">
                            <span className="wb-dash-swatch" style={{ background: 'var(--viz-status-fail)' }} aria-hidden="true" />
                            <span>失败</span>
                        </span>
                        <span className="wb-dash-legend-item">
                            <span className="wb-dash-swatch" style={{ background: 'var(--viz-status-stop)' }} aria-hidden="true" />
                            <span>终止</span>
                        </span>
                    </div>
                </div>

                {operationsAvailable && branchSynced && hasAnyExecutions ? (
                    <div className="wb-dash-view-switch" role="tablist" aria-label="任务运行趋势视图切换">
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
                <div className="wb-dash-state-box" role="alert">
                    <Activity size={24} aria-hidden="true" />
                    <div className="wb-dash-state-title">无法获取任务运行趋势</div>
                    <p className="wb-dash-state-desc">{operationsErrorMessage ?? '请检查 Kestra 调度服务连接后重试'}</p>
                    <Button variant="outline" size="sm" onClick={onRetry}>
                        重试
                    </Button>
                </div>
            ) : !branchSynced ? (
                <div className="wb-dash-state-box">
                    <Activity size={24} aria-hidden="true" />
                    <div className="wb-dash-state-title">{selectedBranch ?? '当前'} 分支尚未启用 Kestra 同步</div>
                    <p className="wb-dash-state-desc">
                        开发分支仅用于手动调试，不会产生周期调度趋势。可切回已同步分支查看运行数据。
                    </p>
                    {primarySyncedBranch && primarySyncedBranch !== selectedBranch ? (
                        <Button variant="outline" size="sm" onClick={() => onSelectBranch(primarySyncedBranch)}>
                            切换到 {primarySyncedBranch} 分支
                        </Button>
                    ) : null}
                </div>
            ) : !hasAnyExecutions ? (
                <div className="wb-dash-state-box">
                    <Activity size={24} aria-hidden="true" />
                    <div className="wb-dash-state-title">所选时间范围内暂无执行记录</div>
                    <p className="wb-dash-state-desc">
                        {selectedBranch ? `${selectedBranch} 分支` : '当前范围'}在此周期内尚未产生调度或手动运行记录。
                    </p>
                </div>
            ) : (
                <div className="wb-dash-panel-body-wrap">
                    {viewMode === 'chart' ? (
                        <div className="wb-dash-trend-body">
                            {rateGeometry ? (
                                <div className="wb-dash-trend-subplot">
                                    <div className="wb-dash-y-axis is-rate">
                                        <span>100%</span>
                                        <span>{rateGeometry.midAxis}%</span>
                                        <span>{rateGeometry.minAxis}%</span>
                                    </div>
                                    <div className="wb-dash-rate-plot">
                                        <svg
                                            viewBox="0 0 680 84"
                                            preserveAspectRatio="none"
                                            className="wb-dash-rate-svg"
                                            role="img"
                                            aria-label="任务成功率趋势折线"
                                        >
                                            <line x1="0" y1="4" x2="680" y2="4" stroke="var(--viz-grid-hairline)" strokeWidth="1" />
                                            <line x1="0" y1="42" x2="680" y2="42" stroke="var(--viz-grid-hairline)" strokeWidth="1" />
                                            <line x1="0" y1="80" x2="680" y2="80" stroke="var(--viz-axis-baseline)" strokeWidth="1" />
                                            {rateGeometry.areaPath ? (
                                                <path d={rateGeometry.areaPath} fill="rgba(217, 119, 87, 0.10)" />
                                            ) : null}
                                            <path
                                                d={rateGeometry.linePath}
                                                fill="none"
                                                stroke="var(--viz-series-1)"
                                                strokeWidth="2"
                                                strokeLinecap="round"
                                                strokeLinejoin="round"
                                            />
                                            {rateGeometry.minPoint.label !== rateGeometry.last.label ? (
                                                <circle
                                                    cx={rateGeometry.minPoint.x}
                                                    cy={rateGeometry.minPoint.y}
                                                    r="4"
                                                    fill="var(--viz-series-1)"
                                                    stroke="var(--admin-list-board-bg)"
                                                    strokeWidth="2"
                                                />
                                            ) : null}
                                            <circle
                                                cx={rateGeometry.last.x}
                                                cy={rateGeometry.last.y}
                                                r="4"
                                                fill="var(--viz-series-1)"
                                                stroke="var(--admin-list-board-bg)"
                                                strokeWidth="2"
                                            />
                                        </svg>
                                        {rateGeometry.minPoint.label !== rateGeometry.last.label ? (
                                            <div
                                                className="wb-dash-rate-callout"
                                                style={{ left: rateGeometry.minLeftPct, top: rateGeometry.minTopPx }}
                                            >
                                                最低 {rateGeometry.minPoint.rate.toFixed(1)}%
                                            </div>
                                        ) : null}
                                        <div className="wb-dash-rate-end-label">
                                            {rateGeometry.last.rate.toFixed(1)}%
                                        </div>
                                    </div>
                                </div>
                            ) : null}

                            <div className="wb-dash-trend-subplot">
                                <div className="wb-dash-y-axis is-count">
                                    <span>{formatCount(maxDailyTotal)}</span>
                                    <span>{formatCount(Math.round(maxDailyTotal / 2))}</span>
                                    <span>0</span>
                                </div>
                                <div className="wb-dash-bars-column">
                                    <div className="wb-dash-bars-stage">
                                        <div className="wb-dash-grid-overlay" aria-hidden="true">
                                            <div className="wb-dash-grid-line" />
                                            <div className="wb-dash-grid-line" />
                                            <div className="wb-dash-grid-line is-base" />
                                        </div>
                                        <div className="wb-dash-bars-row" style={{ gap: barGap }}>
                                            {dailyTrend.map((day) => {
                                                const okPx = day.success > 0
                                                    ? Math.max(4, Math.round((day.success / maxDailyTotal) * 150))
                                                    : 0;
                                                const failPx = day.failed > 0
                                                    ? Math.max(4, Math.round((day.failed / maxDailyTotal) * 150))
                                                    : 0;
                                                const stopPx = day.stopped > 0
                                                    ? Math.max(3, Math.round((day.stopped / maxDailyTotal) * 150))
                                                    : 0;
                                                const isSelected = activeDay?.date === day.date;
                                                const topSegment = day.stopped > 0 ? 'stop' : day.failed > 0 ? 'fail' : 'ok';
                                                return (
                                                    <button
                                                        key={day.date}
                                                        type="button"
                                                        className={`wb-dash-bar-hit${isSelected ? ' is-selected' : ''}`}
                                                        aria-label={`${day.label} 执行 ${day.total} 次，成功率 ${day.successRate != null ? `${day.successRate.toFixed(1)}%` : '无'}`}
                                                        onClick={() => setSelectedDate(day.date)}
                                                    >
                                                        <div className="wb-dash-bar-stack" style={{ maxWidth: barMaxWidth }}>
                                                            {stopPx > 0 ? (
                                                                <div
                                                                    style={{
                                                                        height: `${stopPx}px`,
                                                                        background: 'var(--viz-status-stop)',
                                                                        borderRadius: topSegment === 'stop' ? '4px 4px 0 0' : undefined,
                                                                    }}
                                                                />
                                                            ) : null}
                                                            {failPx > 0 ? (
                                                                <div
                                                                    style={{
                                                                        height: `${failPx}px`,
                                                                        background: 'var(--viz-status-fail)',
                                                                        borderRadius: topSegment === 'fail' ? '4px 4px 0 0' : undefined,
                                                                    }}
                                                                />
                                                            ) : null}
                                                            {okPx > 0 ? (
                                                                <div
                                                                    style={{
                                                                        height: `${okPx}px`,
                                                                        background: 'var(--viz-status-ok)',
                                                                        borderRadius: topSegment === 'ok' ? '4px 4px 0 0' : undefined,
                                                                    }}
                                                                />
                                                            ) : null}
                                                        </div>
                                                    </button>
                                                );
                                            })}
                                        </div>
                                    </div>
                                    <div className="wb-dash-x-axis">
                                        {xTicks.map((label, idx) => (
                                            <span key={`${label}-${idx}`}>{label}</span>
                                        ))}
                                    </div>
                                </div>
                            </div>
                        </div>
                    ) : (
                        <div className="wb-dash-table-scroll">
                            <table className="wb-dash-table" aria-label="每日任务执行统计数据表">
                                <thead>
                                    <tr>
                                        <th>日期</th>
                                        <th className="is-right">总执行</th>
                                        <th className="is-right">成功</th>
                                        <th className="is-right">失败</th>
                                        <th className="is-right">终止</th>
                                        <th className="is-right">成功率</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    {dailyTrend.slice().reverse().map((day) => (
                                        <tr key={day.date}>
                                            <td className="is-mono">{day.label}</td>
                                            <td className="is-right is-mono">{formatCount(day.total)}</td>
                                            <td className="is-right is-mono">{formatCount(day.success)}</td>
                                            <td className="is-right is-mono">{formatCount(day.failed)}</td>
                                            <td className="is-right is-mono">{formatCount(day.stopped)}</td>
                                            <td className="is-right is-mono is-strong">
                                                {day.successRate != null ? `${day.successRate.toFixed(1)}%` : '—'}
                                            </td>
                                        </tr>
                                    ))}
                                </tbody>
                            </table>
                        </div>
                    )}

                    <div className="wb-dash-panel-foot">
                        <span className="wb-dash-foot-readout">
                            {activeDay
                                ? `${activeDay.label} · 共 ${formatCount(activeDay.total)} 次执行 · 成功 ${formatCount(activeDay.success)} · 失败 ${formatCount(activeDay.failed)} · 终止 ${formatCount(activeDay.stopped)} · 成功率 ${activeDay.successRate != null ? `${activeDay.successRate.toFixed(1)}%` : '—'}`
                                : '点击柱条查看单日统计'}
                        </span>
                        <Link className="wb-dash-foot-link" to={operationsHref}>
                            前往运维中心 →
                        </Link>
                    </div>
                </div>
            )}
        </section>
    );
}
