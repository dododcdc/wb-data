import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useMutation, useQuery } from '@tanstack/react-query';
import {
    AlertTriangle,
    GitBranch,
    GitFork,
    RefreshCw,
    Search,
    ShieldCheck,
    Table2,
} from 'lucide-react';
import { useNavigate } from 'react-router-dom';

import { createBackfillBatch } from '../../api/backfill';
import {
    listCatalogTables,
    type CatalogLineageNode,
    type CatalogTableSummary,
} from '../../api/catalog';
import { getDataSourcePage } from '../../api/datasource';
import { getGitSyncConfigs } from '../../api/gitSettings';
import { getQualityStatusMeta } from '../../api/quality';
import { CreateBackfillDialog, type BackfillCreatePreset } from '../../components/backfill/CreateBackfillDialog';
import { formatBackfillTime } from '../../components/backfill/backfillMeta';
import { SimpleSelect } from '../../components/SimpleSelect';
import { Button } from '../../components/ui/button';
import { DataList, type DataListColumn } from '../../components/ui/list/DataList';
import { ListPagination } from '../../components/ui/list/ListPagination';
import { RowActions, type RowActionItem } from '../../components/ui/list/RowActions';
import { StatusPill } from '../../components/ui/list/StatusPill';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';
import { useAuthStore } from '../../utils/auth';
import { getErrorMessage } from '../../utils/error';
import { getSelectedOfflineBranch } from '../../utils/offlineBranchStore';
import { CatalogTableDetailDialog } from './CatalogTableDetailDialog';
import './DataCatalogPage.css';

const ALL = '__all__';

const QUALITY_FILTER_OPTIONS = [
    { value: ALL, label: '全部质量状态' },
    { value: 'PASSED', label: '校验通过' },
    { value: 'WARNED', label: '告警放行' },
    { value: 'BLOCKED', label: '阻断失败' },
    { value: 'ERROR', label: '执行异常' },
    { value: 'NONE', label: '未配置校验' },
];

type SelectedTarget = Pick<
    CatalogTableSummary,
    'dataSourceId' | 'database' | 'table' | 'dataSourceName' | 'dataSourceType'
>;

export default function DataCatalogPage() {
    const navigate = useNavigate();
    const currentGroup = useAuthStore((s) => s.currentGroup);
    const permissions = useAuthStore((s) => s.permissions);
    const systemAdmin = useAuthStore((s) => s.systemAdmin);
    const groupId = currentGroup?.id ?? null;
    const canOperateBackfill = systemAdmin || permissions.includes('offline.execute');
    const canUseQuery = systemAdmin || permissions.includes('query.use');

    const { showSuccess, showError } = useOperationFeedback();

    const [keyword, setKeyword] = useState('');
    const [debouncedKeyword, setDebouncedKeyword] = useState('');
    const [selectedBranch, setSelectedBranch] = useState<string>(() => (
        groupId != null ? (getSelectedOfflineBranch(groupId) ?? '') : ''
    ));
    const [dataSourceFilter, setDataSourceFilter] = useState(ALL);
    const [qualityFilter, setQualityFilter] = useState(ALL);
    const [page, setPage] = useState(1);
    const [pageSize, setPageSize] = useState(20);
    const forceRefreshNextRef = useRef(false);

    const [selectedTarget, setSelectedTarget] = useState<SelectedTarget | null>(null);
    const [backfillPreset, setBackfillPreset] = useState<BackfillCreatePreset | null>(null);
    const [backfillOpen, setBackfillOpen] = useState(false);
    const [backfillError, setBackfillError] = useState('');

    useEffect(() => {
        const timer = window.setTimeout(() => {
            setDebouncedKeyword(keyword.trim());
        }, 250);
        return () => window.clearTimeout(timer);
    }, [keyword]);

    useEffect(() => {
        setKeyword('');
        setDebouncedKeyword('');
        setSelectedBranch(groupId != null ? (getSelectedOfflineBranch(groupId) ?? '') : '');
        setDataSourceFilter(ALL);
        setQualityFilter(ALL);
        setPage(1);
        setSelectedTarget(null);
        setBackfillOpen(false);
        setBackfillPreset(null);
        setBackfillError('');
    }, [groupId]);

    const dataSourcesQuery = useQuery({
        queryKey: ['catalog-datasources', groupId],
        queryFn: () => getDataSourcePage({ groupId: groupId!, page: 1, size: 200, status: 'ENABLED' }),
        enabled: groupId != null,
    });

    const syncConfigsQuery = useQuery({
        queryKey: ['catalog-backfill-sync-configs', groupId],
        queryFn: () => getGitSyncConfigs(groupId!, { includeBranches: false }),
        enabled: groupId != null && backfillOpen,
    });

    const catalogQuery = useQuery({
        queryKey: [
            'catalog-tables',
            groupId,
            selectedBranch,
            debouncedKeyword,
            dataSourceFilter,
            qualityFilter,
            page,
            pageSize,
        ],
        queryFn: () => {
            const shouldRefresh = forceRefreshNextRef.current;
            forceRefreshNextRef.current = false;
            return listCatalogTables(groupId!, {
                branch: selectedBranch || undefined,
                keyword: debouncedKeyword || undefined,
                dataSourceId: dataSourceFilter === ALL ? undefined : Number(dataSourceFilter),
                qualityStatus: qualityFilter === ALL ? undefined : qualityFilter,
                refresh: shouldRefresh,
                page,
                pageSize,
            });
        },
        enabled: groupId != null,
    });

    const createBackfillMutation = useMutation({
        mutationFn: (payload: Parameters<typeof createBackfillBatch>[1]) => createBackfillBatch(groupId!, payload),
        onSuccess: (detail) => {
            showSuccess('已发起影响面补数批次', `批次「${detail.batch.name}」已创建，可在运维中心查看进度`);
            setBackfillError('');
            setBackfillOpen(false);
            setBackfillPreset(null);
        },
        onError: (err) => {
            const msg = getErrorMessage(err, '请稍后重试');
            setBackfillError(msg);
            showError('发起补数失败', msg);
        },
    });

    const dataSourceOptions = useMemo(() => [
        { value: ALL, label: '全部数据源' },
        ...(dataSourcesQuery.data?.records ?? []).map((ds) => ({
            value: String(ds.id),
            label: `${ds.name} (${ds.type})`,
        })),
    ], [dataSourcesQuery.data?.records]);

    const syncedBranches = useMemo(() => (
        (syncConfigsQuery.data?.configs ?? [])
            .filter((item) => item.enabled)
            .map((item) => item.branch)
    ), [syncConfigsQuery.data?.configs]);

    const data = catalogQuery.data;
    const records = data?.records ?? [];
    const total = data?.totalTables ?? 0;
    const activeBranch = selectedBranch || data?.branch || '';
    const branchOptions = useMemo(() => {
        const set = new Set<string>(data?.availableBranches ?? []);
        if (activeBranch) set.add(activeBranch);
        if (data?.branch) set.add(data.branch);
        return Array.from(set).map((branchName) => ({ value: branchName, label: branchName }));
    }, [activeBranch, data?.availableBranches, data?.branch]);
    const otherBranchesWithAssets = data?.otherBranchesWithAssets ?? [];
    const hasFilter = Boolean(debouncedKeyword)
        || dataSourceFilter !== ALL
        || qualityFilter !== ALL;

    const handleSwitchLineageTarget = useCallback((node: CatalogLineageNode) => {
        setSelectedTarget({
            dataSourceId: node.dataSourceId,
            database: node.database,
            table: node.table,
            dataSourceName: node.dataSourceName,
            dataSourceType: node.dataSourceType,
        });
    }, []);

    const columns: DataListColumn<CatalogTableSummary>[] = useMemo(() => [
        {
            key: 'table',
            header: '数据表',
            primary: true,
            cell: (row) => (
                <div>
                    <div className="cat-table-title-row">
                        <button
                            type="button"
                            className="wb-list-name-btn cat-table-name-btn"
                            onClick={() => setSelectedTarget(row)}
                        >
                            {row.database ? `${row.database}.${row.table}` : row.table}
                        </button>
                    </div>
                    <div className="cat-table-sub">
                        {row.dataSourceName} · {row.dataSourceType}
                    </div>
                </div>
            ),
        },
        {
            key: 'lineage',
            header: '直接血缘',
            width: '170px',
            cell: (row) => (
                <div className="cat-metric-cell">
                    <span>直接上游 <strong>{row.upstreamTableCount}</strong></span>
                    <span className="cat-dot-sep">·</span>
                    <span>直接下游 <strong>{row.downstreamTableCount}</strong></span>
                </div>
            ),
        },
        {
            key: 'tasks',
            header: '关联节点',
            width: '190px',
            cell: (row) => (
                <div className="cat-metric-cell">
                    <span>产出 {row.producerCount}</span>
                    <span className="cat-dot-sep">·</span>
                    <span>消费 {row.consumerCount}</span>
                    {row.qualityRuleTaskCount > 0 ? (
                        <>
                            <span className="cat-dot-sep">·</span>
                            <span className="cat-quality-tag">校验 {row.qualityRuleTaskCount}</span>
                        </>
                    ) : null}
                </div>
            ),
        },
        {
            key: 'quality',
            header: '最近质量校验',
            width: '165px',
            cell: (row) => {
                if (!row.latestQualityStatus) {
                    return <span className="cat-muted-text">{row.qualityRuleTaskCount > 0 ? '待首次运行' : '未配置'}</span>;
                }
                const meta = getQualityStatusMeta(row.latestQualityStatus);
                return (
                    <div>
                        <StatusPill tone={meta.tone}>{meta.label}</StatusPill>
                        {row.latestQualityAt ? (
                            <div className="cat-table-sub">{formatBackfillTime(row.latestQualityAt)}</div>
                        ) : null}
                    </div>
                );
            },
        },
        {
            key: 'owner',
            header: '负责人',
            width: '110px',
            cell: (row) => (
                <span className="cat-owner-cell">{row.ownerName || '—'}</span>
            ),
        },
        {
            key: 'actions',
            header: '操作',
            width: '165px',
            align: 'right',
            cell: (row) => {
                const items: RowActionItem[] = [
                    {
                        key: 'detail',
                        label: '血缘与结构',
                        icon: GitFork,
                        onClick: () => setSelectedTarget(row),
                    },
                ];
                if (canUseQuery) {
                    items.push({
                        key: 'query',
                        label: '查询',
                        icon: Search,
                        onClick: () => navigate('/query'),
                    });
                }
                return <RowActions items={items} maxVisible={2} menuLabel={`${row.table}操作`} />;
            },
        },
    ], [canUseQuery, navigate]);

    const listState = catalogQuery.isLoading
        ? 'loading'
        : catalogQuery.isError
            ? 'error'
            : records.length === 0
                ? (hasFilter ? 'filtered-empty' : 'empty')
                : 'ready';

    if (groupId == null) {
        return null;
    }

    return (
        <div className="cat-page">
            <div className="cat-header">
                <div className="cat-header__left">
                    <h1 className="cat-header__title">数据资产与血缘</h1>
                    {data?.branch ? (
                        <span className="cat-branch-pill">
                            <GitBranch size={12} />
                            {data.branch} · 已扫描 {data.scannedFlowCount} 个任务
                        </span>
                    ) : null}
                </div>
                <div className="cat-kpis">
                    <div className="cat-kpi">
                        <Table2 size={14} />
                        <span className="cat-kpi__label">资产表</span>
                        <strong>{data?.allTableCount ?? total}</strong>
                    </div>
                    <div className="cat-kpi">
                        <GitFork size={14} />
                        <span className="cat-kpi__label">任务产出</span>
                        <strong>{data?.producedTables ?? 0}</strong>
                    </div>
                    <div className="cat-kpi">
                        <ShieldCheck size={14} />
                        <span className="cat-kpi__label">质量覆盖</span>
                        <strong>{data?.qualityCoveredTables ?? 0}</strong>
                    </div>
                    <div className={`cat-kpi ${(data?.alertTables ?? 0) > 0 ? 'is-alert' : ''}`}>
                        <AlertTriangle size={14} />
                        <span className="cat-kpi__label">质量异常</span>
                        <strong>{data?.alertTables ?? 0}</strong>
                    </div>
                </div>
            </div>

            <div className="wb-list-toolbar">
                <div className="wb-list-search">
                    <Search size={14} />
                    <input
                        type="text"
                        value={keyword}
                        onChange={(e) => {
                            setKeyword(e.target.value);
                            setPage(1);
                        }}
                        placeholder="搜索表名、库名、数据源或关联任务..."
                        aria-label="搜索数据资产"
                    />
                </div>

                {branchOptions.length > 0 ? (
                    <SimpleSelect
                        className="wb-list-select cat-select is-branch"
                        value={activeBranch}
                        options={branchOptions}
                        onChange={(v) => {
                            setSelectedBranch(v);
                            setSelectedTarget(null);
                            setPage(1);
                        }}
                        ariaLabel="按分支筛选"
                    />
                ) : null}

                <SimpleSelect
                    className="wb-list-select cat-select is-ds"
                    value={dataSourceFilter}
                    options={dataSourceOptions}
                    onChange={(v) => {
                        setDataSourceFilter(v);
                        setPage(1);
                    }}
                    ariaLabel="按数据源筛选"
                />

                <SimpleSelect
                    className="wb-list-select cat-select is-quality"
                    value={qualityFilter}
                    options={QUALITY_FILTER_OPTIONS}
                    onChange={(v) => {
                        setQualityFilter(v);
                        setPage(1);
                    }}
                    ariaLabel="按质量状态筛选"
                />

                <div className="wb-list-toolbar__spacer">
                    <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        onClick={() => {
                            forceRefreshNextRef.current = true;
                            void catalogQuery.refetch();
                        }}
                        disabled={catalogQuery.isFetching}
                    >
                        <RefreshCw size={13} className={catalogQuery.isFetching ? 'animate-spin' : undefined} />
                        重新扫描
                    </Button>
                </div>
            </div>

            <div className="wb-list-table-wrap">
                <DataList<CatalogTableSummary>
                    columns={columns}
                    rows={records}
                    rowKey={(row) => row.tableKey}
                    ariaLabel="数据资产表清单"
                    state={listState}
                    isRefreshing={catalogQuery.isFetching && !catalogQuery.isLoading}
                    errorMessage={catalogQuery.isError ? getErrorMessage(catalogQuery.error, '扫描数据资产失败') : undefined}
                    errorAction={(
                        <Button type="button" variant="outline" size="sm" onClick={() => { void catalogQuery.refetch(); }}>
                            重试
                        </Button>
                    )}
                    emptyTitle={activeBranch ? `分支「${activeBranch}」暂无表级血缘资产` : '暂无表级血缘资产'}
                    emptyDescription={otherBranchesWithAssets.length > 0
                        ? `其他分支已有已解析的任务索引（${otherBranchesWithAssets.map((item) => `${item.branch}: ${item.flowCount} 个任务`).join('、')}），可切换分支查看。`
                        : '在离线开发中保存 SQL、HiveSQL、数据传输或质量校验节点后，系统将自动解析表级血缘并呈现在此。'}
                    emptyAction={otherBranchesWithAssets.length > 0 ? (
                        <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            onClick={() => {
                                setSelectedBranch(otherBranchesWithAssets[0].branch);
                                setPage(1);
                            }}
                        >
                            切换到 {otherBranchesWithAssets[0].branch}
                        </Button>
                    ) : undefined}
                    filteredEmptyTitle="没有匹配的数据表资产"
                    filteredEmptyDescription="可调整筛选条件或清空搜索关键字后重试。"
                    filteredEmptyAction={(
                        <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            onClick={() => {
                                setKeyword('');
                                setDataSourceFilter(ALL);
                                setQualityFilter(ALL);
                                setPage(1);
                            }}
                        >
                            清空筛选
                        </Button>
                    )}
                />
                {total > 0 ? (
                    <ListPagination
                        total={total}
                        currentPage={page}
                        pageSize={pageSize}
                        isFetching={catalogQuery.isFetching}
                        onPageChange={setPage}
                        onPageSizeChange={(next) => {
                            setPageSize(next);
                            setPage(1);
                        }}
                        pageSizeOptions={[20, 50, 100]}
                        selectId="catalog-table-page-size"
                        ariaLabel="数据资产分页"
                    />
                ) : null}
            </div>

            <CatalogTableDetailDialog
                groupId={groupId}
                branch={activeBranch || undefined}
                target={selectedTarget}
                canUseQuery={canUseQuery}
                canOperateBackfill={canOperateBackfill}
                onClose={() => setSelectedTarget(null)}
                onSwitchTarget={handleSwitchLineageTarget}
                onOpenBackfill={(branch, flowIds) => {
                    setBackfillPreset({
                        branch,
                        rootFlowIds: flowIds,
                        includeDownstream: true,
                    });
                    setBackfillOpen(true);
                }}
            />

            {backfillOpen ? (
                <CreateBackfillDialog
                    open={backfillOpen}
                    groupId={groupId}
                    syncedBranches={syncedBranches}
                    initialPreset={backfillPreset}
                    submitting={createBackfillMutation.isPending}
                    serverError={backfillError}
                    onOpenChange={(open) => {
                        if (!open) {
                            setBackfillOpen(false);
                            setBackfillPreset(null);
                            setBackfillError('');
                        }
                    }}
                    onSubmit={(payload) => {
                        setBackfillError('');
                        createBackfillMutation.mutate(payload);
                    }}
                />
            ) : null}
        </div>
    );
}
