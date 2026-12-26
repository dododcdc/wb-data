import { useMemo, useState } from 'react';
import { useMutation, useQuery } from '@tanstack/react-query';
import { CheckCircle2, ExternalLink } from 'lucide-react';

import {
    createBackfillBatch,
    type BackfillBatchSummary,
    type CreateBackfillRequest,
} from '../../api/backfill';
import { getGitSyncConfigs } from '../../api/gitSettings';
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
import { getErrorMessage } from '../../utils/error';
import { CreateBackfillDialog, type BackfillCreatePreset } from '../../components/backfill/CreateBackfillDialog';

interface OfflineBackfillModalProps {
    open: boolean;
    groupId: number;
    branch: string | null;
    flowId: string | null;
    onOpenChange: (open: boolean) => void;
}

export function OfflineBackfillModal({
    open,
    groupId,
    branch,
    flowId,
    onOpenChange,
}: OfflineBackfillModalProps) {
    const [serverError, setServerError] = useState('');
    const [submittedBatch, setSubmittedBatch] = useState<BackfillBatchSummary | null>(null);

    const syncConfigsQuery = useQuery({
        queryKey: ['offline-backfill-sync-configs', groupId],
        queryFn: () => getGitSyncConfigs(groupId, { includeBranches: false }),
        enabled: open,
        staleTime: 30_000,
    });

    const syncedBranches = useMemo(() => {
        const enabled = (syncConfigsQuery.data?.configs ?? [])
            .filter((cfg) => cfg.enabled && cfg.branch)
            .map((cfg) => cfg.branch);
        if (enabled.length > 0) {
            return Array.from(new Set(enabled));
        }
        return branch ? [branch] : [];
    }, [syncConfigsQuery.data?.configs, branch]);

    const preset = useMemo<BackfillCreatePreset | null>(() => {
        if (!open) return null;
        return {
            branch: branch?.trim() || undefined,
            rootFlowIds: flowId?.trim() ? [flowId.trim()] : undefined,
            includeDownstream: false,
        };
    }, [open, branch, flowId]);

    const createMutation = useMutation({
        mutationFn: (payload: CreateBackfillRequest) => createBackfillBatch(groupId, payload),
        onSuccess: (created) => {
            setServerError('');
            onOpenChange(false);
            setSubmittedBatch(created.batch);
        },
        onError: (err) => {
            setServerError(getErrorMessage(err, '创建补数批次失败'));
        },
    });

    const handleCreateOpenChange = (nextOpen: boolean) => {
        if (!nextOpen) {
            setServerError('');
        }
        onOpenChange(nextOpen);
    };

    const handleOpenOperationsInNewTab = () => {
        if (!submittedBatch) return;
        const params = new URLSearchParams({
            tab: 'backfills',
            batchId: String(submittedBatch.id),
        });
        window.open(`/operations?${params.toString()}`, '_blank', 'noopener,noreferrer');
        setSubmittedBatch(null);
    };

    return (
        <>
            <CreateBackfillDialog
                open={open}
                groupId={groupId}
                syncedBranches={syncedBranches}
                initialPreset={preset}
                submitting={createMutation.isPending}
                serverError={serverError}
                onOpenChange={handleCreateOpenChange}
                onSubmit={(payload) => createMutation.mutate(payload)}
            />

            <Dialog
                open={submittedBatch != null}
                onOpenChange={(nextOpen) => {
                    if (!nextOpen) setSubmittedBatch(null);
                }}
            >
                <DialogContent style={{ maxWidth: '460px' }}>
                    <DialogHeader>
                        <DialogTitle style={{ display: 'inline-flex', alignItems: 'center', gap: 8 }}>
                            <CheckCircle2 size={18} style={{ color: '#16a34a', flexShrink: 0 }} />
                            补数批次已启动
                        </DialogTitle>
                        <DialogDescription>
                            任务已在后台按计划顺序调度执行，你可以留在当前画布继续开发，或在新标签页前往运维中心查看执行进度。
                        </DialogDescription>
                    </DialogHeader>

                    {submittedBatch ? (
                        <DialogBody>
                            <div className="ops-backfill-submitted-card">
                                <div className="ops-backfill-submitted-card__row">
                                    <span>批次名称</span>
                                    <strong>{submittedBatch.name}</strong>
                                </div>
                                <div className="ops-backfill-submitted-card__row">
                                    <span>执行分支</span>
                                    <span className="ops-backfill-submitted-card__mono">{submittedBatch.branch}</span>
                                </div>
                                <div className="ops-backfill-submitted-card__row">
                                    <span>业务时间范围</span>
                                    <span className="ops-backfill-submitted-card__mono">
                                        {submittedBatch.startTime} ~ {submittedBatch.endTime}
                                    </span>
                                </div>
                                <div className="ops-backfill-submitted-card__row">
                                    <span>计划实例数</span>
                                    <span>
                                        共 <strong>{submittedBatch.totalItems}</strong> 个执行实例
                                    </span>
                                </div>
                            </div>
                        </DialogBody>
                    ) : null}

                    <DialogFooter>
                        <Button
                            type="button"
                            variant="outline"
                            onClick={() => setSubmittedBatch(null)}
                        >
                            留在离线开发
                        </Button>
                        <Button
                            type="button"
                            onClick={handleOpenOperationsInNewTab}
                        >
                            <ExternalLink size={14} />
                            前往运维中心查看
                        </Button>
                    </DialogFooter>
                </DialogContent>
            </Dialog>
        </>
    );
}
