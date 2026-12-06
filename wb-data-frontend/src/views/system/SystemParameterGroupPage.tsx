import { useQuery } from '@tanstack/react-query';
import { Plus, Search } from 'lucide-react';

import {
    archiveSystemParameterGroup,
    getSystemParameterGroupPage,
    getSystemParameterGroupReferences,
    restoreSystemParameterGroup,
} from '../../api/parameterGroups';
import { SimpleSelect } from '../../components/SimpleSelect';
import { Button } from '../../components/ui/button';
import { ConfirmDialog } from '../../components/ui/confirm-dialog';
import { ListPagination } from '../../components/ui/list/ListPagination';
import { useDelayedBusy } from '../../hooks/useDelayedBusy';
import ParameterGroupDialog from '../../components/parameters/ParameterGroupDialog';
import ParameterPreviewDialog from '../../components/parameters/ParameterPreviewDialog';
import { ParameterGroupTable } from '../../components/parameters/ParameterGroupTable';
import { useParameterGroupManager } from '../../components/parameters/useParameterGroupManager';
import '../../components/parameters/ParameterGroupPage.css';

export default function SystemParameterGroupPage() {
    const manager = useParameterGroupManager({
        referencesQueryKeyPrefix: ['system-parameter-group-references'],
        fetchReferences: getSystemParameterGroupReferences,
        archiveGroup: (target) => archiveSystemParameterGroup(target.id),
        restoreGroup: (target) => restoreSystemParameterGroup(target.id),
        invalidateQueryKeys: [['system-parameter-groups']],
        archiveErrorFallback: '公共参数组状态更新失败',
        getSuccessMessage: (target) => (target.status === 'ACTIVE' ? '已归档公共参数组' : '已恢复公共参数组'),
    });
    const {
        queryClient,
        patchSearchParams,
        keyword,
        keywordInput,
        setKeywordInput,
        currentPage,
        pageSize,
        status,
        dialogOpen,
        setDialogOpen,
        editingId,
        openCreateDialog,
        openEditDialog,
        previewTarget,
        setPreviewTarget,
        actionTarget,
        setActionTarget,
        actionError,
        referencesQuery,
        actionMutation,
    } = manager;

    const pageQuery = useQuery({
        queryKey: ['system-parameter-groups', currentPage, pageSize, keyword, status],
        queryFn: () => getSystemParameterGroupPage({
            page: currentPage,
            size: pageSize,
            keyword,
            status,
        }),
    });

    const records = pageQuery.data?.records ?? [];
    const total = pageQuery.data?.total ?? 0;
    const isRefreshing = useDelayedBusy(pageQuery.isFetching && Boolean(pageQuery.data), { delayMs: 140, minVisibleMs: 320 });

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
                    <Button type="button" onClick={openCreateDialog}>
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
                    onEdit={openEditDialog}
                    onAction={setActionTarget}
                    onCreate={openCreateDialog}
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
