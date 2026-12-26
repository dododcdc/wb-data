import { useEffect, useMemo, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
    AlertTriangle,
    ArrowLeft,
    ArrowRight,
    Check,
    LoaderCircle,
    Plus,
    RotateCcw,
    Search,
    Trash2,
    X,
} from 'lucide-react';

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
import { BackfillDagCanvas } from './BackfillDagCanvas';
import { formatSchedulePeriodBadge } from './backfillMeta';
import './OperationsBackfill.css';

export interface BackfillCreatePreset {
    branch?: string;
    rootFlowIds?: string[];
    includeDownstream?: boolean;
    startTime?: string;
    endTime?: string;
}

interface CreateBackfillDialogProps {
    open: boolean;
    groupId: number;
    syncedBranches: string[];
    initialPreset?: BackfillCreatePreset | null;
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

const MAX_ROOT_FLOWS = 30;
const MAX_TIME_RANGES = 20;
const INITIAL_VISIBLE_CHIPS = 18;
const ALL_DEPTH = 'ALL';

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

function compactFolderPath(flowPath: string): string {
    if (!flowPath) return '';
    return flowPath.replace(/^_flows\//, '').replace(/\/flow\.yaml$/, '');
}

export function CreateBackfillDialog({
    open,
    groupId,
    syncedBranches,
    initialPreset = null,
    submitting,
    serverError,
    onOpenChange,
    onSubmit,
}: CreateBackfillDialogProps) {
    const rangeSeqRef = useRef(2);
    const wasOpenRef = useRef(false);
    const initialPresetRef = useRef<BackfillCreatePreset | null>(null);
    const userTouchedRootsRef = useRef(false);
    const [dialogEl, setDialogEl] = useState<HTMLDivElement | null>(null);
    const [step, setStep] = useState<1 | 2>(1);
    const [name, setName] = useState('');
    const [branch, setBranch] = useState('');
    const [rootFlowIds, setRootFlowIds] = useState<string[]>([]);
    const [missingPresetRoots, setMissingPresetRoots] = useState<string[]>([]);
    const [rootSearch, setRootSearch] = useState('');
    const [timeRanges, setTimeRanges] = useState<TimeRangeDraft[]>(createInitialRanges);
    const [intradayMode, setIntradayMode] = useState<BackfillIntradayFilterMode>('ALL');
    const [lastCount, setLastCount] = useState(1);
    const [selectedDailyTimes, setSelectedDailyTimes] = useState<string[] | null>(null);
    const [excludedItemKeys, setExcludedItemKeys] = useState<string[]>([]);
    const [showAllInstances, setShowAllInstances] = useState(false);
    const [runOrder, setRunOrder] = useState<'ASC' | 'DESC'>('ASC');
    const [maxConcurrency, setMaxConcurrency] = useState(1);
    const [failurePolicy, setFailurePolicy] = useState<'STOP_ON_FAILURE' | 'CONTINUE_ON_FAILURE'>('STOP_ON_FAILURE');
    const [includeDownstream, setIncludeDownstream] = useState(false);
    const [downstreamDepth, setDownstreamDepth] = useState<string>(ALL_DEPTH);
    const [selectedFlowIds, setSelectedFlowIds] = useState<string[] | null>(null);
    const [bypassExternalGate, setBypassExternalGate] = useState(true);
    const [validationError, setValidationError] = useState('');

    // Initialize form state strictly on the false -> true open transition so background
    // polling or async branch reloads never wipe in-progress user edits.
    useEffect(() => {
        if (!open) {
            wasOpenRef.current = false;
            return;
        }
        if (wasOpenRef.current) return;
        wasOpenRef.current = true;
        initialPresetRef.current = initialPreset;
        userTouchedRootsRef.current = false;

        const presetBranch = initialPreset?.branch?.trim();
        const preferred = (presetBranch && syncedBranches.includes(presetBranch))
            ? presetBranch
            : (syncedBranches.includes('main') ? 'main' : (syncedBranches[0] ?? ''));
        setBranch(preferred);
        setStep(1);
        setName('');
        setRootFlowIds(initialPreset?.rootFlowIds?.length ? [...initialPreset.rootFlowIds] : []);
        setMissingPresetRoots([]);
        setRootSearch('');
        if (initialPreset?.startTime && initialPreset?.endTime) {
            setTimeRanges([{
                id: 'range-1',
                startTime: initialPreset.startTime,
                endTime: initialPreset.endTime,
            }]);
        } else {
            setTimeRanges(createInitialRanges());
        }
        setIntradayMode('ALL');
        setLastCount(1);
        setSelectedDailyTimes(null);
        setExcludedItemKeys([]);
        setShowAllInstances(false);
        setRunOrder('ASC');
        setMaxConcurrency(1);
        setFailurePolicy('STOP_ON_FAILURE');
        setIncludeDownstream(Boolean(initialPreset?.includeDownstream));
        setDownstreamDepth(ALL_DEPTH);
        setSelectedFlowIds(null);
        setBypassExternalGate(true);
        setValidationError('');
    }, [open, syncedBranches, initialPreset]);

    // If syncedBranches arrived asynchronously after opening, fill branch once without resetting form fields.
    useEffect(() => {
        if (!open || syncedBranches.length === 0) return;
        setBranch((current) => {
            if (current && syncedBranches.includes(current)) return current;
            const presetBranch = initialPresetRef.current?.branch?.trim();
            if (presetBranch && syncedBranches.includes(presetBranch)) return presetBranch;
            return syncedBranches.includes('main') ? 'main' : syncedBranches[0];
        });
    }, [open, syncedBranches]);

    const candidatesQuery = useQuery({
        queryKey: ['backfill-candidates', groupId, branch],
        queryFn: () => listBackfillCandidates(groupId, branch),
        enabled: open && Boolean(branch),
    });

    const candidates = useMemo(() => candidatesQuery.data ?? [], [candidatesQuery.data]);

    // Validate preset roots once candidates finish loading; only auto-pick candidates[0]
    // when no explicit preset was requested (never silently substitute a wrong task).
    useEffect(() => {
        if (!open || !candidatesQuery.isSuccess || userTouchedRootsRef.current) return;
        const candidateIds = new Set(candidates.map((c) => c.flowId));
        const presetRoots = initialPresetRef.current?.rootFlowIds ?? [];
        if (presetRoots.length > 0) {
            const valid = presetRoots.filter((id) => candidateIds.has(id));
            const missing = presetRoots.filter((id) => !candidateIds.has(id));
            setMissingPresetRoots(missing);
            setRootFlowIds(valid);
            return;
        }
        setMissingPresetRoots([]);
        if (candidates.length > 0) {
            setRootFlowIds((prev) => {
                const validPrev = prev.filter((id) => candidateIds.has(id));
                return validPrev.length > 0 ? validPrev : [candidates[0].flowId];
            });
        }
    }, [open, candidatesQuery.isSuccess, candidates]);

    const filteredCandidates = useMemo(() => {
        const q = rootSearch.trim().toLowerCase();
        if (!q) return candidates;
        return candidates.filter((c) =>
            c.flowId.toLowerCase().includes(q) || (c.flowPath || '').toLowerCase().includes(q),
        );
    }, [candidates, rootSearch]);

    const rootSet = useMemo(() => new Set(rootFlowIds), [rootFlowIds]);

    const totalDetectedDownstreams = useMemo(
        () => candidates
            .filter((c) => rootSet.has(c.flowId))
            .reduce((sum, c) => sum + (c.downstreamCount || 0), 0),
        [candidates, rootSet],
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

    // Performance safeguard: in Step 1 only preview root flows; pull downstream graph when entering Step 2.
    const effectiveIncludeDownstream = includeDownstream && step === 2;
    const parsedMaxDepth = downstreamDepth === ALL_DEPTH ? undefined : Number(downstreamDepth);
    const rootIdsKey = rootFlowIds.join(',');

    const previewQuery = useQuery({
        queryKey: [
            'backfill-preview',
            groupId,
            branch,
            rootIdsKey,
            effectiveIncludeDownstream,
            effectiveIncludeDownstream ? (parsedMaxDepth ?? 'ALL') : 'NONE',
            effectiveIncludeDownstream && selectedFlowIds ? selectedFlowIds.join(',') : '__all__',
            JSON.stringify(requestRanges),
            JSON.stringify(requestIntradayFilter ?? null),
            runOrder,
        ],
        queryFn: () => previewBackfill(groupId, {
            branch,
            rootFlowId: rootFlowIds[0],
            rootFlowIds,
            includeDownstream: effectiveIncludeDownstream,
            maxDownstreamDepth: effectiveIncludeDownstream ? parsedMaxDepth : undefined,
            selectedFlowIds: effectiveIncludeDownstream && selectedFlowIds ? selectedFlowIds : undefined,
            startTime: requestRanges[0]?.startTime,
            endTime: requestRanges[requestRanges.length - 1]?.endTime,
            timeRanges: requestRanges,
            intradayFilter: requestIntradayFilter,
            runOrder,
        }),
        enabled: open && Boolean(branch) && rootFlowIds.length > 0 && hasValidRanges,
        // Keep previous preview when editing filters/selection within the same step,
        // but never show stale Step-1 (includeDownstream=false) data when entering Step 2.
        placeholderData: (previousData, previousQuery) =>
            previousQuery?.queryKey[4] === effectiveIncludeDownstream ? previousData : undefined,
    });

    const preview = useMemo(() => {
        const data = previewQuery.data;
        if (!data || data.branch !== branch) return null;
        const dataRoots = (data.rootFlowIds && data.rootFlowIds.length > 0 ? data.rootFlowIds : [data.rootFlowId]).join(',');
        if (dataRoots !== rootIdsKey) return null;
        return data;
    }, [previewQuery.data, branch, rootIdsKey]);

    const previewInstances = useMemo(() => {
        if (!preview) return [];
        if (preview.instances && preview.instances.length > 0) {
            return preview.instances;
        }
        // Fallback for minimal mock payloads in tests
        const selectedFlows = preview.flows.filter((f) => f.selected);
        return preview.timePoints.flatMap((tp) =>
            selectedFlows.map((f) => ({
                itemKey: `${f.flowId}@${tp.plannedTime}`,
                flowId: f.flowId,
                periodIndex: tp.periodIndex,
                topoOrder: f.topoOrder,
                scheduleKey: tp.scheduleKey,
                plannedTime: tp.plannedTime,
                upstreamItemKeys: [],
            })),
        );
    }, [preview]);

    const activeExcludedSet = useMemo(() => {
        if (!preview || excludedItemKeys.length === 0) return new Set<string>();
        const validKeys = new Set(previewInstances.map((i) => i.itemKey));
        return new Set(excludedItemKeys.filter((k) => validKeys.has(k)));
    }, [preview, previewInstances, excludedItemKeys]);

    const effectiveInstances = useMemo(() => {
        if (activeExcludedSet.size === 0) return previewInstances;
        return previewInstances.filter((i) => !activeExcludedSet.has(i.itemKey));
    }, [previewInstances, activeExcludedSet]);

    const selectedFlowCount = useMemo(
        () => (preview ? preview.flows.filter((f) => f.selected).length : rootFlowIds.length),
        [preview, rootFlowIds.length],
    );
    const effectiveTotalInstances = effectiveInstances.length;
    const maxTotalInstances = preview?.maxTotalInstances || 2000;
    const showFlowPrefixInChip = selectedFlowCount > 1;

    const handleToggleRootFlow = (flowId: string) => {
        userTouchedRootsRef.current = true;
        setMissingPresetRoots([]);
        setValidationError('');
        setSelectedFlowIds(null);
        setSelectedDailyTimes(null);
        setExcludedItemKeys([]);
        setRootFlowIds((prev) => {
            if (prev.includes(flowId)) {
                return prev.filter((id) => id !== flowId);
            }
            if (prev.length >= MAX_ROOT_FLOWS) {
                setValidationError(`单批次最多支持选择 ${MAX_ROOT_FLOWS} 个起点任务`);
                return prev;
            }
            return [...prev, flowId];
        });
    };

    const handleSelectFilteredRoots = () => {
        userTouchedRootsRef.current = true;
        setMissingPresetRoots([]);
        setValidationError('');
        setSelectedFlowIds(null);
        setSelectedDailyTimes(null);
        setExcludedItemKeys([]);
        const next = new Set(rootFlowIds);
        for (const c of filteredCandidates) {
            if (next.size >= MAX_ROOT_FLOWS) break;
            next.add(c.flowId);
        }
        setRootFlowIds(Array.from(next));
    };

    const handleClearRoots = () => {
        userTouchedRootsRef.current = true;
        setMissingPresetRoots([]);
        setSelectedFlowIds(null);
        setSelectedDailyTimes(null);
        setExcludedItemKeys([]);
        setRootFlowIds([]);
    };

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

    const handleExcludeInstance = (itemKey: string) => {
        setExcludedItemKeys((prev) => (prev.includes(itemKey) ? prev : [...prev, itemKey]));
    };

    const handleToggleDownstreamNode = (flowId: string) => {
        if (!preview) return;
        if (rootSet.has(flowId)) return;
        const currentSelected = selectedFlowIds
            ? new Set(selectedFlowIds)
            : new Set(preview.flows.filter((f) => f.selected).map((f) => f.flowId));
        if (currentSelected.has(flowId)) {
            currentSelected.delete(flowId);
        } else {
            currentSelected.add(flowId);
        }
        rootFlowIds.forEach((id) => currentSelected.add(id));
        setSelectedFlowIds(Array.from(currentSelected));
    };

    const handleSelectAllDownstreams = () => {
        if (!preview) return;
        setSelectedFlowIds(preview.flows.map((f) => f.flowId));
    };

    const handleSelectRootsOnly = () => {
        setSelectedFlowIds([...rootFlowIds]);
    };

    const handleGoStep2 = () => {
        if (!branch) {
            setValidationError('请先选择已开启调度同步的分支');
            return;
        }
        if (rootFlowIds.length === 0) {
            setValidationError('请至少选择一个起点任务');
            return;
        }
        if (!hasValidRanges) {
            setValidationError('请填写完整的补数起止时间范围');
            return;
        }
        setValidationError('');
        setStep(2);
    };

    const handleSubmit = (event: React.FormEvent) => {
        event.preventDefault();
        if (includeDownstream && step === 1) {
            handleGoStep2();
            return;
        }
        if (!branch) {
            setValidationError('请先选择已开启调度同步的分支');
            return;
        }
        if (rootFlowIds.length === 0) {
            setValidationError('请至少选择一个起点任务');
            return;
        }
        if (!hasValidRanges) {
            setValidationError('请填写完整的补数起止时间范围');
            return;
        }
        if (preview && effectiveTotalInstances === 0) {
            setValidationError('选定时间范围内没有可执行的计划实例');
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
            rootFlowId: rootFlowIds[0],
            rootFlowIds,
            includeDownstream,
            maxDownstreamDepth: includeDownstream ? parsedMaxDepth : undefined,
            selectedFlowIds: includeDownstream && selectedFlowIds ? selectedFlowIds : undefined,
            startTime: requestRanges[0]?.startTime,
            endTime: requestRanges[requestRanges.length - 1]?.endTime,
            timeRanges: requestRanges,
            intradayFilter: preview?.supportsIntradayFilter ? requestIntradayFilter : undefined,
            excludedItemKeys: excludedList.length > 0 ? excludedList : undefined,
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

    const visibleInstances = showAllInstances
        ? effectiveInstances
        : effectiveInstances.slice(0, INITIAL_VISIBLE_CHIPS);

    const dailySlots = preview?.dailyTimeSlots ?? [];
    const activeSlotSet = new Set(selectedDailyTimes ?? dailySlots);

    const isWideStep = includeDownstream && step === 2;

    const renderDepthSelect = (selectId: string) => (
        <div className="ops-backfill-depth-control">
            <SimpleSelect
                id={selectId}
                size="sm"
                value={downstreamDepth}
                disabled={submitting}
                menuContainer={dialogEl}
                options={[
                    { value: ALL_DEPTH, label: '全部下游' },
                    { value: '1', label: '仅 1 层下游' },
                    { value: '2', label: '仅 2 层下游' },
                    { value: '3', label: '仅 3 层下游' },
                ]}
                onChange={(val) => {
                    setDownstreamDepth(val);
                    setSelectedFlowIds(null);
                }}
            />
        </div>
    );

    const renderIntradayFilter = () => {
        if (!preview?.supportsIntradayFilter) return null;
        return (
            <div className="ops-backfill-intraday">
                <div className="ops-backfill-intraday__head">
                    <div>
                        <div className="ops-backfill-intraday__title">高频任务日内筛选</div>
                        <div className="ops-backfill-intraday__desc">
                            仅对单日多次触发的任务生效（天/周/月任务仍按自身周期正常执行）。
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
        );
    };

    const renderInstancePreview = () => {
        if (previewQuery.isFetching && !preview) {
            return (
                <div className="ops-backfill-preview">
                    <div className="ops-backfill-preview__head">
                        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                            <LoaderCircle size={14} className="animate-spin" />
                            正在计算补数计划预览…
                        </span>
                    </div>
                </div>
            );
        }
        if (previewQuery.isError) {
            return (
                <div className="ops-backfill-warning" role="alert">
                    <AlertTriangle size={13} style={{ display: 'inline', marginRight: 6, verticalAlign: '-2px' }} />
                    {getErrorMessage(previewQuery.error, '计算补数计划预览失败')}
                </div>
            );
        }
        if (!preview) return null;

        return (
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
                                onClick={() => setExcludedItemKeys([])}
                            >
                                <RotateCcw size={11} />
                                恢复已剔除 ({activeExcludedSet.size})
                            </button>
                        ) : null}
                    </div>
                    <span className="ops-backfill-preview__summary">
                        {selectedFlowCount} 个任务 · 共 <strong>{effectiveTotalInstances}</strong> 个执行实例
                        （{preview.timezone}）
                    </span>
                </div>

                {preview.warnings.map((w, idx) => (
                    <div key={idx} className="ops-backfill-warning">
                        <AlertTriangle size={13} style={{ display: 'inline', marginRight: 6, verticalAlign: '-2px' }} />
                        {w}
                    </div>
                ))}

                {effectiveInstances.length > 0 ? (
                    <div className="ops-backfill-time-chips">
                        {visibleInstances.map((inst) => {
                            const label = showFlowPrefixInChip
                                ? `${inst.flowId} · ${inst.scheduleKey}`
                                : inst.scheduleKey;
                            return (
                                <span
                                    key={inst.itemKey}
                                    className="ops-backfill-time-chip"
                                    title={`${inst.flowId} @ ${inst.scheduleKey}${inst.upstreamItemKeys.length > 0 ? `（等待 ${inst.upstreamItemKeys.length} 个批次内上游）` : ''}`}
                                >
                                    <span>{label}</span>
                                    <button
                                        type="button"
                                        className="ops-backfill-time-chip__remove"
                                        aria-label={`移除 ${label}`}
                                        disabled={submitting}
                                        onClick={() => handleExcludeInstance(inst.itemKey)}
                                    >
                                        <X size={11} />
                                    </button>
                                </span>
                            );
                        })}
                        {effectiveInstances.length > INITIAL_VISIBLE_CHIPS ? (
                            <button
                                type="button"
                                className="ops-backfill-time-chip ops-backfill-time-chip--toggle"
                                onClick={() => setShowAllInstances((v) => !v)}
                            >
                                {showAllInstances
                                    ? '收起'
                                    : `展开全部（共 ${effectiveInstances.length} 个实例）`}
                            </button>
                        ) : null}
                    </div>
                ) : null}
            </div>
        );
    };

    return (
        <Dialog open={open} onOpenChange={onOpenChange}>
            <DialogContent
                ref={setDialogEl}
                style={{ maxWidth: isWideStep ? '1020px' : '760px' }}
            >
                <DialogHeader>
                    <DialogTitle>新建批量补数批次</DialogTitle>
                    <DialogDescription>
                        支持多起点任务与跨周期依赖自动对齐；可按需拉取下游依赖图勾选部分或全部下游。
                    </DialogDescription>
                </DialogHeader>

                <DialogBody>
                    <form id="create-backfill-form" className="ops-backfill-form" onSubmit={handleSubmit}>
                        {includeDownstream && step === 2 ? (
                            <div className="ops-backfill-steps" aria-label="补数配置步骤">
                                <button
                                    type="button"
                                    className="ops-backfill-step is-done"
                                    onClick={() => setStep(1)}
                                >
                                    <span className="ops-backfill-step__num">1</span>
                                    <span>选择起点与时间</span>
                                </button>
                                <span className="ops-backfill-step__sep" aria-hidden="true">→</span>
                                <button
                                    type="button"
                                    className="ops-backfill-step is-active"
                                    disabled
                                >
                                    <span className="ops-backfill-step__num">2</span>
                                    <span>确认下游依赖图</span>
                                </button>
                            </div>
                        ) : null}

                        {step === 1 ? (
                            <>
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
                                                userTouchedRootsRef.current = true;
                                                setMissingPresetRoots([]);
                                                setBranch(val);
                                                setRootFlowIds([]);
                                                setSelectedFlowIds(null);
                                                setIntradayMode('ALL');
                                                setSelectedDailyTimes(null);
                                                setExcludedItemKeys([]);
                                            }}
                                        />
                                    </div>
                                    <div className="ops-backfill-field">
                                        <label htmlFor="backfill-name">批次名称（可选）</label>
                                        <input
                                            id="backfill-name"
                                            type="text"
                                            className="ops-backfill-input"
                                            placeholder="留空将自动按任务名与时间范围生成"
                                            value={name}
                                            disabled={submitting}
                                            onChange={(e) => setName(e.target.value)}
                                        />
                                    </div>
                                </div>

                                <div className="ops-backfill-field">
                                    <div className="ops-backfill-range-header">
                                        <div className="ops-backfill-range-header__left">
                                            <label htmlFor="backfill-root-search">
                                                起点任务<span className="ops-backfill-req">*</span>
                                            </label>
                                            <span className="ops-backfill-root-count">
                                                已选 {rootFlowIds.length} / {MAX_ROOT_FLOWS}
                                            </span>
                                        </div>
                                        <div className="ops-backfill-root-actions">
                                            <button
                                                type="button"
                                                className="ops-backfill-text-btn"
                                                disabled={submitting || filteredCandidates.length === 0}
                                                onClick={handleSelectFilteredRoots}
                                            >
                                                全选当前筛选
                                            </button>
                                            {rootFlowIds.length > 0 ? (
                                                <button
                                                    type="button"
                                                    className="ops-backfill-text-btn"
                                                    disabled={submitting}
                                                    onClick={handleClearRoots}
                                                >
                                                    清空
                                                </button>
                                            ) : null}
                                        </div>
                                    </div>

                                    <div className="ops-backfill-root-picker">
                                        {missingPresetRoots.length > 0 ? (
                                            <div className="ops-backfill-warning" role="alert" style={{ margin: '8px 10px 0' }}>
                                                <AlertTriangle size={13} style={{ display: 'inline', marginRight: 6, verticalAlign: '-2px' }} />
                                                任务 {missingPresetRoots.join('、')} 尚未发布同步到分支 {branch} 或未配置定时调度，无法自动选中。
                                            </div>
                                        ) : null}
                                        <div className="ops-backfill-root-picker__search">
                                            <Search size={13} />
                                            <input
                                                id="backfill-root-search"
                                                type="text"
                                                placeholder="搜索任务名或目录路径，可多选起点任务…"
                                                value={rootSearch}
                                                disabled={submitting || candidatesQuery.isLoading}
                                                onChange={(e) => setRootSearch(e.target.value)}
                                            />
                                        </div>

                                        {rootFlowIds.length > 0 ? (
                                            <div className="ops-backfill-root-chips">
                                                {rootFlowIds.map((id) => (
                                                    <span key={id} className="ops-backfill-root-chip">
                                                        <span>{id}</span>
                                                        <button
                                                            type="button"
                                                            aria-label={`取消起点 ${id}`}
                                                            disabled={submitting}
                                                            onClick={() => handleToggleRootFlow(id)}
                                                        >
                                                            <X size={11} />
                                                        </button>
                                                    </span>
                                                ))}
                                            </div>
                                        ) : null}

                                        <div className="ops-backfill-root-picker__list" role="listbox" aria-label="起点任务列表">
                                            {candidatesQuery.isLoading ? (
                                                <div className="ops-backfill-root-picker__empty">加载任务中…</div>
                                            ) : filteredCandidates.length === 0 ? (
                                                <div className="ops-backfill-root-picker__empty">
                                                    {candidates.length === 0
                                                        ? '当前分支暂无已配置定时调度的同步任务'
                                                        : '暂无匹配的已调度任务'}
                                                </div>
                                            ) : (
                                                filteredCandidates.map((cand) => {
                                                    const checked = rootSet.has(cand.flowId);
                                                    return (
                                                        <label
                                                            key={cand.flowId}
                                                            className={`ops-backfill-root-row${checked ? ' is-checked' : ''}`}
                                                        >
                                                            <input
                                                                type="checkbox"
                                                                checked={checked}
                                                                disabled={submitting}
                                                                onChange={() => handleToggleRootFlow(cand.flowId)}
                                                            />
                                                            <span className="ops-backfill-root-row__id">{cand.flowId}</span>
                                                            <span className="backfill-dag-period-pill">
                                                                {formatSchedulePeriodBadge(cand.schedulePeriod)}
                                                            </span>
                                                            {!cand.scheduleEnabled ? (
                                                                <span className="ops-backfill-root-row__paused">
                                                                    调度已暂停
                                                                </span>
                                                            ) : null}
                                                            {cand.downstreamCount > 0 ? (
                                                                <span className="ops-backfill-root-row__down">
                                                                    下游 {cand.downstreamCount}
                                                                </span>
                                                            ) : null}
                                                            <span className="ops-backfill-root-row__path" title={compactFolderPath(cand.flowPath)}>
                                                                {compactFolderPath(cand.flowPath)}
                                                            </span>
                                                        </label>
                                                    );
                                                })
                                            )}
                                        </div>
                                    </div>
                                </div>

                                <div className="ops-backfill-field">
                                    <div className="ops-backfill-range-header">
                                        <label htmlFor="backfill-start-time-0">
                                            补数时间范围<span className="ops-backfill-req">*</span>
                                        </label>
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

                                {renderIntradayFilter()}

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
                                    <div className="ops-backfill-option-row ops-backfill-option-row--with-control">
                                        <label className="ops-backfill-option-main">
                                            <input
                                                type="checkbox"
                                                checked={includeDownstream}
                                                disabled={submitting}
                                                onChange={(e) => {
                                                    setIncludeDownstream(e.target.checked);
                                                    setSelectedFlowIds(null);
                                                    if (!e.target.checked) setStep(1);
                                                }}
                                            />
                                            <div>
                                                <div className="ops-backfill-option-title">
                                                    连带下游依赖任务一起补数
                                                </div>
                                                <div className="ops-backfill-option-desc">
                                                    {totalDetectedDownstreams > 0
                                                        ? '已检测到同组下游；多起点共享下游自动合并去重，下一步可在依赖图中勾选部分或全部下游。'
                                                        : '多起点共享下游自动合并去重，跨周期依赖自动按调度规则对齐；下一步可按需勾选下游。'}
                                                </div>
                                            </div>
                                        </label>
                                        <div className="ops-backfill-option-control-slot">
                                            {includeDownstream ? renderDepthSelect('backfill-downstream-depth') : null}
                                        </div>
                                    </div>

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

                                {renderInstancePreview()}
                            </>
                        ) : (
                            <>
                                <div className="ops-backfill-step2-bar">
                                    <div className="ops-backfill-step2-bar__info">
                                        点击依赖图中的下游任务即可切换<strong>「本次补数 / 跳过」</strong>；跳过中间任务时仍自动保留传递上游顺序。
                                    </div>
                                    {renderDepthSelect('backfill-downstream-depth-step2')}
                                </div>

                                {preview ? (
                                    <BackfillDagCanvas
                                        flows={preview.flows}
                                        edges={preview.edges ?? []}
                                        disabled={submitting}
                                        onToggleNode={handleToggleDownstreamNode}
                                        onSelectAll={handleSelectAllDownstreams}
                                        onSelectRootsOnly={handleSelectRootsOnly}
                                    />
                                ) : (
                                    <div className="ops-backfill-preview">
                                        <div className="ops-backfill-preview__head">
                                            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                                                <LoaderCircle size={14} className="animate-spin" />
                                                正在拉取下游依赖拓扑图…
                                            </span>
                                        </div>
                                    </div>
                                )}

                                {renderIntradayFilter()}

                                {renderInstancePreview()}
                            </>
                        )}

                        {validationError || serverError ? (
                            <p className="text-xs text-destructive" role="alert">
                                {validationError || serverError}
                            </p>
                        ) : null}
                    </form>
                </DialogBody>

                <DialogFooter>
                    {includeDownstream && step === 2 ? (
                        <Button
                            type="button"
                            variant="outline"
                            style={{ marginRight: 'auto' }}
                            disabled={submitting}
                            onClick={() => setStep(1)}
                        >
                            <ArrowLeft size={14} />
                            上一步
                        </Button>
                    ) : null}
                    <Button type="button" variant="outline" onClick={() => onOpenChange(false)} disabled={submitting}>
                        取消
                    </Button>
                    {includeDownstream && step === 1 ? (
                        <Button
                            type="button"
                            disabled={submitting || !branch || rootFlowIds.length === 0 || !hasValidRanges}
                            onClick={handleGoStep2}
                        >
                            下一步：确认下游依赖
                            <ArrowRight size={14} />
                        </Button>
                    ) : (
                        <Button
                            type="submit"
                            form="create-backfill-form"
                            disabled={
                                submitting
                                || !branch
                                || rootFlowIds.length === 0
                                || !hasValidRanges
                                || previewQuery.isFetching
                                || previewQuery.isError
                                || (preview != null && (effectiveTotalInstances === 0 || effectiveTotalInstances > maxTotalInstances))
                            }
                        >
                            {submitting ? <LoaderCircle size={14} className="animate-spin" /> : null}
                            {submitting ? '创建并启动中…' : '创建并启动补数'}
                        </Button>
                    )}
                </DialogFooter>
            </DialogContent>
        </Dialog>
    );
}
