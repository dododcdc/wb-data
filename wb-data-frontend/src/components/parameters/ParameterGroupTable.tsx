import { useMemo } from 'react';
import { Archive, ArchiveRestore, ArrowLeftRight, Braces, Eye, Pencil, Share2 } from 'lucide-react';
import type { ParameterGroupSummary } from '../../api/parameterGroups';
import { Button } from '../../components/ui/button';
import { DataList, type DataListColumn } from '../../components/ui/list/DataList';
import { RowActions, type RowActionItem } from '../../components/ui/list/RowActions';
import { StatusPill } from '../../components/ui/list/StatusPill';
import { OwnerCell } from '../../components/owner/OwnerCell';

interface ParameterGroupTableProps {
    data: ParameterGroupSummary[];
    mode?: 'group' | 'shared' | 'global';
    canWrite: boolean;
    canManageOthersOwnership?: boolean;
    currentUserId?: number | null;
    isLoading: boolean;
    isRefreshing: boolean;
    errorMessage: string;
    hasActiveFilter: boolean;
    hasFooter: boolean;
    selectedIds?: number[];
    onToggleRow?: (id: number) => void;
    onToggleAll?: (checked: boolean) => void;
    onPreview: (record: ParameterGroupSummary) => void;
    onEdit: (record: ParameterGroupSummary) => void;
    onManageSharing?: (record: ParameterGroupSummary) => void;
    onTransferOwner?: (record: ParameterGroupSummary) => void;
    onAction: (record: ParameterGroupSummary) => void;
    onCreate: () => void;
    onClearFilters: () => void;
    onRetry: () => void;
}

function formatUpdatedAt(value: string) {
    return new Intl.DateTimeFormat('zh-CN', {
        month: '2-digit',
        day: '2-digit',
        hour: '2-digit',
        minute: '2-digit',
        hour12: false,
    }).format(new Date(value));
}

export function ParameterGroupTable(props: ParameterGroupTableProps) {
    const {
        data,
        mode,
        canWrite,
        canManageOthersOwnership = false,
        currentUserId = null,
        isLoading,
        isRefreshing,
        errorMessage,
        hasActiveFilter,
        hasFooter,
        selectedIds = [],
        onToggleRow,
        onToggleAll,
        onPreview,
        onEdit,
        onManageSharing,
        onTransferOwner,
        onAction,
        onCreate,
        onClearFilters,
        onRetry,
    } = props;

    const tableMode = mode ?? 'group';
    const isReadOnlyTab = tableMode === 'shared';

    const canMutateRecord = (record: ParameterGroupSummary) => {
        if (!canWrite || isReadOnlyTab) return false;
        if (tableMode === 'global') return true;
        return Boolean(
            canManageOthersOwnership
            || (currentUserId != null && record.ownerUserId === currentUserId),
        );
    };

    const canTransferRecord = (record: ParameterGroupSummary) =>
        canMutateRecord(record);

    const getActions = (record: ParameterGroupSummary): RowActionItem[] => {
        const actions: RowActionItem[] = [
            {
                key: 'preview',
                label: `预览${record.name}`,
                icon: Eye,
                onClick: () => onPreview(record),
            },
        ];
        const mutable = canMutateRecord(record);
        if (mutable && record.status === 'ACTIVE') {
            actions.push({
                key: 'edit',
                label: `编辑${record.name}`,
                icon: Pencil,
                onClick: () => onEdit(record),
            });
        }
        if (tableMode === 'group' && onManageSharing && canWrite && record.status === 'ACTIVE') {
            actions.push({
                key: 'manage-sharing',
                label: '共享设置',
                icon: Share2,
                onClick: () => onManageSharing(record),
            });
        }
        if (tableMode === 'group' && onTransferOwner && canTransferRecord(record)) {
            actions.push({
                key: 'transfer-owner',
                label: '转移负责人',
                icon: ArrowLeftRight,
                onClick: () => onTransferOwner(record),
            });
        }
        if (mutable && record.status === 'ACTIVE') {
            actions.push({
                key: 'archive',
                label: `归档${record.name}`,
                icon: Archive,
                onClick: () => onAction(record),
            });
        } else if (mutable) {
            actions.push({
                key: 'restore',
                label: `恢复${record.name}`,
                icon: ArchiveRestore,
                onClick: () => onAction(record),
            });
        }
        return actions;
    };

    const columns: DataListColumn<ParameterGroupSummary>[] = [
        {
            key: 'identity',
            header: '参数组',
            primary: true,
            truncate: true,
            width: '22%',
            cell: (record) => <span title={record.name}>{record.name}</span>,
        },
        {
            key: 'description',
            header: '说明',
            truncate: true,
            width: '26%',
            cell: (record) => (
                <span className="wb-list-secondary wb-list-secondary-text" title={record.description || undefined}>
                    {record.description || '--'}
                </span>
            ),
        },
        {
            key: 'parameterCount',
            header: '参数',
            mono: true,
            width: 96,
            cell: (record) => `${record.parameterCount} 个参数`,
        },
        {
            key: 'version',
            header: '版本',
            mono: true,
            width: 72,
            cell: (record) => `v${record.version}`,
        },
        {
            key: 'status',
            header: '状态',
            width: 92,
            cell: (record) => (
                <StatusPill tone={record.status === 'ACTIVE' ? 'success' : 'warning'}>
                    {record.status === 'ACTIVE' ? '使用中' : '已归档'}
                </StatusPill>
            ),
        },
        ...(tableMode === 'group'
            ? [{
                key: 'visibility',
                header: '共享范围',
                width: 124,
                cell: (record: ParameterGroupSummary) => {
                    if (record.visibility === 'ALL_GROUPS') {
                        return <span className="parameter-scope-badge is-global">全平台只读</span>;
                    }
                    if (record.visibility === 'SHARED_GROUPS') {
                        const count = record.sharedGroupCount ?? 0;
                        return <span className="parameter-scope-badge is-shared">共享 {count} 组</span>;
                    }
                    return <span className="parameter-scope-badge">仅本组</span>;
                },
            } satisfies DataListColumn<ParameterGroupSummary>]
            : [{
                key: 'sourceScope',
                header: '来源',
                width: 140,
                truncate: true,
                cell: (record: ParameterGroupSummary) => (
                    tableMode === 'global' || record.scope === 'GLOBAL'
                        ? <span className="parameter-scope-badge is-global">系统公共</span>
                        : <span className="parameter-scope-badge is-shared">{record.sourceGroupName || '其他项目组'}</span>
                ),
            } satisfies DataListColumn<ParameterGroupSummary>]),
        ...(tableMode === 'global' ? [] : [{
            key: 'owner',
            header: '负责人',
            truncate: true,
            width: 136,
            cell: (record: ParameterGroupSummary) => (
                <OwnerCell
                    name={record.ownerName}
                    username={record.ownerUsername}
                    status={record.ownerStatus}
                />
            ),
        } satisfies DataListColumn<ParameterGroupSummary>]),
        {
            key: 'updatedAt',
            header: '最近更新',
            mono: true,
            width: 120,
            cell: (record) => formatUpdatedAt(record.updatedAt),
        },
        {
            key: 'actions',
            header: '操作',
            align: 'right',
            width: 96,
            cell: (record) => (
                <RowActions
                    items={getActions(record)}
                    maxVisible={canWrite && record.status === 'ACTIVE' ? 2 : 1}
                    menuLabel={`${record.name}的更多操作`}
                />
            ),
        },
    ];

    const state = isLoading && data.length === 0
        ? 'loading'
        : errorMessage && data.length === 0
            ? 'error'
            : data.length === 0
                ? hasActiveFilter ? 'filtered-empty' : 'empty'
                : 'ready';

    const selectedKeySet = useMemo(() => new Set(selectedIds), [selectedIds]);

    return (
        <DataList
            rows={data}
            columns={columns}
            rowKey={(record) => record.id}
            ariaLabel="参数组列表"
            minWidth="900px"
            state={state}
            isRefreshing={isRefreshing}
            errorMessage={errorMessage}
            hasFooter={hasFooter}
            selectable={canWrite && Boolean(onToggleRow && onToggleAll)}
            selectedKeys={selectedKeySet}
            isRowSelectable={canTransferRecord}
            onToggleRow={(key) => onToggleRow?.(Number(key))}
            onToggleAll={onToggleAll}
            emptyIcon={<Braces size={32} />}
            emptyTitle="还没有参数组"
            emptyDescription="创建一组可复用的参数，在多个任务中保持一致。"
            emptyAction={canWrite ? <Button type="button" size="sm" onClick={onCreate}>新建参数组</Button> : undefined}
            filteredEmptyTitle="没有匹配的参数组"
            filteredEmptyDescription="当前搜索或状态筛选没有结果，清空后查看全部参数组。"
            filteredEmptyAction={<Button type="button" size="sm" variant="outline" onClick={onClearFilters}>清空筛选</Button>}
            errorAction={<Button type="button" size="sm" variant="outline" onClick={onRetry}>重试</Button>}
        />
    );
}
