import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useMemo, useState } from 'react';
import { AlertTriangle, Building2, Globe2, Lock, Search } from 'lucide-react';

import {
    getParameterGroupReferences,
    getParameterGroupSharing,
    getShareTargetGroups,
    updateParameterGroupSharing,
    type ParameterGroupSummary,
    type ParameterGroupVisibility,
} from '../../api/parameterGroups';
import { Button } from '../../components/ui/button';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '../../components/ui/dialog';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';
import { getErrorMessage } from '../../utils/error';
import '../../components/parameters/ParameterGroupPage.css';

interface ParameterGroupSharingDialogProps {
    open: boolean;
    groupId: number;
    target: ParameterGroupSummary | null;
    onOpenChange: (open: boolean) => void;
}

const VISIBILITY_OPTIONS: Array<{
    value: ParameterGroupVisibility;
    title: string;
    description: string;
    icon: typeof Lock;
}> = [
    {
        value: 'PRIVATE',
        title: '仅本项目组使用',
        description: '其他项目组无法查看或引用此参数组。',
        icon: Lock,
    },
    {
        value: 'SHARED_GROUPS',
        title: '共享给指定项目组（只读）',
        description: '选中的项目组可在新建/编辑任务时引用此参数组，不可修改。',
        icon: Building2,
    },
    {
        value: 'ALL_GROUPS',
        title: '对全平台所有项目组可见（只读）',
        description: '所有启用中的项目组均可引用此参数组，建议确认不含敏感默认值。',
        icon: Globe2,
    },
];

export default function ParameterGroupSharingDialog({
    open,
    groupId,
    target,
    onOpenChange,
}: ParameterGroupSharingDialogProps) {
    const queryClient = useQueryClient();
    const { showSuccess } = useOperationFeedback();
    const [visibility, setVisibility] = useState<ParameterGroupVisibility>('PRIVATE');
    const [selectedGroupIds, setSelectedGroupIds] = useState<number[]>([]);
    const [groupKeyword, setGroupKeyword] = useState('');
    const [error, setError] = useState('');

    const sharingQuery = useQuery({
        queryKey: ['parameter-group-sharing', groupId, target?.id],
        queryFn: () => getParameterGroupSharing(groupId, target!.id),
        enabled: open && target != null,
    });

    const targetGroupsQuery = useQuery({
        queryKey: ['parameter-group-share-targets', groupId],
        queryFn: () => getShareTargetGroups(groupId),
        enabled: open,
        staleTime: 30_000,
    });

    const referencesQuery = useQuery({
        queryKey: ['parameter-group-references', groupId, target?.id],
        queryFn: () => getParameterGroupReferences(groupId, target!.id),
        enabled: open && target != null,
        staleTime: 30_000,
    });

    useEffect(() => {
        if (!open) {
            setGroupKeyword('');
            setError('');
            return;
        }
        if (sharingQuery.data) {
            setVisibility(sharingQuery.data.visibility ?? 'PRIVATE');
            setSelectedGroupIds(sharingQuery.data.sharedGroupIds ?? []);
        } else if (target) {
            setVisibility(target.visibility ?? 'PRIVATE');
            setSelectedGroupIds([]);
        }
    }, [open, sharingQuery.data, target]);

    const otherGroupRefCount = useMemo(() => {
        const breakdown = referencesQuery.data?.groupBreakdown ?? [];
        return breakdown
            .filter((item) => item.groupId !== groupId)
            .reduce((sum, item) => sum + item.count, 0);
    }, [groupId, referencesQuery.data]);

    const otherGroupNames = useMemo(() => {
        const breakdown = referencesQuery.data?.groupBreakdown ?? [];
        return breakdown
            .filter((item) => item.groupId !== groupId && item.count > 0)
            .map((item) => `${item.groupName} (${item.count}个)`);
    }, [groupId, referencesQuery.data]);

    const filteredTargetGroups = useMemo(() => {
        const list = targetGroupsQuery.data ?? [];
        const needle = groupKeyword.trim().toLowerCase();
        if (!needle) return list;
        return list.filter((g) => g.name.toLowerCase().includes(needle)
            || (g.description ?? '').toLowerCase().includes(needle));
    }, [groupKeyword, targetGroupsQuery.data]);

    const initialVisibility = sharingQuery.data?.visibility ?? target?.visibility ?? 'PRIVATE';
    const initialIds = useMemo(
        () => new Set(sharingQuery.data?.sharedGroupIds ?? []),
        [sharingQuery.data?.sharedGroupIds],
    );
    const hasNarrowingWarning = useMemo(() => {
        if (otherGroupRefCount <= 0) return false;
        if (visibility === 'PRIVATE' && initialVisibility !== 'PRIVATE') {
            return true;
        }
        if (visibility === 'SHARED_GROUPS') {
            const breakdown = referencesQuery.data?.groupBreakdown ?? [];
            const selectedSet = new Set(selectedGroupIds);
            return breakdown.some((item) => item.groupId !== groupId && item.count > 0 && !selectedSet.has(item.groupId));
        }
        if (initialVisibility === 'ALL_GROUPS' && visibility !== 'ALL_GROUPS') {
            return true;
        }
        return false;
    }, [groupId, initialVisibility, otherGroupRefCount, referencesQuery.data, selectedGroupIds, visibility]);

    const mutation = useMutation({
        mutationFn: () => updateParameterGroupSharing(groupId, target!.id, {
            visibility,
            sharedGroupIds: visibility === 'SHARED_GROUPS' ? selectedGroupIds : [],
        }),
        onSuccess: () => {
            showSuccess('共享设置已保存');
            void queryClient.invalidateQueries({ queryKey: ['parameter-groups', groupId] });
            void queryClient.invalidateQueries({ queryKey: ['parameter-group-sharing', groupId, target?.id] });
            onOpenChange(false);
        },
        onError: (cause) => {
            setError(getErrorMessage(cause, '保存共享设置失败'));
        },
    });

    const toggleTargetGroup = (targetId: number) => {
        setSelectedGroupIds((prev) => (
            prev.includes(targetId) ? prev.filter((id) => id !== targetId) : [...prev, targetId]
        ));
    };

    const handleSubmit = async (event: React.FormEvent) => {
        event.preventDefault();
        setError('');
        if (!target) return;
        if (visibility === 'SHARED_GROUPS' && selectedGroupIds.length === 0) {
            setError('请至少选择一个目标项目组，或切换为“仅本项目组使用”。');
            return;
        }
        await mutation.mutateAsync();
    };

    return (
        <Dialog open={open} onOpenChange={onOpenChange}>
            <DialogContent className="parameter-sharing-dialog">
                <DialogHeader>
                    <DialogTitle>共享设置</DialogTitle>
                    <DialogDescription>
                        {target ? `${target.name} (${target.code})` : '配置参数组跨项目组只读引用范围'}
                    </DialogDescription>
                </DialogHeader>

                <form
                    id="parameter-sharing-form"
                    className="dialog-body parameter-sharing-body"
                    onSubmit={handleSubmit}
                >
                        <div className="parameter-sharing-options" role="radiogroup" aria-label="可见范围">
                            {VISIBILITY_OPTIONS.map((option) => {
                                const Icon = option.icon;
                                const active = visibility === option.value;
                                return (
                                    <label
                                        key={option.value}
                                        className={`parameter-sharing-option${active ? ' is-selected' : ''}`}
                                    >
                                        <input
                                            type="radio"
                                            name="visibility"
                                            value={option.value}
                                            checked={active}
                                            onChange={() => {
                                                setVisibility(option.value);
                                                setError('');
                                            }}
                                        />
                                        <Icon size={16} className="parameter-sharing-option-icon" aria-hidden="true" />
                                        <div className="parameter-sharing-option-copy">
                                            <span className="parameter-sharing-option-title">{option.title}</span>
                                            <span className="parameter-sharing-option-desc">{option.description}</span>
                                        </div>
                                    </label>
                                );
                            })}
                        </div>

                        {visibility === 'SHARED_GROUPS' ? (
                            <div className="parameter-sharing-targets">
                                <div className="parameter-sharing-targets-head">
                                    <span>选择可引用的项目组（已选 {selectedGroupIds.length} 个）</span>
                                    <label className="parameter-sharing-target-search">
                                        <Search size={13} aria-hidden="true" />
                                        <input
                                            aria-label="筛选目标项目组"
                                            placeholder="搜索项目组..."
                                            value={groupKeyword}
                                            onChange={(e) => setGroupKeyword(e.target.value)}
                                        />
                                    </label>
                                </div>
                                <div className="parameter-sharing-target-list">
                                    {targetGroupsQuery.isLoading ? (
                                        <p className="parameter-sharing-empty">正在加载项目组列表...</p>
                                    ) : filteredTargetGroups.length === 0 ? (
                                        <p className="parameter-sharing-empty">暂无其他可共享的项目组</p>
                                    ) : (
                                        filteredTargetGroups.map((group) => {
                                            const checked = selectedGroupIds.includes(group.id);
                                            return (
                                                <label key={group.id} className="parameter-sharing-target-item">
                                                    <input
                                                        type="checkbox"
                                                        checked={checked}
                                                        onChange={() => toggleTargetGroup(group.id)}
                                                    />
                                                    <span className="parameter-sharing-target-name">{group.name}</span>
                                                    {initialIds.has(group.id) ? (
                                                        <span className="parameter-sharing-target-tag">已共享</span>
                                                    ) : null}
                                                </label>
                                            );
                                        })
                                    )}
                                </div>
                            </div>
                        ) : null}

                        {hasNarrowingWarning ? (
                            <div className="parameter-sharing-warning" role="status">
                                <AlertTriangle size={15} className="shrink-0" aria-hidden="true" />
                                <span>
                                    当前仍有其他项目组的 {otherGroupRefCount} 个任务在引用此参数组（{otherGroupNames.join('、')}）。
                                    收回权限后，这些任务已有快照不受影响，但下次编辑将无法继续升级版本。
                                </span>
                            </div>
                        ) : null}

                    {error ? <p className="parameter-form-error parameter-sharing-error" role="alert">{error}</p> : null}
                </form>

                <DialogFooter>
                    <Button type="button" variant="outline" onClick={() => onOpenChange(false)}>
                        取消
                    </Button>
                    <Button
                        type="submit"
                        form="parameter-sharing-form"
                        disabled={mutation.isPending || sharingQuery.isLoading}
                    >
                        {mutation.isPending ? '保存中...' : '保存共享设置'}
                    </Button>
                </DialogFooter>
            </DialogContent>
        </Dialog>
    );
}
