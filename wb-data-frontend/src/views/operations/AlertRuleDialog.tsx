import { useEffect, useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Search } from 'lucide-react';

import {
    getAlertChannelTypeLabel,
    listAlertFlowCandidates,
    type AlertChannel,
    type AlertRule,
    type AlertScopeType,
    type SaveAlertRulePayload,
} from '../../api/alert';
import { SimpleSelect } from '../../components/SimpleSelect';
import { Button } from '../../components/ui/button';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '../../components/ui/dialog';

interface AlertRuleDialogProps {
    open: boolean;
    groupId: number;
    editingRule: AlertRule | null;
    channels: AlertChannel[];
    syncedBranches: string[];
    submitting: boolean;
    serverError: string;
    onOpenChange: (open: boolean) => void;
    onSubmit: (payload: SaveAlertRulePayload) => void;
}

const ALL_BRANCHES_VALUE = '__all_branches__';

export function AlertRuleDialog({
    open,
    groupId,
    editingRule,
    channels,
    syncedBranches,
    submitting,
    serverError,
    onOpenChange,
    onSubmit,
}: AlertRuleDialogProps) {
    const [name, setName] = useState('');
    const [enabled, setEnabled] = useState(true);
    const [scopeType, setScopeType] = useState<AlertScopeType>('SELECTED_FLOWS');
    const [branch, setBranch] = useState<string>(ALL_BRANCHES_VALUE);
    const [selectedFlowPaths, setSelectedFlowPaths] = useState<string[]>([]);
    const [flowKeyword, setFlowKeyword] = useState('');
    const [onFailed, setOnFailed] = useState(true);
    const [excludeGateFailed, setExcludeGateFailed] = useState(false);
    const [onTimeout, setOnTimeout] = useState(false);
    const [timeoutMinutes, setTimeoutMinutes] = useState('30');
    const [onRecovery, setOnRecovery] = useState(false);
    const [onKilled, setOnKilled] = useState(false);
    const [selectedChannelIds, setSelectedChannelIds] = useState<number[]>([]);
    const [mentionOwner, setMentionOwner] = useState(true);
    const [localError, setLocalError] = useState('');

    useEffect(() => {
        if (!open) return;
        if (editingRule) {
            setName(editingRule.name);
            setEnabled(editingRule.enabled);
            setScopeType(editingRule.scopeType);
            setBranch(editingRule.branch || ALL_BRANCHES_VALUE);
            setSelectedFlowPaths(editingRule.flowPaths);
            setOnFailed(editingRule.onFailed);
            setExcludeGateFailed(editingRule.excludeGateFailed);
            setOnTimeout(editingRule.onTimeout);
            setTimeoutMinutes(String(editingRule.timeoutMinutes ?? 30));
            setOnRecovery(editingRule.onRecovery);
            setOnKilled(editingRule.onKilled);
            setSelectedChannelIds(editingRule.channelIds);
            setMentionOwner(editingRule.mentionOwner);
        } else {
            setName('');
            setEnabled(true);
            setScopeType('SELECTED_FLOWS');
            setBranch(syncedBranches.includes('main') ? 'main' : ALL_BRANCHES_VALUE);
            setSelectedFlowPaths([]);
            setOnFailed(true);
            setExcludeGateFailed(false);
            setOnTimeout(false);
            setTimeoutMinutes('30');
            setOnRecovery(false);
            setOnKilled(false);
            setSelectedChannelIds(channels.length === 1 && channels[0].enabled ? [channels[0].id] : []);
            setMentionOwner(true);
        }
        setFlowKeyword('');
        setLocalError('');
    }, [open, editingRule, channels, syncedBranches]);

    const effectiveBranch = branch === ALL_BRANCHES_VALUE ? undefined : branch;

    const flowCandidatesQuery = useQuery({
        queryKey: ['alert-flow-candidates', groupId, effectiveBranch ?? '__all__'],
        queryFn: () => listAlertFlowCandidates(groupId, effectiveBranch ? { branch: effectiveBranch } : undefined),
        enabled: open && scopeType === 'SELECTED_FLOWS',
    });

    const filteredCandidates = useMemo(() => {
        const list = flowCandidatesQuery.data ?? [];
        const kw = flowKeyword.trim().toLowerCase();
        if (!kw) return list;
        return list.filter((item) =>
            item.flowPath.toLowerCase().includes(kw)
            || (item.flowId ?? '').toLowerCase().includes(kw)
            || (item.ownerName ?? '').toLowerCase().includes(kw),
        );
    }, [flowCandidatesQuery.data, flowKeyword]);

    const branchOptions = useMemo(() => {
        const set = new Set<string>(syncedBranches);
        if (editingRule?.branch) set.add(editingRule.branch);
        return [
            { value: ALL_BRANCHES_VALUE, label: '全部已同步分支' },
            ...Array.from(set).map((item) => ({ value: item, label: item })),
        ];
    }, [syncedBranches, editingRule?.branch]);

    const toggleFlowPath = (path: string) => {
        setSelectedFlowPaths((prev) =>
            prev.includes(path) ? prev.filter((item) => item !== path) : [...prev, path],
        );
    };

    const toggleChannelId = (channelId: number) => {
        setSelectedChannelIds((prev) =>
            prev.includes(channelId) ? prev.filter((item) => item !== channelId) : [...prev, channelId],
        );
    };

    const canEnableRecovery = onFailed || onTimeout;

    const handleSubmit = (event: React.FormEvent) => {
        event.preventDefault();
        const trimmedName = name.trim();
        if (!trimmedName) {
            setLocalError('请输入告警规则名称');
            return;
        }
        if (scopeType === 'SELECTED_FLOWS' && selectedFlowPaths.length === 0) {
            setLocalError('按指定任务告警时，请至少选择一个任务');
            return;
        }
        if (!onFailed && !onTimeout && !onKilled) {
            setLocalError('请至少勾选一种触发事件（执行失败、运行超时或执行中止）');
            return;
        }
        let parsedTimeout: number | null = null;
        if (onTimeout) {
            parsedTimeout = Number.parseInt(timeoutMinutes, 10);
            if (!Number.isFinite(parsedTimeout) || parsedTimeout < 1 || parsedTimeout > 10080) {
                setLocalError('运行超时阈值需为 1 到 10080 之间的整数分钟');
                return;
            }
        }
        if (selectedChannelIds.length === 0) {
            setLocalError('请至少绑定一个通知渠道');
            return;
        }

        setLocalError('');
        onSubmit({
            name: trimmedName,
            enabled,
            scopeType,
            branch: effectiveBranch ?? null,
            flowPaths: scopeType === 'SELECTED_FLOWS' ? selectedFlowPaths : [],
            onFailed,
            excludeGateFailed: onFailed ? excludeGateFailed : false,
            onTimeout,
            timeoutMinutes: parsedTimeout,
            onRecovery: canEnableRecovery ? onRecovery : false,
            onKilled,
            channelIds: selectedChannelIds,
            mentionOwner,
        });
    };

    const displayError = localError || serverError;

    return (
        <Dialog open={open} onOpenChange={onOpenChange}>
            <DialogContent className="ops-rule-dialog-content">
                <DialogHeader>
                    <DialogTitle>{editingRule ? '编辑告警规则' : '新建告警规则'}</DialogTitle>
                    <DialogDescription>
                        告警规则仅对已发布同步的运维执行生效，不会对画布调试执行触发通知。
                    </DialogDescription>
                </DialogHeader>

                <form className="ops-rule-form" onSubmit={handleSubmit}>
                    {displayError ? (
                        <div className="ops-rule-error" role="alert">
                            {displayError}
                        </div>
                    ) : null}

                    <div className="ops-rule-field">
                        <label htmlFor="alert-rule-name">规则名称 *</label>
                        <input
                            id="alert-rule-name"
                            type="text"
                            maxLength={100}
                            placeholder="例如：核心数仓主链路失败与超时告警"
                            value={name}
                            onChange={(e) => setName(e.target.value)}
                        />
                    </div>

                    <div className="ops-rule-row-2">
                        <div className="ops-rule-field">
                            <label htmlFor="alert-rule-scope">作用范围</label>
                            <SimpleSelect
                                id="alert-rule-scope"
                                value={scopeType}
                                options={[
                                    { value: 'SELECTED_FLOWS', label: '指定任务（按需选择）' },
                                    { value: 'ALL_FLOWS', label: '项目组全部任务' },
                                ]}
                                onChange={(val) => setScopeType(val as AlertScopeType)}
                            />
                        </div>

                        <div className="ops-rule-field">
                            <label htmlFor="alert-rule-branch">限定分支</label>
                            <SimpleSelect
                                id="alert-rule-branch"
                                value={branch}
                                options={branchOptions}
                                onChange={setBranch}
                            />
                        </div>
                    </div>

                    {scopeType === 'SELECTED_FLOWS' ? (
                        <div className="ops-rule-field">
                            <label>选择任务（已选 {selectedFlowPaths.length} 个）*</label>
                            <div className="ops-rule-picker-box">
                                <div className="ops-rule-picker-search">
                                    <Search size={14} />
                                    <input
                                        type="text"
                                        aria-label="搜索任务路径或标识"
                                        placeholder="搜索任务名称、路径或负责人..."
                                        value={flowKeyword}
                                        onChange={(e) => setFlowKeyword(e.target.value)}
                                    />
                                </div>
                                <div className="ops-rule-picker-list">
                                    {flowCandidatesQuery.isLoading ? (
                                        <div className="ops-rule-picker-item">加载任务列表中...</div>
                                    ) : filteredCandidates.length === 0 ? (
                                        <div className="ops-rule-picker-item">未找到可选任务</div>
                                    ) : (
                                        filteredCandidates.map((item) => (
                                            <label key={item.flowPath} className="ops-rule-picker-item">
                                                <input
                                                    type="checkbox"
                                                    checked={selectedFlowPaths.includes(item.flowPath)}
                                                    onChange={() => toggleFlowPath(item.flowPath)}
                                                />
                                                <span>{item.flowId || item.flowPath}</span>
                                                <span className="ops-rule-picker-meta">
                                                    {item.ownerName ? `${item.ownerName} · ` : ''}{item.flowPath}
                                                </span>
                                            </label>
                                        ))
                                    )}
                                </div>
                            </div>
                        </div>
                    ) : null}

                    <div className="ops-rule-field">
                        <label>触发事件 *</label>
                        <div className="ops-rule-events">
                            <label className="ops-rule-check">
                                <input
                                    type="checkbox"
                                    checked={onFailed}
                                    onChange={(e) => {
                                        const checked = e.target.checked;
                                        setOnFailed(checked);
                                        if (!checked && !onTimeout) {
                                            setOnRecovery(false);
                                        }
                                    }}
                                />
                                任务执行失败
                            </label>
                            {onFailed ? (
                                <label className="ops-rule-check ops-rule-check--indent">
                                    <input
                                        type="checkbox"
                                        checked={excludeGateFailed}
                                        onChange={(e) => setExcludeGateFailed(e.target.checked)}
                                    />
                                    排除上游门禁阻断失败（避免上游失败引发下游连环告警）
                                </label>
                            ) : null}

                            <div className="ops-rule-timeout-row">
                                <label className="ops-rule-check">
                                    <input
                                        type="checkbox"
                                        checked={onTimeout}
                                        onChange={(e) => {
                                            const checked = e.target.checked;
                                            setOnTimeout(checked);
                                            if (!checked && !onFailed) {
                                                setOnRecovery(false);
                                            }
                                        }}
                                    />
                                    任务运行超时：运行中耗时超过
                                </label>
                                <input
                                    type="number"
                                    min={1}
                                    max={10080}
                                    aria-label="运行超时分钟数"
                                    className="ops-rule-timeout-input"
                                    disabled={!onTimeout}
                                    value={timeoutMinutes}
                                    onChange={(e) => setTimeoutMinutes(e.target.value)}
                                />
                                <span style={{ fontSize: '0.84rem' }}>分钟即触发告警</span>
                            </div>

                            <label className="ops-rule-check">
                                <input
                                    type="checkbox"
                                    disabled={!canEnableRecovery}
                                    checked={canEnableRecovery && onRecovery}
                                    onChange={(e) => setOnRecovery(e.target.checked)}
                                />
                                失败或超时后，后续运维执行成功时发送恢复通知
                            </label>

                            <label className="ops-rule-check">
                                <input
                                    type="checkbox"
                                    checked={onKilled}
                                    onChange={(e) => setOnKilled(e.target.checked)}
                                />
                                执行被中止或取消
                            </label>
                        </div>
                    </div>

                    <div className="ops-rule-field">
                        <label>绑定通知渠道 *</label>
                        <div className="ops-rule-picker-box">
                            <div className="ops-rule-picker-list">
                                {channels.length === 0 ? (
                                    <div className="ops-rule-picker-item">
                                        暂无可用渠道，请先在「项目组设置 → 通知渠道」中添加
                                    </div>
                                ) : (
                                    channels.map((ch) => (
                                        <label key={ch.id} className="ops-rule-picker-item">
                                            <input
                                                type="checkbox"
                                                checked={selectedChannelIds.includes(ch.id)}
                                                onChange={() => toggleChannelId(ch.id)}
                                            />
                                            <span>{ch.name}</span>
                                            <span className="ops-rule-picker-meta">
                                                {getAlertChannelTypeLabel(ch.channelType)}
                                                {!ch.enabled ? '（已停用）' : ''}
                                            </span>
                                        </label>
                                    ))
                                )}
                            </div>
                        </div>
                    </div>

                    <div style={{ display: 'flex', gap: '20px', flexWrap: 'wrap' }}>
                        <label className="ops-rule-check">
                            <input
                                type="checkbox"
                                checked={mentionOwner}
                                onChange={(e) => setMentionOwner(e.target.checked)}
                            />
                            消息中标注任务负责人
                        </label>
                        <label className="ops-rule-check">
                            <input
                                type="checkbox"
                                checked={enabled}
                                onChange={(e) => setEnabled(e.target.checked)}
                            />
                            立即启用规则
                        </label>
                    </div>

                    <DialogFooter>
                        <Button
                            type="button"
                            variant="outline"
                            onClick={() => onOpenChange(false)}
                            disabled={submitting}
                        >
                            取消
                        </Button>
                        <Button type="submit" disabled={submitting || channels.length === 0}>
                            {submitting ? '保存中...' : '保存规则'}
                        </Button>
                    </DialogFooter>
                </form>
            </DialogContent>
        </Dialog>
    );
}
