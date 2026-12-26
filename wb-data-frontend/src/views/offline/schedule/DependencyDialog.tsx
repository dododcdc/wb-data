import { useEffect, useId, useMemo, useRef, useState } from 'react';
import {
    AlertCircle,
    Check,
    Clock,
    GitBranch,
    LoaderCircle,
    Plus,
    Search,
    ShieldAlert,
    X,
} from 'lucide-react';
import {
    getOfflineDependents,
    searchOfflineDependencyCandidates,
    type OfflineDependencyCandidate,
    type OfflineDependentItem,
    type OfflineFlowDependencyRef,
    type OfflineFlowDependencySettings,
    type OfflineFlowDocument,
    type OfflineSchedulePeriod,
} from '../../../api/offline';
import { Button } from '../../../components/ui/button';
import { ListShell } from '../../../components/ui/list/ListShell';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '../../../components/ui/dialog';
import {
    buildDependencyAlignmentPreview,
    formatHourlyScheduleSummary,
    inferPeriodFromCron,
    isValidCronExpression,
    normalizeTimezone,
    parsePeriodPartsFromCron,
    resolveDependencyAlignmentMode,
} from './ScheduleUtils';
import './ScheduleDialog.css';
import './DependencyDialog.css';

interface DependencyDialogProps {
    groupId: number;
    document: OfflineFlowDocument;
    onClose: () => void;
    onStage: (config: OfflineFlowDependencySettings) => void;
    canWrite?: boolean;
    readOnly?: boolean;
    readOnlyRevision?: string | null;
}

type LoadState =
    | { status: 'loading' | 'error' }
    | {
        status: 'ready';
        serverSearchMode: boolean;
        candidates: OfflineDependencyCandidate[];
        candidatesTruncated: boolean;
        dependents: OfflineDependentItem[];
    };

const MAX_DEPENDENCIES = 20;
const CANDIDATE_DISPLAY_LIMIT = 100;
const SERVER_SEARCH_DEBOUNCE_MS = 200;
const OWN_SCHEDULE_UNAVAILABLE_REASON = '当前任务未配置标准调度频率，请先配置调度';
const PERIOD_LABELS: Record<OfflineSchedulePeriod, string> = {
    HOURLY: '每小时',
    DAILY: '每天',
    WEEKLY: '每周',
    MONTHLY: '每月',
    YEARLY: '每年',
    CUSTOM: '非标准频率',
};
const WEEKDAY_LABELS = ['周日', '周一', '周二', '周三', '周四', '周五', '周六', '周日'];

function refKey(ref: OfflineFlowDependencyRef) {
    return `${ref.groupId}:${ref.flowId}`;
}

function groupLabel(item: { groupName: string | null; groupId: number }) {
    return item.groupName || `项目组 ${item.groupId}`;
}

function directoryLabel(path: string) {
    return path.replace(/^_flows\//, '').replace(/\/?flow\.ya?ml$/, '');
}

function standardPeriod(period: OfflineSchedulePeriod | null | undefined): period is Exclude<OfflineSchedulePeriod, 'CUSTOM'> {
    return period != null && period !== 'CUSTOM' && period in PERIOD_LABELS;
}

function scheduleSummary(schedule: {
    period: OfflineSchedulePeriod | null;
    cron: string | null;
    timezone: string | null;
    enabled: boolean;
} | null | undefined) {
    if (!schedule) return '未配置调度';
    const { period, cron, timezone, enabled } = schedule;
    const label = period ? PERIOD_LABELS[period] : '未配置标准频率';
    // Never fall back to the schedule editor's default time for missing or legacy cron.
    const parts = cron && standardPeriod(period) && inferPeriodFromCron(cron) === period
        && isValidCronExpression(cron, timezone || undefined)
        ? parsePeriodPartsFromCron(cron)
        : null;
    let time = '计划时间不可用';
    if (parts) {
        const clock = `${String(parts.hour).padStart(2, '0')}:${String(parts.minute).padStart(2, '0')}`;
        switch (period) {
            case 'HOURLY': time = formatHourlyScheduleSummary(parts.minute, parts.hourly); break;
            case 'DAILY': time = clock; break;
            case 'WEEKLY': time = `${WEEKDAY_LABELS[parts.dayOfWeek]} ${clock}`; break;
            case 'MONTHLY': time = `${parts.dayOfMonth} 日 ${clock}`; break;
            case 'YEARLY': time = `${parts.month} 月 ${parts.dayOfMonth} 日 ${clock}`; break;
        }
    }
    return [label, time, timezone, !enabled ? '调度已暂停' : null].filter(Boolean).join(' · ');
}

function unavailableReason(candidate: OfflineDependencyCandidate, groupId: number, document: OfflineFlowDocument) {
    if (candidate.groupId === groupId && candidate.flowId === document.flowId) return '不能依赖当前任务';
    if (!standardPeriod(document.schedule?.period)) return OWN_SCHEDULE_UNAVAILABLE_REASON;
    if (!candidate.hasSchedule || !standardPeriod(candidate.period)) return '未配置标准调度频率';
    if (
        !document.schedule?.cron?.trim()
        || !isValidCronExpression(document.schedule.cron, document.schedule.timezone || undefined)
        || !candidate.cron?.trim()
        || !isValidCronExpression(candidate.cron, candidate.timezone || undefined)
    ) {
        return '调度时间不可用，无法计算依赖对齐';
    }
    if (candidate.groupId !== groupId && candidate.crossGroupDependency === 'DENY') return '该任务不允许跨项目组依赖';
    return null;
}

function candidateAlignmentHint(candidate: OfflineDependencyCandidate, document: OfflineFlowDocument): string | null {
    const ownSchedule = document.schedule;
    if (!ownSchedule || !standardPeriod(ownSchedule.period) || !standardPeriod(candidate.period)) {
        return null;
    }
    const mode = resolveDependencyAlignmentMode(ownSchedule, candidate);
    if (mode !== 'LATEST_BEFORE') {
        return null;
    }
    const tags: string[] = [];
    if (candidate.period !== ownSchedule.period) {
        tags.push('跨频率');
    }
    if (normalizeTimezone(candidate.timezone) !== normalizeTimezone(ownSchedule.timezone)) {
        tags.push('跨时区');
    }
    if (tags.length === 0) {
        tags.push('部分小时覆盖');
    }
    return `${tags.join(' · ')} · 按计划时间前最近一次对齐`;
}

// A task switch starts a fresh editing session and disposes all requests from the old task.
export function DependencyDialog(props: DependencyDialogProps) {
    return (
        <DependencyDialogSession
            key={JSON.stringify([
                props.groupId,
                props.document.path,
                props.document.flowId,
                Boolean(props.readOnly),
                props.readOnlyRevision ?? null,
            ])}
            {...props}
        />
    );
}

function DependencyDialogSession({
    groupId,
    document,
    onClose,
    onStage,
    canWrite = true,
    readOnly = false,
    readOnlyRevision,
}: DependencyDialogProps) {
    const effectiveCanWrite = canWrite && !readOnly;
    const [settings, setSettings] = useState<OfflineFlowDependencySettings>(() => ({
        dependencies: Array.from(new Map((document.dependencyConfig?.dependencies ?? []).map(({ groupId, flowId }) => (
            [refKey({ groupId, flowId }), { groupId, flowId }]
        ))).values()),
        failurePolicy: document.dependencyConfig?.failurePolicy ?? 'CONTINUE',
        crossGroupDependency: document.dependencyConfig?.crossGroupDependency ?? 'ALLOW',
    }));
    const [load, setLoad] = useState<LoadState>({ status: 'loading' });
    const [knownCandidates, setKnownCandidates] = useState<Map<string, OfflineDependencyCandidate>>(() => new Map());
    const [searching, setSearching] = useState(false);
    const [attempt, setAttempt] = useState(0);
    const [keyword, setKeyword] = useState('');
    const [filterQuery, setFilterQuery] = useState('');
    const [onlyEligible, setOnlyEligible] = useState(false);
    // Ref, not state: marking composition must not re-render, or React would
    // restore the controlled value mid-composition and destroy the IME session.
    const isComposingRef = useRef(false);
    const searchSeqRef = useRef(0);
    const hasSearchedOnServerRef = useRef(false);
    const initialDependenciesRef = useRef(document.dependencyConfig?.dependencies);
    const searchInputRef = useRef<HTMLInputElement | null>(null);
    const id = useId();
    const path = document.path;

    useEffect(() => {
        let active = true;
        searchSeqRef.current += 1;
        hasSearchedOnServerRef.current = false;
        setSearching(false);

        Promise.all([
            searchOfflineDependencyCandidates(groupId, path, undefined, { limit: CANDIDATE_DISPLAY_LIMIT + 1 }),
            getOfflineDependents(groupId, path),
        ]).then(async ([rawCandidates, dependents]) => {
            if (!active) return;
            const truncated = rawCandidates.length > CANDIDATE_DISPLAY_LIMIT;
            const visible = rawCandidates.slice(0, CANDIDATE_DISPLAY_LIMIT);
            const known = new Map(rawCandidates.map((candidate) => [refKey(candidate), candidate]));
            const missingRefs = (initialDependenciesRef.current ?? []).filter((ref) => !known.has(refKey(ref)));
            if (truncated && missingRefs.length > 0) {
                const hydrated = await searchOfflineDependencyCandidates(groupId, path, undefined, { includeRefs: missingRefs });
                if (!active) return;
                hydrated.forEach((candidate) => {
                    known.set(refKey(candidate), candidate);
                });
            }
            setKnownCandidates(known);
            setLoad({
                status: 'ready',
                serverSearchMode: truncated,
                candidates: visible,
                candidatesTruncated: truncated,
                dependents,
            });
        }).catch(() => {
            if (active) setLoad({ status: 'error' });
        });
        return () => { active = false; };
    }, [groupId, path, attempt]);

    const query = filterQuery.trim().toLocaleLowerCase();
    const serverSearchMode = load.status === 'ready' && load.serverSearchMode;

    useEffect(() => {
        if (load.status !== 'ready' || !serverSearchMode) {
            return;
        }
        if (!hasSearchedOnServerRef.current && query === '') {
            return;
        }
        hasSearchedOnServerRef.current = true;
        const seq = ++searchSeqRef.current;
        setSearching(true);
        const timer = window.setTimeout(() => {
            searchOfflineDependencyCandidates(groupId, path, query || undefined, { limit: CANDIDATE_DISPLAY_LIMIT + 1 })
                .then((raw) => {
                    if (searchSeqRef.current !== seq) return;
                    const truncated = raw.length > CANDIDATE_DISPLAY_LIMIT;
                    const visible = raw.slice(0, CANDIDATE_DISPLAY_LIMIT);
                    setKnownCandidates((prev) => {
                        const next = new Map(prev);
                        raw.forEach((candidate) => next.set(refKey(candidate), candidate));
                        return next;
                    });
                    setLoad((prev) => (prev.status === 'ready'
                        ? { ...prev, candidates: visible, candidatesTruncated: truncated }
                        : prev));
                    setSearching(false);
                })
                .catch(() => {
                    if (searchSeqRef.current === seq) {
                        setSearching(false);
                    }
                });
        }, SERVER_SEARCH_DEBOUNCE_MS);
        return () => {
            window.clearTimeout(timer);
            searchSeqRef.current += 1;
        };
    }, [load.status, serverSearchMode, groupId, path, query]);

    const selectedKeys = useMemo(
        () => new Set(settings.dependencies.map(refKey)),
        [settings.dependencies],
    );
    const matchedCandidates = useMemo(() => {
        if (load.status !== 'ready') return [];
        return serverSearchMode
            ? load.candidates.slice(0, CANDIDATE_DISPLAY_LIMIT)
            : load.candidates
                .filter((candidate) => (
                    [candidate.flowId, candidate.path, groupLabel(candidate)]
                        .some((value) => value.toLocaleLowerCase().includes(query))
                ))
                .slice(0, CANDIDATE_DISPLAY_LIMIT);
    }, [load, serverSearchMode, query]);

    const ownScheduleUnavailable = !standardPeriod(document.schedule?.period);
    const unavailableCandidateCount = useMemo(
        () => matchedCandidates.filter((candidate) => (
            !selectedKeys.has(refKey(candidate)) && unavailableReason(candidate, groupId, document) != null
        )).length,
        [matchedCandidates, selectedKeys, groupId, document],
    );
    const candidates = useMemo(() => {
        if (!onlyEligible) return matchedCandidates;
        return matchedCandidates.filter((candidate) => (
            selectedKeys.has(refKey(candidate)) || unavailableReason(candidate, groupId, document) == null
        ));
    }, [matchedCandidates, onlyEligible, selectedKeys, groupId, document]);

    const crossGroupDependents = load.status === 'ready'
        ? load.dependents.filter((dependent) => dependent.groupId !== groupId)
        : [];
    const allowCrossGroup = settings.crossGroupDependency === 'ALLOW';
    const crossGroupLocked = crossGroupDependents.length > 0;
    const atLimit = settings.dependencies.length >= MAX_DEPENDENCIES;
    const selectedItems = settings.dependencies.map((ref) => {
        const candidate = knownCandidates.get(refKey(ref));
        const reason = load.status !== 'ready' ? null : candidate
            ? unavailableReason(candidate, groupId, document)
            : '任务不可见或已不存在，请移除后暂存';
        return { ref, candidate, reason };
    });
    const stageDisabled = !effectiveCanWrite || load.status !== 'ready'
        || settings.dependencies.length > MAX_DEPENDENCIES
        || selectedItems.some((item) => item.reason != null)
        || (crossGroupLocked && !allowCrossGroup);

    const remove = (ref: OfflineFlowDependencyRef) => {
        if (!effectiveCanWrite) return;
        setSettings((current) => ({
            ...current,
            dependencies: current.dependencies.filter((item) => refKey(item) !== refKey(ref)),
        }));
    };
    const clearAll = () => {
        if (!effectiveCanWrite) return;
        setSettings((current) => ({
            ...current,
            dependencies: [],
        }));
    };
    const add = (candidate: OfflineDependencyCandidate) => {
        if (!effectiveCanWrite || load.status !== 'ready' || unavailableReason(candidate, groupId, document)) return;
        setSettings((current) => {
            if (current.dependencies.length >= MAX_DEPENDENCIES || current.dependencies.some((ref) => refKey(ref) === refKey(candidate))) return current;
            return { ...current, dependencies: [...current.dependencies, { groupId: candidate.groupId, flowId: candidate.flowId }] };
        });
    };
    const clearSearch = () => {
        isComposingRef.current = false;
        setKeyword('');
        setFilterQuery('');
        searchInputRef.current?.focus();
    };

    const showOnlyEligibleToggle = load.status === 'ready'
        && !ownScheduleUnavailable
        && (unavailableCandidateCount > 0 || onlyEligible);
    const hasOwnScheduleBanner = !readOnly && load.status === 'ready' && ownScheduleUnavailable
        && !selectedItems.some((item) => item.reason === OWN_SCHEDULE_UNAVAILABLE_REASON);

    return (
        <Dialog open onOpenChange={(open) => { if (!open) onClose(); }}>
            <DialogContent className={`offline-schedule-dialog-standard offline-dependency-dialog${readOnly ? ' is-readonly' : ''}`}>
                <DialogHeader>
                    <div className="offline-dialog-title-row">
                        <DialogTitle>依赖配置</DialogTitle>
                        {readOnly ? <span className="offline-readonly-pill">线上只读</span> : null}
                    </div>
                    <DialogDescription className="offline-dependency-subtitle">
                        <span className="offline-dep-context-flow">{document.flowId}</span>
                        <span className="offline-dep-context-sep" aria-hidden="true">·</span>
                        <span className="offline-dep-context-schedule">
                            <Clock size={12} aria-hidden="true" />
                            <span>{scheduleSummary(document.schedule)}</span>
                        </span>
                    </DialogDescription>
                </DialogHeader>

                <div className="offline-schedule-body offline-dependency-body">
                    {!readOnly && !effectiveCanWrite ? (
                        <div className="offline-dep-notice-banner" role="note">
                            <AlertCircle size={14} aria-hidden="true" />
                            <span>当前为只读，无法修改依赖配置。</span>
                        </div>
                    ) : null}

                    <div className={`offline-dep-workspace${readOnly ? ' is-single' : ''}`}>
                        {!readOnly ? (
                            <section
                                aria-labelledby={`${id}-search-label`}
                                aria-busy={load.status === 'loading' || searching}
                                className="offline-dep-pane offline-dep-picker-pane"
                            >
                                <div className="offline-dep-pane-header">
                                    <div className="offline-dep-pane-title-group">
                                        <span className="offline-dep-pane-title">候选任务</span>
                                        {load.status === 'ready' ? (
                                            <span className="offline-dep-pane-badge">
                                                {load.candidatesTruncated && !onlyEligible ? `${candidates.length}+` : candidates.length}
                                            </span>
                                        ) : null}
                                    </div>
                                    {showOnlyEligibleToggle ? (
                                        <button
                                            type="button"
                                            className={`offline-dep-filter-toggle${onlyEligible ? ' is-active' : ''}`}
                                            aria-pressed={onlyEligible}
                                            onClick={() => setOnlyEligible((prev) => !prev)}
                                        >
                                            仅看可添加
                                        </button>
                                    ) : null}
                                </div>

                                <div className="offline-dep-search-bar">
                                    <label id={`${id}-search-label`} htmlFor={`${id}-search`} className="sr-only">添加前置任务</label>
                                    <div className="offline-dependency-search">
                                        {searching ? (
                                            <LoaderCircle size={14} className="offline-spin" aria-hidden="true" />
                                        ) : (
                                            <Search size={14} aria-hidden="true" />
                                        )}
                                        <input
                                            ref={searchInputRef}
                                            id={`${id}-search`}
                                            type="search"
                                            placeholder="搜索任务名、目录或项目组..."
                                            value={keyword}
                                            onCompositionStart={() => { isComposingRef.current = true; }}
                                            onCompositionEnd={(event) => {
                                                isComposingRef.current = false;
                                                const next = event.currentTarget.value;
                                                setKeyword(next);
                                                setFilterQuery(next);
                                            }}
                                            onChange={(event) => {
                                                const next = event.target.value;
                                                setKeyword(next);
                                                if (!isComposingRef.current) setFilterQuery(next);
                                            }}
                                            aria-controls={`${id}-candidates`}
                                        />
                                        {keyword ? (
                                            <button
                                                type="button"
                                                className="offline-dep-search-clear"
                                                aria-label="清空搜索"
                                                onClick={clearSearch}
                                            >
                                                <X size={13} aria-hidden="true" />
                                            </button>
                                        ) : null}
                                    </div>
                                </div>

                                {hasOwnScheduleBanner ? (
                                    <div className="offline-dep-pane-banner is-warning" role="note">
                                        <AlertCircle size={13} aria-hidden="true" />
                                        <span>{OWN_SCHEDULE_UNAVAILABLE_REASON}</span>
                                    </div>
                                ) : null}

                                {load.status === 'ready' && atLimit ? (
                                    <div className="offline-dep-pane-banner is-warning" role="note">
                                        <AlertCircle size={13} aria-hidden="true" />
                                        <span>已达到 {MAX_DEPENDENCIES} 个前置任务上限</span>
                                    </div>
                                ) : null}

                                {load.status === 'ready' && load.candidatesTruncated ? (
                                    <p className="offline-dep-pane-banner" role="note">
                                        已展示前 {CANDIDATE_DISPLAY_LIMIT} 项，输入关键词实时检索更多任务
                                    </p>
                                ) : null}

                                <ListShell
                                    state={load.status === 'loading'
                                        ? 'loading'
                                        : load.status === 'error'
                                            ? 'error'
                                            : candidates.length === 0
                                                ? (query || onlyEligible) ? 'filtered-empty' : 'empty'
                                                : 'ready'}
                                    className="offline-dep-pane-shell"
                                    errorMessage={load.status === 'error' ? '候选任务加载失败，暂时无法暂存配置。' : undefined}
                                    errorAction={<Button type="button" variant="outline" size="sm" onClick={() => {
                                        setLoad({ status: 'loading' });
                                        setAttempt((current) => current + 1);
                                    }}>重试</Button>}
                                    emptyTitle="暂无可依赖的任务"
                                    emptyDescription="当前可见项目组中还没有其他任务。"
                                    filteredEmptyTitle="没有匹配的任务"
                                    filteredEmptyDescription={onlyEligible && !query
                                        ? '当前列表中暂无可直接添加的候选任务。'
                                        : '换个关键词或清空筛选条件试试。'}
                                    filteredEmptyAction={onlyEligible ? (
                                        <Button type="button" variant="outline" size="sm" onClick={() => setOnlyEligible(false)}>
                                            显示全部候选
                                        </Button>
                                    ) : undefined}
                                >
                                    {load.status === 'loading' ? (
                                        <div aria-hidden="true" className="offline-dependency-skeleton">
                                            {[0, 1, 2, 3].map((row) => (
                                                <div key={row} className="offline-dep-skeleton-card">
                                                    <div className="skeleton-line" style={{ width: '58%', height: 13 }} />
                                                    <div className="skeleton-line" style={{ width: '82%', height: 11 }} />
                                                </div>
                                            ))}
                                        </div>
                                    ) : (
                                        <ul
                                            id={`${id}-candidates`}
                                            className="offline-dependency-list offline-dependency-candidates"
                                            aria-label="候选任务"
                                            tabIndex={0}
                                        >
                                            {candidates.map((candidate) => {
                                                const selected = selectedKeys.has(refKey(candidate));
                                                const baseReason = unavailableReason(candidate, groupId, document);
                                                const reason = baseReason ?? (!selected && atLimit ? `已达到 ${MAX_DEPENDENCIES} 个前置任务上限` : null);
                                                const rowReason = baseReason && !(hasOwnScheduleBanner && baseReason === OWN_SCHEDULE_UNAVAILABLE_REASON)
                                                    ? baseReason
                                                    : null;
                                                const alignmentHint = reason ? null : candidateAlignmentHint(candidate, document);
                                                const canAdd = effectiveCanWrite && !selected && reason == null;
                                                const isCrossGroup = candidate.groupId !== groupId;

                                                return (
                                                    <li
                                                        key={refKey(candidate)}
                                                        className={[
                                                            'offline-dep-candidate-row',
                                                            selected ? 'is-selected' : '',
                                                            !selected && reason != null ? 'is-unavailable' : '',
                                                            canAdd ? 'is-clickable' : '',
                                                        ].filter(Boolean).join(' ')}
                                                        onClick={canAdd ? () => add(candidate) : undefined}
                                                    >
                                                        <div className="offline-dep-candidate-main">
                                                            <div className="offline-dep-candidate-top">
                                                                <span className="offline-dep-flow-name">{candidate.flowId}</span>
                                                                {isCrossGroup ? (
                                                                    <span className="offline-dep-cross-tag">跨组</span>
                                                                ) : null}
                                                            </div>
                                                            <div className="offline-dep-candidate-meta">
                                                                <span className="offline-dep-schedule-text">
                                                                    {scheduleSummary(candidate.hasSchedule ? candidate : null)}
                                                                </span>
                                                                <span
                                                                    className="offline-dep-dir"
                                                                    title={`${groupLabel(candidate)} / ${directoryLabel(candidate.path)}`}
                                                                >
                                                                    {groupLabel(candidate)} / {directoryLabel(candidate.path)}
                                                                </span>
                                                            </div>
                                                            {rowReason ? (
                                                                <p className="offline-dep-row-reason">{rowReason}</p>
                                                            ) : alignmentHint ? (
                                                                <p className="offline-dep-row-alignment">{alignmentHint}</p>
                                                            ) : null}
                                                        </div>
                                                        <Button
                                                            type="button"
                                                            variant={selected ? 'ghost' : 'outline'}
                                                            size="sm"
                                                            className={[
                                                                'offline-dep-add-btn',
                                                                selected ? 'is-added' : '',
                                                                !selected && reason != null ? 'is-unavailable' : '',
                                                            ].filter(Boolean).join(' ')}
                                                            disabled={!effectiveCanWrite || selected || reason != null}
                                                            aria-label={`${selected ? '已添加' : '添加'} ${groupLabel(candidate)} / ${candidate.flowId}`}
                                                            onClick={(event) => {
                                                                event.stopPropagation();
                                                                add(candidate);
                                                            }}
                                                        >
                                                            {selected ? (
                                                                <>
                                                                    <Check size={12} aria-hidden="true" />
                                                                    <span>已添加</span>
                                                                </>
                                                            ) : (
                                                                <>
                                                                    {reason == null ? <Plus size={12} aria-hidden="true" /> : null}
                                                                    <span>添加</span>
                                                                </>
                                                            )}
                                                        </Button>
                                                    </li>
                                                );
                                            })}
                                        </ul>
                                    )}
                                </ListShell>
                            </section>
                        ) : null}

                        <section aria-labelledby={`${id}-selected`} className="offline-dep-pane offline-dep-selected-pane">
                            <div className="offline-dep-pane-header">
                                <div className="offline-dep-pane-title-group">
                                    <h3 id={`${id}-selected`} className="offline-dep-pane-title">前置任务</h3>
                                    <span
                                        className={`offline-dependency-count${atLimit ? ' is-limit' : ''}`}
                                        aria-live="polite"
                                    >
                                        {settings.dependencies.length} / {MAX_DEPENDENCIES}
                                    </span>
                                </div>
                                {!readOnly && effectiveCanWrite && settings.dependencies.length > 1 ? (
                                    <button
                                        type="button"
                                        className="offline-dep-clear-all"
                                        onClick={clearAll}
                                    >
                                        清空
                                    </button>
                                ) : null}
                            </div>

                            <ListShell
                                state={settings.dependencies.length === 0 ? 'empty' : 'ready'}
                                className="offline-dep-pane-shell offline-dep-selected-shell"
                                emptyIcon={
                                    <span className="offline-dep-empty-icon" aria-hidden="true">
                                        <GitBranch size={17} />
                                    </span>
                                }
                                emptyTitle="暂无前置任务"
                                emptyDescription={readOnly ? '当前线上版本未配置前置依赖。' : '从左侧候选任务中选择上游任务添加。'}
                            >
                                <ul className="offline-dependency-list offline-dependency-selected" aria-label="已选前置任务" tabIndex={0}>
                                    {selectedItems.map(({ ref, candidate, reason }, index) => {
                                        const preview = candidate && !reason
                                            ? buildDependencyAlignmentPreview(document.schedule, candidate, 3)
                                            : null;
                                        const firstPair = preview?.pairs[0];
                                        const modeLabel = preview?.mode === 'LATEST_BEFORE' ? '最近一次对齐' : '同周期对齐';
                                        const isCrossGroup = candidate != null && candidate.groupId !== groupId;

                                        return (
                                            <li
                                                key={refKey(ref)}
                                                className={`offline-dep-selected-card${reason ? ' is-invalid' : ''}`}
                                            >
                                                <div className="offline-dep-selected-card-head">
                                                    <div className="offline-dep-selected-title-wrap">
                                                        {candidate ? (
                                                            <>
                                                                <span className="offline-dep-flow-name">{candidate.flowId}</span>
                                                                {isCrossGroup ? <span className="offline-dep-cross-tag">跨组</span> : null}
                                                            </>
                                                        ) : (
                                                            <span className="offline-dep-flow-name">
                                                                {load.status === 'ready' ? '不可见前置任务' : '前置任务'} {index + 1}
                                                            </span>
                                                        )}
                                                    </div>
                                                    {!readOnly ? (
                                                        <Button
                                                            type="button"
                                                            variant="ghost"
                                                            size="icon-sm"
                                                            className="offline-dep-remove-btn"
                                                            disabled={!effectiveCanWrite}
                                                            aria-label={candidate ? `移除 ${groupLabel(candidate)} / ${candidate.flowId}` : `移除前置任务 ${index + 1}`}
                                                            onClick={() => remove(ref)}
                                                        >
                                                            <X size={14} aria-hidden="true" />
                                                        </Button>
                                                    ) : null}
                                                </div>

                                                {candidate ? (
                                                    <div className="offline-dep-selected-meta">
                                                        <span className="offline-dep-schedule-text">
                                                            {scheduleSummary(candidate.hasSchedule ? candidate : null)}
                                                        </span>
                                                        <span
                                                            className="offline-dep-dir"
                                                            title={`${groupLabel(candidate)} / ${directoryLabel(candidate.path)}`}
                                                        >
                                                            {groupLabel(candidate)} / {directoryLabel(candidate.path)}
                                                        </span>
                                                    </div>
                                                ) : load.status === 'error' ? (
                                                    <span className="offline-dep-schedule-text">任务信息暂不可用</span>
                                                ) : null}

                                                {reason ? <p className="offline-dependency-invalid">{reason}</p> : null}

                                                {preview && firstPair ? (
                                                    <div className="offline-dependency-alignment">
                                                        <p className="offline-dependency-alignment-summary">
                                                            {modeLabel} · 下次 {firstPair.downstreamLabel} → 等上游 {firstPair.upstreamLabel}
                                                        </p>
                                                        {preview.pairs.length > 1 ? (
                                                            <details className="offline-dependency-alignment-details">
                                                                <summary>查看未来 {preview.pairs.length} 次对齐</summary>
                                                                <div className="offline-dependency-alignment-list">
                                                                    {preview.pairs.map((pair) => (
                                                                        <div key={pair.downstreamIso} className="offline-dependency-alignment-item">
                                                                            <span>{pair.downstreamLabel}</span>
                                                                            <span aria-hidden="true">→</span>
                                                                            <span>{pair.upstreamLabel}</span>
                                                                        </div>
                                                                    ))}
                                                                </div>
                                                            </details>
                                                        ) : null}
                                                    </div>
                                                ) : null}
                                            </li>
                                        );
                                    })}
                                </ul>
                            </ListShell>
                        </section>
                    </div>

                    <div className="offline-dependency-policies">
                        <fieldset className="offline-dep-policy-row" disabled={!effectiveCanWrite}>
                            <div className="offline-dep-policy-info">
                                <span className="offline-dep-policy-label" id={`${id}-failure-label`}>上一期失败后</span>
                                <span className="offline-dep-policy-desc">上一调度周期失败时，决定后续周期是否继续触发</span>
                            </div>
                            <div className="offline-dep-segmented" role="radiogroup" aria-labelledby={`${id}-failure-label`}>
                                <label className="offline-dep-seg-option">
                                    <input
                                        type="radio"
                                        className="sr-only"
                                        name={`${id}-failure`}
                                        disabled={!effectiveCanWrite}
                                        checked={settings.failurePolicy === 'CONTINUE'}
                                        onChange={() => setSettings((current) => ({ ...current, failurePolicy: 'CONTINUE' }))}
                                    />
                                    <span>继续调度</span>
                                </label>
                                <label className="offline-dep-seg-option">
                                    <input
                                        type="radio"
                                        className="sr-only"
                                        name={`${id}-failure`}
                                        disabled={!effectiveCanWrite}
                                        checked={settings.failurePolicy === 'PAUSE'}
                                        onChange={() => setSettings((current) => ({ ...current, failurePolicy: 'PAUSE' }))}
                                    />
                                    <span>暂停后续调度</span>
                                </label>
                            </div>
                        </fieldset>

                        <div className="offline-dep-policy-row">
                            <div className="offline-dep-policy-info">
                                <span id={`${id}-cross-label`} className="offline-dep-policy-label">允许被其他项目组依赖</span>
                                <span className="offline-dep-policy-desc">关闭后，其他项目组将无法把本任务设为前置任务</span>
                            </div>
                            <div className="offline-dep-switch-wrap">
                                {readOnly ? (
                                    <span className="offline-schedule-toggle-state">{allowCrossGroup ? '已开启' : '已关闭'}</span>
                                ) : null}
                                <button
                                    type="button"
                                    role="switch"
                                    aria-labelledby={`${id}-cross-label`}
                                    aria-describedby={crossGroupLocked ? `${id}-cross-note` : undefined}
                                    aria-checked={allowCrossGroup}
                                    disabled={!effectiveCanWrite || load.status !== 'ready' || (crossGroupLocked && allowCrossGroup)}
                                    className="offline-switch offline-dependency-switch"
                                    onClick={() => {
                                        if (!effectiveCanWrite) return;
                                        setSettings((current) => ({
                                            ...current,
                                            crossGroupDependency: current.crossGroupDependency === 'ALLOW' ? 'DENY' : 'ALLOW',
                                        }));
                                    }}
                                >
                                    <span className="offline-switch-thumb" aria-hidden="true" />
                                </button>
                            </div>
                        </div>

                        {crossGroupLocked ? (
                            <div id={`${id}-cross-note`} className="offline-dependency-downstream">
                                <div className="offline-dep-downstream-head">
                                    <ShieldAlert size={14} aria-hidden="true" />
                                    <p>{readOnly ? '当前存在以下跨项目组下游依赖：' : '已有跨项目组下游依赖，请先解除以下依赖，再关闭开关：'}</p>
                                </div>
                                <ul aria-label="跨项目组下游任务" className="offline-dep-downstream-list">
                                    {crossGroupDependents.map((dependent) => (
                                        <li key={refKey(dependent)}>{groupLabel(dependent)} / {dependent.flowId}</li>
                                    ))}
                                </ul>
                            </div>
                        ) : null}
                    </div>
                </div>

                <DialogFooter className="offline-schedule-footer">
                    {readOnly ? (
                        <>
                            <p className="offline-schedule-publish-note">
                                当前为已确认线上快照{readOnlyRevision ? `（${readOnlyRevision.slice(0, 7)}）` : ''}的只读视图
                            </p>
                            <div className="offline-schedule-actions">
                                <Button type="button" variant="outline" onClick={onClose}>关闭</Button>
                            </div>
                        </>
                    ) : (
                        <>
                            <p className="offline-schedule-publish-note">暂存后自动保存草稿，提交并推送、同步成功后生效</p>
                            <div className="offline-schedule-actions">
                                <Button type="button" variant="outline" onClick={onClose}>取消</Button>
                                <Button type="button" disabled={stageDisabled} onClick={() => {
                                    if (stageDisabled) return;
                                    onStage({
                                        dependencies: settings.dependencies.map(({ groupId, flowId }) => ({ groupId, flowId })),
                                        failurePolicy: settings.failurePolicy,
                                        crossGroupDependency: settings.crossGroupDependency,
                                    });
                                    onClose();
                                }}>暂存配置</Button>
                            </div>
                        </>
                    )}
                </DialogFooter>
            </DialogContent>
        </Dialog>
    );
}
