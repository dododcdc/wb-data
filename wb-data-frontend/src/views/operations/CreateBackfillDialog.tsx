import { useEffect, useMemo, useRef, useState } from 'react';
import { keepPreviousData, useQuery } from '@tanstack/react-query';
import { AlertTriangle, Check, LoaderCircle, Plus, RotateCcw, Trash2, X } from 'lucide-react';

import {
    listBackfillCandidates,
    previewBackfill,
    type BackfillIntradayFilter,
    type BackfillIntradayFilterMode,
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

interface TimeRangeDraft {
    id: string;
    startTime: string;
    endTime: string;
}

const MAX_TIME_RANGES = 20;
const INITIAL_VISIBLE_CHIPS = 18;

function formatDateOffset(daysDelta: number): string {
    const d = new Date();
    d.setDate(d.getDate() + daysDelta);
    const y = d.getFullYear();
    const m = String(d.getMonth() + 1).padStart(2, '0');
    const day = String(d.getDate()).padStart(2, '0');
    return `${y}-${m}-${day}`;
}

function nextDayRangeFrom(lastEndTime: string): { startTime: string; endTime: string } {
    const m = /^(\d{4})-(\d{2})-(\d{2})/.exec(lastEndTime.trim());
    if (m) {
        const d = new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3]));
        d.setDate(d.getDate() + 1);
        const y = d.getFullYear();
        const mo = String(d.getMonth() + 1).padStart(2, '0');
        const day = String(d.getDate()).padStart(2, '0');
        const dateStr = `${y}-${mo}-${day}`;
        return { startTime: `${dateStr} 00:00:00`, endTime: `${dateStr} 23:59:59` };
    }
    const fallback = formatDateOffset(-1);
    return { startTime: `${fallback} 00:00:00`, endTime: `${fallback} 23:59:59` };
}

function createInitialRanges(): TimeRangeDraft[] {
    return [
        {
            id: 'range-1',
            startTime: `${formatDateOffset(-3)} 00:00:00`,
            endTime: `${formatDateOffset(-1)} 23:59:59`,
        },
    ];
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
    const rangeSeqRef = useRef(2);
    const [dialogEl, setDialogEl] = useState<HTMLDivElement | null>(null);
    const [name, setName] = useState('');
    const [branch, setBranch] = useState('');
    const [rootFlowId, setRootFlowId] = useState('');
    const [timeRanges, setTimeRanges] = useState<TimeRangeDraft[]>(createInitialRanges);
    const [intradayMode, setIntradayMode] = useState<BackfillIntradayFilterMode>('ALL');
    const [lastCount, setLastCount] = useState(1);
    const [selectedDailyTimes, setSelectedDailyTimes] = useState<string[] | null>(null);
    const [excludedPlannedTimes, setExcludedPlannedTimes] = useState<string[]>([]);
    const [showAllTimePoints, setShowAllTimePoints] = useState(false);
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
        setTimeRanges(createInitialRanges());
        setIntradayMode('ALL');
        setLastCount(1);
        setSelectedDailyTimes(null);
        setExcludedPlannedTimes([]);
        setShowAllTimePoints(false);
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
            setIntradayMode('ALL');
            setSelectedDailyTimes(null);
            setExcludedPlannedTimes([]);
        }
    }, [open, candidates, rootFlowId]);

    const selectedCandidate = useMemo(
        () => candidates.find((c) => c.flowId === rootFlowId) ?? null,
        [candidates, rootFlowId],
    );

    const requestRanges = useMemo(
        () => timeRanges.map(({ startTime, endTime }) => ({ startTime, endTime })),
        [timeRanges],
    );

    const requestIntradayFilter = useMemo<BackfillIntradayFilter | undefined>(() => {
        if (intradayMode === 'ALL') return undefined;
        if (intradayMode === 'LAST_N') {
            return { mode: 'LAST_N', lastCount: Math.max(1, lastCount || 1) };
        }
        return { mode: 'SELECTED_TIMES', dailyTimes: selectedDailyTimes ?? [] };
    }, [intradayMode, lastCount, selectedDailyTimes]);

    const hasValidRanges = useMemo(
        () => requestRanges.length > 0 && requestRanges.every((r) => Boolean(r.startTime) && Boolean(r.endTime)),
        [requestRanges],
    );

    const previewQuery = useQuery({
        queryKey: [
            'backfill-preview',
            groupId,
            branch,
            rootFlowId,
            includeDownstream,
            selectedFlowIds ? selectedFlowIds.join(',') : '__all__',
            JSON.stringify(requestRanges),
            JSON.stringify(requestIntradayFilter ?? null),
            runOrder,
        ],
        queryFn: () => previewBackfill(groupId, {
            branch,
            rootFlowId,
            includeDownstream,
            selectedFlowIds: includeDownstream && selectedFlowIds ? selectedFlowIds : undefined,
            startTime: requestRanges[0]?.startTime,
            endTime: requestRanges[requestRanges.length - 1]?.endTime,
            timeRanges: requestRanges,
            intradayFilter: requestIntradayFilter,
            runOrder,
        }),
        enabled: open && Boolean(branch) && Boolean(rootFlowId) && hasValidRanges,
        placeholderData: keepPreviousData,
    });

    const preview = previewQuery.data
        && previewQuery.data.rootFlowId === rootFlowId
        && previewQuery.data.branch === branch
        ? previewQuery.data
        : null;

    const activeExcludedSet = useMemo(() => {
        if (!preview || excludedPlannedTimes.length === 0) return new Set<string>();
        const validSet = new Set(preview.timePoints.map((tp) => tp.plannedTime));
        return new Set(excludedPlannedTimes.filter((t) => validSet.has(t)));
    }, [preview, excludedPlannedTimes]);

    const effectiveTimePoints = useMemo(() => {
        if (!preview) return [];
        if (activeExcludedSet.size === 0) return preview.timePoints;
        return preview.timePoints.filter((tp) => !activeExcludedSet.has(tp.plannedTime));
    }, [preview, activeExcludedSet]);

    const selectedFlowCount = useMemo(
        () => (preview ? preview.flows.filter((f) => f.selected).length : 0),
        [preview],
    );
    const effectiveTotalInstances = effectiveTimePoints.length * selectedFlowCount;
    const maxTotalInstances = preview?.maxTotalInstances || 2000;

    const handleAddRange = () => {
        if (timeRanges.length >= MAX_TIME_RANGES) return;
        const last = timeRanges[timeRanges.length - 1];
        const next = nextDayRangeFrom(last?.endTime ?? '');
        const nextId = `range-${rangeSeqRef.current++}`;
        setTimeRanges((prev) => [...prev, { id: nextId, ...next }]);
    };

    const handleUpdateRange = (id: string, field: 'startTime' | 'endTime', value: string) => {
        setTimeRanges((prev) => prev.map((r) => (r.id === id ? { ...r, [field]: value } : r)));
    };

    const handleRemoveRange = (id: string) => {
        setTimeRanges((prev) => (prev.length > 1 ? prev.filter((r) => r.id !== id) : prev));
    };

    const handleSwitchIntradayMode = (mode: BackfillIntradayFilterMode) => {
        setIntradayMode(mode);
        if (mode === 'SELECTED_TIMES' && selectedDailyTimes === null && preview?.dailyTimeSlots?.length) {
            setSelectedDailyTimes([...preview.dailyTimeSlots]);
        }
    };

    const handleToggleDailySlot = (slot: string) => {
        const allSlots = preview?.dailyTimeSlots ?? [];
        const current = new Set(selectedDailyTimes ?? allSlots);
        if (current.has(slot)) {
            current.delete(slot);
        } else {
            current.add(slot);
        }
        setSelectedDailyTimes(allSlots.filter((s) => current.has(s)));
    };

    const handleExcludeTimePoint = (plannedTime: string) => {
        setExcludedPlannedTimes((prev) => (prev.includes(plannedTime) ? prev : [...prev, plannedTime]));
    };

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
        if (!hasValidRanges) {
            setValidationError('请填写完整的补数起止时间范围');
            return;
        }
        if (preview && effectiveTimePoints.length === 0) {
            setValidationError('选定时间范围内没有可执行的计划时间点');
            return;
        }
        if (preview && effectiveTotalInstances > maxTotalInstances) {
            setValidationError(`单批次总实例数不能超过 ${maxTotalInstances}，请缩小时间范围、开启日内筛选或减少下游任务`);
            return;
        }
        setValidationError('');
        const excludedList = Array.from(activeExcludedSet);
        onSubmit({
            name: name.trim() || undefined,
            branch,
            rootFlowId,
            includeDownstream,
            selectedFlowIds: includeDownstream && selectedFlowIds ? selectedFlowIds : undefined,
            startTime: requestRanges[0]?.startTime,
            endTime: requestRanges[requestRanges.length - 1]?.endTime,
            timeRanges: requestRanges,
            intradayFilter: preview?.supportsIntradayFilter ? requestIntradayFilter : undefined,
            excludedPlannedTimes: excludedList.length > 0 ? excludedList : undefined,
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

    const visibleTimePoints = showAllTimePoints
        ? effectiveTimePoints
        : effectiveTimePoints.slice(0, INITIAL_VISIBLE_CHIPS);

    const dailySlots = preview?.dailyTimeSlots ?? [];
    const activeSlotSet = new Set(selectedDailyTimes ?? dailySlots);

    return (
        <Dialog open={open} onOpenChange={onOpenChange}>
            <DialogContent ref={setDialogEl} style={{ maxWidth: '760px' }}>
                <DialogHeader>
                    <DialogTitle>新建批量补数批次</DialogTitle>
                    <DialogDescription>
                        按业务计划时间区间精确回刷已发布的离线任务；支持多段时间范围、高频任务日内筛选与同组下游联动。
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
                                        setIntradayMode('ALL');
                                        setSelectedDailyTimes(null);
                                        setExcludedPlannedTimes([]);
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
                                        setIntradayMode('ALL');
                                        setSelectedDailyTimes(null);
                                        setExcludedPlannedTimes([]);
                                    }}
                                />
                            </div>
                        </div>

                        <div className="ops-backfill-field">
                            <div className="ops-backfill-range-header">
                                <div className="ops-backfill-range-header__left">
                                    <label htmlFor="backfill-start-time-0">
                                        补数时间范围<span className="ops-backfill-req">*</span>
                                    </label>
                                    {selectedCandidate?.scheduleCron ? (
                                        <span className="ops-backfill-cron-badge" title="起点任务调度表达式">
                                            Cron: {selectedCandidate.scheduleCron}
                                        </span>
                                    ) : null}
                                </div>
                                <button
                                    type="button"
                                    className="ops-backfill-add-range-btn"
                                    disabled={submitting || timeRanges.length >= MAX_TIME_RANGES}
                                    onClick={handleAddRange}
                                >
                                    <Plus size={13} />
                                    添加时间段
                                </button>
                            </div>

                            <div className="ops-backfill-range-list">
                                {timeRanges.map((range, index) => (
                                    <div key={range.id} className="ops-backfill-range-row">
                                        <DateTimePicker
                                            id={`backfill-start-time-${index}`}
                                            mode="datetime"
                                            showSeconds
                                            defaultTimeBoundary="start"
                                            value={range.startTime}
                                            disabled={submitting}
                                            className="datetime-picker__trigger--compact"
                                            placeholder="选择开始时间"
                                            ariaLabel={`第 ${index + 1} 段开始业务时间`}
                                            container={dialogEl}
                                            onChange={(val) => handleUpdateRange(range.id, 'startTime', val)}
                                        />
                                        <span className="ops-backfill-range-sep">至</span>
                                        <DateTimePicker
                                            id={`backfill-end-time-${index}`}
                                            mode="datetime"
                                            showSeconds
                                            defaultTimeBoundary="end"
                                            value={range.endTime}
                                            disabled={submitting}
                                            className="datetime-picker__trigger--compact"
                                            placeholder="选择结束时间"
                                            ariaLabel={`第 ${index + 1} 段结束业务时间`}
                                            align="end"
                                            container={dialogEl}
                                            onChange={(val) => handleUpdateRange(range.id, 'endTime', val)}
                                        />
                                        {timeRanges.length > 1 ? (
                                            <button
                                                type="button"
                                                className="ops-backfill-remove-range-btn"
                                                aria-label={`删除第 ${index + 1} 段`}
                                                disabled={submitting}
                                                onClick={() => handleRemoveRange(range.id)}
                                            >
                                                <Trash2 size={14} />
                                            </button>
                                        ) : null}
                                    </div>
                                ))}
                            </div>
                        </div>

                        {preview?.supportsIntradayFilter ? (
                            <div className="ops-backfill-intraday">
                                <div className="ops-backfill-intraday__head">
                                    <div>
                                        <div className="ops-backfill-intraday__title">日内触发点筛选</div>
                                        <div className="ops-backfill-intraday__desc">
                                            当前任务单日多次触发，可按需只保留每日最后 N 次或指定时刻点。
                                        </div>
                                    </div>
                                    <div className="ops-backfill-seg-group" role="group" aria-label="日内触发点筛选模式">
                                        <button
                                            type="button"
                                            className={`ops-backfill-seg-btn${intradayMode === 'ALL' ? ' is-active' : ''}`}
                                            disabled={submitting}
                                            onClick={() => handleSwitchIntradayMode('ALL')}
                                        >
                                            全部命中点
                                        </button>
                                        <button
                                            type="button"
                                            className={`ops-backfill-seg-btn${intradayMode === 'LAST_N' ? ' is-active' : ''}`}
                                            disabled={submitting}
                                            onClick={() => handleSwitchIntradayMode('LAST_N')}
                                        >
                                            每日最后 N 次
                                        </button>
                                        {dailySlots.length > 0 ? (
                                            <button
                                                type="button"
                                                className={`ops-backfill-seg-btn${intradayMode === 'SELECTED_TIMES' ? ' is-active' : ''}`}
                                                disabled={submitting}
                                                onClick={() => handleSwitchIntradayMode('SELECTED_TIMES')}
                                            >
                                                指定每日时刻
                                            </button>
                                        ) : null}
                                    </div>
                                </div>

                                {intradayMode === 'LAST_N' ? (
                                    <div className="ops-backfill-intraday__body">
                                        <span className="ops-backfill-intraday__label">每日仅保留最后</span>
                                        <input
                                            type="number"
                                            min={1}
                                            max={1440}
                                            aria-label="每日保留最后次数"
                                            className="ops-backfill-input ops-backfill-intraday__num"
                                            value={lastCount}
                                            disabled={submitting}
                                            onChange={(e) => {
                                                const parsed = parseInt(e.target.value, 10);
                                                setLastCount(Number.isNaN(parsed) ? 1 : Math.min(1440, Math.max(1, parsed)));
                                            }}
                                        />
                                        <span className="ops-backfill-intraday__label">次执行</span>
                                        <div className="ops-backfill-intraday__quick">
                                            {[1, 2, 3].map((n) => (
                                                <button
                                                    key={n}
                                                    type="button"
                                                    className={`ops-backfill-slot-chip${lastCount === n ? ' is-active' : ''}`}
                                                    disabled={submitting}
                                                    onClick={() => setLastCount(n)}
                                                >
                                                    最后 {n} 次
                                                </button>
                                            ))}
                                        </div>
                                    </div>
                                ) : null}

                                {intradayMode === 'SELECTED_TIMES' && dailySlots.length > 0 ? (
                                    <div className="ops-backfill-intraday__slots-wrap">
                                        <div className="ops-backfill-intraday__slots">
                                            {dailySlots.map((slot) => {
                                                const active = activeSlotSet.has(slot);
                                                return (
                                                    <button
                                                        key={slot}
                                                        type="button"
                                                        className={`ops-backfill-slot-chip${active ? ' is-active' : ''}`}
                                                        aria-pressed={active}
                                                        disabled={submitting}
                                                        onClick={() => handleToggleDailySlot(slot)}
                                                    >
                                                        {active ? <Check size={11} /> : null}
                                                        <span>{slot}</span>
                                                    </button>
                                                );
                                            })}
                                        </div>
                                        {dailySlots.length > 2 ? (
                                            <div className="ops-backfill-intraday__slot-actions">
                                                <button
                                                    type="button"
                                                    className="ops-backfill-text-btn"
                                                    disabled={submitting}
                                                    onClick={() => setSelectedDailyTimes([...dailySlots])}
                                                >
                                                    全选
                                                </button>
                                                <button
                                                    type="button"
                                                    className="ops-backfill-text-btn"
                                                    disabled={submitting}
                                                    onClick={() => setSelectedDailyTimes([dailySlots[dailySlots.length - 1]])}
                                                >
                                                    仅最后一次
                                                </button>
                                            </div>
                                        ) : null}
                                    </div>
                                ) : null}
                            </div>
                        ) : null}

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

                        {previewQuery.isFetching && !preview ? (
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
                                    <div className="ops-backfill-preview__head-left">
                                        <span>补数计划预览</span>
                                        {previewQuery.isFetching ? (
                                            <LoaderCircle size={13} className="animate-spin text-muted-foreground" />
                                        ) : null}
                                        {activeExcludedSet.size > 0 ? (
                                            <button
                                                type="button"
                                                className="ops-backfill-text-btn"
                                                onClick={() => setExcludedPlannedTimes([])}
                                            >
                                                <RotateCcw size={11} />
                                                恢复已剔除 ({activeExcludedSet.size})
                                            </button>
                                        ) : null}
                                    </div>
                                    <span className="ops-backfill-preview__summary">
                                        {effectiveTimePoints.length} 个业务期 × {selectedFlowCount} 个任务 = <strong>{effectiveTotalInstances}</strong> 个执行实例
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

                                {effectiveTimePoints.length > 0 ? (
                                    <div className="ops-backfill-time-chips">
                                        {visibleTimePoints.map((tp) => (
                                            <span key={tp.plannedTime} className="ops-backfill-time-chip" title={tp.plannedTime}>
                                                <span>{tp.scheduleKey}</span>
                                                <button
                                                    type="button"
                                                    className="ops-backfill-time-chip__remove"
                                                    aria-label={`移除 ${tp.scheduleKey}`}
                                                    disabled={submitting}
                                                    onClick={() => handleExcludeTimePoint(tp.plannedTime)}
                                                >
                                                    <X size={11} />
                                                </button>
                                            </span>
                                        ))}
                                        {effectiveTimePoints.length > INITIAL_VISIBLE_CHIPS ? (
                                            <button
                                                type="button"
                                                className="ops-backfill-time-chip ops-backfill-time-chip--toggle"
                                                onClick={() => setShowAllTimePoints((v) => !v)}
                                            >
                                                {showAllTimePoints
                                                    ? '收起'
                                                    : `展开全部（共 ${effectiveTimePoints.length} 期）`}
                                            </button>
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
                            || !hasValidRanges
                            || previewQuery.isFetching
                            || previewQuery.isError
                            || (preview != null && (effectiveTimePoints.length === 0 || effectiveTotalInstances > maxTotalInstances))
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
