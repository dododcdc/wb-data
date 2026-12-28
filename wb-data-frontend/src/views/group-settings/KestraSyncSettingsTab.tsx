import { useCallback, useMemo, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { AxiosError } from 'axios';
import { Lock, RefreshCw, Trash2 } from 'lucide-react';

import './GitSettings.css';
import { listEnvironments, type RuntimeEnvironment } from '../../api/environments';
import {
    createGitSyncConfig,
    deleteGitSyncConfig,
    getGitConfig,
    getGitSyncConfigs,
    triggerGitSyncConfig,
    updateGitSyncConfigEnv,
    updateGitSyncConfigStatus,
    type GitSyncConfig,
    type GitSyncConfigList,
} from '../../api/gitSettings';
import { SimpleSelect } from '../../components/SimpleSelect';
import { Button } from '../../components/ui/button';
import { ConfirmDialog } from '../../components/ui/confirm-dialog';
import { DataList, type DataListColumn } from '../../components/ui/list/DataList';
import { RowActions, type RowActionItem } from '../../components/ui/list/RowActions';
import { StatusPill } from '../../components/ui/list/StatusPill';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';
import { getErrorMessage } from '../../utils/error';
import { formatTimestamp } from './config';

interface KestraSyncSettingsTabProps {
    groupId: number;
    canEdit: boolean;
    onConfigureGit?: () => void;
}

function formatSyncCron(cron: string | undefined): string {
    if (!cron || cron.trim() === '*/5 * * * *') {
        return '每 5 分钟';
    }
    const stepMatch = /^[*][/](\d+)\s+[*]\s+[*]\s+[*]\s+[*]$/.exec(cron.trim());
    if (stepMatch) {
        return `每 ${stepMatch[1]} 分钟`;
    }
    return cron;
}

const FALLBACK_ENVIRONMENTS: RuntimeEnvironment[] = [
    { id: 1, code: 'prod', name: '生产环境', description: null, isProd: true, isDefaultDebug: false, isBuiltin: true, status: 'ACTIVE', sortOrder: 0, createdAt: '', updatedAt: '' },
    { id: 2, code: 'dev', name: '测试环境', description: null, isProd: false, isDefaultDebug: true, isBuiltin: true, status: 'ACTIVE', sortOrder: 10, createdAt: '', updatedAt: '' },
];

type PendingReplaceConflict =
    | { kind: 'create'; branch: string; envCode?: string; message: string }
    | { kind: 'status'; id: number; branch: string; enabled: boolean; message: string }
    | { kind: 'env'; id: number; branch: string; envCode: string; message: string };

function isConflictError(error: unknown): boolean {
    if (error instanceof AxiosError) {
        return error.response?.status === 409;
    }
    if (typeof error === 'object' && error !== null && 'response' in error) {
        const resp = (error as { response?: { status?: number } }).response;
        return resp?.status === 409;
    }
    return false;
}

const ACTIVE_SYNC_STATUSES = new Set(['CREATED', 'QUEUED', 'RUNNING', 'RETRYING', 'PENDING']);
const SYNC_POLL_INTERVAL_MS = 3_000;

export default function KestraSyncSettingsTab({ groupId, canEdit, onConfigureGit }: KestraSyncSettingsTabProps) {
    const { showSuccess, showError } = useOperationFeedback();
    const queryClient = useQueryClient();
    const [pendingEnvByBranch, setPendingEnvByBranch] = useState<Record<string, string>>({});
    const [pendingConflict, setPendingConflict] = useState<PendingReplaceConflict | null>(null);

    const { data: config, isLoading: configLoading } = useQuery({
        queryKey: ['git-config', groupId],
        queryFn: () => getGitConfig(groupId),
        enabled: groupId != null,
    });

    const syncConfigsQuery = useQuery({
        queryKey: ['git-sync-config', groupId],
        queryFn: () => getGitSyncConfigs(groupId, { includeBranches: false }),
        enabled: groupId != null && !!config,
        refetchInterval: (query) => {
            const configs = query.state.data?.configs ?? [];
            return configs.some((item) => item.lastSyncStatus != null && ACTIVE_SYNC_STATUSES.has(item.lastSyncStatus))
                ? SYNC_POLL_INTERVAL_MS
                : false;
        },
    });
    const syncData = syncConfigsQuery.data;
    const syncLoading = syncConfigsQuery.isLoading;

    const branchesQuery = useQuery({
        queryKey: ['git-sync-branches', groupId],
        queryFn: () => getGitSyncConfigs(groupId, { includeBranches: true }),
        enabled: groupId != null && !!config && canEdit,
        retry: false,
        staleTime: 60_000,
    });

    const { data: envList } = useQuery({
        queryKey: ['runtime-environments', 'ACTIVE'],
        queryFn: () => listEnvironments('ACTIVE').catch(() => FALLBACK_ENVIRONMENTS),
        staleTime: 60_000,
    });

    const environments = useMemo(
        () => (envList && envList.length > 0 ? envList : FALLBACK_ENVIRONMENTS),
        [envList],
    );
    const nonProdEnvironments = useMemo(
        () => environments.filter((env) => !env.isProd),
        [environments],
    );
    const defaultNonProdCode = useMemo(
        () => nonProdEnvironments.find((env) => env.isDefaultDebug)?.code
            ?? nonProdEnvironments[0]?.code
            ?? 'dev',
        [nonProdEnvironments],
    );

    const invalidateSyncConfigs = useCallback(() => {
        void queryClient.invalidateQueries({ queryKey: ['git-sync-config', groupId] });
    }, [groupId, queryClient]);

    const createSyncMutation = useMutation({
        mutationFn: ({ branch, envCode, replaceExisting }: { branch: string; envCode?: string; replaceExisting?: boolean }) => {
            const options: { envCode?: string; replaceExisting?: boolean } = {};
            if (branch !== 'main' && envCode && envCode !== defaultNonProdCode) {
                options.envCode = envCode;
            }
            if (replaceExisting !== undefined) {
                options.replaceExisting = replaceExisting;
            }
            return Object.keys(options).length > 0
                ? createGitSyncConfig(groupId, branch, options)
                : createGitSyncConfig(groupId, branch);
        },
        onSuccess: () => {
            setPendingConflict(null);
            showSuccess('同步分支已添加');
            invalidateSyncConfigs();
        },
        onError: (error, variables) => {
            if (!variables.replaceExisting && isConflictError(error)) {
                setPendingConflict({
                    kind: 'create',
                    branch: variables.branch,
                    envCode: variables.envCode,
                    message: getErrorMessage(error, '该运行环境已被其他启用中的分支占用，是否停用原分支并切换？'),
                });
                return;
            }
            showError(error, '添加同步分支失败');
        },
    });


    const triggerSyncMutation = useMutation({
        mutationFn: (id: number) => triggerGitSyncConfig(groupId, id),
        onSuccess: (response, id) => {
            const nextStatus = response?.status || 'RUNNING';
            const nextSyncAt = response?.triggeredAt ?? new Date().toISOString();
            queryClient.setQueryData<GitSyncConfigList>(['git-sync-config', groupId], (current) => {
                if (!current) return current;
                return {
                    ...current,
                    configs: current.configs.map((item) => (
                        item.id === id
                            ? {
                                ...item,
                                lastSyncStatus: nextStatus,
                                lastSyncAt: nextSyncAt,
                                lastSyncMessage: response?.executionId ?? item.lastSyncMessage,
                            }
                            : item
                    )),
                };
            });
            showSuccess('同步已触发');
        },
        onError: (error) => {
            showError(error, '触发同步失败');
        },
    });

    const deleteSyncMutation = useMutation({
        mutationFn: (id: number) => deleteGitSyncConfig(groupId, id),
        onSuccess: () => {
            showSuccess('已移出同步');
            invalidateSyncConfigs();
        },
        onError: (error) => {
            showError(error, '移出同步失败');
        },
    });

    const updateStatusMutation = useMutation({
        mutationFn: ({ id, enabled, replaceExisting }: { id: number; branch?: string; enabled: boolean; replaceExisting?: boolean }) => (
            replaceExisting === undefined
                ? updateGitSyncConfigStatus(groupId, id, enabled)
                : updateGitSyncConfigStatus(groupId, id, enabled, replaceExisting)
        ),
        onSuccess: () => {
            setPendingConflict(null);
            showSuccess('自动同步状态已更新');
            invalidateSyncConfigs();
        },
        onError: (error, variables) => {
            if (!variables.replaceExisting && isConflictError(error)) {
                setPendingConflict({
                    kind: 'status',
                    id: variables.id,
                    branch: variables.branch ?? '',
                    enabled: variables.enabled,
                    message: getErrorMessage(error, '该运行环境已被其他启用中的分支占用，是否停用原分支并启用当前分支？'),
                });
                return;
            }
            showError(error, '更新同步状态失败');
        },
    });

    const updateEnvMutation = useMutation({
        mutationFn: ({ id, envCode, replaceExisting }: { id: number; branch?: string; envCode: string; replaceExisting?: boolean }) => (
            replaceExisting === undefined
                ? updateGitSyncConfigEnv(groupId, id, envCode)
                : updateGitSyncConfigEnv(groupId, id, envCode, replaceExisting)
        ),
        onSuccess: () => {
            setPendingConflict(null);
            showSuccess('分支运行环境已更新');
            invalidateSyncConfigs();
        },
        onError: (error, variables) => {
            if (!variables.replaceExisting && isConflictError(error)) {
                setPendingConflict({
                    kind: 'env',
                    id: variables.id,
                    branch: variables.branch ?? '',
                    envCode: variables.envCode,
                    message: getErrorMessage(error, '目标运行环境已被其他启用中的分支占用，是否停用原分支并切换？'),
                });
                return;
            }
            showError(error, '更新分支运行环境失败');
        },
    });

    const handleConfirmReplace = async () => {
        if (!pendingConflict) return;
        if (pendingConflict.kind === 'create') {
            await createSyncMutation.mutateAsync({
                branch: pendingConflict.branch,
                envCode: pendingConflict.envCode,
                replaceExisting: true,
            });
        } else if (pendingConflict.kind === 'status') {
            await updateStatusMutation.mutateAsync({
                id: pendingConflict.id,
                branch: pendingConflict.branch,
                enabled: pendingConflict.enabled,
                replaceExisting: true,
            });
        } else {
            await updateEnvMutation.mutateAsync({
                id: pendingConflict.id,
                branch: pendingConflict.branch,
                envCode: pendingConflict.envCode,
                replaceExisting: true,
            });
        }
    };

    const isLoading = configLoading || (!!config && syncLoading);
    const mergedBranches = useMemo(() => {
        const ordered = new Set<string>();
        for (const configItem of syncData?.configs ?? []) {
            if (configItem.branch) ordered.add(configItem.branch);
        }
        for (const branch of branchesQuery.data?.availableBranches ?? syncData?.availableBranches ?? []) {
            if (branch) ordered.add(branch);
        }
        return Array.from(ordered);
    }, [branchesQuery.data?.availableBranches, syncData?.availableBranches, syncData?.configs]);

    const syncRows: SyncBranchRow[] = mergedBranches.map((branch) => {
        const item = syncData?.configs.find((configItem) => configItem.branch === branch);
        const resolvedEnvCode = branch === 'main'
            ? 'prod'
            : (item?.envCode || pendingEnvByBranch[branch] || defaultNonProdCode);
        return {
            branch,
            item,
            envCode: resolvedEnvCode,
            onEnvChange: (nextEnvCode) => {
                if (item) {
                    updateEnvMutation.mutate({ id: item.id, branch, envCode: nextEnvCode });
                } else {
                    setPendingEnvByBranch((prev) => ({ ...prev, [branch]: nextEnvCode }));
                }
            },
            onTrigger: () => item && triggerSyncMutation.mutate(item.id),
            onDelete: () => item && deleteSyncMutation.mutate(item.id),
            onToggle: (enabled) => {
                if (item) {
                    updateStatusMutation.mutate({ id: item.id, branch, enabled });
                } else if (enabled) {
                    createSyncMutation.mutate({ branch, envCode: resolvedEnvCode });
                }
            },
            isTriggering: item ? triggerSyncMutation.isPending && triggerSyncMutation.variables === item.id : false,
            isDeleting: item ? deleteSyncMutation.isPending && deleteSyncMutation.variables === item.id : false,
            isUpdatingEnv: item ? updateEnvMutation.isPending && updateEnvMutation.variables?.id === item.id : false,
            isToggling: item
                ? updateStatusMutation.isPending && updateStatusMutation.variables?.id === item.id
                : createSyncMutation.isPending && createSyncMutation.variables?.branch === branch,
        };
    });

    return (
        <div className="kestra-sync-settings-page">
            <section className="git-settings-section">
                <div className="git-settings-section-header">
                    <div>
                        <h2 className="git-settings-title">自动同步</h2>
                        <p className="git-settings-description">
                            按分支定时同步远程仓库中的任务与脚本，默认{formatSyncCron(syncData?.syncCron)}自动拉取一次。每个运行环境同一时刻最多对应一个启用中的同步分支。
                        </p>
                    </div>
                </div>

                {isLoading ? (
                    <KestraSyncTable rows={[]} canEdit={canEdit} nonProdEnvironments={nonProdEnvironments} isLoading />
                ) : !config ? (
                    <div className="git-sync-empty-state">
                        <p>{canEdit ? '先连接远程仓库，再选择需要自动同步的分支。' : '尚未配置远程仓库，请联系项目组管理员处理。'}</p>
                        {canEdit && onConfigureGit ? (
                            <Button type="button" size="sm" variant="outline" onClick={onConfigureGit}>
                                配置远程仓库
                            </Button>
                        ) : null}
                    </div>
                ) : syncConfigsQuery.isError ? (
                    <div className="git-sync-empty-state" role="alert">
                        <p><strong>同步配置加载失败</strong></p>
                        <p>{getErrorMessage(syncConfigsQuery.error, '请检查网络连接或稍后重试。')}</p>
                        <Button type="button" size="sm" variant="outline" onClick={() => void syncConfigsQuery.refetch()}>
                            重试
                        </Button>
                    </div>
                ) : (
                    <>
                        {branchesQuery.isError ? (
                            <div className="git-sync-inline-warning" role="status">
                                <span>远端分支列表加载失败，已保留当前已配置分支。</span>
                                <Button type="button" size="sm" variant="outline" onClick={() => void branchesQuery.refetch()}>
                                    重试加载分支
                                </Button>
                            </div>
                        ) : null}
                        <KestraSyncTable rows={syncRows} canEdit={canEdit} nonProdEnvironments={nonProdEnvironments} />
                    </>
                )}
            </section>
            <ConfirmDialog
                open={pendingConflict != null}
                onOpenChange={(open) => {
                    if (!open) setPendingConflict(null);
                }}
                title="运行环境占用确认"
                description={pendingConflict?.message ?? ''}
                confirmText="停用原分支并切换"
                variant="warning"
                icon="warning"
                isLoading={createSyncMutation.isPending || updateStatusMutation.isPending || updateEnvMutation.isPending}
                onConfirm={handleConfirmReplace}
            />
        </div>
    );
}

interface SyncBranchRow {
    branch: string;
    item: GitSyncConfig | undefined;
    envCode: string;
    onEnvChange: (envCode: string) => void;
    onTrigger: () => void;
    onDelete: () => void;
    onToggle: (enabled: boolean) => void;
    isTriggering: boolean;
    isDeleting: boolean;
    isUpdatingEnv: boolean;
    isToggling: boolean;
}

function KestraSyncTable({
    rows,
    canEdit,
    nonProdEnvironments,
    isLoading = false,
}: {
    rows: SyncBranchRow[];
    canEdit: boolean;
    nonProdEnvironments: RuntimeEnvironment[];
    isLoading?: boolean;
}) {
    const [expandedErrorBranch, setExpandedErrorBranch] = useState<string | null>(null);
    const nonProdOptions = useMemo(
        () => nonProdEnvironments.map((env) => ({ value: env.code, label: `${env.name} (${env.code})` })),
        [nonProdEnvironments],
    );
    const columns: DataListColumn<SyncBranchRow>[] = [
        {
            key: 'branch',
            header: '分支',
            primary: true,
            width: '24%',
            cell: (row) => <strong>{row.branch}</strong>,
        },
        {
            key: 'envCode',
            header: '运行环境',
            width: 180,
            cell: (row) => {
                if (row.branch === 'main') {
                    return (
                        <StatusPill tone="info" dot={false}>
                            <Lock size={11} className="mr-1 inline-block" aria-hidden="true" />
                            生产环境 (prod)
                        </StatusPill>
                    );
                }
                const matchedEnv = nonProdEnvironments.find((env) => env.code === row.envCode);
                if (!canEdit) {
                    return <span>{matchedEnv ? `${matchedEnv.name} (${matchedEnv.code})` : row.envCode}</span>;
                }
                return (
                    <SimpleSelect
                        size="sm"
                        className="kestra-sync-env-select"
                        ariaLabel={`${row.branch} 运行环境`}
                        value={row.envCode}
                        disabled={row.isUpdatingEnv || row.isToggling}
                        options={nonProdOptions.length > 0
                            ? nonProdOptions
                            : [{ value: row.envCode, label: row.envCode }]}
                        onChange={row.onEnvChange}
                    />
                );
            },
        },
        {
            key: 'lastSyncStatus',
            header: '最近结果',
            width: 200,
            cell: (row) => {
                const status = row.item?.lastSyncStatus;
                const isActive = status != null && ACTIVE_SYNC_STATUSES.has(status);
                const isFailed = status === 'FAILED' || status === 'FAILED_TO_TRIGGER';
                return (
                    <div className="git-sync-result-cell">
                        {status === 'SUCCESS' ? <StatusPill tone="success" dot={false}>同步成功</StatusPill> : null}
                        {status === 'FAILED' ? <StatusPill tone="danger" dot={false}>同步失败</StatusPill> : null}
                        {status === 'FAILED_TO_TRIGGER' ? <StatusPill tone="danger" dot={false}>触发失败</StatusPill> : null}
                        {isActive ? <StatusPill tone="info" dot={false}>同步中</StatusPill> : null}
                        {status !== 'SUCCESS' && !isFailed && !isActive ? <span className="wb-list-action-note">—</span> : null}
                        {isFailed && row.item?.lastSyncMessage ? (
                            <div className="git-sync-error-container">
                                <button
                                    type="button"
                                    className="git-sync-error-toggle"
                                    onClick={() => setExpandedErrorBranch((current) => current === row.branch ? null : row.branch)}
                                >
                                    {expandedErrorBranch === row.branch ? '隐藏同步报错详情' : '查看同步报错详情'}
                                </button>
                                {expandedErrorBranch === row.branch ? <pre className="git-sync-error-details">{row.item.lastSyncMessage}</pre> : null}
                            </div>
                        ) : null}
                    </div>
                );
            },
        },
        {
            key: 'lastSyncAt',
            header: '上次同步时间',
            mono: true,
            width: 172,
            cell: (row) => row.item?.lastSyncAt
                ? formatTimestamp(row.item.lastSyncAt)
                : row.item ? '无' : '未开启自动同步',
        },
        {
            key: 'autoSync',
            header: '自动同步',
            width: 96,
            cell: (row) => {
                const enabled = row.item?.enabled ?? false;
                return canEdit ? (
                    <div className="git-sync-toggle-wrapper">
                        <label className="git-sync-switch">
                            <input
                                type="checkbox"
                                aria-label="启用/禁用自动同步"
                                checked={enabled}
                                disabled={row.isToggling}
                                onChange={(event) => row.onToggle(event.target.checked)}
                            />
                            <span className="git-sync-slider" />
                        </label>
                        {row.isToggling ? <span className="git-sync-toggle-label">更新中...</span> : null}
                    </div>
                ) : (
                    <StatusPill tone={enabled ? 'success' : 'neutral'} dot={false}>
                        {enabled ? '已开启' : '未开启'}
                    </StatusPill>
                );
            },
        },
    ];

    if (canEdit) {
        columns.push({
            key: 'actions',
            header: '操作',
            align: 'right',
            width: 76,
            cell: (row) => {
                if (!row.item) return null;
                const enabled = row.item.enabled;
                const disabledAction = row.isTriggering || row.isDeleting || row.isToggling;
                const actions: RowActionItem[] = [
                    {
                        key: 'trigger',
                        label: `同步一次 ${row.branch}`,
                        icon: RefreshCw,
                        pending: row.isTriggering,
                        disabled: disabledAction || !enabled,
                        onClick: row.onTrigger,
                    },
                ];
                if (!enabled) {
                    actions.push({
                        key: 'delete',
                        label: `移出同步 ${row.branch}`,
                        icon: Trash2,
                        tone: 'danger',
                        pending: row.isDeleting,
                        disabled: disabledAction,
                        onClick: row.onDelete,
                    });
                }
                return <RowActions items={actions} maxVisible={1} menuLabel={`${row.branch}的更多操作`} />;
            },
        });
    }

    return (
        <DataList
            rows={rows}
            columns={columns}
            rowKey={(row) => row.branch}
            ariaLabel="调度同步分支列表"
            minWidth="680px"
            className="wb-kestra-sync-grid wb-list-compact"
            state={isLoading ? 'loading' : rows.length === 0 ? 'empty' : 'ready'}
            emptyTitle="尚未添加同步分支"
            emptyDescription="选择分支后开启自动同步。"
        />
    );
}
