import { useEffect, useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { AlertTriangle, LoaderCircle } from 'lucide-react';

import {
    listBackfillCandidates,
    previewBackfill,
    type CreateBackfillRequest,
} from '../../api/backfill';
import { SimpleSelect } from '../../components/SimpleSelect';
import { Button } from '../../components/ui/button';
import { DateTimePicker } from '../../components/ui/DateTimePicker';
import {
    Dialog,
    DialogBody,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '../../components/ui/dialog';
import { getErrorMessage } from '../../utils/error';

interface CreateBackfillDialogProps {
    open: boolean;
    groupId: number;
    syncedBranches: string[];
    submitting: boolean;
    serverError: string;
    onOpenChange: (open: boolean) => void;
    onSubmit: (payload: CreateBackfillRequest) => void;
}

function formatDateOffset(daysDelta: number): string {
    const d = new Date();
    d.setDate(d.getDate() + daysDelta);
    const y = d.getFullYear();
    const m = String(d.getMonth() + 1).padStart(2, '0');
    const day = String(d.getDate()).padStart(2, '0');
    return `${y}-${m}-${day}`;
}

function formatInputValueForMode(raw: string, hourly: boolean, isEnd: boolean): string {
    if (!raw) return '';
    if (hourly) {
        return raw.length === 10 ? `${raw}T${isEnd ? '23:59' : '00:00'}` : raw.slice(0, 16);
    }
    return raw.length > 10 ? raw.slice(0, 10) : raw;
}

export function CreateBackfillDialog({
    open,
    groupId,
    syncedBranches,
    submitting,
    serverError,
    onOpenChange,
    onSubmit,
}: CreateBackfillDialogProps) {
    const [dialogEl, setDialogEl] = useState<HTMLDivElement | null>(null);
    const [name, setName] = useState('');
    const [branch, setBranch] = useState('');
    const [rootFlowId, setRootFlowId] = useState('');
    const [startTime, setStartTime] = useState(() => formatDateOffset(-3));
    const [endTime, setEndTime] = useState(() => formatDateOffset(-1));
    const [runOrder, setRunOrder] = useState<'ASC' | 'DESC'>('ASC');
    const [maxConcurrency, setMaxConcurrency] = useState(1);
    const [failurePolicy, setFailurePolicy] = useState<'STOP_ON_FAILURE' | 'CONTINUE_ON_FAILURE'>('STOP_ON_FAILURE');
    const [includeDownstream, setIncludeDownstream] = useState(false);
    const [selectedFlowIds, setSelectedFlowIds] = useState<string[] | null>(null);
    const [bypassExternalGate, setBypassExternalGate] = useState(true);
    const [validationError, setValidationError] = useState('');

    useEffect(() => {
        if (!open) return;
        const preferred = syncedBranches.includes('main') ? 'main' : (syncedBranches[0] ?? '');
        setBranch((cur) => (cur && syncedBranches.includes(cur) ? cur : preferred));
        setName('');
        setStartTime(formatDateOffset(-3));
        setEndTime(formatDateOffset(-1));
        setRunOrder('ASC');
        setMaxConcurrency(1);
        setFailurePolicy('STOP_ON_FAILURE');
        setIncludeDownstream(false);
        setSelectedFlowIds(null);
        setBypassExternalGate(true);
        setValidationError('');
    }, [open, syncedBranches]);

    const candidatesQuery = useQuery({
        queryKey: ['backfill-candidates', groupId, branch],
        queryFn: () => listBackfillCandidates(groupId, branch),
        enabled: open && Boolean(branch),
    });

    const candidates = useMemo(() => candidatesQuery.data ?? [], [candidatesQuery.data]);

    useEffect(() => {
        if (!open) return;
        if (candidates.length === 0) {
            setRootFlowId('');
            return;
        }
        if (!candidates.some((c) => c.flowId === rootFlowId)) {
            setRootFlowId(candidates[0].flowId);
            setSelectedFlowIds(null);
        }
    }, [open, candidates, rootFlowId]);

    const selectedCandidate = useMemo(
        () => candidates.find((c) => c.flowId === rootFlowId) ?? null,
        [candidates, rootFlowId],
    );

    const isHourly = selectedCandidate?.schedulePeriod?.toUpperCase() === 'HOURLY';
    const effectiveStartTime = formatInputValueForMode(startTime, isHourly, false);
    const effectiveEndTime = formatInputValueForMode(endTime, isHourly, true);

    const previewQuery = useQuery({
        queryKey: [
            'backfill-preview',
            groupId,
            branch,
            rootFlowId,
            includeDownstream,
            selectedFlowIds ? selectedFlowIds.join(',') : '__all__',
            effectiveStartTime,
            effectiveEndTime,
            runOrder,
        ],
        queryFn: () => previewBackfill(groupId, {
            branch,
            rootFlowId,
            includeDownstream,
            selectedFlowIds: includeDownstream && selectedFlowIds ? selectedFlowIds : undefined,
            startTime: effectiveStartTime,
            endTime: effectiveEndTime,
            runOrder,
        }),
        enabled: open && Boolean(branch) && Boolean(rootFlowId) && Boolean(effectiveStartTime) && Boolean(effectiveEndTime),
    });

    const preview = previewQuery.data ?? null;

    const handleToggleDownstreamNode = (flowId: string) => {
        if (!preview) return;
        const currentSelected = selectedFlowIds
            ? new Set(selectedFlowIds)
            : new Set(preview.flows.filter((f) => f.selected).map((f) => f.flowId));
        if (currentSelected.has(flowId)) {
            currentSelected.delete(flowId);
        } else {
            currentSelected.add(flowId);
        }
        currentSelected.add(rootFlowId);
        setSelectedFlowIds(Array.from(currentSelected));
    };

    const handleSubmit = (event: React.FormEvent) => {
        event.preventDefault();
        if (!branch) {
            setValidationError('请先选择已开启调度同步的分支');
            return;
        }
        if (!rootFlowId) {
            setValidationError('请选择起点任务');
            return;
        }
        if (!effectiveStartTime || !effectiveEndTime) {
            setValidationError('请选择起止业务时间范围');
            return;
        }
        if (preview && preview.timePoints.length === 0) {
            setValidationError('选定时间范围内没有匹配的计划执行时间点');
            return;
        }
        if (preview && preview.totalInstances > 500) {
            setValidationError('单批次总实例数不能超过 500，请缩小时间范围或减少下游任务');
            return;
        }
        setValidationError('');
        onSubmit({
            name: name.trim() || undefined,
            branch,
            rootFlowId,
            includeDownstream,
            selectedFlowIds: includeDownstream && selectedFlowIds ? selectedFlowIds : undefined,
            startTime: effectiveStartTime,
            endTime: effectiveEndTime,
            runOrder,
            maxConcurrency,
            failurePolicy,
            bypassExternalGate,
        });
    };

    const branchOptions = useMemo(
        () => syncedBranches.map((b) => ({ value: b, label: b })),
        [syncedBranches],
    );

    const flowOptions = useMemo(
        () => candidates.map((c) => ({
            value: c.flowId,
            label: c.downstreamCount > 0 ? `${c.flowId}（下游 ${c.downstreamCount}）` : c.flowId,
        })),
        [candidates],
    );

    return (
        <Dialog open={open} onOpenChange={onOpenChange}>
            <DialogContent ref={setDialogEl} style={{ maxWidth: '720px' }}>
                <DialogHeader>
                    <DialogTitle>新建批量补数批次</DialogTitle>
                    <DialogDescription>
                        按业务计划时间区间逐期回刷已发布的离线任务；支持连带同项目组下游按拓扑顺序补数。
                    </DialogDescription>
                </DialogHeader>

                <DialogBody>
                    <form id="create-backfill-form" className="ops-backfill-form" onSubmit={handleSubmit}>
                        <div className="ops-backfill-grid-2">
                            <div className="ops-backfill-field">
                                <label htmlFor="backfill-branch">
                                    分支<span className="ops-backfill-req">*</span>
                                </label>
                                <SimpleSelect
                                    id="backfill-branch"
                                    value={branch}
                                    options={branchOptions}
                                    placeholder={branchOptions.length === 0 ? '暂无已同步分支' : '选择分支'}
                                    disabled={submitting || branchOptions.length === 0}
                                    menuContainer={dialogEl}
                                    onChange={(val) => {
                                        setBranch(val);
                                        setRootFlowId('');
                                        setSelectedFlowIds(null);
                                    }}
                                />
                            </div>
                            <div className="ops-backfill-field">
                                <label htmlFor="backfill-root-flow">
                                    起点任务<span className="ops-backfill-req">*</span>
                                </label>
                                <SimpleSelect
                                    id="backfill-root-flow"
                                    value={rootFlowId}
                                    options={flowOptions}
                                    placeholder={candidatesQuery.isLoading ? '加载任务中...' : '选择任务'}
                                    disabled={submitting || candidatesQuery.isLoading || flowOptions.length === 0}
                                    menuContainer={dialogEl}
                                    onChange={(val) => {
                                        setRootFlowId(val);
                                        setSelectedFlowIds(null);
                                    }}
                                />
                            </div>
                        </div>

                        <div className="ops-backfill-grid-2">
                            <div className="ops-backfill-field">
                                <label htmlFor="backfill-start-time">
                                    开始业务时间<span className="ops-backfill-req">*</span>
                                </label>
                                <DateTimePicker
                                    id="backfill-start-time"
                                    mode={isHourly ? 'datetime' : 'date'}
                                    value={effectiveStartTime}
                                    disabled={submitting}
                                    className="datetime-picker__trigger--compact"
                                    placeholder={isHourly ? '选择开始时间' : '选择开始日期'}
                                    ariaLabel="开始业务时间"
                                    container={dialogEl}
                                    onChange={setStartTime}
                                />
                            </div>
                            <div className="ops-backfill-field">
                                <label htmlFor="backfill-end-time">
                                    结束业务时间<span className="ops-backfill-req">*</span>
                                </label>
                                <DateTimePicker
                                    id="backfill-end-time"
                                    mode={isHourly ? 'datetime' : 'date'}
                                    value={effectiveEndTime}
                                    disabled={submitting}
                                    className="datetime-picker__trigger--compact"
                                    placeholder={isHourly ? '选择结束时间' : '选择结束日期'}
                                    ariaLabel="结束业务时间"
                                    align="end"
                                    container={dialogEl}
                                    onChange={setEndTime}
                                />
                            </div>
                        </div>

                        <div className="ops-backfill-grid-3">
                            <div className="ops-backfill-field">
                                <label htmlFor="backfill-run-order">执行顺序</label>
                                <SimpleSelect
                                    id="backfill-run-order"
                                    value={runOrder}
                                    disabled={submitting}
                                    menuContainer={dialogEl}
                                    options={[
                                        { value: 'ASC', label: '从早到晚（推荐）' },
                                        { value: 'DESC', label: '从晚到早' },
                                    ]}
                                    onChange={(val) => setRunOrder(val as 'ASC' | 'DESC')}
                                />
                            </div>
                            <div className="ops-backfill-field">
                                <label htmlFor="backfill-concurrency">并发度</label>
                                <SimpleSelect
                                    id="backfill-concurrency"
                                    value={String(maxConcurrency)}
                                    disabled={submitting}
                                    menuContainer={dialogEl}
                                    options={[
                                        { value: '1', label: '1（串行，推荐）' },
                                        { value: '2', label: '2 并发' },
                                        { value: '3', label: '3 并发' },
                                        { value: '4', label: '4 并发' },
                                        { value: '5', label: '5 并发' },
                                    ]}
                                    onChange={(val) => setMaxConcurrency(Number(val))}
                                />
                            </div>
                            <div className="ops-backfill-field">
                                <label htmlFor="backfill-failure-policy">失败策略</label>
                                <SimpleSelect
                                    id="backfill-failure-policy"
                                    value={failurePolicy}
                                    disabled={submitting}
                                    menuContainer={dialogEl}
                                    options={[
                                        { value: 'STOP_ON_FAILURE', label: '失败中止后续日期' },
                                        { value: 'CONTINUE_ON_FAILURE', label: '失败继续执行后续日期' },
                                    ]}
                                    onChange={(val) => setFailurePolicy(val as 'STOP_ON_FAILURE' | 'CONTINUE_ON_FAILURE')}
                                />
                            </div>
                        </div>

                        <div className="ops-backfill-options">
                            <label className="ops-backfill-option-row">
                                <input
                                    type="checkbox"
                                    checked={includeDownstream}
                                    disabled={submitting}
                                    onChange={(e) => {
                                        setIncludeDownstream(e.target.checked);
                                        setSelectedFlowIds(null);
                                    }}
                                />
                                <div>
                                    <div className="ops-backfill-option-title">
                                        连带下游依赖任务一起补数
                                        {selectedCandidate && selectedCandidate.downstreamCount > 0
                                            ? `（检测到 ${selectedCandidate.downstreamCount} 个同组下游）`
                                            : ''}
                                    </div>
                                    <div className="ops-backfill-option-desc">
                                        同一业务期内严格按拓扑顺序执行，上游成功后才触发下游；可在下方预览中按需取消勾选部分下游。
                                    </div>
                                </div>
                            </label>
                            <label className="ops-backfill-option-row">
                                <input
                                    type="checkbox"
                                    checked={bypassExternalGate}
                                    disabled={submitting}
                                    onChange={(e) => setBypassExternalGate(e.target.checked)}
                                />
                                <div>
                                    <div className="ops-backfill-option-title">忽略外部上游门禁检查（推荐）</div>
                                    <div className="ops-backfill-option-desc">
                                        补历史日期时跳过批次外上游的依赖闸门；本批次内联动的上下游仍由补数引擎严格按顺序等待。
                                    </div>
                                </div>
                            </label>
                        </div>

                        <div className="ops-backfill-field">
                            <label htmlFor="backfill-name">批次名称（可选）</label>
                            <input
                                id="backfill-name"
                                type="text"
                                className="ops-backfill-input"
                                placeholder="留空将自动按任务名与日期区间生成"
                                value={name}
                                disabled={submitting}
                                onChange={(e) => setName(e.target.value)}
                            />
                        </div>

                        {previewQuery.isFetching ? (
                            <div className="ops-backfill-preview">
                                <div className="ops-backfill-preview__head">
                                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                                        <LoaderCircle size={14} className="animate-spin" />
                                        正在计算补数计划预览…
                                    </span>
                                </div>
                            </div>
                        ) : previewQuery.isError ? (
                            <div className="ops-backfill-warning" role="alert">
                                <AlertTriangle size={13} style={{ display: 'inline', marginRight: 6, verticalAlign: '-2px' }} />
                                {getErrorMessage(previewQuery.error, '计算补数计划预览失败')}
                            </div>
                        ) : preview ? (
                            <div className="ops-backfill-preview">
                                <div className="ops-backfill-preview__head">
                                    <span>补数计划预览</span>
                                    <span className="ops-backfill-preview__summary">
                                        {preview.timePoints.length} 个业务期 × {preview.flows.filter((f) => f.selected).length} 个任务 = <strong>{preview.totalInstances}</strong> 个执行实例
                                        （{preview.timezone}）
                                    </span>
                                </div>

                                {preview.warnings.map((w, idx) => (
                                    <div key={idx} className="ops-backfill-warning">
                                        <AlertTriangle size={13} style={{ display: 'inline', marginRight: 6, verticalAlign: '-2px' }} />
                                        {w}
                                    </div>
                                ))}

                                {includeDownstream && preview.flows.length > 1 ? (
                                    <div className="ops-backfill-flow-list">
                                        {preview.flows.map((node) => (
                                            <label key={node.flowId} className="ops-backfill-flow-item">
                                                <input
                                                    type="checkbox"
                                                    checked={node.selected}
                                                    disabled={node.root || submitting}
                                                    onChange={() => handleToggleDownstreamNode(node.flowId)}
                                                />
                                                <span className="ops-backfill-flow-order">{node.topoOrder + 1}</span>
                                                <span className="ops-backfill-flow-id">{node.flowId}</span>
                                                {node.root ? (
                                                    <span className="ops-backfill-tag">起点</span>
                                                ) : null}
                                                {node.upstreamFlowIds.length > 0 ? (
                                                    <span className="ops-backfill-flow-up">
                                                        依赖: {node.upstreamFlowIds.join(', ')}
                                                    </span>
                                                ) : null}
                                            </label>
                                        ))}
                                    </div>
                                ) : null}

                                {preview.timePoints.length > 0 ? (
                                    <div className="ops-backfill-time-chips">
                                        {preview.timePoints.slice(0, 12).map((tp) => (
                                            <span key={tp.periodIndex} className="ops-backfill-time-chip" title={tp.plannedTime}>
                                                {tp.scheduleKey}
                                            </span>
                                        ))}
                                        {preview.timePoints.length > 12 ? (
                                            <span className="ops-backfill-time-chip">
                                                … 共 {preview.timePoints.length} 期
                                            </span>
                                        ) : null}
                                    </div>
                                ) : null}
                            </div>
                        ) : null}

                        {validationError || serverError ? (
                            <p className="text-xs text-destructive" role="alert">
                                {validationError || serverError}
                            </p>
                        ) : null}
                    </form>
                </DialogBody>

                <DialogFooter>
                    <Button type="button" variant="outline" onClick={() => onOpenChange(false)} disabled={submitting}>
                        取消
                    </Button>
                    <Button
                        type="submit"
                        form="create-backfill-form"
                        disabled={
                            submitting
                            || !branch
                            || !rootFlowId
                            || previewQuery.isFetching
                            || previewQuery.isError
                            || (preview != null && (preview.timePoints.length === 0 || preview.totalInstances > 500))
                        }
                    >
                        {submitting ? <LoaderCircle size={14} className="animate-spin" /> : null}
                        {submitting ? '创建并启动中…' : '创建并启动补数'}
                    </Button>
                </DialogFooter>
            </DialogContent>
        </Dialog>
    );
}
