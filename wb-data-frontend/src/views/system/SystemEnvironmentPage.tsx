import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { Archive, ArchiveRestore, Pencil, Plus } from 'lucide-react';

import {
    archiveSystemEnvironment,
    createSystemEnvironment,
    listEnvironments,
    restoreSystemEnvironment,
    updateSystemEnvironment,
    type RuntimeEnvironment,
} from '../../api/environments';
import { Button } from '../../components/ui/button';
import { ConfirmDialog } from '../../components/ui/confirm-dialog';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '../../components/ui/dialog';
import { Input } from '../../components/ui/input';
import { DataList, type DataListColumn } from '../../components/ui/list/DataList';
import { RowActions, type RowActionItem } from '../../components/ui/list/RowActions';
import { StatusPill } from '../../components/ui/list/StatusPill';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';
import { getErrorMessage } from '../../utils/error';

export default function SystemEnvironmentPage() {
    const queryClient = useQueryClient();
    const { showSuccess, showError } = useOperationFeedback();
    const [dialogOpen, setDialogOpen] = useState(false);
    const [editing, setEditing] = useState<RuntimeEnvironment | null>(null);
    const [code, setCode] = useState('');
    const [name, setName] = useState('');
    const [description, setDescription] = useState('');
    const [sortOrder, setSortOrder] = useState('50');
    const [isDefaultDebug, setIsDefaultDebug] = useState(false);
    const [formError, setFormError] = useState('');
    const [actionTarget, setActionTarget] = useState<RuntimeEnvironment | null>(null);

    const envQuery = useQuery({
        queryKey: ['system-environments'],
        queryFn: () => listEnvironments(),
    });

    const invalidate = () => {
        void queryClient.invalidateQueries({ queryKey: ['system-environments'] });
        void queryClient.invalidateQueries({ queryKey: ['runtime-environments'] });
    };

    const saveMutation = useMutation({
        mutationFn: () => {
            const parsedOrder = Number.parseInt(sortOrder, 10);
            const safeOrder = Number.isFinite(parsedOrder) ? parsedOrder : 50;
            if (editing) {
                return updateSystemEnvironment(editing.id, {
                    name: name.trim(),
                    description: description.trim() || null,
                    sortOrder: safeOrder,
                    isDefaultDebug: editing.isProd ? false : isDefaultDebug,
                });
            }
            return createSystemEnvironment({
                code: code.trim(),
                name: name.trim(),
                description: description.trim() || null,
                sortOrder: safeOrder,
                isDefaultDebug,
            });
        },
        onSuccess: () => {
            showSuccess(editing ? '运行环境已更新' : '测试环境已创建');
            setDialogOpen(false);
            invalidate();
        },
        onError: (cause) => {
            setFormError(getErrorMessage(cause, '保存运行环境失败'));
        },
    });

    const statusMutation = useMutation({
        mutationFn: (target: RuntimeEnvironment) => (
            target.status === 'ACTIVE'
                ? archiveSystemEnvironment(target.id)
                : restoreSystemEnvironment(target.id)
        ),
        onSuccess: (_res, target) => {
            showSuccess(target.status === 'ACTIVE' ? '已归档运行环境' : '已恢复运行环境');
            setActionTarget(null);
            invalidate();
        },
        onError: (cause) => {
            showError(cause, '更新运行环境状态失败');
            setActionTarget(null);
        },
    });

    const openCreate = () => {
        setEditing(null);
        setCode('');
        setName('');
        setDescription('');
        setSortOrder('50');
        setIsDefaultDebug(false);
        setFormError('');
        setDialogOpen(true);
    };

    const openEdit = (env: RuntimeEnvironment) => {
        setEditing(env);
        setCode(env.code);
        setName(env.name);
        setDescription(env.description ?? '');
        setSortOrder(String(env.sortOrder ?? 50));
        setIsDefaultDebug(env.isDefaultDebug);
        setFormError('');
        setDialogOpen(true);
    };

    const handleSubmit = () => {
        if (!editing && !/^[a-z][a-z0-9_]{1,31}$/.test(code.trim())) {
            setFormError('环境编码须以小写字母开头，仅含小写字母、数字和下划线（2-32 位）');
            return;
        }
        if (!name.trim()) {
            setFormError('请填写环境名称');
            return;
        }
        setFormError('');
        saveMutation.mutate();
    };

    const columns: DataListColumn<RuntimeEnvironment>[] = [
        {
            key: 'code',
            header: '环境编码',
            mono: true,
            width: 140,
            cell: (row) => <code>{row.code}</code>,
        },
        {
            key: 'name',
            header: '环境名称',
            primary: true,
            width: '22%',
            cell: (row) => (
                <div className="flex items-center gap-2">
                    <span>{row.name}</span>
                    {row.isProd ? <StatusPill tone="info" dot={false}>生产主环境</StatusPill> : null}
                    {row.isDefaultDebug ? <StatusPill tone="success" dot={false}>默认调试</StatusPill> : null}
                    {row.isBuiltin ? <StatusPill tone="neutral" dot={false}>内置</StatusPill> : null}
                </div>
            ),
        },
        {
            key: 'description',
            header: '说明',
            truncate: true,
            width: '30%',
            cell: (row) => (
                <span className="wb-list-secondary wb-list-secondary-text">
                    {row.description || '--'}
                </span>
            ),
        },
        {
            key: 'status',
            header: '状态',
            width: 96,
            cell: (row) => (
                <StatusPill tone={row.status === 'ACTIVE' ? 'success' : 'warning'}>
                    {row.status === 'ACTIVE' ? '使用中' : '已归档'}
                </StatusPill>
            ),
        },
        {
            key: 'actions',
            header: '操作',
            align: 'right',
            width: 96,
            cell: (row) => {
                const items: RowActionItem[] = [
                    {
                        key: 'edit',
                        label: `编辑${row.name}`,
                        icon: Pencil,
                        onClick: () => openEdit(row),
                    },
                ];
                if (!row.isBuiltin && !row.isProd) {
                    items.push(row.status === 'ACTIVE'
                        ? {
                            key: 'archive',
                            label: `归档${row.name}`,
                            icon: Archive,
                            onClick: () => setActionTarget(row),
                        }
                        : {
                            key: 'restore',
                            label: `恢复${row.name}`,
                            icon: ArchiveRestore,
                            onClick: () => setActionTarget(row),
                        });
                }
                return <RowActions items={items} maxVisible={2} menuLabel={`${row.name}的更多操作`} />;
            },
        },
    ];

    const rows = envQuery.data ?? [];

    return (
        <section className="parameter-page">
            <div className="parameter-toolbar">
                <div className="parameter-toolbar-filters">
                    <span className="text-sm text-muted-foreground">
                        全平台统一维护的运行环境字典。默认内置生产（prod）与测试（dev）环境，可按需新增额外测试环境（如 uat、sit）。
                    </span>
                </div>
                <div className="parameter-toolbar-actions">
                    <Button type="button" onClick={openCreate}>
                        <Plus aria-hidden="true" />
                        新增测试环境
                    </Button>
                </div>
            </div>

            <div className="parameter-table-panel">
                <DataList
                    rows={rows}
                    columns={columns}
                    rowKey={(row) => row.id}
                    ariaLabel="运行环境列表"
                    minWidth="760px"
                    state={envQuery.isLoading ? 'loading' : envQuery.error ? 'error' : rows.length === 0 ? 'empty' : 'ready'}
                    errorMessage={envQuery.error instanceof Error ? envQuery.error.message : ''}
                    emptyTitle="暂无运行环境"
                    emptyDescription="点击右上角新增测试环境。"
                    errorAction={(
                        <Button type="button" size="sm" variant="outline" onClick={() => void envQuery.refetch()}>
                            重试
                        </Button>
                    )}
                />
            </div>

            <Dialog open={dialogOpen} onOpenChange={setDialogOpen}>
                <DialogContent style={{ maxWidth: '460px' }}>
                    <DialogHeader>
                        <DialogTitle>{editing ? '编辑运行环境' : '新增测试环境'}</DialogTitle>
                        <DialogDescription>
                            全平台参数组和分支同步共享同一套环境编码，确保跨组引用时环境自动对齐。
                        </DialogDescription>
                    </DialogHeader>
                    <div className="px-6 py-4 space-y-3">
                        <label className="block space-y-1 text-sm">
                            <span className="font-medium">环境编码</span>
                            <Input
                                aria-label="环境编码"
                                value={code}
                                disabled={Boolean(editing)}
                                placeholder="例如 uat / sit / pre"
                                onChange={(e) => setCode(e.target.value)}
                            />
                        </label>
                        <label className="block space-y-1 text-sm">
                            <span className="font-medium">环境名称</span>
                            <Input
                                aria-label="环境名称"
                                value={name}
                                placeholder="例如 UAT 验收环境"
                                onChange={(e) => setName(e.target.value)}
                            />
                        </label>
                        <label className="block space-y-1 text-sm">
                            <span className="font-medium">说明（可选）</span>
                            <Input
                                aria-label="环境说明"
                                value={description}
                                placeholder="说明该环境用途"
                                onChange={(e) => setDescription(e.target.value)}
                            />
                        </label>
                        <label className="block space-y-1 text-sm">
                            <span className="font-medium">排序值</span>
                            <Input
                                aria-label="排序值"
                                type="number"
                                value={sortOrder}
                                onChange={(e) => setSortOrder(e.target.value)}
                            />
                        </label>
                        {!editing?.isProd ? (
                            <label className="flex items-center gap-2 text-sm pt-1">
                                <input
                                    type="checkbox"
                                    checked={isDefaultDebug}
                                    onChange={(e) => setIsDefaultDebug(e.target.checked)}
                                />
                                <span>设为画布调试及新分支同步的默认测试环境</span>
                            </label>
                        ) : null}
                        {formError ? <p className="text-xs text-destructive" role="alert">{formError}</p> : null}
                    </div>
                    <DialogFooter>
                        <Button type="button" variant="outline" onClick={() => setDialogOpen(false)}>取消</Button>
                        <Button type="button" disabled={saveMutation.isPending} onClick={handleSubmit}>
                            {saveMutation.isPending ? '保存中…' : '保存'}
                        </Button>
                    </DialogFooter>
                </DialogContent>
            </Dialog>

            <ConfirmDialog
                open={actionTarget != null}
                onOpenChange={(open) => {
                    if (!open) setActionTarget(null);
                }}
                title={actionTarget?.status === 'ACTIVE' ? '归档运行环境' : '恢复运行环境'}
                description={actionTarget?.status === 'ACTIVE'
                    ? `归档后，“${actionTarget.name} (${actionTarget.code})”将不能再被新增或切换用于分支同步和参数配置；历史快照不受影响。`
                    : `恢复后，“${actionTarget?.name ?? ''}”可重新用于参数配置与分支同步。`}
                confirmText={actionTarget?.status === 'ACTIVE' ? '确认归档' : '确认恢复'}
                variant={actionTarget?.status === 'ACTIVE' ? 'warning' : 'default'}
                icon="warning"
                isLoading={statusMutation.isPending}
                onConfirm={async () => {
                    if (actionTarget) await statusMutation.mutateAsync(actionTarget);
                }}
            />
        </section>
    );
}
