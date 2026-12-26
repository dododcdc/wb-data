import { useEffect, useMemo, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Eye, Pause, Play, Plus, RefreshCw, RotateCcw, Search, Square } from 'lucide-react';

import {
    cancelBackfillBatch,
    createBackfillBatch,
    listBackfillBatches,
    listBackfillCreators,
    pauseBackfillBatch,
    resumeBackfillBatch,
    retryFailedBackfillBatch,
    type BackfillBatchSummary,
    type CreateBackfillRequest,
} from '../../api/backfill';
import { SimpleSelect } from '../../components/SimpleSelect';
import { Button } from '../../components/ui/button';
import { DataList, type DataListColumn } from '../../components/ui/list/DataList';
import { ListPagination } from '../../components/ui/list/ListPagination';
import { RowActions, type RowActionItem } from '../../components/ui/list/RowActions';
import { StatusPill } from '../../components/ui/list/StatusPill';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';
import { parseLocalDateTime } from '../../lib/dateTime';
import { useAuthStore } from '../../utils/auth';
import { getErrorMessage } from '../../utils/error';
import { BackfillDetailDialog } from './BackfillDetailDialog';
import {
    BATCH_STATUS_META,
    canRetryBackfillBatch,
    formatBackfillTime,
} from '../../components/backfill/backfillMeta';
import { CreateBackfillDialog, type BackfillCreatePreset } from '../../components/backfill/CreateBackfillDialog';
import { OperationsTimeFilter } from './OperationsTimeFilter';
import '../../components/backfill/OperationsBackfill.css';

interface OperationsBackfillPanelProps {
    groupId: number;
    canOperate: boolean;
    syncedBranches: string[];
    quickCreatePreset?: BackfillCreatePreset | null;
    onConsumeQuickCreate?: () => void;
    initialBatchId?: number | null;
    onConsumeInitialBatch?: () => void;
    onOpenExecution: (executionId: string) => void;
}

const ALL_STATUS = '__all__';
const ALL_CREATORS = '__all_creators__';

export function OperationsBackfillPanel({
    groupId,
    canOperate,
    syncedBranches,
    quickCreatePreset = null,
    onConsumeQuickCreate,
    initialBatchId = null,
    onConsumeInitialBatch,
    onOpenExecution,
}: OperationsBackfillPanelProps) {
    const queryClient = useQueryClient();
    const { showSuccess, showError } = useOperationFeedback();
    const currentUser = useAuthStore((state) => state.userInfo);

    const [keyword, setKeyword] = useState('');
    const [statusFilter, setStatusFilter] = useState(ALL_STATUS);
    const [creatorFilter, setCreatorFilter] = useState(ALL_CREATORS);
    const [createdFrom, setCreatedFrom] = useState('');
    const [createdTo, setCreatedTo] = useState('');
    const [rollingWindowMs, setRollingWindowMs] = useState<number | null>(null);
    const [page, setPage] = useState(1);
    const [pageSize, setPageSize] = useState(20);
    const [createOpen, setCreateOpen] = useState(false);
    const [activePreset, setActivePreset] = useState<BackfillCreatePreset | null>(null);
    const [createError, setCreateError] = useState('');
    const [detailBatchId, setDetailBatchId] = useState<number | null>(null);

    useEffect(() => {
        if (!quickCreatePreset || !canOperate) return;
        setActivePreset(quickCreatePreset);
        setCreateError('');
        setCreateOpen(true);
        onConsumeQuickCreate?.();
    }, [quickCreatePreset, canOperate, onConsumeQuickCreate]);

    useEffect(() => {
        if (initialBatchId == null) return;
        setDetailBatchId(initialBatchId);
        onConsumeInitialBatch?.();
    }, [initialBatchId, onConsumeInitialBatch]);

    const creatorsQuery = useQuery({
        queryKey: ['backfill-creators', groupId],
        queryFn: () => listBackfillCreators(groupId),
        staleTime: 30_000,
    });

    const creatorOptions = useMemo(() => {
        const creators = creatorsQuery.data ?? [];
        const myId = currentUser?.id;
        const mySummary = myId != null ? creators.find((c) => c.userId === myId) : undefined;
        const options = [{ value: ALL_CREATORS, label: '全部发起人' }];
        if (myId != null) {
            options.push({
                value: String(myId),
                label: mySummary ? `我发起的 (${mySummary.count})` : '我发起的',
            });
        }
        creators.forEach((creator) => {
            if (creator.userId === myId) return;
            options.push({
                value: String(creator.userId),
                label: `${creator.displayName} (${creator.count})`,
            });
        });
        return options;
    }, [creatorsQuery.data, currentUser?.id]);

    const createdFromIso = useMemo(
        () => (createdFrom.trim() ? (parseLocalDateTime(createdFrom)?.toISOString() ?? createdFrom.trim()) : undefined),
        [createdFrom],
    );
    const createdToIso = useMemo(
        () => (createdTo.trim() ? (parseLocalDateTime(createdTo)?.toISOString() ?? createdTo.trim()) : undefined),
        [createdTo],
    );

    const batchesQuery = useQuery({
        queryKey: [
            'backfill-batches',
            groupId,
            statusFilter,
            creatorFilter,
            keyword.trim(),
            createdFromIso ?? '',
            createdToIso ?? '',
            page,
            pageSize,
        ],
        queryFn: () => listBackfillBatches(groupId, {
            status: statusFilter === ALL_STATUS ? undefined : statusFilter,
            keyword: keyword.trim() || undefined,
            createdBy: creatorFilter === ALL_CREATORS ? undefined : Number(creatorFilter),
            createdFrom: createdFromIso,
            createdTo: createdToIso,
            page,
            pageSize,
        }),
        refetchInterval: (query) => {
            const list = query.state.data?.records ?? [];
            return list.some((b) => b.status === 'RUNNING') ? 5000 : false;
        },
    });

    const invalidateBatches = () => {
        void queryClient.invalidateQueries({ queryKey: ['backfill-batches', groupId] });
        void queryClient.invalidateQueries({ queryKey: ['backfill-creators', groupId] });
    };

    const createMutation = useMutation({
        mutationFn: (payload: CreateBackfillRequest) => createBackfillBatch(groupId, payload),
        onSuccess: (created) => {
            showSuccess(`补数批次「${created.batch.name}」已创建并启动`);
            setCreateOpen(false);
            setCreateError('');
            invalidateBatches();
            setDetailBatchId(created.batch.id);
        },
        onError: (err) => {
            setCreateError(getErrorMessage(err, '创建补数批次失败'));
        },
    });

    const pauseMutation = useMutation({
        mutationFn: (batchId: number) => pauseBackfillBatch(groupId, batchId),
        onSuccess: () => { showSuccess('补数批次已暂停'); invalidateBatches(); },
        onError: (err) => showError(err, '暂停补数失败'),
    });

    const resumeMutation = useMutation({
        mutationFn: (batchId: number) => resumeBackfillBatch(groupId, batchId),
        onSuccess: () => { showSuccess('补数批次已恢复'); invalidateBatches(); },
        onError: (err) => showError(err, '恢复补数失败'),
    });

    const cancelMutation = useMutation({
        mutationFn: (batchId: number) => cancelBackfillBatch(groupId, batchId),
        onSuccess: () => { showSuccess('补数批次已取消'); invalidateBatches(); },
        onError: (err) => showError(err, '取消补数失败'),
    });

    const retryMutation = useMutation({
        mutationFn: (batchId: number) => retryFailedBackfillBatch(groupId, batchId),
        onSuccess: () => { showSuccess('已重试失败实例'); invalidateBatches(); },
        onError: (err) => showError(err, '重试失败实例失败'),
    });

    const records = batchesQuery.data?.records ?? [];
    const total = batchesQuery.data?.total ?? 0;

    const columns: DataListColumn<BackfillBatchSummary>[] = useMemo(() => [
        {
            key: 'name',
            header: '补数批次',
            primary: true,
            cell: (row) => (
                <div>
                    <button
                        type="button"
                        className="ops-backfill-name-btn"
                        onClick={() => setDetailBatchId(row.id)}
                    >
                        {row.name}
                    </button>
                    <div className="ops-backfill-sub">
                        {row.branch} · {(row.rootFlowIds?.length ?? 0) > 1
                            ? `${row.rootFlowIds![0]} 等 ${row.rootFlowIds!.length} 个起点`
                            : row.rootFlowId}
                        {row.includeDownstream && row.selectedFlowIds.length > Math.max(1, row.rootFlowIds?.length ?? 1)
                            ? `（含 ${row.selectedFlowIds.length - Math.max(1, row.rootFlowIds?.length ?? 1)} 个下游）`
                            : ''}
                    </div>
                </div>
            ),
        },
        {
            key: 'range',
            header: '业务时间区间',
            cell: (row) => (
                <div>
                    <div style={{ fontFamily: 'var(--font-mono)', fontSize: '0.8rem' }}>
                        {row.startTime} ~ {row.endTime}
                    </div>
                    <div className="ops-backfill-sub">
                        共 {row.periodCount} 期 · 并发 {row.maxConcurrency} · {row.runOrder === 'ASC' ? '升序' : '降序'}
                    </div>
                </div>
            ),
        },
        {
            key: 'progress',
            header: '执行进度',
            cell: (row) => {
                const denom = Math.max(1, row.totalItems);
                const sPct = (row.successItems / denom) * 100;
                const rPct = (row.runningItems / denom) * 100;
                const fPct = (row.failedItems / denom) * 100;
                return (
                    <div className="ops-backfill-progress">
                        <div className="ops-backfill-progress__bar" aria-hidden="true">
                            {sPct > 0 ? <div className="ops-backfill-progress__seg--success" style={{ width: `${sPct}%` }} /> : null}
                            {rPct > 0 ? <div className="ops-backfill-progress__seg--running" style={{ width: `${rPct}%` }} /> : null}
                            {fPct > 0 ? <div className="ops-backfill-progress__seg--failed" style={{ width: `${fPct}%` }} /> : null}
                        </div>
                        <div className="ops-backfill-progress__meta">
                            <span>成功 {row.successItems}/{row.totalItems}</span>
                            {row.runningItems > 0 ? <span>运行中 {row.runningItems}</span> : null}
                            {row.failedItems > 0 ? <span className="ops-backfill-progress__failed">失败 {row.failedItems}</span> : null}
                        </div>
                    </div>
                );
            },
        },
        {
            key: 'status',
            header: '状态',
            cell: (row) => (
                <StatusPill tone={BATCH_STATUS_META[row.status].tone}>
                    {BATCH_STATUS_META[row.status].label}
                </StatusPill>
            ),
        },
        {
            key: 'creator',
            header: '创建人 / 时间',
            cell: (row) => (
                <div>
                    <div>{row.createdByName || `#${row.createdBy}`}</div>
                    <div className="ops-backfill-sub">{formatBackfillTime(row.createdAt)}</div>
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
                        label: '查看明细',
                        icon: Eye,
                        onClick: () => setDetailBatchId(row.id),
                    },
                ];
                if (canOperate) {
                    if (row.status === 'RUNNING') {
                        items.push({
                            key: 'pause',
                            label: '暂停',
                            icon: Pause,
                            onClick: () => pauseMutation.mutate(row.id),
                        });
                    } else if (row.status === 'PAUSED') {
                        items.push({
                            key: 'resume',
                            label: '恢复',
                            icon: Play,
                            onClick: () => resumeMutation.mutate(row.id),
                        });
                    }
                    if (canRetryBackfillBatch(row, canOperate)) {
                        items.push({
                            key: 'retry',
                            label: '重试未成功项',
                            icon: RotateCcw,
                            onClick: () => retryMutation.mutate(row.id),
                        });
                    }
                    if (row.status === 'RUNNING' || row.status === 'PAUSED') {
                        items.push({
                            key: 'cancel',
                            label: '取消批次',
                            icon: Square,
                            tone: 'danger',
                            onClick: () => cancelMutation.mutate(row.id),
                        });
                    }
                }
                return <RowActions items={items} maxVisible={2} menuLabel={`${row.name}的更多操作`} />;
            },
        },
    ], [canOperate, pauseMutation, resumeMutation, retryMutation, cancelMutation]);

    const hasFilter = statusFilter !== ALL_STATUS
        || creatorFilter !== ALL_CREATORS
        || Boolean(keyword.trim())
        || Boolean(createdFrom.trim())
        || Boolean(createdTo.trim());

    const handleResetFilters = () => {
        setKeyword('');
        setStatusFilter(ALL_STATUS);
        setCreatorFilter(ALL_CREATORS);
        setCreatedFrom('');
        setCreatedTo('');
        setRollingWindowMs(null);
        setPage(1);
    };

    const listState = batchesQuery.isLoading
        ? 'loading'
        : batchesQuery.error
            ? 'error'
            : records.length === 0
                ? (hasFilter ? 'filtered-empty' : 'empty')
                : 'ready';

    return (
        <div className="ops-backfill-panel">
            <div className="ops-backfill-toolbar">
                <div className="ops-backfill-search">
                    <Search size={14} />
                    <input
                        aria-label="搜索补数批次"
                        placeholder="搜索批次名或起点任务..."
                        value={keyword}
                        onChange={(e) => {
                            setKeyword(e.target.value);
                            setPage(1);
                        }}
                    />
                </div>
                <SimpleSelect
                    id="backfill-status-filter"
                    ariaLabel="按状态筛选"
                    value={statusFilter}
                    className="ops-backfill-select"
                    options={[
                        { value: ALL_STATUS, label: '全部状态' },
                        { value: 'RUNNING', label: '补数中' },
                        { value: 'PAUSED', label: '已暂停' },
                        { value: 'COMPLETED', label: '已完成' },
                        { value: 'PARTIAL_FAILED', label: '部分失败' },
                        { value: 'FAILED', label: '失败' },
                        { value: 'CANCELLED', label: '已取消' },
                    ]}
                    onChange={(val) => {
                        setStatusFilter(val);
                        setPage(1);
                    }}
                />
                <SimpleSelect
                    id="backfill-creator-filter"
                    ariaLabel="按发起人筛选"
                    value={creatorFilter}
                    className="ops-backfill-select ops-backfill-select--creator"
                    options={creatorOptions}
                    onChange={(val) => {
                        setCreatorFilter(val);
                        setPage(1);
                    }}
                />
                <div className="ops-backfill-time-filter">
                    <OperationsTimeFilter
                        from={createdFrom}
                        to={createdTo}
                        rollingWindowMs={rollingWindowMs}
                        allowClear
                        title="发起时间范围"
                        placeholder="全部发起时间"
                        onChange={(nextFrom, nextTo) => {
                            setCreatedFrom(nextFrom);
                            setCreatedTo(nextTo);
                            setPage(1);
                        }}
                        onRollingWindowChange={setRollingWindowMs}
                    />
                </div>
                {hasFilter ? (
                    <Button type="button" variant="ghost" size="sm" onClick={handleResetFilters}>
                        重置
                    </Button>
                ) : null}
                <div className="ops-backfill-toolbar__spacer">
                    <Button
                        type="button"
                        variant="outline"
                        onClick={() => void batchesQuery.refetch()}
                        disabled={batchesQuery.isFetching}
                    >
                        <RefreshCw size={14} />
                        刷新
                    </Button>
                    {canOperate ? (
                        <Button
                            type="button"
                            onClick={() => {
                                setActivePreset(null);
                                setCreateError('');
                                setCreateOpen(true);
                            }}
                        >
                            <Plus size={15} />
                            新建补数批次
                        </Button>
                    ) : null}
                </div>
            </div>

            <div className="ops-backfill-table-wrap">
                <DataList<BackfillBatchSummary>
                    rows={records}
                    columns={columns}
                    rowKey={(row) => String(row.id)}
                    ariaLabel="批量补数批次列表"
                    state={listState}
                    errorMessage={batchesQuery.error ? getErrorMessage(batchesQuery.error, '加载补数批次失败') : undefined}
                    errorAction={(
                        <Button type="button" variant="outline" size="sm" onClick={() => void batchesQuery.refetch()}>
                            重试
                        </Button>
                    )}
                    emptyTitle="暂无批量补数批次"
                    emptyDescription="支持按日期区间串行或并发回刷历史数据，并可选连带下游依赖任务按拓扑顺序补数。"
                    emptyAction={canOperate ? (
                        <Button type="button" onClick={() => { setActivePreset(null); setCreateError(''); setCreateOpen(true); }}>
                            <Plus size={15} />
                            新建补数批次
                        </Button>
                    ) : undefined}
                />
                {total > 0 ? (
                    <ListPagination
                        total={total}
                        currentPage={page}
                        pageSize={pageSize}
                        isFetching={batchesQuery.isFetching}
                        onPageChange={setPage}
                        onPageSizeChange={(next) => {
                            setPageSize(next);
                            setPage(1);
                        }}
                        pageSizeOptions={[20, 50, 100]}
                        selectId="backfill-page-size"
                        ariaLabel="补数批次分页"
                    />
                ) : null}
            </div>

            <CreateBackfillDialog
                open={createOpen}
                groupId={groupId}
                syncedBranches={syncedBranches}
                initialPreset={activePreset}
                submitting={createMutation.isPending}
                serverError={createError}
                onOpenChange={(nextOpen) => {
                    setCreateOpen(nextOpen);
                    if (!nextOpen) setActivePreset(null);
                }}
                onSubmit={(payload) => createMutation.mutate(payload)}
            />

            <BackfillDetailDialog
                groupId={groupId}
                batchId={detailBatchId}
                canOperate={canOperate}
                onClose={() => setDetailBatchId(null)}
                onOpenExecution={onOpenExecution}
            />
        </div>
    );
}
