import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { Plus, Search } from 'lucide-react';
import { useSearchParams } from 'react-router-dom';

import {
    archiveSystemParameterGroup,
    getSystemParameterGroupPage,
    getSystemParameterGroupReferences,
    restoreSystemParameterGroup,
    type ParameterGroupSummary,
} from '../../api/parameterGroups';
import { SimpleSelect } from '../../components/SimpleSelect';
import { Button } from '../../components/ui/button';
import { ConfirmDialog } from '../../components/ui/confirm-dialog';
import { ListPagination } from '../../components/ui/list/ListPagination';
import { useDelayedBusy } from '../../hooks/useDelayedBusy';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';
import { getErrorMessage } from '../../utils/error';
import ParameterGroupDialog from '../../components/parameters/ParameterGroupDialog';
import ParameterPreviewDialog from '../../components/parameters/ParameterPreviewDialog';
import { ParameterGroupTable } from '../../components/parameters/ParameterGroupTable';
import '../../components/parameters/ParameterGroupPage.css';

const DEFAULT_PAGE_SIZE = 20;

function parsePositiveInteger(value: string | null, fallback: number) {
    const parsed = Number(value);
    return Number.isInteger(parsed) && parsed > 0 ? parsed : fallback;
}

export default function SystemParameterGroupPage() {
    const queryClient = useQueryClient();
    const { showSuccess } = useOperationFeedback();
    const [searchParams, setSearchParams] = useSearchParams();
    const [dialogOpen, setDialogOpen] = useState(false);
    const [editingId, setEditingId] = useState<number | null>(null);
    const [previewTarget, setPreviewTarget] = useState<ParameterGroupSummary | null>(null);
    const [actionTarget, setActionTarget] = useState<ParameterGroupSummary | null>(null);
    const [keywordInput, setKeywordInput] = useState(searchParams.get('keyword') ?? '');
    const [actionError, setActionError] = useState('');

    const keyword = searchParams.get('keyword')?.trim() || undefined;
    const currentPage = parsePositiveInteger(searchParams.get('page'), 1);
    const pageSize = parsePositiveInteger(searchParams.get('size'), DEFAULT_PAGE_SIZE);
    const statusValue = searchParams.get('status');
    const status = statusValue === 'ACTIVE' || statusValue === 'ARCHIVED' ? statusValue : undefined;

    useEffect(() => {
        setKeywordInput(keyword ?? '');
    }, [keyword]);

    useEffect(() => {
        const normalized = keywordInput.trim();
        if (normalized === (keyword ?? '')) return;
        const timer = window.setTimeout(() => {
            const next = new URLSearchParams(searchParams);
            if (normalized) next.set('keyword', normalized);
            else next.delete('keyword');
            next.delete('page');
            setSearchParams(next, { replace: true });
        }, 350);
        return () => window.clearTimeout(timer);
    }, [keyword, keywordInput, searchParams, setSearchParams]);

    const pageQuery = useQuery({
        queryKey: ['system-parameter-groups', currentPage, pageSize, keyword, status],
        queryFn: () => getSystemParameterGroupPage({
            page: currentPage,
            size: pageSize,
            keyword,
            status,
        }),
    });

    const archivingTarget = actionTarget?.status === 'ACTIVE' ? actionTarget : null;
    const referencesQuery = useQuery({
        queryKey: ['system-parameter-group-references', archivingTarget?.id],
        queryFn: () => getSystemParameterGroupReferences(archivingTarget!.id),
        enabled: archivingTarget != null,
        staleTime: 30_000,
    });

    const actionMutation = useMutation({
        mutationFn: (target: ParameterGroupSummary) => target.status === 'ACTIVE'
            ? archiveSystemParameterGroup(target.id)
            : restoreSystemParameterGroup(target.id),
        onSuccess: (_res, target) => {
            setActionTarget(null);
            setActionError('');
            showSuccess(target.status === 'ACTIVE' ? '已归档公共参数组' : '已恢复公共参数组');
            void queryClient.invalidateQueries({ queryKey: ['system-parameter-groups'] });
        },
        onError: (cause) => {
            setActionError(getErrorMessage(cause, '公共参数组状态更新失败'));
        },
    });

    const records = pageQuery.data?.records ?? [];
    const total = pageQuery.data?.total ?? 0;
    const isRefreshing = useDelayedBusy(pageQuery.isFetching && Boolean(pageQuery.data), { delayMs: 140, minVisibleMs: 320 });

    const patchSearchParams = (mutate: (next: URLSearchParams) => void) => {
        const next = new URLSearchParams(searchParams);
        mutate(next);
        if (next.get('page') === '1') next.delete('page');
        if (next.get('size') === String(DEFAULT_PAGE_SIZE)) next.delete('size');
        if (!next.get('status')) next.delete('status');
        setSearchParams(next);
    };

    return (
        <section className="parameter-page">
            <div className="parameter-toolbar">
                <div className="parameter-toolbar-filters">
                    <label className="parameter-search">
                        <Search aria-hidden="true" />
                        <input
                            aria-label="搜索公共参数组"
                            placeholder="搜索公共参数组名称或代码"
                            value={keywordInput}
                            onChange={(event) => setKeywordInput(event.target.value)}
                        />
                    </label>
                    <div className="parameter-status-filter">
                        <SimpleSelect
                            ariaLabel="状态筛选"
                            value={status ?? 'ALL'}
                            className="parameter-status-select"
                            options={[
                                { value: 'ALL', label: '全部状态' },
                                { value: 'ACTIVE', label: '使用中' },
                                { value: 'ARCHIVED', label: '已归档' },
                            ]}
                            onChange={(value) => patchSearchParams((next) => {
                                if (value === 'ALL') next.delete('status');
                                else next.set('status', value);
                                next.delete('page');
                            })}
                        />
                    </div>
                </div>
                <div className="parameter-toolbar-actions">
                    <Button
                        type="button"
                        onClick={() => {
                            setEditingId(null);
                            setDialogOpen(true);
                        }}
                    >
                        <Plus aria-hidden="true" />
                        新建公共参数组
                    </Button>
                </div>
            </div>

            {actionError ? <p className="parameter-page-error" role="alert">{actionError}</p> : null}

            <div className="parameter-table-panel">
                <ParameterGroupTable
                    data={records}
                    canWrite={true}
                    canManageOthersOwnership={true}
                    mode="global"
                    errorMessage={pageQuery.error instanceof Error ? pageQuery.error.message : ''}
                    hasActiveFilter={Boolean(keyword || status)}
                    hasFooter={total > 0}
                    isLoading={pageQuery.isLoading && !pageQuery.data}
                    isRefreshing={isRefreshing}
                    onPreview={setPreviewTarget}
                    onEdit={(record) => {
                        setEditingId(record.id);
                        setDialogOpen(true);
                    }}
                    onAction={setActionTarget}
                    onCreate={() => {
                        setEditingId(null);
                        setDialogOpen(true);
                    }}
                    onClearFilters={() => patchSearchParams((next) => {
                        next.delete('keyword');
                        next.delete('status');
                        next.delete('page');
                    })}
                    onRetry={() => void pageQuery.refetch()}
                />
                <ListPagination
                    currentPage={currentPage}
                    isFetching={pageQuery.isFetching}
                    onPageChange={(page) => patchSearchParams((next) => next.set('page', String(page)))}
                    onPageSizeChange={(nextPageSize) => patchSearchParams((next) => {
                        next.set('size', String(nextPageSize));
                        next.delete('page');
                    })}
                    pageSize={pageSize}
                    total={total}
                    ariaLabel="公共参数组分页导航"
                />
            </div>

            <ParameterGroupDialog
                open={dialogOpen}
                scope="GLOBAL"
                editingId={editingId}
                onOpenChange={setDialogOpen}
                onSuccess={() => {
                    void queryClient.invalidateQueries({ queryKey: ['system-parameter-groups'] });
                }}
            />

            <ParameterPreviewDialog
                open={previewTarget != null}
                scope="GLOBAL"
                parameterGroup={previewTarget}
                onOpenChange={(open) => {
                    if (!open) setPreviewTarget(null);
                }}
            />

            <ConfirmDialog
                open={actionTarget != null}
                onOpenChange={(open) => {
                    if (!open) setActionTarget(null);
                }}
                title={actionTarget?.status === 'ACTIVE' ? '归档公共参数组' : '恢复公共参数组'}
                description={actionTarget?.status === 'ACTIVE' ? (
                    <>
                        <span>归档后，新任务不能再引用公共参数组“{actionTarget.name}”；已有任务仍保留当前快照。</span>
                        {referencesQuery.data ? (
                            referencesQuery.data.totalCount > 0 ? (
                                <span className="parameter-archive-references">
                                    全平台当前有 <strong>{referencesQuery.data.totalCount}</strong> 个任务绑定该参数组
                                    {referencesQuery.data.groupBreakdown && referencesQuery.data.groupBreakdown.length > 0
                                        ? `（分布：${referencesQuery.data.groupBreakdown.map((g) => `${g.groupName} ${g.count} 个`).join('、')}）`
                                        : ''}。
                                </span>
                            ) : (
                                <span className="parameter-archive-references">当前没有任务绑定该公共参数组。</span>
                            )
                        ) : null}
                    </>
                ) : `恢复后，公共参数组“${actionTarget?.name ?? ''}”可以再次被各项目组任务引用。`}
                confirmText={actionTarget?.status === 'ACTIVE' ? '确认归档' : '确认恢复'}
                variant={actionTarget?.status === 'ACTIVE' ? 'warning' : 'default'}
                icon="warning"
                isLoading={actionMutation.isPending}
                onConfirm={async () => {
                    if (actionTarget) await actionMutation.mutateAsync(actionTarget);
                }}
            />
        </section>
    );
}
