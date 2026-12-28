import { useMemo, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { ExternalLink, Pause, Play, RefreshCw, RotateCcw, Square } from 'lucide-react';

import {
    cancelBackfillBatch,
    getBackfillBatchDetail,
    pauseBackfillBatch,
    resumeBackfillBatch,
    retryFailedBackfillBatch,
    type BackfillItemStatus,
} from '../../api/backfill';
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
import { StatusPill } from '../../components/ui/list/StatusPill';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';
import {
    canRetryBackfillBatch,
    formatBackfillTime,
    ITEM_STATUS_META,
} from '../../components/backfill/backfillMeta';

interface BackfillDetailDialogProps {
    groupId: number;
    batchId: number | null;
    canOperate: boolean;
    onClose: () => void;
    onOpenExecution: (executionId: string) => void;
}

export function BackfillDetailDialog({
    groupId,
    batchId,
    canOperate,
    onClose,
    onOpenExecution,
}: BackfillDetailDialogProps) {
    const queryClient = useQueryClient();
    const { showSuccess, showError } = useOperationFeedback();
    const [statusFilter, setStatusFilter] = useState<'ALL' | BackfillItemStatus>('ALL');

    const detailQuery = useQuery({
        queryKey: ['backfill-detail', groupId, batchId],
        queryFn: () => getBackfillBatchDetail(groupId, batchId as number),
        enabled: batchId != null,
        refetchInterval: (query) => {
            const b = query.state.data?.batch;
            if (!b) return false;
            return b.status === 'RUNNING' || (b.status === 'PAUSED' && b.runningItems > 0) ? 4000 : false;
        },
    });

    const invalidateAll = () => {
        void queryClient.invalidateQueries({ queryKey: ['backfill-detail', groupId, batchId] });
        void queryClient.invalidateQueries({ queryKey: ['backfill-batches', groupId] });
    };

    const pauseMutation = useMutation({
        mutationFn: () => pauseBackfillBatch(groupId, batchId as number),
        onSuccess: () => { showSuccess('补数批次已暂停'); invalidateAll(); },
        onError: (err) => showError(err, '暂停补数失败'),
    });

    const resumeMutation = useMutation({
        mutationFn: () => resumeBackfillBatch(groupId, batchId as number),
        onSuccess: () => { showSuccess('补数批次已恢复运行'); invalidateAll(); },
        onError: (err) => showError(err, '恢复补数失败'),
    });

    const cancelMutation = useMutation({
        mutationFn: () => cancelBackfillBatch(groupId, batchId as number),
        onSuccess: () => { showSuccess('补数批次已取消'); invalidateAll(); },
        onError: (err) => showError(err, '取消补数失败'),
    });

    const retryMutation = useMutation({
        mutationFn: () => retryFailedBackfillBatch(groupId, batchId as number),
        onSuccess: () => { showSuccess('已重新拉起失败/跳过的补数实例'); invalidateAll(); },
        onError: (err) => showError(err, '重试失败实例失败'),
    });

    const batch = detailQuery.data?.batch ?? null;
    const items = useMemo(() => detailQuery.data?.items ?? [], [detailQuery.data?.items]);
    const filteredItems = useMemo(
        () => (statusFilter === 'ALL' ? items : items.filter((item) => item.status === statusFilter)),
        [items, statusFilter],
    );

    const anyMutating = pauseMutation.isPending || resumeMutation.isPending || cancelMutation.isPending || retryMutation.isPending;
    const canRetry = canRetryBackfillBatch(batch, canOperate);

    return (
        <Dialog open={batchId != null} onOpenChange={(open) => { if (!open) onClose(); }}>
            <DialogContent style={{ maxWidth: '880px' }}>
                <DialogHeader>
                    <DialogTitle>{batch ? batch.name : '补数批次详情'}</DialogTitle>
                    <DialogDescription>
                        {batch
                            ? `分支 ${batch.branch} · 起点 ${(batch.rootFlowIds?.length ?? 0) > 1 ? `${batch.rootFlowIds![0]} 等 ${batch.rootFlowIds!.length} 个` : batch.rootFlowId} · 并发 ${batch.maxConcurrency} · ${batch.failurePolicy === 'STOP_ON_FAILURE' ? '失败中止' : '失败继续'}${batch.bypassExternalGate ? ' · 忽略外部上游门禁' : ''}`
                            : '正在加载补数明细…'}
                    </DialogDescription>
                </DialogHeader>

                <DialogBody>
                    {batch ? (
                        <>
                            <div className="ops-backfill-detail-summary">
                                <div className="ops-backfill-detail-stats">
                                    <button
                                        type="button"
                                        className={`ops-backfill-stat-pill ${statusFilter === 'ALL' ? 'is-active' : ''}`}
                                        onClick={() => setStatusFilter('ALL')}
                                    >
                                        全部 {batch.totalItems}
                                    </button>
                                    <button
                                        type="button"
                                        className={`ops-backfill-stat-pill ${statusFilter === 'SUCCESS' ? 'is-active' : ''}`}
                                        onClick={() => setStatusFilter('SUCCESS')}
                                    >
                                        成功 {batch.successItems}
                                    </button>
                                    <button
                                        type="button"
                                        className={`ops-backfill-stat-pill ${statusFilter === 'RUNNING' ? 'is-active' : ''}`}
                                        onClick={() => setStatusFilter('RUNNING')}
                                    >
                                        运行中 {batch.runningItems}
                                    </button>
                                    <button
                                        type="button"
                                        className={`ops-backfill-stat-pill ${statusFilter === 'PENDING' ? 'is-active' : ''}`}
                                        onClick={() => setStatusFilter('PENDING')}
                                    >
                                        待执行 {batch.pendingItems}
                                    </button>
                                    <button
                                        type="button"
                                        className={`ops-backfill-stat-pill ${statusFilter === 'FAILED' ? 'is-active' : ''}`}
                                        onClick={() => setStatusFilter('FAILED')}
                                    >
                                        失败 {batch.failedItems}
                                    </button>
                                    {batch.skippedItems > 0 ? (
                                        <button
                                            type="button"
                                            className={`ops-backfill-stat-pill ${statusFilter === 'SKIPPED' ? 'is-active' : ''}`}
                                            onClick={() => setStatusFilter('SKIPPED')}
                                        >
                                            跳过 {batch.skippedItems}
                                        </button>
                                    ) : null}
                                    {batch.cancelledItems > 0 ? (
                                        <button
                                            type="button"
                                            className={`ops-backfill-stat-pill ${statusFilter === 'CANCELLED' ? 'is-active' : ''}`}
                                            onClick={() => setStatusFilter('CANCELLED')}
                                        >
                                            已取消 {batch.cancelledItems}
                                        </button>
                                    ) : null}
                                </div>

                                <div className="ops-backfill-detail-actions">
                                    <Button
                                        type="button"
                                        variant="outline"
                                        size="sm"
                                        disabled={detailQuery.isFetching}
                                        onClick={() => void detailQuery.refetch()}
                                    >
                                        <RefreshCw size={13} />
                                        刷新
                                    </Button>
                                    {canOperate && batch.status === 'RUNNING' ? (
                                        <Button
                                            type="button"
                                            variant="outline"
                                            size="sm"
                                            disabled={anyMutating}
                                            onClick={() => pauseMutation.mutate()}
                                        >
                                            <Pause size={13} />
                                            暂停
                                        </Button>
                                    ) : null}
                                    {canOperate && batch.status === 'PAUSED' ? (
                                        <Button
                                            type="button"
                                            size="sm"
                                            disabled={anyMutating}
                                            onClick={() => resumeMutation.mutate()}
                                        >
                                            <Play size={13} />
                                            恢复
                                        </Button>
                                    ) : null}
                                    {canRetry ? (
                                        <Button
                                            type="button"
                                            variant="outline"
                                            size="sm"
                                            disabled={anyMutating}
                                            onClick={() => retryMutation.mutate()}
                                        >
                                            <RotateCcw size={13} />
                                            重试未成功项
                                        </Button>
                                    ) : null}
                                    {canOperate && (batch.status === 'RUNNING' || batch.status === 'PAUSED') ? (
                                        <Button
                                            type="button"
                                            variant="destructive"
                                            size="sm"
                                            disabled={anyMutating}
                                            onClick={() => cancelMutation.mutate()}
                                        >
                                            <Square size={12} />
                                            取消批次
                                        </Button>
                                    ) : null}
                                </div>
                            </div>

                            <div className="ops-backfill-detail-table-wrap">
                                <table className="ops-backfill-detail-table">
                                    <thead>
                                        <tr>
                                            <th>业务期</th>
                                            <th>任务</th>
                                            <th>状态</th>
                                            <th>开始时间</th>
                                            <th>完成时间</th>
                                            <th>执行实例</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        {filteredItems.map((item) => (
                                            <tr key={item.id}>
                                                <td style={{ fontFamily: 'var(--font-mono)', whiteSpace: 'nowrap' }}>
                                                    {item.scheduleKey}
                                                </td>
                                                <td>
                                                    <div style={{ fontWeight: 600 }}>{item.flowId}</div>
                                                    {item.errorMessage ? (
                                                        <div className="ops-backfill-error" title={item.errorMessage}>
                                                            {item.errorMessage}
                                                        </div>
                                                    ) : null}
                                                </td>
                                                <td>
                                                    <StatusPill tone={ITEM_STATUS_META[item.status].tone}>
                                                        {ITEM_STATUS_META[item.status].label}
                                                    </StatusPill>
                                                </td>
                                                <td style={{ fontFamily: 'var(--font-mono)', fontSize: '0.75rem', whiteSpace: 'nowrap' }}>
                                                    {formatBackfillTime(item.startedAt)}
                                                </td>
                                                <td style={{ fontFamily: 'var(--font-mono)', fontSize: '0.75rem', whiteSpace: 'nowrap' }}>
                                                    {formatBackfillTime(item.finishedAt)}
                                                </td>
                                                <td>
                                                    {item.executionId ? (
                                                        <button
                                                            type="button"
                                                            className="ops-backfill-link"
                                                            title={`查看执行详情：${item.executionId}`}
                                                            onClick={() => onOpenExecution(item.executionId!)}
                                                        >
                                                            {item.executionId.length > 14 ? `${item.executionId.slice(0, 12)}…` : item.executionId}
                                                            <ExternalLink size={11} />
                                                        </button>
                                                    ) : '—'}
                                                </td>
                                            </tr>
                                        ))}
                                    </tbody>
                                </table>
                            </div>
                        </>
                    ) : (
                        <div className="text-sm text-muted-foreground">正在加载补数批次详情…</div>
                    )}
                </DialogBody>

                <DialogFooter>
                    <Button type="button" variant="outline" onClick={onClose}>
                        关闭
                    </Button>
                </DialogFooter>
            </DialogContent>
        </Dialog>
    );
}
