import { useMemo, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Pencil, Plus, Send, Trash2 } from 'lucide-react';

import './AlertChannels.css';
import {
    ALERT_CHANNEL_TYPE_OPTIONS,
    createAlertChannel,
    deleteAlertChannel,
    getAlertChannelTypeLabel,
    listAlertChannels,
    testAlertChannel,
    updateAlertChannel,
    type AlertChannel,
    type AlertChannelType,
    type SaveAlertChannelPayload,
} from '../../api/alert';
import { SimpleSelect } from '../../components/SimpleSelect';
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
import { DataList, type DataListColumn } from '../../components/ui/list/DataList';
import { RowActions, type RowActionItem } from '../../components/ui/list/RowActions';
import { StatusPill } from '../../components/ui/list/StatusPill';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';
import { getErrorMessage } from '../../utils/error';
import { formatTimestamp } from './config';

interface AlertChannelsTabProps {
    groupId: number;
    canEdit: boolean;
}

interface ChannelFormState {
    name: string;
    channelType: AlertChannelType;
    endpointUrl: string;
    secret: string;
    clearSecret: boolean;
    enabled: boolean;
}

const INITIAL_FORM: ChannelFormState = {
    name: '',
    channelType: 'FEISHU',
    endpointUrl: '',
    secret: '',
    clearSecret: false,
    enabled: true,
};

export default function AlertChannelsTab({ groupId, canEdit }: AlertChannelsTabProps) {
    const queryClient = useQueryClient();
    const { showSuccess, showError } = useOperationFeedback();

    const [dialogEl, setDialogEl] = useState<HTMLDivElement | null>(null);
    const [dialogOpen, setDialogOpen] = useState(false);
    const [editingChannel, setEditingChannel] = useState<AlertChannel | null>(null);
    const [form, setForm] = useState<ChannelFormState>(INITIAL_FORM);
    const [formError, setFormError] = useState('');
    const [pendingDelete, setPendingDelete] = useState<AlertChannel | null>(null);
    const [testingChannelId, setTestingChannelId] = useState<number | null>(null);

    const channelsQuery = useQuery({
        queryKey: ['alert-channels', groupId],
        queryFn: () => listAlertChannels(groupId),
        enabled: groupId != null,
    });

    const invalidateChannels = () => {
        void queryClient.invalidateQueries({ queryKey: ['alert-channels', groupId] });
        void queryClient.invalidateQueries({ queryKey: ['alert-rules', groupId] });
    };

    const saveMutation = useMutation({
        mutationFn: async (payload: SaveAlertChannelPayload) => {
            if (editingChannel) {
                return updateAlertChannel(groupId, editingChannel.id, payload);
            }
            return createAlertChannel(groupId, payload);
        },
        onSuccess: (saved) => {
            showSuccess(editingChannel ? `通知渠道「${saved.name}」已更新` : `通知渠道「${saved.name}」已创建`);
            invalidateChannels();
            setDialogOpen(false);
            setEditingChannel(null);
            setForm(INITIAL_FORM);
            setFormError('');
        },
        onError: (error) => {
            setFormError(getErrorMessage(error, '保存通知渠道失败'));
        },
    });

    const deleteMutation = useMutation({
        mutationFn: (channelId: number) => deleteAlertChannel(groupId, channelId),
        onSuccess: () => {
            showSuccess(`通知渠道「${pendingDelete?.name ?? ''}」已删除`);
            setPendingDelete(null);
            invalidateChannels();
        },
        onError: (error) => {
            showError(error, '删除通知渠道失败');
            setPendingDelete(null);
        },
    });

    const testMutation = useMutation({
        mutationFn: (channelId: number) => testAlertChannel(groupId, channelId),
        onMutate: (channelId) => {
            setTestingChannelId(channelId);
        },
        onSuccess: (result) => {
            if (result.success) {
                showSuccess(result.message || '测试消息已发送成功');
            } else {
                showError(new Error(result.message || '测试消息发送失败'), '测试发送失败');
            }
            void queryClient.invalidateQueries({ queryKey: ['alert-deliveries', groupId] });
        },
        onError: (error) => {
            showError(error, '测试发送失败');
        },
        onSettled: () => {
            setTestingChannelId(null);
        },
    });

    const openCreateDialog = () => {
        setEditingChannel(null);
        setForm(INITIAL_FORM);
        setFormError('');
        setDialogOpen(true);
    };

    const openEditDialog = (channel: AlertChannel) => {
        setEditingChannel(channel);
        setForm({
            name: channel.name,
            channelType: channel.channelType,
            endpointUrl: '',
            secret: '',
            clearSecret: false,
            enabled: channel.enabled,
        });
        setFormError('');
        setDialogOpen(true);
    };

    const handleSubmit = (event: React.FormEvent) => {
        event.preventDefault();
        const trimmedName = form.name.trim();
        if (!trimmedName) {
            setFormError('请输入通知渠道名称');
            return;
        }
        const trimmedUrl = form.endpointUrl.trim();
        if (!editingChannel && !trimmedUrl) {
            setFormError('请输入 Webhook 地址');
            return;
        }
        setFormError('');
        const payload: SaveAlertChannelPayload = {
            name: trimmedName,
            channelType: form.channelType,
            enabled: form.enabled,
        };
        if (trimmedUrl) {
            payload.endpointUrl = trimmedUrl;
        }
        if (form.clearSecret) {
            payload.clearSecret = true;
        } else if (form.secret.trim()) {
            payload.secret = form.secret.trim();
        }
        saveMutation.mutate(payload);
    };

    const selectedTypeMeta = useMemo(
        () => ALERT_CHANNEL_TYPE_OPTIONS.find((item) => item.value === form.channelType) ?? ALERT_CHANNEL_TYPE_OPTIONS[0],
        [form.channelType],
    );

    const columns: DataListColumn<AlertChannel>[] = useMemo(() => [
        {
            key: 'name',
            header: '渠道名称',
            primary: true,
            cell: (row) => <strong>{row.name}</strong>,
        },
        {
            key: 'channelType',
            header: '渠道类型',
            cell: (row) => getAlertChannelTypeLabel(row.channelType),
        },
        {
            key: 'endpointUrlMasked',
            header: 'Webhook 地址',
            mono: true,
            cell: (row) => <span className="alert-channels-url">{row.endpointUrlMasked}</span>,
        },
        {
            key: 'hasSecret',
            header: '加签 / 密钥',
            cell: (row) => (row.hasSecret ? '已配置' : '未配置'),
        },
        {
            key: 'referencedRuleCount',
            header: '绑定规则',
            cell: (row) => `${row.referencedRuleCount} 条`,
        },
        {
            key: 'enabled',
            header: '状态',
            cell: (row) => (
                <StatusPill tone={row.enabled ? 'success' : 'neutral'}>
                    {row.enabled ? '已启用' : '已停用'}
                </StatusPill>
            ),
        },
        {
            key: 'updatedAt',
            header: '更新时间',
            cell: (row) => formatTimestamp(row.updatedAt ?? row.createdAt),
        },
        ...(canEdit
            ? [{
                key: 'actions',
                header: '操作',
                align: 'right' as const,
                cell: (row: AlertChannel) => {
                    const items: RowActionItem[] = [
                        {
                            key: 'test',
                            label: '测试发送',
                            ariaLabel: `测试发送 ${row.name}`,
                            icon: Send,
                            disabled: testingChannelId === row.id,
                            pending: testingChannelId === row.id,
                            onClick: () => testMutation.mutate(row.id),
                        },
                        {
                            key: 'edit',
                            label: '编辑',
                            ariaLabel: `编辑 ${row.name}`,
                            icon: Pencil,
                            onClick: () => openEditDialog(row),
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
                    return <RowActions items={items} maxVisible={3} />;
                },
            }]
            : []),
    ], [canEdit, testingChannelId, testMutation]);

    const channels = channelsQuery.data ?? [];
    const listState = channelsQuery.isLoading
        ? 'loading'
        : channelsQuery.error
            ? 'error'
            : channels.length === 0
                ? 'empty'
                : 'ready';

    return (
        <div className="alert-channels-tab">
            <div className="alert-channels-header">
                <p className="alert-channels-desc">
                    项目组级告警通知渠道（Webhook 与加签密钥加密保存）。配置完成后，可在「运维中心 → 告警规则」按任务按需绑定。
                </p>
                {canEdit ? (
                    <Button type="button" onClick={openCreateDialog}>
                        <Plus size={16} />
                        新建通知渠道
                    </Button>
                ) : null}
            </div>

            <DataList<AlertChannel>
                rows={channels}
                columns={columns}
                rowKey={(row) => String(row.id)}
                ariaLabel="通知渠道列表"
                state={listState}
                isRefreshing={channelsQuery.isFetching && channels.length > 0}
                errorMessage={channelsQuery.error ? getErrorMessage(channelsQuery.error, '加载通知渠道失败') : ''}
                errorAction={(
                    <Button type="button" variant="outline" size="sm" onClick={() => void channelsQuery.refetch()}>
                        重试
                    </Button>
                )}
                emptyTitle="尚未配置通知渠道"
                emptyDescription={canEdit
                    ? '添加一个飞书、企业微信、钉钉或自定义 Webhook 渠道，即可为关键运维任务开启告警。'
                    : '当前项目组尚未配置通知渠道，请联系项目组管理员添加。'}
                emptyAction={canEdit ? (
                    <Button type="button" onClick={openCreateDialog}>
                        <Plus size={16} />
                        新建通知渠道
                    </Button>
                ) : undefined}
            />

            <Dialog open={dialogOpen} onOpenChange={(open) => {
                setDialogOpen(open);
                if (!open) {
                    setFormError('');
                }
            }}>
                <DialogContent ref={setDialogEl} className="alert-channel-dialog-content">
                    <DialogHeader>
                        <DialogTitle>{editingChannel ? '编辑通知渠道' : '新建通知渠道'}</DialogTitle>
                        <DialogDescription>
                            Webhook 地址与签名密钥均以 AES-256-GCM 加密存储，不会写入 Git 仓库或任务 YAML。
                        </DialogDescription>
                    </DialogHeader>

                    <form id="alert-channel-form" className="alert-channel-form" onSubmit={handleSubmit}>
                        {formError ? (
                            <div className="alert-channel-dialog-error" role="alert">
                                {formError}
                            </div>
                        ) : null}

                        <div className="alert-channel-field">
                            <label htmlFor="alert-channel-name">
                                渠道名称<span className="gs-required">*</span>
                            </label>
                            <input
                                id="alert-channel-name"
                                type="text"
                                maxLength={100}
                                placeholder="例如：数仓核心值班飞书群"
                                value={form.name}
                                onChange={(e) => setForm((prev) => ({ ...prev, name: e.target.value }))}
                            />
                        </div>

                        <div className="alert-channel-field">
                            <label htmlFor="alert-channel-type">
                                渠道类型<span className="gs-required">*</span>
                            </label>
                            <SimpleSelect
                                id="alert-channel-type"
                                value={form.channelType}
                                menuContainer={dialogEl}
                                options={ALERT_CHANNEL_TYPE_OPTIONS.map((opt) => ({
                                    value: opt.value,
                                    label: opt.label,
                                }))}
                                onChange={(value) => setForm((prev) => ({
                                    ...prev,
                                    channelType: value as AlertChannelType,
                                }))}
                            />
                        </div>

                        <div className="alert-channel-field">
                            <label htmlFor="alert-channel-url">
                                Webhook 地址{editingChannel ? '' : <span className="gs-required">*</span>}
                            </label>
                            <input
                                id="alert-channel-url"
                                type="url"
                                placeholder={editingChannel
                                    ? `留空则保留原地址（当前：${editingChannel.endpointUrlMasked}）`
                                    : 'https://...'}
                                value={form.endpointUrl}
                                onChange={(e) => setForm((prev) => ({ ...prev, endpointUrl: e.target.value }))}
                            />
                        </div>

                        <div className="alert-channel-field">
                            <label htmlFor="alert-channel-secret">加签密钥 / 令牌</label>
                            <input
                                id="alert-channel-secret"
                                type="password"
                                disabled={form.clearSecret}
                                placeholder={editingChannel?.hasSecret
                                    ? '留空则保留已配置密钥'
                                    : '可选，按渠道安全配置填写'}
                                value={form.secret}
                                onChange={(e) => setForm((prev) => ({ ...prev, secret: e.target.value }))}
                            />
                            <p className="alert-channel-hint">{selectedTypeMeta.secretHint}</p>
                            {editingChannel?.hasSecret ? (
                                <label className="alert-channel-checkbox">
                                    <input
                                        type="checkbox"
                                        checked={form.clearSecret}
                                        onChange={(e) => setForm((prev) => ({
                                            ...prev,
                                            clearSecret: e.target.checked,
                                            secret: e.target.checked ? '' : prev.secret,
                                        }))}
                                    />
                                    <span>清除已保存的加签密钥</span>
                                </label>
                            ) : null}
                        </div>
                    </form>

                    <DialogFooter className="alert-channel-footer">
                        <label className="alert-channel-checkbox">
                            <input
                                type="checkbox"
                                checked={form.enabled}
                                onChange={(e) => setForm((prev) => ({ ...prev, enabled: e.target.checked }))}
                            />
                            <span>启用该通知渠道</span>
                        </label>
                        <div className="alert-channel-footer-actions">
                            <Button
                                type="button"
                                variant="outline"
                                onClick={() => setDialogOpen(false)}
                                disabled={saveMutation.isPending}
                            >
                                取消
                            </Button>
                            <Button type="submit" form="alert-channel-form" disabled={saveMutation.isPending}>
                                {saveMutation.isPending ? '保存中...' : '保存'}
                            </Button>
                        </div>
                    </DialogFooter>
                </DialogContent>
            </Dialog>

            <ConfirmDialog
                open={Boolean(pendingDelete)}
                title="删除通知渠道"
                description={pendingDelete
                    ? `确认删除通知渠道「${pendingDelete.name}」吗？若该渠道仍被告警规则引用，系统会阻止删除并提示具体规则名称。`
                    : ''}
                confirmText={deleteMutation.isPending ? '删除中...' : '确认删除'}
                variant="destructive"
                icon="warning"
                isLoading={deleteMutation.isPending}
                onOpenChange={(open) => {
                    if (!open) setPendingDelete(null);
                }}
                onConfirm={() => {
                    if (pendingDelete) {
                        deleteMutation.mutate(pendingDelete.id);
                    }
                }}
            />
        </div>
    );
}
