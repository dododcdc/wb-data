import { useMemo, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Pencil, Plus, RefreshCw, Search, Trash2 } from 'lucide-react';
import { useNavigate } from 'react-router-dom';

import {
    createAlertRule,
    deleteAlertRule,
    listAlertChannels,
    listAlertRules,
    toggleAlertRuleEnabled,
    updateAlertRule,
    type AlertRule,
    type SaveAlertRulePayload,
} from '../../api/alert';
import { SimpleSelect } from '../../components/SimpleSelect';
import { Button } from '../../components/ui/button';
import { ConfirmDialog } from '../../components/ui/confirm-dialog';
import { DataList, type DataListColumn } from '../../components/ui/list/DataList';
import { RowActions, type RowActionItem } from '../../components/ui/list/RowActions';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';
import { useAuthStore } from '../../utils/auth';
import { getErrorMessage } from '../../utils/error';
import { AlertRuleDialog } from './AlertRuleDialog';

interface AlertRulesPanelProps {
    groupId: number;
    canEdit: boolean;
    syncedBranches: string[];
}

const ALL_ENABLED = '__all__';

export function AlertRulesPanel({ groupId, canEdit, syncedBranches }: AlertRulesPanelProps) {
    const queryClient = useQueryClient();
    const navigate = useNavigate();
    const { showSuccess, showError } = useOperationFeedback();
    const systemAdmin = useAuthStore((s) => s.systemAdmin);
    const permissions = useAuthStore((s) => s.permissions);
    const canManageChannels = systemAdmin || permissions.includes('group.settings');

    const [keyword, setKeyword] = useState('');
    const [enabledFilter, setEnabledFilter] = useState<string>(ALL_ENABLED);
    const [dialogOpen, setDialogOpen] = useState(false);
    const [editingRule, setEditingRule] = useState<AlertRule | null>(null);
    const [serverError, setServerError] = useState('');
    const [pendingDelete, setPendingDelete] = useState<AlertRule | null>(null);
    const [togglingId, setTogglingId] = useState<number | null>(null);

    const enabledParam = enabledFilter === 'true' ? true : enabledFilter === 'false' ? false : undefined;

    const rulesQuery = useQuery({
        queryKey: ['alert-rules', groupId, keyword.trim(), enabledFilter],
        queryFn: () => listAlertRules(groupId, {
            keyword: keyword.trim() || undefined,
            enabled: enabledParam,
        }),
    });

    const channelsQuery = useQuery({
        queryKey: ['alert-channels', groupId],
        queryFn: () => listAlertChannels(groupId),
    });

    const invalidateRules = () => {
        void queryClient.invalidateQueries({ queryKey: ['alert-rules', groupId] });
        void queryClient.invalidateQueries({ queryKey: ['alert-channels', groupId] });
    };

    const saveMutation = useMutation({
        mutationFn: (payload: SaveAlertRulePayload) =>
            editingRule ? updateAlertRule(groupId, editingRule.id, payload) : createAlertRule(groupId, payload),
        onSuccess: (saved) => {
            showSuccess(editingRule ? `告警规则「${saved.name}」已更新` : `告警规则「${saved.name}」已创建`);
            setDialogOpen(false);
            setEditingRule(null);
            setServerError('');
            invalidateRules();
        },
        onError: (error) => {
            setServerError(getErrorMessage(error, '保存告警规则失败'));
        },
    });

    const toggleMutation = useMutation({
        mutationFn: ({ ruleId, enabled }: { ruleId: number; enabled: boolean }) =>
            toggleAlertRuleEnabled(groupId, ruleId, enabled),
        onMutate: ({ ruleId }) => setTogglingId(ruleId),
        onSuccess: (updated) => {
            showSuccess(`告警规则「${updated.name}」已${updated.enabled ? '启用' : '停用'}`);
            invalidateRules();
        },
        onError: (error) => {
            showError(error, '更新规则状态失败');
        },
        onSettled: () => setTogglingId(null),
    });

    const deleteMutation = useMutation({
        mutationFn: (ruleId: number) => deleteAlertRule(groupId, ruleId),
        onSuccess: () => {
            showSuccess(`告警规则「${pendingDelete?.name ?? ''}」已删除`);
            setPendingDelete(null);
            invalidateRules();
        },
        onError: (error) => {
            showError(error, '删除告警规则失败');
            setPendingDelete(null);
        },
    });

    const channels = channelsQuery.data ?? [];
    const rules = rulesQuery.data ?? [];

    const columns: DataListColumn<AlertRule>[] = useMemo(() => [
        {
            key: 'name',
            header: '规则名称',
            primary: true,
            cell: (row) => <strong>{row.name}</strong>,
        },
        {
            key: 'scope',
            header: '作用范围',
            cell: (row) => {
                const isGitSyncOnly = row.onGitSyncFailed
                    && !row.onFailed
                    && !row.onTimeout
                    && !row.onKilled
                    && !row.onSlaBreach;
                return (
                    <div className="ops-alert-tags">
                        <span className="ops-alert-tag">
                            {isGitSyncOnly
                                ? 'Git 同步（分支级）'
                                : row.scopeType === 'ALL_FLOWS'
                                    ? '项目组全部任务'
                                    : `指定 ${row.flowPaths.length} 个任务`}
                        </span>
                        <span className="ops-alert-tag">{row.branch || '全部分支'}</span>
                    </div>
                );
            },
        },
        {
            key: 'events',
            header: '触发条件',
            cell: (row) => (
                <div className="ops-alert-tags">
                    {row.onFailed ? (
                        <span className="ops-alert-tag ops-alert-tag--danger">
                            {row.excludeGateFailed ? '执行失败（不含门禁）' : '执行失败'}
                        </span>
                    ) : null}
                    {row.onTimeout ? (
                        <span className="ops-alert-tag ops-alert-tag--warning">
                            超时 {row.timeoutMinutes}m
                        </span>
                    ) : null}
                    {row.onSlaBreach && row.slaDeadlineTime ? (
                        <span className="ops-alert-tag ops-alert-tag--warning">
                            SLA {row.slaDeadlineTime}
                        </span>
                    ) : null}
                    {row.onGitSyncFailed ? (
                        <span className="ops-alert-tag ops-alert-tag--danger">同步失败</span>
                    ) : null}
                    {row.onRecovery ? (
                        <span className="ops-alert-tag ops-alert-tag--success">恢复通知</span>
                    ) : null}
                    {row.onKilled ? (
                        <span className="ops-alert-tag">执行中止</span>
                    ) : null}
                    {row.cooldownMinutes ? (
                        <span className="ops-alert-tag">冷却 {row.cooldownMinutes}m</span>
                    ) : null}
                    {row.quietHoursStart && row.quietHoursEnd ? (
                        <span className="ops-alert-tag">
                            免打扰 {row.quietHoursStart}-{row.quietHoursEnd}
                        </span>
                    ) : null}
                </div>
            ),
        },
        {
            key: 'channels',
            header: '通知渠道',
            cell: (row) => (
                <div className="ops-alert-tags">
                    {row.channels.map((ch) => (
                        <span key={ch.id} className="ops-alert-tag">
                            {ch.name}{!ch.enabled ? '（已停用）' : ''}
                        </span>
                    ))}
                </div>
            ),
        },
        {
            key: 'enabled',
            header: '状态',
            cell: (row) => (
                <button
                    type="button"
                    className={`ops-alert-toggle-btn ${row.enabled ? 'is-enabled' : ''}`}
                    disabled={!canEdit || togglingId === row.id}
                    onClick={() => toggleMutation.mutate({ ruleId: row.id, enabled: !row.enabled })}
                    title={canEdit ? (row.enabled ? '点击停用规则' : '点击启用规则') : undefined}
                >
                    {row.enabled ? '已启用' : '已停用'}
                </button>
            ),
        },
        ...(canEdit
            ? [{
                key: 'actions',
                header: '操作',
                align: 'right' as const,
                cell: (row: AlertRule) => {
                    const actions: RowActionItem[] = [
                        {
                            key: 'edit',
                            label: '编辑',
                            ariaLabel: `编辑 ${row.name}`,
                            icon: Pencil,
                            onClick: () => {
                                setEditingRule(row);
                                setServerError('');
                                setDialogOpen(true);
                            },
                        },
                        {
                            key: 'delete',
                            label: '删除',
                            ariaLabel: `删除 ${row.name}`,
                            icon: Trash2,
                            tone: 'danger',
                            onClick: () => setPendingDelete(row),
                        },
                    ];
                    return <RowActions items={actions} maxVisible={2} />;
                },
            }]
            : []),
    ], [canEdit, togglingId, toggleMutation]);

    const hasFilter = Boolean(keyword.trim()) || enabledFilter !== ALL_ENABLED;
    const listState = rulesQuery.isLoading
        ? 'loading'
        : rulesQuery.error
            ? 'error'
            : rules.length === 0
                ? (hasFilter ? 'filtered-empty' : 'empty')
                : 'ready';

    return (
        <div className="wb-list-panel">
            {!channelsQuery.isLoading && channels.length === 0 ? (
                <div className="ops-alerts-banner">
                    <span>
                        {canManageChannels
                            ? '当前项目组尚未配置通知渠道，创建告警规则前请先添加至少一个飞书、企微、钉钉或 Webhook 渠道。'
                            : '当前项目组尚未配置通知渠道，请联系项目组管理员在「项目组设置 → 通知渠道」中添加。'}
                    </span>
                    {canManageChannels ? (
                        <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            onClick={() => navigate('/group-settings?tab=alerts')}
                        >
                            前往配置通知渠道
                        </Button>
                    ) : null}
                </div>
            ) : null}

            <div className="wb-list-toolbar">
                <div className="wb-list-search">
                    <Search size={14} />
                    <input
                        aria-label="搜索告警规则"
                        placeholder="搜索规则名、任务路径或渠道..."
                        value={keyword}
                        onChange={(e) => setKeyword(e.target.value)}
                    />
                </div>
                <SimpleSelect
                    id="alert-rule-status-filter"
                    value={enabledFilter}
                    className="wb-list-select ops-alerts-select"
                    options={[
                        { value: ALL_ENABLED, label: '全部状态' },
                        { value: 'true', label: '已启用' },
                        { value: 'false', label: '已停用' },
                    ]}
                    onChange={setEnabledFilter}
                />
                <div className="wb-list-toolbar__spacer">
                    <Button
                        type="button"
                        variant="outline"
                        onClick={() => void rulesQuery.refetch()}
                        disabled={rulesQuery.isFetching}
                    >
                        <RefreshCw size={14} />
                        刷新
                    </Button>
                    {canEdit ? (
                        <Button
                            type="button"
                            onClick={() => {
                                setEditingRule(null);
                                setServerError('');
                                setDialogOpen(true);
                            }}
                        >
                            <Plus size={15} />
                            新建告警规则
                        </Button>
                    ) : null}
                </div>
            </div>

            <div className="wb-list-table-wrap">
                <DataList<AlertRule>
                    rows={rules}
                    columns={columns}
                    rowKey={(row) => String(row.id)}
                    ariaLabel="告警规则列表"
                    state={listState}
                    isRefreshing={rulesQuery.isFetching && rules.length > 0}
                    errorMessage={rulesQuery.error ? getErrorMessage(rulesQuery.error, '加载告警规则失败') : ''}
                    errorAction={(
                        <Button type="button" variant="outline" size="sm" onClick={() => void rulesQuery.refetch()}>
                            重试
                        </Button>
                    )}
                    emptyTitle="暂无告警规则"
                    emptyDescription="WB Data 默认不对任务发送告警。你可以按需为关键离线任务配置失败告警或运行超时告警。"
                    emptyAction={canEdit && channels.length > 0 ? (
                        <Button
                            type="button"
                            onClick={() => {
                                setEditingRule(null);
                                setServerError('');
                                setDialogOpen(true);
                            }}
                        >
                            <Plus size={15} />
                            新建告警规则
                        </Button>
                    ) : undefined}
                    filteredEmptyTitle="未找到匹配的告警规则"
                    filteredEmptyDescription="请调整搜索关键词或状态筛选条件。"
                    filteredEmptyAction={(
                        <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            onClick={() => {
                                setKeyword('');
                                setEnabledFilter(ALL_ENABLED);
                            }}
                        >
                            重置筛选
                        </Button>
                    )}
                />
            </div>

            <AlertRuleDialog
                open={dialogOpen}
                groupId={groupId}
                editingRule={editingRule}
                channels={channels}
                syncedBranches={syncedBranches}
                canManageChannels={canManageChannels}
                submitting={saveMutation.isPending}
                serverError={serverError}
                onConfigureChannels={() => {
                    setDialogOpen(false);
                    setServerError('');
                    navigate('/group-settings?tab=alerts');
                }}
                onOpenChange={(open) => {
                    setDialogOpen(open);
                    if (!open) setServerError('');
                }}
                onSubmit={(payload) => saveMutation.mutate(payload)}
            />

            <ConfirmDialog
                open={Boolean(pendingDelete)}
                title="删除告警规则"
                description={pendingDelete ? `确认删除告警规则「${pendingDelete.name}」吗？删除后将不再按该规则发送通知，历史发送记录会保留。` : ''}
                confirmText={deleteMutation.isPending ? '删除中...' : '确认删除'}
                variant="destructive"
                icon="warning"
                isLoading={deleteMutation.isPending}
                onOpenChange={(open) => {
                    if (!open) setPendingDelete(null);
                }}
                onConfirm={() => {
                    if (pendingDelete) deleteMutation.mutate(pendingDelete.id);
                }}
            />
        </div>
    );
}
