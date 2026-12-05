import { useMemo, useState } from 'react';
import { Database } from 'lucide-react';
import { Link } from 'react-router-dom';
import type { DashboardDataSourceUsageSummary } from '../../api/workspace';
import {
    dataSourceTypeLabel,
    formatCount,
    formatDataSourceBreakdown,
} from './dashboardUtils';

interface DataSourceUsagePanelProps {
    datasourceUsage: DashboardDataSourceUsageSummary;
}

type ViewMode = 'chart' | 'table';

export function DataSourceUsagePanel({ datasourceUsage }: DataSourceUsagePanelProps) {
    const [viewMode, setViewMode] = useState<ViewMode>('chart');

    const topItems = useMemo(() => datasourceUsage.topItems.slice(0, 6), [datasourceUsage.topItems]);

    const maxUsage = useMemo(() => {
        const peak = topItems.reduce((acc, item) => Math.max(acc, item.totalUsage), 0);
        return Math.max(1, peak);
    }, [topItems]);

    const breakdownText = datasourceUsage.byType.length > 0
        ? ` · ${formatDataSourceBreakdown(datasourceUsage.byType)}`
        : '';

    return (
        <section className="wb-dash-panel" aria-label="数据源使用热度">
            <div className="wb-dash-panel-head">
                <div className="wb-dash-panel-head-left">
                    <h2 className="wb-dash-panel-title">数据源使用热度</h2>
                    <div className="wb-dash-legend" aria-label="图例">
                        <span className="wb-dash-legend-item">
                            <span className="wb-dash-swatch" style={{ background: 'var(--viz-series-1)' }} aria-hidden="true" />
                            <span>离线任务引用</span>
                        </span>
                        <span className="wb-dash-legend-item">
                            <span className="wb-dash-swatch" style={{ background: 'var(--viz-series-2)' }} aria-hidden="true" />
                            <span>自助查询次数</span>
                        </span>
                    </div>
                </div>

                {topItems.length > 0 ? (
                    <div className="wb-dash-view-switch" role="tablist" aria-label="数据源热度视图切换">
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

            <div className="wb-dash-panel-body-wrap">
                {topItems.length === 0 ? (
                    <div className="wb-dash-state-box">
                        <Database size={22} aria-hidden="true" />
                        <div className="wb-dash-state-title">暂无数据源引用或查询记录</div>
                        <p className="wb-dash-state-desc">
                            在离线流程中使用数据源或执行自助 SQL 查询后，将在此统计热度分布。
                        </p>
                    </div>
                ) : viewMode === 'chart' ? (
                    <div className="wb-dash-ds-list">
                        {topItems.map((item) => {
                            const offlinePct = item.offlineRefCount > 0
                                ? Math.max(2.5, (item.offlineRefCount / maxUsage) * 100)
                                : 0;
                            const queryPct = item.queryCount > 0
                                ? Math.max(2.5, (item.queryCount / maxUsage) * 100)
                                : 0;
                            const hasBoth = item.offlineRefCount > 0 && item.queryCount > 0;
                            return (
                                <div
                                    key={item.id}
                                    className="wb-dash-ds-row"
                                    title={`${item.name}（${dataSourceTypeLabel(item.type)}）· 离线引用 ${formatCount(item.offlineRefCount)} · 自助查询 ${formatCount(item.queryCount)}`}
                                >
                                    <div className="wb-dash-rank-meta">
                                        <span className="wb-dash-ds-label">
                                            <span className="wb-dash-rank-name">{item.name}</span>
                                            <span className="wb-dash-ds-type">{dataSourceTypeLabel(item.type)}</span>
                                        </span>
                                        <span className="wb-dash-rank-val is-mono">
                                            {formatCount(item.totalUsage)}
                                        </span>
                                    </div>
                                    <div className="wb-dash-ds-track">
                                        {item.offlineRefCount > 0 ? (
                                            <div
                                                className={`wb-dash-ds-seg is-offline${hasBoth ? '' : ' is-end'}`}
                                                style={{ width: `${Math.min(100, offlinePct)}%` }}
                                            />
                                        ) : null}
                                        {item.queryCount > 0 ? (
                                            <div
                                                className={`wb-dash-ds-seg is-query is-end${item.offlineRefCount === 0 ? ' is-start' : ''}`}
                                                style={{
                                                    width: `${Math.min(100 - (hasBoth ? Math.min(96, offlinePct) : 0), queryPct)}%`,
                                                }}
                                            />
                                        ) : null}
                                    </div>
                                </div>
                            );
                        })}
                    </div>
                ) : (
                    <div className="wb-dash-table-scroll">
                        <table className="wb-dash-table" aria-label="数据源使用热度数据表">
                            <thead>
                                <tr>
                                    <th>数据源</th>
                                    <th>类型</th>
                                    <th className="is-right">任务引用</th>
                                    <th className="is-right">自助查询</th>
                                    <th className="is-right">合计</th>
                                </tr>
                            </thead>
                            <tbody>
                                {topItems.map((item) => (
                                    <tr key={item.id}>
                                        <td className="is-mono">{item.name}</td>
                                        <td>{dataSourceTypeLabel(item.type)}</td>
                                        <td className="is-right is-mono">{formatCount(item.offlineRefCount)}</td>
                                        <td className="is-right is-mono">{formatCount(item.queryCount)}</td>
                                        <td className="is-right is-mono is-strong">{formatCount(item.totalUsage)}</td>
                                    </tr>
                                ))}
                            </tbody>
                        </table>
                    </div>
                )}

                <div className="wb-dash-panel-foot">
                    <span className="wb-dash-foot-readout">
                        共 {formatCount(datasourceUsage.enabledCount)} 个已启用数据源{breakdownText}
                    </span>
                    <Link className="wb-dash-foot-link" to="/datasources">
                        管理数据源 →
                    </Link>
                </div>
            </div>
        </section>
    );
}
