import { useMemo, useState } from 'react';
import type { DashboardScheduleDistribution } from '../../api/workspace';
import { formatCount } from './dashboardUtils';

interface ScheduleDistributionPanelProps {
    distribution: DashboardScheduleDistribution;
}

export function ScheduleDistributionPanel({ distribution }: ScheduleDistributionPanelProps) {
    const [selectedHourOverride, setSelectedHourOverride] = useState<number | null>(null);

    const hourlyCounts = useMemo(
        () => (distribution.hourlyCounts.length === 24
            ? distribution.hourlyCounts
            : Array.from({ length: 24 }, (_, idx) => distribution.hourlyCounts[idx] ?? 0)),
        [distribution.hourlyCounts],
    );

    const maxHourCount = useMemo(
        () => hourlyCounts.reduce((acc, count) => Math.max(acc, count), 0),
        [hourlyCounts],
    );

    const activeHour = selectedHourOverride ?? distribution.peakHour ?? 0;
    const activeHourCount = hourlyCounts[activeHour] ?? 0;
    const activeHourShare = distribution.scheduledFlowCount > 0
        ? ((activeHourCount / distribution.scheduledFlowCount) * 100).toFixed(1)
        : '0.0';

    const formatHourLabel = (hour: number) => `${String(hour).padStart(2, '0')}:00`;
    const formatHourRange = (hour: number) => `${formatHourLabel(hour)}–${formatHourLabel((hour + 1) % 24)}`;

    const totalFlows = distribution.totalFlowCount;
    const { periods } = distribution;
    const periodItems = [
        { key: 'daily', label: '每日调度', count: periods.daily, color: 'var(--viz-series-1)' },
        { key: 'hourly', label: '每小时调度', count: periods.hourly, color: 'var(--viz-series-2)' },
        { key: 'weekly', label: '每周调度', count: periods.weekly, color: 'var(--viz-series-3)' },
        { key: 'other', label: '每月 / 自定义', count: periods.other, color: 'var(--viz-series-4)' },
        { key: 'manual', label: '仅手动触发', count: periods.manual, color: 'var(--viz-bar-muted)' },
    ];

    const peakThreshold = maxHourCount > 0 ? Math.max(1, Math.round(maxHourCount * 0.65)) : IntegerMax();

    return (
        <section className="wb-dash-panel" aria-label="任务调度分布">
            <div className="wb-dash-panel-head">
                <h2 className="wb-dash-panel-title">任务调度分布</h2>
                <span className="wb-dash-panel-meta">
                    {distribution.peakHour != null && distribution.peakCount > 0
                        ? `高峰 ${formatHourLabel(distribution.peakHour)} · ${formatCount(distribution.peakCount)} 个任务`
                        : '暂无启用调度'}
                </span>
            </div>

            <div className="wb-dash-sched-body">
                {/* 上半区：24 小时 Cron 触发分布 */}
                <div className="wb-dash-cron-block">
                    <div className="wb-dash-cron-head">
                        <span>24 小时 Cron 计划触发分布（共 {formatCount(distribution.scheduledFlowCount)} 个调度）</span>
                        {distribution.peakHour != null && distribution.peakCount > 0 ? (
                            <span className="wb-dash-legend-item">
                                <span className="wb-dash-swatch" style={{ background: 'var(--viz-series-1)' }} aria-hidden="true" />
                                <span>高峰时段</span>
                            </span>
                        ) : null}
                    </div>

                    <div className="wb-dash-cron-bars">
                        {hourlyCounts.map((count, hour) => {
                            const heightPx = maxHourCount > 0 && count > 0
                                ? Math.max(6, Math.round((count / maxHourCount) * 86))
                                : 4;
                            const isPeakBand = count > 0 && count >= peakThreshold;
                            const color = count === 0
                                ? 'var(--viz-track-bg)'
                                : isPeakBand
                                    ? 'var(--viz-series-1)'
                                    : 'var(--viz-bar-muted)';
                            const isSelected = activeHour === hour;
                            return (
                                <button
                                    key={hour}
                                    type="button"
                                    className={`wb-dash-hour-hit${isSelected ? ' is-selected' : ''}`}
                                    aria-label={`${formatHourLabel(hour)} 计划触发 ${count} 个任务`}
                                    onClick={() => setSelectedHourOverride(hour)}
                                >
                                    <div
                                        className="wb-dash-hour-bar"
                                        style={{ height: `${heightPx}px`, background: color }}
                                    />
                                </button>
                            );
                        })}
                    </div>

                    <div className="wb-dash-x-axis">
                        <span>00:00</span>
                        <span>06:00</span>
                        <span>12:00</span>
                        <span>18:00</span>
                        <span>23:00</span>
                    </div>

                    <div className="wb-dash-cron-readout">
                        {distribution.scheduledFlowCount > 0
                            ? `${formatHourRange(activeHour)} 计划触发 ${formatCount(activeHourCount)} 个任务（占调度总数 ${activeHourShare}%）`
                            : '当前分支尚未配置启用的定时 Cron 调度'}
                    </div>
                </div>

                {/* 下半区：调度周期构成 */}
                <div className="wb-dash-period-block">
                    <div className="wb-dash-period-head">
                        <span className="wb-dash-period-title">调度周期构成</span>
                        <span className="wb-dash-period-total">共 {formatCount(totalFlows)} 个任务</span>
                    </div>

                    <div className="wb-dash-period-strip" role="img" aria-label="调度周期构成比例条">
                        {totalFlows > 0 ? (
                            periodItems
                                .filter((item) => item.count > 0)
                                .map((item) => (
                                    <div
                                        key={item.key}
                                        className="wb-dash-period-seg"
                                        style={{
                                            width: `${(item.count / totalFlows) * 100}%`,
                                            background: item.color,
                                        }}
                                        title={`${item.label}: ${item.count}`}
                                    />
                                ))
                        ) : (
                            <div
                                className="wb-dash-period-seg"
                                style={{ width: '100%', background: 'var(--viz-track-bg)' }}
                            />
                        )}
                    </div>

                    <div className="wb-dash-period-legend">
                        {periodItems.map((item) => {
                            const pct = totalFlows > 0 ? ((item.count / totalFlows) * 100).toFixed(1) : '0.0';
                            return (
                                <div key={item.key} className="wb-dash-period-item">
                                    <span className="wb-dash-legend-item">
                                        <span className="wb-dash-swatch" style={{ background: item.color }} aria-hidden="true" />
                                        <span>{item.label}</span>
                                    </span>
                                    <span className="wb-dash-period-val">
                                        {formatCount(item.count)} ({pct}%)
                                    </span>
                                </div>
                            );
                        })}
                    </div>
                </div>
            </div>
        </section>
    );
}

function IntegerMax() {
    return Number.MAX_SAFE_INTEGER;
}
