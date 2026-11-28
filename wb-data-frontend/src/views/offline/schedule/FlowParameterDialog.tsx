import { useEffect, useMemo, useState } from 'react';
import {
    AlertCircle,
    ChevronDown,
    ChevronRight,
    GripVertical,
    RefreshCw,
    Search,
    Trash2,
    Unlink,
} from 'lucide-react';

import type {
    FlowParameterBinding,
    FlowParameterBindingItem,
    FlowParameterDefinitionSnapshot,
} from '../../../api/offline';
import {
    getAvailableParameterGroups,
    getParameterGroup,
    type ParameterGroup,
    type ParameterGroupSummary,
} from '../../../api/parameterGroups';
import {
    describeParameterDefinition,
    diffParameterDefinitions,
    type ParameterDiffEntry,
} from '../version/flowParameterDiff';
import { SearchableCombobox, type SearchableComboboxOption } from '../../../components/SearchableCombobox';
import { Button } from '../../../components/ui/button';
import { Tooltip, TooltipContent, TooltipProvider, TooltipTrigger } from '../../../components/ui/tooltip';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '../../../components/ui/dialog';
import { getErrorMessage } from '../../../utils/error';

import './FlowParameterDialog.css';

interface FlowParameterDialogProps {
    open: boolean;
    groupId: number;
    binding: FlowParameterBinding | null | undefined;
    onOpenChange: (open: boolean) => void;
    onStage: (binding: FlowParameterBinding | null) => void;
    readOnly?: boolean;
    readOnlyRevision?: string | null;
}

function toBindingItem(group: ParameterGroup): FlowParameterBindingItem {
    return {
        parameterGroupId: group.id,
        scope: group.scope,
        sourceGroupId: group.sourceGroupId,
        sourceGroupName: group.sourceGroupName,
        code: group.code,
        name: group.name,
        boundVersion: group.version,
        currentVersion: group.version,
        status: 'CURRENT',
        definitions: group.definitions.map((definition) => ({
            key: definition.key,
            valueSource: definition.valueSource,
            constantValue: definition.constantValue,
            envValues: definition.envValues,
            format: definition.format,
            offsetDays: definition.offsetDays,
            timeBasis: definition.timeBasis,
            description: definition.description,
            sortOrder: definition.sortOrder,
        })),
    };
}

export function FlowParameterDialog({
    open,
    groupId,
    binding,
    onOpenChange,
    onStage,
    readOnly = false,
    readOnlyRevision,
}: FlowParameterDialogProps) {
    const [availableGroups, setAvailableGroups] = useState<ParameterGroupSummary[]>([]);
    const [boundItems, setBoundItems] = useState<FlowParameterBindingItem[]>([]);
    const [selectedToAddId, setSelectedToAddId] = useState('');
    const [expandedIds, setExpandedIds] = useState<Set<string>>(new Set());
    const [searchFilters, setSearchFilters] = useState<Record<string, string>>({});
    const [loadingGroups, setLoadingGroups] = useState(false);
    const [addingGroup, setAddingGroup] = useState(false);
    const [error, setError] = useState('');
    const [draggedIndex, setDraggedIndex] = useState<number | null>(null);
    const [dragOverIndex, setDragOverIndex] = useState<number | null>(null);
    const [upgradePreview, setUpgradePreview] = useState<{
        index: number;
        group: ParameterGroup;
        diff: ParameterDiffEntry[];
    } | null>(null);

    // Initial load: parse existing bindings from binding prop
    useEffect(() => {
        if (!open) return;
        setError('');
        setSelectedToAddId('');
        setSearchFilters({});
        setUpgradePreview(null);

        if (binding?.bindings && binding.bindings.length > 0) {
            setBoundItems(binding.bindings.map((it) => ({
                ...it,
                definitions: it.definitions.map((d) => ({ ...d })),
            })));
        } else if (binding && (binding.parameterGroupId != null || Boolean(binding.code) || (binding.definitions?.length ?? 0) > 0)) {
            setBoundItems([{
                parameterGroupId: binding.parameterGroupId,
                code: binding.code,
                name: binding.name,
                boundVersion: binding.boundVersion,
                currentVersion: binding.currentVersion,
                status: binding.status,
                definitions: binding.definitions.map((d) => ({ ...d })),
            }]);
        } else {
            setBoundItems([]);
        }

        if (readOnly) {
            setAvailableGroups([]);
            setLoadingGroups(false);
            return;
        }

        setLoadingGroups(true);
        let active = true;
        getAvailableParameterGroups({ groupId, page: 1, size: 100 })
            .then((page) => {
                if (active) {
                    setAvailableGroups(page?.records || []);
                }
            })
            .catch((cause) => {
                if (active) {
                    setError(getErrorMessage(cause, '参数组列表加载失败'));
                }
            })
            .finally(() => {
                if (active) {
                    setLoadingGroups(false);
                }
            });

        return () => {
            active = false;
        };
    }, [binding, groupId, open, readOnly]);

    // Handle adding a new parameter group
    const handleAddGroup = async (targetIdStr: string) => {
        if (readOnly || !targetIdStr) return;
        const targetId = Number(targetIdStr);
        if (boundItems.some((item) => item.parameterGroupId === targetId)) {
            setSelectedToAddId('');
            return;
        }

        setAddingGroup(true);
        setError('');
        try {
            const groupDetail = await getParameterGroup(groupId, targetId);
            const newItem = toBindingItem(groupDetail);
            setBoundItems((prev) => [...prev, newItem]);
            setSelectedToAddId('');
        } catch (cause) {
            setError(getErrorMessage(cause, '添加参数组失败'));
        } finally {
            setAddingGroup(false);
        }
    };

    // Updating an outdated group: value changes require explicit confirmation with a diff;
    // a version bump without value changes applies directly.
    const handleUpgradeGroup = async (item: FlowParameterBindingItem, index: number) => {
        if (readOnly || item.parameterGroupId == null) return;
        setError('');
        try {
            const groupDetail = await getParameterGroup(groupId, item.parameterGroupId);
            const diff = diffParameterDefinitions(item.definitions, groupDetail.definitions);
            if (diff.length === 0) {
                applyUpgrade(index, groupDetail);
            } else {
                setUpgradePreview({ index, group: groupDetail, diff });
            }
        } catch (cause) {
            setError(getErrorMessage(cause, '更新参数组失败'));
        }
    };

    const applyUpgrade = (index: number, groupDetail: ParameterGroup) => {
        if (readOnly) return;
        const updated = toBindingItem(groupDetail);
        setBoundItems((prev) => {
            const next = [...prev];
            next[index] = updated;
            return next;
        });
        setUpgradePreview(null);
    };

    // Handle removing a group
    const handleRemoveGroup = (index: number) => {
        if (readOnly) return;
        setBoundItems((prev) => prev.filter((_, i) => i !== index));
    };

    // Handle moving items up/down
    const handleMove = (fromIndex: number, toIndex: number) => {
        if (
            readOnly
            || fromIndex === toIndex
            || fromIndex < 0
            || toIndex < 0
            || fromIndex >= boundItems.length
            || toIndex >= boundItems.length
        ) {
            return;
        }
        setBoundItems((prev) => {
            const next = [...prev];
            const [moved] = next.splice(fromIndex, 1);
            next.splice(toIndex, 0, moved);
            return next;
        });
    };

    // Toggle expand/collapse
    const toggleExpand = (id: string) => {
        setExpandedIds((prev) => {
            const next = new Set(prev);
            if (next.has(id)) {
                next.delete(id);
            } else {
                next.add(id);
            }
            return next;
        });
    };

    // Options for add selector (excluding already added groups)
    const addOptions: SearchableComboboxOption[] = useMemo(() => {
        const boundIdSet = new Set(boundItems.map((it) => it.parameterGroupId).filter(Boolean));
        return availableGroups
            .filter((g) => !boundIdSet.has(g.id))
            .map((g) => {
                const scopeLabel = g.scope === 'GLOBAL'
                    ? '系统公共'
                    : (g.sourceGroupId != null && g.sourceGroupId !== groupId
                        ? `共享自 ${g.sourceGroupName || '其他组'}`
                        : null);
                return {
                    value: String(g.id),
                    label: g.name,
                    subLabel: scopeLabel ? `${g.code} · ${scopeLabel}` : g.code,
                    badge: `v${g.version}`,
                    count: g.parameterCount,
                    description: g.description,
                    keywords: [g.code, g.name, g.description || '', g.sourceGroupName || '', scopeLabel || ''],
                };
            });
    }, [availableGroups, boundItems, groupId]);

    // Compute merged parameter definitions & overridden status map
    const { mergedDefinitions, overriddenKeysByGroupIndex } = useMemo(() => {
        const merged = new Map<string, FlowParameterDefinitionSnapshot>();
        const overrides: Record<number, Set<string>> = {};

        boundItems.forEach((item, index) => {
            overrides[index] = new Set<string>();
            item.definitions.forEach((def) => {
                if (merged.has(def.key)) {
                    overrides[index].add(def.key);
                } else {
                    merged.set(def.key, def);
                }
            });
        });

        return {
            mergedDefinitions: Array.from(merged.values()),
            overriddenKeysByGroupIndex: overrides,
        };
    }, [boundItems]);

    // Check if configuration changed
    const isUnchanged = useMemo(() => {
        const initialBindings = binding?.bindings && binding.bindings.length > 0
            ? binding.bindings
            : binding?.parameterGroupId != null
                ? [{
                    parameterGroupId: binding.parameterGroupId,
                    code: binding.code,
                    name: binding.name,
                    boundVersion: binding.boundVersion,
                    currentVersion: binding.currentVersion,
                    status: binding.status,
                    definitions: binding.definitions,
                }]
                : [];

        if (initialBindings.length !== boundItems.length) return false;
        return initialBindings.every((init, idx) => {
            const current = boundItems[idx];
            return init.parameterGroupId === current?.parameterGroupId && init.boundVersion === current?.boundVersion;
        });
    }, [binding, boundItems]);

    // Check overall status across bound items
    const compositeStatus = useMemo((): FlowParameterBinding['status'] => {
        if (boundItems.length === 0) return 'CURRENT';
        if (boundItems.some((it) => it.status === 'MISSING')) return 'MISSING';
        if (boundItems.some((it) => it.status === 'REVOKED')) return 'REVOKED';
        if (boundItems.some((it) => it.status === 'ARCHIVED')) return 'ARCHIVED';
        if (boundItems.some((it) => it.status === 'OUTDATED')) return 'OUTDATED';
        return 'CURRENT';
    }, [boundItems]);

    const handleConfirmStage = () => {
        if (readOnly) return;
        if (boundItems.length === 0) {
            onStage(null);
            onOpenChange(false);
            return;
        }

        const primaryGroup = boundItems[0];
        onStage({
            parameterGroupId: primaryGroup.parameterGroupId,
            code: primaryGroup.code,
            name: primaryGroup.name,
            boundVersion: primaryGroup.boundVersion,
            currentVersion: primaryGroup.currentVersion,
            status: compositeStatus,
            definitions: mergedDefinitions,
            bindings: boundItems,
        });
        onOpenChange(false);
    };

    return (
        <TooltipProvider delayDuration={150}>
            <Dialog open={open} onOpenChange={onOpenChange}>
            <DialogContent
                className="flow-parameter-dialog"
                style={{ maxWidth: '640px' }}
                onOpenAutoFocus={(e) => e.preventDefault()}
            >
                <DialogHeader>
                    {readOnly ? (
                        <div className="offline-dialog-title-row">
                            <DialogTitle>任务参数</DialogTitle>
                            <span className="offline-readonly-pill">线上只读</span>
                        </div>
                    ) : (
                        <DialogTitle>任务参数</DialogTitle>
                    )}
                    <DialogDescription>
                        可引用多个参数组。排在靠前的参数组具有更高的参数覆盖优先级。
                    </DialogDescription>
                </DialogHeader>

                <div className="flow-parameter-dialog-body">
                    {/* Add Parameter Group Bar */}
                    {!readOnly ? (
                        <div className="flow-parameter-add-bar">
                            <div className="flow-parameter-add-select">
                                <SearchableCombobox
                                    id="flow-parameter-add-select"
                                    ariaLabel="参数组"
                                    value={selectedToAddId}
                                    options={addOptions}
                                    placeholder={
                                        loadingGroups
                                            ? '正在加载可用参数组…'
                                            : addOptions.length === 0
                                                ? '暂无更多可用参数组'
                                                : '选择或搜索要添加的参数组…'
                                    }
                                    emptyText="未找到匹配的参数组"
                                    disabled={loadingGroups || addingGroup || addOptions.length === 0}
                                    onChange={(val) => {
                                        setSelectedToAddId(val);
                                        void handleAddGroup(val);
                                    }}
                                />
                            </div>
                        </div>
                    ) : null}

                    {/* Bound Parameter Groups List */}
                    <div className="flow-parameter-groups-list">
                        {boundItems.length === 0 ? (
                            <div className="flow-parameter-empty-state">
                                {readOnly ? '当前线上版本未引用任何参数组。' : '尚未引入任何参数组。请在上方选择并添加参数组。'}
                            </div>
                        ) : (
                            boundItems.map((item, index) => {
                                const itemKey = item.parameterGroupId != null ? String(item.parameterGroupId) : (item.code || `group-${index}`);
                                const isExpanded = expandedIds.has(itemKey);
                                const searchFilter = searchFilters[itemKey] || '';
                                const filteredDefinitions = item.definitions.filter((d) => (
                                    d.key.toLowerCase().includes(searchFilter.toLowerCase())
                                    || (d.description && d.description.toLowerCase().includes(searchFilter.toLowerCase()))
                                ));
                                const isDragging = draggedIndex === index;

                                return (
                                    <div
                                        key={itemKey}
                                        className={`flow-parameter-group-card ${isDragging ? 'is-dragging' : ''} ${dragOverIndex === index && !isDragging ? 'is-drag-over' : ''}`}
                                        draggable={!readOnly}
                                        onDragStart={(e) => {
                                            if (readOnly) {
                                                e.preventDefault();
                                                return;
                                            }
                                            if ((e.target as HTMLElement).closest('button, input, [role="button"]')) {
                                                e.preventDefault();
                                                return;
                                            }
                                            setDraggedIndex(index);
                                            e.dataTransfer.effectAllowed = 'move';
                                            e.dataTransfer.setData('text/plain', String(index));
                                        }}
                                        onDragOver={(e) => {
                                            if (readOnly) return;
                                            e.preventDefault();
                                            e.dataTransfer.dropEffect = 'move';
                                            if (dragOverIndex !== index) {
                                                setDragOverIndex(index);
                                            }
                                        }}
                                        onDragLeave={(e) => {
                                            if (readOnly) return;
                                            if (!e.currentTarget.contains(e.relatedTarget as Node)) {
                                                setDragOverIndex(null);
                                            }
                                        }}
                                        onDrop={(e) => {
                                            if (readOnly) return;
                                            e.preventDefault();
                                            const fromStr = e.dataTransfer.getData('text/plain');
                                            const from = fromStr !== '' ? parseInt(fromStr, 10) : draggedIndex;
                                            if (from !== null && !isNaN(from) && from !== index) {
                                                handleMove(from, index);
                                            }
                                            setDraggedIndex(null);
                                            setDragOverIndex(null);
                                        }}
                                        onDragEnd={() => {
                                            if (readOnly) return;
                                            setDraggedIndex(null);
                                            setDragOverIndex(null);
                                        }}
                                    >
                                        {/* Card Header */}
                                        <div className="flow-parameter-card-header">
                                            {!readOnly ? (
                                                <Tooltip>
                                                    <TooltipTrigger asChild>
                                                        <div className="flow-parameter-card-drag-handle">
                                                            <GripVertical size={16} />
                                                        </div>
                                                    </TooltipTrigger>
                                                    <TooltipContent className="tooltip-content z-[2400]" side="top">
                                                        拖拽调整优先级顺序
                                                    </TooltipContent>
                                                </Tooltip>
                                            ) : null}

                                            <Tooltip>
                                                <TooltipTrigger asChild>
                                                    <div className="flow-parameter-card-priority">
                                                        #{index + 1}
                                                    </div>
                                                </TooltipTrigger>
                                                <TooltipContent className="tooltip-content tooltip-content-wrap z-[2400]" side="top">
                                                    优先级序号（排在前面优先级高）
                                                </TooltipContent>
                                            </Tooltip>

                                            <div
                                                className="flow-parameter-card-main-info"
                                                onClick={() => toggleExpand(itemKey)}
                                            >
                                                <span className="flow-parameter-card-name">
                                                    {item.name || item.code}
                                                </span>
                                                <span className="flow-parameter-card-meta">
                                                    v{item.boundVersion} · {item.definitions.length} 个参数
                                                </span>
                                                {item.scope === 'GLOBAL' ? (
                                                    <span className="flow-parameter-badge is-scope-global">系统公共</span>
                                                ) : item.sourceGroupId != null && item.sourceGroupId !== groupId ? (
                                                    <span className="flow-parameter-badge is-scope-shared">
                                                        来自 {item.sourceGroupName || '其他项目组'}
                                                    </span>
                                                ) : null}
                                                {!readOnly && item.status === 'OUTDATED' ? (
                                                    <span className="flow-parameter-badge is-outdated">
                                                        有新版 v{item.currentVersion}
                                                    </span>
                                                ) : !readOnly && item.status === 'REVOKED' ? (
                                                    <span className="flow-parameter-badge is-revoked">共享已撤销</span>
                                                ) : !readOnly && item.status === 'ARCHIVED' ? (
                                                    <span className="flow-parameter-badge is-archived">已归档</span>
                                                ) : !readOnly && item.status === 'MISSING' ? (
                                                    <span className="flow-parameter-badge is-missing">不存在</span>
                                                ) : null}
                                            </div>

                                            <div className="flow-parameter-card-actions">
                                                {!readOnly && item.status === 'OUTDATED' ? (
                                                    <Tooltip>
                                                        <TooltipTrigger asChild>
                                                            <button
                                                                type="button"
                                                                className="flow-parameter-action-btn is-upgrade"
                                                                aria-label="更新到最新版本"
                                                                onClick={() => void handleUpgradeGroup(item, index)}
                                                            >
                                                                <RefreshCw size={13} />
                                                                <span>更新</span>
                                                            </button>
                                                        </TooltipTrigger>
                                                        <TooltipContent className="tooltip-content z-[2400]" side="top">
                                                            更新到最新版本
                                                        </TooltipContent>
                                                    </Tooltip>
                                                ) : null}

                                                {!readOnly ? (
                                                    <Tooltip>
                                                        <TooltipTrigger asChild>
                                                            <button
                                                                type="button"
                                                                className="flow-parameter-action-icon-btn is-remove"
                                                                aria-label="移除此参数组"
                                                                onClick={() => handleRemoveGroup(index)}
                                                            >
                                                                <Trash2 size={14} />
                                                            </button>
                                                        </TooltipTrigger>
                                                        <TooltipContent className="tooltip-content z-[2400]" side="top">
                                                            移除此参数组
                                                        </TooltipContent>
                                                    </Tooltip>
                                                ) : null}

                                                <button
                                                    type="button"
                                                    className="flow-parameter-action-icon-btn"
                                                    aria-label={isExpanded ? '收起参数详情' : '展开参数详情'}
                                                    onClick={() => toggleExpand(itemKey)}
                                                >
                                                    {isExpanded ? <ChevronDown size={15} /> : <ChevronRight size={15} />}
                                                </button>
                                            </div>
                                        </div>

                                        {!readOnly && upgradePreview?.index === index ? (
                                            <div className="flow-parameter-upgrade-preview" role="alert">
                                                <div className="flow-parameter-upgrade-title">
                                                    v{item.boundVersion} → v{upgradePreview.group.version} 的参数变化
                                                </div>
                                                <ul className="flow-parameter-upgrade-diff-list">
                                                    {upgradePreview.diff.map((entry) => (
                                                        <li key={entry.key} className={`is-${entry.kind}`}>
                                                            <code>{entry.key}</code>
                                                            {entry.kind === 'added' ? (
                                                                <span>新增：{entry.after}</span>
                                                            ) : entry.kind === 'removed' ? (
                                                                <span>移除：{entry.before}（SQL 中的该参数升级后将无法解析）</span>
                                                            ) : (
                                                                <span>变更：{entry.before} → {entry.after}</span>
                                                            )}
                                                        </li>
                                                    ))}
                                                </ul>
                                                <div className="flow-parameter-upgrade-actions">
                                                    <Button
                                                        type="button"
                                                        size="sm"
                                                        variant={upgradePreview.diff.some((entry) => entry.kind === 'removed') ? 'destructive' : 'default'}
                                                        onClick={() => applyUpgrade(index, upgradePreview.group)}
                                                    >
                                                        确认升级
                                                    </Button>
                                                    <Button
                                                        type="button"
                                                        size="sm"
                                                        variant="outline"
                                                        onClick={() => setUpgradePreview(null)}
                                                    >
                                                        取消
                                                    </Button>
                                                </div>
                                            </div>
                                        ) : null}

                                        {/* Expanded Definitions Panel */}
                                        {isExpanded ? (
                                            <div
                                                className="flow-parameter-card-body"
                                                draggable={false}
                                                onDragStart={(e) => e.stopPropagation()}
                                            >
                                                {item.definitions.length > 5 ? (
                                                    <div className="flow-parameter-search-bar">
                                                        <Search size={13} className="flow-parameter-search-icon" />
                                                        <input
                                                            type="text"
                                                            placeholder="搜索参数名或描述..."
                                                            value={searchFilter}
                                                            onChange={(e) => {
                                                                setSearchFilters((prev) => ({
                                                                    ...prev,
                                                                    [itemKey]: e.target.value,
                                                                }));
                                                            }}
                                                        />
                                                    </div>
                                                ) : null}

                                                <div className="flow-parameter-items-list">
                                                    {filteredDefinitions.length === 0 ? (
                                                        <div className="flow-parameter-items-empty">无匹配参数</div>
                                                    ) : (
                                                        filteredDefinitions.map((def) => {
                                                            const isOverridden = overriddenKeysByGroupIndex[index]?.has(def.key);

                                                            return (
                                                                <div
                                                                    key={def.key}
                                                                    className={`flow-parameter-item-row ${isOverridden ? 'is-overridden' : ''}`}
                                                                >
                                                                    <div className="flow-parameter-item-left">
                                                                        <code>{def.key}</code>
                                                                        {def.description ? (
                                                                            <span className="flow-parameter-item-desc">
                                                                                ({def.description})
                                                                            </span>
                                                                        ) : null}
                                                                    </div>

                                                                    <div className="flow-parameter-item-right">
                                                                        {isOverridden ? (
                                                                            <Tooltip>
                                                                                <TooltipTrigger asChild>
                                                                                    <span className="flow-parameter-overridden-badge">
                                                                                        已被上层覆盖
                                                                                    </span>
                                                                                </TooltipTrigger>
                                                                                <TooltipContent className="tooltip-content tooltip-content-wrap z-[2400]" side="top">
                                                                                    已被上方更高优先级的参数组覆盖
                                                                                </TooltipContent>
                                                                            </Tooltip>
                                                                        ) : null}
                                                                        <span className="flow-parameter-item-val">
                                                                            {describeParameterDefinition(def)}
                                                                        </span>
                                                                    </div>
                                                                </div>
                                                            );
                                                        })
                                                    )}
                                                </div>
                                            </div>
                                        ) : null}
                                    </div>
                                );
                            })
                        )}
                    </div>

                    {error ? (
                        <div className="flow-parameter-error" role="alert">
                            <AlertCircle size={15} />
                            <span>{error}</span>
                        </div>
                    ) : null}
                </div>

                <DialogFooter className="flow-parameter-dialog-footer">
                    <div>
                        {readOnly ? (
                            <span className="offline-readonly-footer-note">
                                当前为已确认线上快照{readOnlyRevision ? `（${readOnlyRevision.slice(0, 7)}）` : ''}的只读视图
                            </span>
                        ) : boundItems.length > 0 ? (
                            <Button
                                type="button"
                                variant="ghost"
                                size="sm"
                                onClick={() => {
                                    setBoundItems([]);
                                }}
                            >
                                <Unlink size={14} aria-hidden="true" style={{ marginRight: 4 }} /> 清空所有绑定
                            </Button>
                        ) : null}
                    </div>
                    <div className="flow-parameter-dialog-actions">
                        {readOnly ? (
                            <Button type="button" variant="outline" size="sm" onClick={() => onOpenChange(false)}>
                                关闭
                            </Button>
                        ) : (
                            <>
                                <Button type="button" variant="outline" size="sm" onClick={() => onOpenChange(false)}>
                                    取消
                                </Button>
                                <Button
                                    type="button"
                                    size="sm"
                                    disabled={isUnchanged && !error}
                                    onClick={handleConfirmStage}
                                >
                                    暂存绑定
                                </Button>
                            </>
                        )}
                    </div>
                </DialogFooter>
            </DialogContent>
            </Dialog>
        </TooltipProvider>
    );
}
