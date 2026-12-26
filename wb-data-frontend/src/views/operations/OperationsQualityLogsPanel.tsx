import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
    AlertTriangle,
    CheckCircle2,
    ChevronDown,
    ChevronRight,
    ExternalLink,
    Eye,
    RefreshCw,
    Search,
    ShieldAlert,
} from 'lucide-react';

import {
    getQualityStatusMeta,
    listQualityCheckLogs,
    type QualityCheckRunResponse,
} from '../../api/quality';
import { SimpleSelect } from '../../components/SimpleSelect';
import { Button } from '../../components/ui/button';
import {
    Dialog,
    DialogBody,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '../../components/ui/dialog';
import { DataList, type DataListColumn } from '../../components/ui/list/DataList';
import { ListPagination } from '../../components/ui/list/ListPagination';
import { RowActions, type RowActionItem } from '../../components/ui/list/RowActions';
import { StatusPill } from '../../components/ui/list/StatusPill';
import { getErrorMessage } from '../../utils/error';
import { formatBackfillTime } from './backfillMeta';
import './OperationsQualityLogsPanel.css';

interface OperationsQualityLogsPanelProps {
    groupId: number;
    onOpenExecution: (executionId: string) => void;
}

const ALL_STATUS = '__all__';

export function QualityResultsTable({ run }: { run: QualityCheckRunResponse }) {
    const [expandedSql, setExpandedSql] = useState<Record<string, boolean>>({});
    return (
        <div className="ops-dq-results-wrap">
            <table className="ops-dq-results-table">
                <thead>
                    <tr>
                        <th>规则</th>
                        <th>级别</th>
                        <th>实际值</th>
                        <th>期望条件</th>
                        <th>结果</th>
                        <th>耗时</th>
                    </tr>
                </thead>
                <tbody>
                    {run.results.map((r) => {
                        const badge = r.status === 'PASSED'
                            ? { label: '通过', tone: 'success' as const }
                            : r.status === 'WARNED'
                                ? { label: '弱规则告警', tone: 'warning' as const }
                                : r.status === 'BLOCKED'
                                    ? { label: '强规则阻断', tone: 'danger' as const }
                                    : { label: '执行异常', tone: 'danger' as const };
                        const openSql = Boolean(expandedSql[r.ruleId]);
                        return (
                            <tr key={r.ruleId}>
                                <td>
                                    <div className="ops-dq-rule-name">{r.ruleName}</div>
                                    {r.errorMessage ? <div className="ops-dq-rule-err">{r.errorMessage}</div> : null}
                                    {r.executedSql ? (
                                        <button
                                            type="button"
                                            className="ops-dq-sql-btn"
                                            onClick={() => setExpandedSql((prev) => ({ ...prev, [r.ruleId]: !prev[r.ruleId] }))}
                                        >
                                            {openSql ? <ChevronDown size={11} /> : <ChevronRight size={11} />}
                                            {openSql ? '收起 SQL' : '查看 SQL'}
                                        </button>
                                    ) : null}
                                    {openSql && r.executedSql ? (
                                        <pre className="ops-dq-sql-box">{r.executedSql}</pre>
                                    ) : null}
                                </td>
                                <td>
                                    <span className={`ops-dq-sev-pill is-${String(r.severity).toLowerCase()}`}>
                                        {r.severity === 'BLOCK' ? '强规则' : '弱规则'}
                                    </span>
                                </td>
                                <td className="ops-dq-mono">
                                    {r.actualValue == null ? '—' : `${r.actualValue}${r.ruleType === 'NULL_RATE' ? '%' : ''}`}
                                </td>
                                <td className="ops-dq-mono">{r.expectedText || '—'}</td>
                                <td>
                                    <StatusPill tone={badge.tone}>{badge.label}</StatusPill>
                                </td>
                                <td className="ops-dq-mono">{r.durationMs} ms</td>
                            </tr>
                        );
                    })}
                </tbody>
            </table>
        </div>
    );
}

export function OperationsQualityLogsPanel({
    groupId,
    onOpenExecution,
}: OperationsQualityLogsPanelProps) {
    const [keyword, setKeyword] = useState('');
    const [statusFilter, setStatusFilter] = useState(ALL_STATUS);
    const [page, setPage] = useState(1);
    const [pageSize, setPageSize] = useState(20);
    const [detailRun, setDetailRun] = useState<QualityCheckRunResponse | null>(null);

    const logsQuery = useQuery({
        queryKey: ['quality-check-logs', groupId, statusFilter, keyword.trim(), page, pageSize],
        queryFn: () => listQualityCheckLogs(groupId, {
            status: statusFilter === ALL_STATUS ? undefined : statusFilter,
            keyword: keyword.trim() || undefined,
            page,
            pageSize,
        }),
    });

    const records = logsQuery.data?.records ?? [];
    const total = logsQuery.data?.total ?? 0;
    const hasFilter = statusFilter !== ALL_STATUS || Boolean(keyword.trim());

    const columns: DataListColumn<QualityCheckRunResponse>[] = useMemo(() => [
        {
            key: 'flow',
            header: '任务 / 质量节点',
            primary: true,
            cell: (row) => (
                <div>
                    <button
                        type="button"
                        className="ops-dq-name-btn"
                        onClick={() => setDetailRun(row)}
                    >
                        {row.flowId}
                    </button>
                    <div className="ops-dq-sub">
                        节点 <span className="ops-dq-mono">{row.taskId}</span>
                        {row.alertSent ? ' · 已发送弱规则告警' : ''}
                    </div>
                </div>
            ),
        },
        {
            key: 'target',
            header: '数据源 / 目标表',
            cell: (row) => (
                <div>
                    <div>{row.dataSourceName || `#${row.dataSourceId}`}</div>
                    <div className="ops-dq-sub ops-dq-mono">
                        {row.table
                            ? (row.database ? `${row.database}.${row.table}` : row.table)
                            : '自定义 SQL 断言'}
                        {row.whereClause ? ` · ${row.whereClause}` : ''}
                    </div>
                </div>
            ),
        },
        {
            key: 'counts',
            header: '规则汇总',
            cell: (row) => (
                <div className="ops-dq-counts">
                    <span>通过 {row.passedRules}/{row.totalRules}</span>
                    {row.warnedRules > 0 ? <span className="is-warn">告警 {row.warnedRules}</span> : null}
                    {row.blockedRules > 0 ? <span className="is-block">阻断 {row.blockedRules}</span> : null}
                </div>
            ),
        },
        {
            key: 'status',
            header: '校验结果',
            cell: (row) => {
                const meta = getQualityStatusMeta(row.overallStatus);
                return <StatusPill tone={meta.tone}>{meta.label}</StatusPill>;
            },
        },
        {
            key: 'time',
            header: '校验时间 / 耗时',
            cell: (row) => (
                <div>
                    <div>{formatBackfillTime(row.createdAt)}</div>
                    <div className="ops-dq-sub ops-dq-mono">{row.durationMs} ms</div>
                </div>
            ),
        },
        {
            key: 'actions',
            header: '操作',
            align: 'right',
            cell: (row) => {
                const items: RowActionItem[] = [
                    {
                        key: 'detail',
                        label: '规则明细',
                        icon: Eye,
                        onClick: () => setDetailRun(row),
                    },
                ];
                if (row.executionId) {
                    items.push({
                        key: 'exec',
                        label: '执行详情',
                        icon: ExternalLink,
                        onClick: () => onOpenExecution(row.executionId!),
                    });
                }
                return <RowActions items={items} maxVisible={2} menuLabel={`${row.flowId}质量记录操作`} />;
            },
        },
    ], [onOpenExecution]);

    const listState = logsQuery.isLoading
        ? 'loading'
        : logsQuery.error
            ? 'error'
            : records.length === 0
                ? (hasFilter ? 'filtered-empty' : 'empty')
                : 'ready';

    return (
        <div className="ops-dq-panel">
            <div className="ops-dq-toolbar">
                <div className="ops-dq-search">
                    <Search size={14} />
                    <input
                        aria-label="搜索质量校验记录"
                        placeholder="搜索任务、节点名或目标表..."
                        value={keyword}
                        onChange={(e) => {
                            setKeyword(e.target.value);
                            setPage(1);
                        }}
                    />
                </div>
                <SimpleSelect
                    id="quality-log-status-filter"
                    ariaLabel="按校验结果筛选"
                    value={statusFilter}
                    className="ops-dq-select"
                    options={[
                        { value: ALL_STATUS, label: '全部结果' },
                        { value: 'BLOCKED', label: '阻断失败' },
                        { value: 'WARNED', label: '告警放行' },
                        { value: 'PASSED', label: '全部通过' },
                    ]}
                    onChange={(val) => {
                        setStatusFilter(val);
                        setPage(1);
                    }}
                />
                {hasFilter ? (
                    <Button
                        type="button"
                        variant="ghost"
                        size="sm"
                        onClick={() => {
                            setKeyword('');
                            setStatusFilter(ALL_STATUS);
                            setPage(1);
                        }}
                    >
                        重置
                    </Button>
                ) : null}
                <div className="ops-dq-toolbar__spacer">
                    <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        onClick={() => void logsQuery.refetch()}
                        disabled={logsQuery.isFetching}
                    >
                        <RefreshCw size={14} />
                        刷新
                    </Button>
                </div>
            </div>

            <div className="ops-dq-table-wrap">
                <DataList<QualityCheckRunResponse>
                    rows={records}
                    columns={columns}
                    rowKey={(row) => String(row.id ?? `${row.executionId}-${row.taskId}`)}
                    ariaLabel="数据质量校验记录"
                    state={listState}
                    errorMessage={logsQuery.error ? getErrorMessage(logsQuery.error, '加载质量校验记录失败') : undefined}
                    errorAction={(
                        <Button type="button" variant="outline" size="sm" onClick={() => void logsQuery.refetch()}>
                            重试
                        </Button>
                    )}
                    emptyTitle="暂无数据质量校验记录"
                    emptyDescription="在离线开发画布中拖入「质量校验」节点并运行任务后，每次校验明细与告警结果将在此留档。"
                />
                {total > 0 ? (
                    <ListPagination
                        total={total}
                        currentPage={page}
                        pageSize={pageSize}
                        isFetching={logsQuery.isFetching}
                        onPageChange={setPage}
                        onPageSizeChange={(next) => {
                            setPageSize(next);
                            setPage(1);
                        }}
                        pageSizeOptions={[20, 50, 100]}
                        selectId="quality-log-page-size"
                        ariaLabel="质量校验记录分页"
                    />
                ) : null}
            </div>

            <Dialog open={detailRun != null} onOpenChange={(open) => { if (!open) setDetailRun(null); }}>
                <DialogContent style={{ maxWidth: '820px' }}>
                    {detailRun ? (
                        <>
                            <DialogHeader>
                                <DialogTitle style={{ display: 'inline-flex', alignItems: 'center', gap: 8 }}>
                                    {detailRun.overallStatus === 'PASSED' ? (
                                        <CheckCircle2 size={17} style={{ color: '#16a34a' }} />
                                    ) : detailRun.overallStatus === 'WARNED' ? (
                                        <AlertTriangle size={17} style={{ color: '#d97706' }} />
                                    ) : (
                                        <ShieldAlert size={17} style={{ color: 'var(--color-error)' }} />
                                    )}
                                    <span>{detailRun.flowId} · {detailRun.taskId}</span>
                                </DialogTitle>
                                <DialogDescription>
                                    数据源：{detailRun.dataSourceName || `#${detailRun.dataSourceId}`}
                                    {detailRun.table ? ` · 目标表：${detailRun.database ? `${detailRun.database}.${detailRun.table}` : detailRun.table}` : ''}
                                    {detailRun.whereClause ? ` · 过滤：${detailRun.whereClause}` : ''}
                                </DialogDescription>
                            </DialogHeader>
                            <DialogBody>
                                <QualityResultsTable run={detailRun} />
                            </DialogBody>
                            <DialogFooter>
                                {detailRun.executionId ? (
                                    <Button
                                        type="button"
                                        variant="outline"
                                        onClick={() => {
                                            const execId = detailRun.executionId!;
                                            setDetailRun(null);
                                            onOpenExecution(execId);
                                        }}
                                    >
                                        <ExternalLink size={14} />
                                        打开执行详情
                                    </Button>
                                ) : null}
                                <Button type="button" onClick={() => setDetailRun(null)}>
                                    关闭
                                </Button>
                            </DialogFooter>
                        </>
                    ) : null}
                </DialogContent>
            </Dialog>
        </div>
    );
}
