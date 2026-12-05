import { useMemo } from 'react';
import { GitBranch } from 'lucide-react';
import type { DashboardRange, WorkspaceDashboardResponse } from '../../api/workspace';
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from '../../components/ui/select';
import { DataSourceUsagePanel } from './DataSourceUsagePanel';
import { DurationRankingPanel } from './DurationRankingPanel';
import { ExecutionTrendPanel } from './ExecutionTrendPanel';
import { ScheduleDistributionPanel } from './ScheduleDistributionPanel';
import {
    formatCount,
    formatExecutionDuration,
    formatSignedDurationDelta,
    formatSignedPercentDelta,
} from './dashboardUtils';

interface WorkspaceHomeProps {
    dashboard: WorkspaceDashboardResponse;
    onBranchChange: (branch: string | undefined) => void;
    onRangeChange: (range: DashboardRange) => void;
    onRefresh: () => void;
    isRefreshing: boolean;
}

const RANGE_OPTIONS: Array<{ value: DashboardRange; label: string }> = [
    { value: '7d', label: '近 7 天' },
    { value: '14d', label: '近 14 天' },
    { value: '30d', label: '近 30 天' },
];

interface SparklineGeometry {
    points: string;
    lastX: number;
    lastY: number;
}

function buildSparklineGeometry(values: Array<number | null | undefined>): SparklineGeometry | null {
    const width = 68;
    const height = 30;
    const padX = 4;
    const padY = 4;
    const usableW = width - padX * 2;
    const usableH = height - padY * 2;

    const validEntries: Array<{ idx: number; value: number }> = [];
    values.forEach((raw, idx) => {
        if (typeof raw === 'number' && Number.isFinite(raw)) {
            validEntries.push({ idx, value: raw });
        }
    });

    if (validEntries.length === 0) {
        return null;
    }

    const totalSlots = Math.max(1, values.length - 1);
    const minVal = Math.min(...validEntries.map((item) => item.value));
    const maxVal = Math.max(...validEntries.map((item) => item.value));
    const span = maxVal - minVal;

    const coords = validEntries.map((entry) => {
        const x = values.length <= 1
            ? width / 2
            : Math.round((padX + (entry.idx / totalSlots) * usableW) * 10) / 10;
        const normalized = span > 0 ? (entry.value - minVal) / span : 0.5;
        const y = Math.round((height - padY - normalized * usableH) * 10) / 10;
        return { x, y };
    });

    const last = coords[coords.length - 1];
    return {
        points: coords.map((pt) => `${pt.x},${pt.y}`).join(' '),
        lastX: last.x,
        lastY: last.y,
    };
}

function KpiSparkline({
    values,
    color,
    label,
}: {
    values: Array<number | null | undefined>;
    color: string;
    label: string;
}) {
    const geometry = useMemo(() => buildSparklineGeometry(values), [values]);
    if (!geometry) {
        return null;
    }

    return (
        <svg
            className="wb-dash-spark"
            viewBox="0 0 68 30"
            width="68"
            height="30"
            role="img"
            aria-label={label}
        >
            <polyline
                fill="none"
                stroke={color}
                strokeWidth="1.75"
                strokeLinecap="round"
                strokeLinejoin="round"
                points={geometry.points}
            />
            <circle cx={geometry.lastX} cy={geometry.lastY} r="2.5" fill={color} />
        </svg>
    );
}

export function WorkspaceHome({
    dashboard,
    onBranchChange,
    onRangeChange,
    onRefresh,
    isRefreshing,
}: WorkspaceHomeProps) {
    const branchOptions = useMemo(() => {
        const set = new Set<string>();
        dashboard.availableBranches.forEach((branch) => {
            if (branch) set.add(branch);
        });
        if (dashboard.selectedBranch) {
            set.add(dashboard.selectedBranch);
        }
        return Array.from(set);
    }, [dashboard.availableBranches, dashboard.selectedBranch]);

    const primarySyncedBranch = useMemo(() => {
        if (dashboard.availableBranches.includes('main')) {
            return 'main';
        }
        if (dashboard.workingTreeBranch && dashboard.workingTreeBranch !== dashboard.selectedBranch) {
            return dashboard.workingTreeBranch;
        }
        return dashboard.availableBranches.find((b) => b !== dashboard.selectedBranch) ?? null;
    }, [dashboard.availableBranches, dashboard.selectedBranch, dashboard.workingTreeBranch]);

    const { kpi } = dashboard;
    const opsHealthy = dashboard.operationsAvailable && dashboard.branchSynced;

    const rateDeltaText = formatSignedPercentDelta(kpi.successRateDelta);
    const rateSubText = !dashboard.operationsAvailable
        ? 'Kestra 连接不可用'
        : !dashboard.branchSynced
            ? '当前分支未同步'
            : [
                rateDeltaText ? `较上周期 ${rateDeltaText}` : null,
                `失败 ${formatCount(kpi.failedCount)} 次`,
            ].filter(Boolean).join(' · ');

    const execSubText = !dashboard.operationsAvailable
        ? '暂无法统计执行次数'
        : !dashboard.branchSynced
            ? '仅已同步分支统计执行'
            : `日均 ${kpi.avgDailyExecutions.toFixed(1)} 次 · 运行中 ${formatCount(kpi.activeCount)}`;

    const p95DeltaText = formatSignedDurationDelta(kpi.p95DurationDeltaMs);
    const p95SubText = !dashboard.operationsAvailable
        ? '暂无法统计耗时'
        : !dashboard.branchSynced
            ? '仅已同步分支统计耗时'
            : [
                `平均 ${formatExecutionDuration(kpi.avgDurationMs)}`,
                p95DeltaText ? `较上周期 ${p95DeltaText}` : null,
            ].filter(Boolean).join(' · ');

    return (
        <div
            className={`wb-home-page wb-dash-root animate-enter${isRefreshing ? ' is-refreshing' : ''}`}
            aria-busy={isRefreshing}
        >
            {/* 头部：仅保留项目组标题、分支切换与时间范围选择（按约定不放“新建 SQL 查询 / 进入离线开发”按钮） */}
            <header className="wb-dash-header">
                <div className="wb-dash-title-group">
                    <h1 className="wb-page-title">{dashboard.groupName}</h1>
                    <p className="wb-dash-subtitle">项目组运行与资产总览</p>
                </div>

                <div className="wb-dash-controls">
                    {branchOptions.length === 1 ? (
                        <span className="wb-branch-chip" title="当前统计分支">
                            <GitBranch size={13} aria-hidden="true" />
                            <span>{branchOptions[0]}</span>
                        </span>
                    ) : branchOptions.length >= 2 && branchOptions.length <= 3 ? (
                        <div className="wb-dash-seg-group" role="group" aria-label="分支切换">
                            {branchOptions.map((branch) => {
                                const isActive = branch === dashboard.selectedBranch;
                                return (
                                    <button
                                        key={branch}
                                        type="button"
                                        aria-pressed={isActive}
                                        className={`wb-dash-seg-btn is-mono${isActive ? ' is-active' : ''}`}
                                        onClick={() => onBranchChange(branch)}
                                    >
                                        {branch}
                                    </button>
                                );
                            })}
                        </div>
                    ) : branchOptions.length > 3 ? (
                        <Select
                            value={dashboard.selectedBranch ?? branchOptions[0]}
                            onValueChange={(value) => {
                                if (typeof value === 'string' && value.length > 0) {
                                    onBranchChange(value);
                                }
                            }}
                        >
                            <SelectTrigger size="sm" className="wb-dash-branch-select" aria-label="分支切换">
                                <GitBranch size={13} aria-hidden="true" />
                                <SelectValue />
                            </SelectTrigger>
                            <SelectContent>
                                {branchOptions.map((branch) => (
                                    <SelectItem key={branch} value={branch}>
                                        {branch}
                                    </SelectItem>
                                ))}
                            </SelectContent>
                        </Select>
                    ) : null}

                    <div className="wb-dash-seg-group" role="group" aria-label="统计周期">
                        {RANGE_OPTIONS.map((option) => {
                            const isActive = dashboard.range === option.value;
                            return (
                                <button
                                    key={option.value}
                                    type="button"
                                    aria-pressed={isActive}
                                    className={`wb-dash-seg-btn${isActive ? ' is-active' : ''}`}
                                    onClick={() => onRangeChange(option.value)}
                                >
                                    {option.label}
                                </button>
                            );
                        })}
                    </div>
                </div>
            </header>

            {/* 第 1 层：4 格 KPI 摘要条 */}
            <section className="wb-dash-panel wb-dash-kpi-strip" aria-label="核心运行指标">
                <div className="wb-dash-kpi-grid">
                    <div className="wb-dash-kpi-cell">
                        <div className="wb-dash-kpi-main">
                            <span className="wb-dash-kpi-label">任务成功率</span>
                            <div className="wb-dash-kpi-value">
                                {opsHealthy && kpi.successRate != null ? `${kpi.successRate.toFixed(1)}%` : '—'}
                            </div>
                            <div className="wb-dash-kpi-sub">{rateSubText}</div>
                        </div>
                        {opsHealthy ? (
                            <KpiSparkline
                                values={kpi.rateSparkline}
                                color="var(--viz-series-1)"
                                label="任务成功率迷你趋势"
                            />
                        ) : null}
                    </div>

                    <div className="wb-dash-kpi-cell">
                        <div className="wb-dash-kpi-main">
                            <span className="wb-dash-kpi-label">累计执行次数</span>
                            <div className="wb-dash-kpi-value">
                                {opsHealthy ? formatCount(kpi.totalExecutions) : '—'}
                            </div>
                            <div className="wb-dash-kpi-sub">{execSubText}</div>
                        </div>
                        {opsHealthy ? (
                            <KpiSparkline
                                values={kpi.execSparkline}
                                color="var(--viz-series-2)"
                                label="累计执行次数迷你趋势"
                            />
                        ) : null}
                    </div>

                    <div className="wb-dash-kpi-cell">
                        <div className="wb-dash-kpi-main">
                            <span className="wb-dash-kpi-label">任务 P95 耗时</span>
                            <div className="wb-dash-kpi-value">
                                {opsHealthy && kpi.p95DurationMs != null
                                    ? formatExecutionDuration(kpi.p95DurationMs)
                                    : '—'}
                            </div>
                            <div className="wb-dash-kpi-sub">{p95SubText}</div>
                        </div>
                        {opsHealthy ? (
                            <KpiSparkline
                                values={kpi.p95Sparkline}
                                color="var(--viz-series-3)"
                                label="任务 P95 耗时迷你趋势"
                            />
                        ) : null}
                    </div>

                    <div className="wb-dash-kpi-cell">
                        <div className="wb-dash-kpi-main">
                            <span className="wb-dash-kpi-label">活跃数据源 / 调度任务</span>
                            <div className="wb-dash-kpi-value">
                                {formatCount(kpi.enabledDataSourceCount)} / {formatCount(kpi.scheduledFlowCount)}
                            </div>
                            <div className="wb-dash-kpi-sub">已启用数据源 · 已配置定时调度</div>
                        </div>
                    </div>
                </div>
            </section>

            {/* 第 2 层：任务运行趋势（64%） + 任务调度分布（36%） */}
            <div className="wb-dash-mid-grid">
                <ExecutionTrendPanel
                    range={dashboard.range}
                    selectedBranch={dashboard.selectedBranch}
                    branchSynced={dashboard.branchSynced}
                    operationsAvailable={dashboard.operationsAvailable}
                    operationsErrorMessage={dashboard.operationsErrorMessage}
                    dailyTrend={dashboard.dailyTrend}
                    primarySyncedBranch={primarySyncedBranch}
                    onSelectBranch={(branch) => onBranchChange(branch)}
                    onRetry={onRefresh}
                />

                <ScheduleDistributionPanel distribution={dashboard.scheduleDistribution} />
            </div>

            {/* 第 3 层：任务耗时排行 P95（50%） + 数据源使用热度（50%） */}
            <div className={`wb-dash-bot-grid${dashboard.datasourceUsage == null ? ' is-single' : ''}`}>
                <DurationRankingPanel
                    selectedBranch={dashboard.selectedBranch}
                    branchSynced={dashboard.branchSynced}
                    operationsAvailable={dashboard.operationsAvailable}
                    durationRanking={dashboard.durationRanking}
                />

                {dashboard.datasourceUsage ? (
                    <DataSourceUsagePanel datasourceUsage={dashboard.datasourceUsage} />
                ) : null}
            </div>
        </div>
    );
}

export default WorkspaceHome;
