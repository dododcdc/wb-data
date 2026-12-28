import { useEffect, useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
    AlertCircle,
    CalendarClock,
    Code2,
    Database,
    ExternalLink,
    GitFork,
    KeyRound,
    Layers,
    LoaderCircle,
    Search,
    ShieldCheck,
    Table2,
} from 'lucide-react';
import { useNavigate } from 'react-router-dom';

import {
    getCatalogTableDetail,
    type CatalogFlowRef,
    type CatalogLineageNode,
    type CatalogTableSummary,
} from '../../api/catalog';
import { getQualityStatusMeta } from '../../api/quality';
import { formatBackfillTime, formatSchedulePeriodBadge } from '../../components/backfill/backfillMeta';
import { QualityResultsTable } from '../../components/quality/QualityResultsTable';
import { Button } from '../../components/ui/button';
import {
    Dialog,
    DialogBody,
    DialogContent,
    DialogDescription,
    DialogHeader,
    DialogTitle,
} from '../../components/ui/dialog';
import { StatusPill } from '../../components/ui/list/StatusPill';
import { getErrorMessage } from '../../utils/error';
import { CatalogLineageGraph } from './CatalogLineageGraph';

interface CatalogTableDetailDialogProps {
    groupId: number;
    branch?: string;
    target: Pick<CatalogTableSummary, 'dataSourceId' | 'database' | 'table' | 'dataSourceName' | 'dataSourceType'> | null;
    canUseQuery: boolean;
    canOperateBackfill: boolean;
    onClose: () => void;
    onSwitchTarget: (node: CatalogLineageNode) => void;
    onOpenBackfill: (branch: string, flowIds: string[]) => void;
}

type DetailTab = 'lineage' | 'tasks' | 'schema' | 'quality';

function formatNodeKindLabel(kind: string): string {
    switch ((kind || '').toUpperCase()) {
        case 'MYSQL':
            return 'MySQL';
        case 'POSTGRESQL':
            return 'PostgreSQL';
        case 'CLICKHOUSE':
            return 'ClickHouse';
        case 'HIVE_SQL':
            return 'HiveSQL';
        case 'TRANSFER':
            return '数据传输';
        case 'DATA_QUALITY':
            return '质量校验';
        case 'SHELL':
            return 'Shell';
        default:
            return 'SQL';
    }
}

function FlowRefSection({
    title,
    emptyText,
    items,
    onOpenFlow,
}: {
    title: string;
    emptyText: string;
    items: CatalogFlowRef[];
    onOpenFlow: (flowPath: string) => void;
}) {
    return (
        <div className="cat-task-group">
            <div className="cat-task-group__head">
                <span>{title}</span>
                <span className="cat-task-group__count">{items.length}</span>
            </div>
            {items.length === 0 ? (
                <div className="cat-muted-empty">{emptyText}</div>
            ) : (
                <div className="cat-task-list">
                    {items.map((item) => (
                        <div key={`${item.flowPath}:${item.taskId}`} className="cat-task-row">
                            <div className="cat-task-row__main">
                                <button
                                    type="button"
                                    className="cat-task-row__link"
                                    onClick={() => onOpenFlow(item.flowPath)}
                                >
                                    <span>{item.flowId}</span>
                                    <ExternalLink size={12} />
                                </button>
                                <span className="cat-task-row__node">节点 {item.taskId} · {formatNodeKindLabel(item.nodeKind)}</span>
                            </div>
                            <div className="cat-task-row__meta">
                                {item.hasSchedule ? (
                                    <span className={`cat-sched-badge ${item.scheduleEnabled ? 'is-on' : ''}`}>
                                        {formatSchedulePeriodBadge(item.schedulePeriod)}
                                        {item.scheduleEnabled ? '' : ' · 已暂停'}
                                    </span>
                                ) : (
                                    <span className="cat-sched-badge">未配置调度</span>
                                )}
                                {item.ownerName ? <span className="cat-task-row__owner">{item.ownerName}</span> : null}
                            </div>
                        </div>
                    ))}
                </div>
            )}
        </div>
    );
}

export function CatalogTableDetailDialog({
    groupId,
    branch,
    target,
    canUseQuery,
    canOperateBackfill,
    onClose,
    onSwitchTarget,
    onOpenBackfill,
}: CatalogTableDetailDialogProps) {
    const navigate = useNavigate();
    const [activeTab, setActiveTab] = useState<DetailTab>('lineage');
    const [showDdl, setShowDdl] = useState(false);

    const targetIdentity = target ? `${target.dataSourceId}:${target.database}:${target.table}` : '';
    useEffect(() => {
        setActiveTab('lineage');
        setShowDdl(false);
    }, [targetIdentity]);

    const detailQuery = useQuery({
        queryKey: ['catalog-table-detail', groupId, branch ?? '', target?.dataSourceId, target?.database ?? '', target?.table ?? ''],
        queryFn: () => getCatalogTableDetail(groupId, {
            branch: branch || undefined,
            dataSourceId: target!.dataSourceId,
            database: target?.database || undefined,
            table: target!.table,
        }),
        enabled: Boolean(target),
    });

    const detail = detailQuery.data ?? null;
    const summary = detail?.summary ?? null;

    const scheduledBackfillFlowIds = useMemo(() => {
        if (!detail) return [];
        const ids = new Set<string>();
        for (const item of detail.producers) {
            if (item.hasSchedule) ids.add(item.flowId);
        }
        if (ids.size === 0) {
            for (const item of detail.consumers) {
                if (item.hasSchedule) ids.add(item.flowId);
            }
        }
        return Array.from(ids);
    }, [detail]);

    const handleOpenFlow = (flowPath: string) => {
        const params = new URLSearchParams();
        params.set('flowPath', flowPath);
        if (detail?.branch) {
            params.set('branch', detail.branch);
        }
        window.open(`/offline?${params.toString()}`, '_blank', 'noopener,noreferrer');
    };

    const handleOpenQuery = () => {
        if (!target) return;
        onClose();
        navigate('/query');
    };

    const fullTableName = target ? (target.database ? `${target.database}.${target.table}` : target.table) : '';
    const qMeta = summary?.latestQualityStatus ? getQualityStatusMeta(summary.latestQualityStatus) : null;

    return (
        <Dialog open={Boolean(target)} onOpenChange={(open) => { if (!open) onClose(); }}>
            <DialogContent className="cat-detail-dialog">
                <DialogHeader>
                    <div className="cat-detail-head">
                        <div className="cat-detail-head__title">
                            <DialogTitle className="cat-detail-mono">{fullTableName}</DialogTitle>
                            {qMeta ? <StatusPill tone={qMeta.tone}>{qMeta.label}</StatusPill> : null}
                        </div>
                        <div className="cat-detail-head__actions">
                            {canUseQuery ? (
                                <Button type="button" variant="outline" size="sm" onClick={handleOpenQuery}>
                                    <Search size={13} />
                                    自助查询
                                </Button>
                            ) : null}
                            {canOperateBackfill && scheduledBackfillFlowIds.length > 0 && detail ? (
                                <Button
                                    type="button"
                                    variant="default"
                                    size="sm"
                                    onClick={() => {
                                        onClose();
                                        onOpenBackfill(detail.branch, scheduledBackfillFlowIds);
                                    }}
                                >
                                    <CalendarClock size={13} />
                                    发起影响面补数
                                </Button>
                            ) : null}
                        </div>
                    </div>
                    <DialogDescription className="cat-detail-sub">
                        <span className="cat-detail-sub__item">
                            <Database size={12} />
                            {target?.dataSourceName} ({target?.dataSourceType})
                        </span>
                        {detail ? (
                            <span className="cat-detail-sub__item">分支 {detail.branch}</span>
                        ) : null}
                        {summary?.ownerName ? (
                            <span className="cat-detail-sub__item">负责人 {summary.ownerName}</span>
                        ) : null}
                    </DialogDescription>
                </DialogHeader>

                <div className="cat-detail-tabs" role="tablist" aria-label="数据表详情视图">
                    <button
                        type="button"
                        id="cat-tab-lineage"
                        role="tab"
                        aria-selected={activeTab === 'lineage'}
                        aria-controls="cat-panel-lineage"
                        className={`cat-detail-tab ${activeTab === 'lineage' ? 'is-active' : ''}`}
                        onClick={() => setActiveTab('lineage')}
                    >
                        <GitFork size={13} />
                        表级血缘
                        {detail ? (
                            <span className="cat-tab-badge">
                                {detail.lineageNodes.filter((node) => !node.center).length}
                            </span>
                        ) : null}
                    </button>
                    <button
                        type="button"
                        id="cat-tab-tasks"
                        role="tab"
                        aria-selected={activeTab === 'tasks'}
                        aria-controls="cat-panel-tasks"
                        className={`cat-detail-tab ${activeTab === 'tasks' ? 'is-active' : ''}`}
                        onClick={() => setActiveTab('tasks')}
                    >
                        <Layers size={13} />
                        关联节点
                        {detail ? (
                            <span className="cat-tab-badge">
                                {detail.producers.length + detail.consumers.length + detail.qualityTasks.length}
                            </span>
                        ) : null}
                    </button>
                    <button
                        type="button"
                        id="cat-tab-schema"
                        role="tab"
                        aria-selected={activeTab === 'schema'}
                        aria-controls="cat-panel-schema"
                        className={`cat-detail-tab ${activeTab === 'schema' ? 'is-active' : ''}`}
                        onClick={() => setActiveTab('schema')}
                    >
                        <Table2 size={13} />
                        表结构与 DDL
                        {detail ? <span className="cat-tab-badge">{detail.columns.length}</span> : null}
                    </button>
                    <button
                        type="button"
                        id="cat-tab-quality"
                        role="tab"
                        aria-selected={activeTab === 'quality'}
                        aria-controls="cat-panel-quality"
                        className={`cat-detail-tab ${activeTab === 'quality' ? 'is-active' : ''}`}
                        onClick={() => setActiveTab('quality')}
                    >
                        <ShieldCheck size={13} />
                        质量记录
                        {detail ? <span className="cat-tab-badge">{detail.recentQualityLogs.length}</span> : null}
                    </button>
                </div>

                <DialogBody className="cat-detail-body">
                    {detailQuery.isLoading ? (
                        <div className="cat-loading-state">
                            <LoaderCircle size={18} className="animate-spin" />
                            <span>正在加载血缘与表结构信息...</span>
                        </div>
                    ) : detailQuery.isError ? (
                        <div className="cat-error-banner">
                            <AlertCircle size={15} />
                            <span>{getErrorMessage(detailQuery.error, '加载数据表详情失败')}</span>
                        </div>
                    ) : detail ? (
                        <>
                            {activeTab === 'lineage' ? (
                                <div id="cat-panel-lineage" role="tabpanel" aria-labelledby="cat-tab-lineage">
                                    <CatalogLineageGraph
                                        nodes={detail.lineageNodes}
                                        edges={detail.lineageEdges}
                                        directUpstreamCount={detail.summary.upstreamTableCount}
                                        directDownstreamCount={detail.summary.downstreamTableCount}
                                        onSelectTable={onSwitchTarget}
                                    />
                                </div>
                            ) : null}

                            {activeTab === 'tasks' ? (
                                <div id="cat-panel-tasks" role="tabpanel" aria-labelledby="cat-tab-tasks" className="cat-tasks-stack">
                                    <FlowRefSection
                                        title="产出节点（写入该表）"
                                        emptyText="暂无离线节点直接写入该表（可能为外部业务源表）"
                                        items={detail.producers}
                                        onOpenFlow={handleOpenFlow}
                                    />
                                    <FlowRefSection
                                        title="下游消费节点（读取该表）"
                                        emptyText="暂无离线节点读取该表"
                                        items={detail.consumers}
                                        onOpenFlow={handleOpenFlow}
                                    />
                                    <FlowRefSection
                                        title="数据质量校验节点"
                                        emptyText="尚未配置针对该表的质量校验节点"
                                        items={detail.qualityTasks}
                                        onOpenFlow={handleOpenFlow}
                                    />
                                </div>
                            ) : null}

                            {activeTab === 'schema' ? (
                                <div id="cat-panel-schema" role="tabpanel" aria-labelledby="cat-tab-schema" className="cat-schema-pane">
                                    {detail.metadataError ? (
                                        <div className="cat-warn-banner">
                                            <AlertCircle size={14} />
                                            <span>{detail.metadataError}</span>
                                        </div>
                                    ) : null}

                                    {detail.ddl ? (
                                        <div className="cat-ddl-bar">
                                            <button
                                                type="button"
                                                className="cat-ddl-toggle"
                                                onClick={() => setShowDdl((v) => !v)}
                                            >
                                                <Code2 size={13} />
                                                {showDdl ? '收起建表 DDL' : '查看建表 DDL'}
                                            </button>
                                        </div>
                                    ) : null}

                                    {showDdl && detail.ddl ? (
                                        <pre className="cat-ddl-box">{detail.ddl}</pre>
                                    ) : null}

                                    {detail.columns.length > 0 ? (
                                        <div className="cat-col-table-wrap">
                                            <table className="cat-col-table">
                                                <thead>
                                                    <tr>
                                                        <th>字段名</th>
                                                        <th>类型</th>
                                                        <th>可空</th>
                                                        <th>注释</th>
                                                    </tr>
                                                </thead>
                                                <tbody>
                                                    {detail.columns.map((col) => (
                                                        <tr key={col.name}>
                                                            <td className="cat-col-name">
                                                                {col.primaryKey ? (
                                                                    <KeyRound size={12} className="cat-pk-icon" aria-label="主键" />
                                                                ) : null}
                                                                <span>{col.name}</span>
                                                            </td>
                                                            <td className="cat-mono">
                                                                {col.type}{col.size > 0 ? `(${col.size})` : ''}
                                                            </td>
                                                            <td>{col.nullable ? '是' : '否'}</td>
                                                            <td className="cat-col-remark">{col.remarks || '—'}</td>
                                                        </tr>
                                                    ))}
                                                </tbody>
                                            </table>
                                        </div>
                                    ) : !detail.metadataError ? (
                                        <div className="cat-empty-box">未探测到字段信息。</div>
                                    ) : null}
                                </div>
                            ) : null}

                            {activeTab === 'quality' ? (
                                <div id="cat-panel-quality" role="tabpanel" aria-labelledby="cat-tab-quality" className="cat-quality-pane">
                                    {detail.recentQualityLogs.length === 0 ? (
                                        <div className="cat-empty-box">
                                            该表暂无正式运维执行的数据质量校验记录。
                                        </div>
                                    ) : (
                                        detail.recentQualityLogs.map((run) => {
                                            const meta = getQualityStatusMeta(run.overallStatus);
                                            return (
                                                <div key={run.id ?? `${run.executionId}-${run.taskId}`} className="cat-qlog-card">
                                                    <div className="cat-qlog-card__head">
                                                        <div className="cat-qlog-card__title">
                                                            <StatusPill tone={meta.tone}>{meta.label}</StatusPill>
                                                            <strong>{run.flowId} / {run.taskId}</strong>
                                                            <span className="cat-qlog-card__time">
                                                                {formatBackfillTime(run.createdAt)} · {run.durationMs} ms
                                                            </span>
                                                        </div>
                                                        {run.executionId ? (
                                                            <button
                                                                type="button"
                                                                className="cat-task-row__link"
                                                                onClick={() => window.open(
                                                                    `/operations/instances?execution=${encodeURIComponent(run.executionId!)}`,
                                                                    '_blank',
                                                                    'noopener,noreferrer',
                                                                )}
                                                            >
                                                                查看实例
                                                                <ExternalLink size={12} />
                                                            </button>
                                                        ) : null}
                                                    </div>
                                                    <QualityResultsTable run={run} />
                                                </div>
                                            );
                                        })
                                    )}
                                </div>
                            ) : null}
                        </>
                    ) : null}
                </DialogBody>
            </DialogContent>
        </Dialog>
    );
}
