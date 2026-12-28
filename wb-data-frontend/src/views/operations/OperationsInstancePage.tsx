import { useCallback, useEffect, useMemo, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
    CheckCheck,
    Info,
    LayoutList,
    Network,
    Search,
    SlidersHorizontal,
    Terminal,
    TriangleAlert,
} from 'lucide-react';
import { useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { isAxiosError } from 'axios';

import {
    getOperationsExecution,
    getOperationsExecutionLogs,
    getOperationsInstanceDiagnosis,
    markOperationsExecutionSuccess,
    rerunOperationsExecution,
    stopOperationsExecution,
    type OperationsExecutionGraphNode,
    type OperationsExecutionLogEntry,
    type OperationsExecutionRerunRequest,
    type OperationsExecutionTaskRun,
    type OperationsInstanceDiagnosis,
    type OperationsInstanceUpstreamItem,
    type OperationsRerunGraphEdge,
} from '../../api/operations';
import { listExecutionQualityLogs } from '../../api/quality';
import {
    getExecutionPresentation,
    getRerunBadgeMeta,
    isActiveStatus,
    isMarkableSuccess,
    isStoppable,
    isUserTaskId,
} from '../../components/execution/executionPresentation';
import type { LogViewerItem } from '../../components/execution/LogViewer';
import { Button } from '../../components/ui/button';
import { ConfirmDialog } from '../../components/ui/confirm-dialog';
import { useDelayedBusy } from '../../hooks/useDelayedBusy';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';
import { formatBrowserDateTime, formatDurationCompact as formatDuration } from '../../lib/dateTime';
import { useAuthStore } from '../../utils/auth';
import {
    computeNodeTimelineSpans,
    getInstanceStateTone,
    isActiveInstanceState,
} from './instancePresentation';
import { OperationsInstanceHeader } from './OperationsInstanceHeader';
import { OperationsInstanceLogsTab } from './OperationsInstanceLogsTab';
import { OperationsInstanceOverviewTab } from './OperationsInstanceOverviewTab';
import { OperationsInstanceParametersTab } from './OperationsInstanceParametersTab';
import { DetailMetric, InstanceStatusPill, type InstanceTrailEntry } from './OperationsInstanceStatusPill';
import { OperationsNodeSnapshotDialog } from './OperationsNodeSnapshotDialog';
import { OperationsRerunDialog } from './OperationsRerunDialog';
import { OperationsUpstreamDrawer } from './OperationsUpstreamDrawer';
import './OperationsExecutionDetailPage.css';
import './OperationsInstancePage.css';

const LEVELS = ['ERROR', 'WARN', 'INFO', 'DEBUG', 'TRACE'] as const;
const DEFAULT_ACTIVE_LEVELS = ['ERROR', 'WARN', 'INFO'] as const;
const EMPTY_LOGS: OperationsExecutionLogEntry[] = [];

function computeInstanceLogLevelCounts(logs: readonly OperationsExecutionLogEntry[]) {
    const counts: Record<(typeof LEVELS)[number], number> = {
        ERROR: 0,
        WARN: 0,
        INFO: 0,
        DEBUG: 0,
        TRACE: 0,
    };
    for (const entry of logs) {
        const level = (entry.level ?? 'INFO').toUpperCase();
        if (level in counts) {
            counts[level as (typeof LEVELS)[number]] += 1;
        }
    }
    return counts;
}

function pickDefaultTaskId(taskRuns: OperationsExecutionTaskRun[]) {
    const failedTask = taskRuns.find((task) => getExecutionPresentation(task.status).dotTone === 'failed');
    if (failedTask) return failedTask.taskId;
    const activeTask = taskRuns.find((task) => isActiveStatus(task.status));
    if (activeTask) return activeTask.taskId;
    const executedTask = taskRuns.find((task) => task.status !== 'SKIPPED');
    return executedTask?.taskId ?? taskRuns[0]?.taskId ?? undefined;
}

export default function OperationsInstancePage() {
    const navigate = useNavigate();
    const queryClient = useQueryClient();
    const { executionId: routeExecutionId } = useParams<{ executionId: string }>();
    const [searchParams, setSearchParams] = useSearchParams();
    const currentGroup = useAuthStore((state) => state.currentGroup);
    const permissions = useAuthStore((state) => state.permissions);
    const systemAdmin = useAuthStore((state) => state.systemAdmin);
    const { showSuccess, showError } = useOperationFeedback();
    const currentGroupId = currentGroup?.id ?? null;

    const groupParam = Number(searchParams.get('group'));
    const groupId = Number.isFinite(groupParam) && groupParam > 0 ? groupParam : currentGroupId;
    const branch = searchParams.get('branch');
    const flowId = searchParams.get('flowId');
    const period = searchParams.get('period');
    const executionParam = searchParams.get('execution');
    const hasInstanceAddress = Boolean(branch && flowId && period);
    const locatorExecutionId = routeExecutionId ?? (hasInstanceAddress ? null : executionParam);

    const [trail, setTrail] = useState<InstanceTrailEntry[]>([]);
    const [drawerOpen, setDrawerOpen] = useState(false);
    const [selectedTaskId, setSelectedTaskId] = useState<string | undefined>(undefined);
    const [activeLevels, setActiveLevels] = useState<Set<string>>(() => new Set(DEFAULT_ACTIVE_LEVELS));
    const [searchText, setSearchText] = useState('');
    const [autoRefresh, setAutoRefresh] = useState(true);
    const [activeTab, setActiveTab] = useState<'overview' | 'logs' | 'parameters'>('overview');
    const [overviewMode, setOverviewMode] = useState<'list' | 'dag'>('list');
    const [snapshotTaskId, setSnapshotTaskId] = useState<string | null>(null);
    const [dagSelectedTaskId, setDagSelectedTaskId] = useState<string | null>(null);
    const [rerunDialogOpen, setRerunDialogOpen] = useState(false);
    const [stopDialogOpen, setStopDialogOpen] = useState(false);
    const [markSuccessDialogOpen, setMarkSuccessDialogOpen] = useState(false);

    const handleCloseDrawer = useCallback(() => {
        setDrawerOpen(false);
    }, []);

    const locateQuery = useQuery({
        queryKey: ['operations-instance-locate', groupId, locatorExecutionId],
        enabled: groupId != null && locatorExecutionId != null,
        queryFn: () => getOperationsInstanceDiagnosis(groupId ?? 0, { executionId: locatorExecutionId }),
        retry: false,
    });

    useEffect(() => {
        const located = locateQuery.data;
        if (!located || locatorExecutionId == null || groupId == null) return;
        const next = new URLSearchParams();
        next.set('group', String(groupId));
        next.set('branch', located.branch);
        next.set('flowId', located.flowId);
        if (located.scheduleKey) next.set('period', located.scheduleKey);
        next.set('execution', locatorExecutionId);
        setSearchParams(next, { replace: true });
    }, [groupId, locateQuery.data, locatorExecutionId, setSearchParams]);

    const diagnosisQuery = useQuery({
        queryKey: ['operations-instance-diagnosis', groupId, branch, flowId, period, executionParam],
        enabled: groupId != null && hasInstanceAddress,
        queryFn: () => getOperationsInstanceDiagnosis(groupId ?? 0, {
            branch,
            flowId,
            scheduleKey: period,
            ...(executionParam ? { targetExecutionId: executionParam } : {}),
        }),
        refetchInterval: (query) => (autoRefresh && isActiveInstanceState(query.state.data?.state) ? 5_000 : false),
    });

    const diagnosis: OperationsInstanceDiagnosis | null = diagnosisQuery.data
        ?? (locateQuery.data
            && locateQuery.data.branch === branch
            && locateQuery.data.flowId === flowId
            && locateQuery.data.scheduleKey === period
            ? locateQuery.data
            : null);
    const isDiagnosisActive = isActiveInstanceState(diagnosis?.state);

    const executions = useMemo(() => {
        const base = diagnosis?.executions ?? [];
        const located = locateQuery.data;
        if (!located || located.branch !== branch || located.flowId !== flowId || located.scheduleKey !== period) {
            return base;
        }
        const merged = [...base];
        for (const item of located.executions) {
            if (!merged.some((existing) => existing.id === item.id)) {
                merged.push(item);
            }
        }
        return merged;
    }, [diagnosis?.executions, locateQuery.data, branch, flowId, period]);
    const selectedExecutionId = useMemo(() => {
        if (executionParam) return executionParam;
        return executions[0]?.id ?? null;
    }, [executions, executionParam]);

    const detailQuery = useQuery({
        queryKey: ['operations-execution', groupId, selectedExecutionId],
        enabled: groupId != null && Boolean(selectedExecutionId),
        queryFn: () => getOperationsExecution(groupId ?? 0, selectedExecutionId ?? ''),
        refetchInterval: (query) => (
            autoRefresh && (isActiveStatus(query.state.data?.status) || isDiagnosisActive) ? 5_000 : false
        ),
    });
    const qualityLogsQuery = useQuery({
        queryKey: ['operations-execution-quality-logs', groupId, selectedExecutionId, detailQuery.data?.status ?? ''],
        enabled: groupId != null && Boolean(selectedExecutionId),
        queryFn: () => listExecutionQualityLogs(groupId ?? 0, selectedExecutionId ?? ''),
        refetchInterval: () => (
            autoRefresh && (isActiveStatus(detailQuery.data?.status) || isDiagnosisActive) ? 5_000 : false
        ),
        retry: false,
    });
    const detail = detailQuery.data ?? null;
    const isExecutionActive = isActiveStatus(detail?.status);
    const isLivePolling = isDiagnosisActive || isExecutionActive;

    const visibleTaskRuns = useMemo(
        () => detail?.taskRuns.filter((task) => isUserTaskId(task.taskId)) ?? [],
        [detail],
    );
    const hasOverviewDag = Boolean(detail?.graphNodes && detail.graphNodes.length > 0);
    const overviewNodes = useMemo<OperationsExecutionGraphNode[]>(() => {
        if (detail?.graphNodes && detail.graphNodes.length > 0) {
            return detail.graphNodes;
        }
        return visibleTaskRuns.map((task) => ({
            taskId: task.taskId,
            kind: 'SHELL',
            dataSourceType: null,
            status: task.status,
            startDate: task.startDate,
            endDate: task.endDate,
            durationMs: task.durationMs,
            hasCodeSnapshot: false,
        }));
    }, [detail?.graphNodes, visibleTaskRuns]);
    const overviewEdges = useMemo<OperationsRerunGraphEdge[]>(
        () => detail?.graphEdges ?? [],
        [detail?.graphEdges],
    );
    const blockedUpstreamIds = useMemo(() => {
        if (overviewEdges.length === 0 || overviewNodes.length === 0) {
            return new Set<string>();
        }
        const adj = new Map<string, string[]>();
        for (const edge of overviewEdges) {
            const list = adj.get(edge.source);
            if (list) list.push(edge.target);
            else adj.set(edge.source, [edge.target]);
        }
        const blocked = new Set<string>();
        const queue: string[] = [];
        for (const node of overviewNodes) {
            if (getExecutionPresentation(node.status).dotTone === 'failed') {
                for (const next of adj.get(node.taskId) ?? []) {
                    if (!blocked.has(next)) {
                        blocked.add(next);
                        queue.push(next);
                    }
                }
            }
        }
        while (queue.length > 0) {
            const current = queue.shift()!;
            for (const next of adj.get(current) ?? []) {
                if (!blocked.has(next)) {
                    blocked.add(next);
                    queue.push(next);
                }
            }
        }
        return blocked;
    }, [overviewEdges, overviewNodes]);
    const skippedTaskCount = useMemo(
        () => overviewNodes.filter((task) => task.status === 'SKIPPED').length,
        [overviewNodes],
    );
    const notRunTaskCount = useMemo(
        () => overviewNodes.filter((task) => task.status === 'NOT_RUN').length,
        [overviewNodes],
    );
    const defaultTaskId = useMemo(
        () => (detail ? pickDefaultTaskId(visibleTaskRuns) : undefined),
        [detail, visibleTaskRuns],
    );

    const timelineSpans = useMemo(
        () => (detail
            ? computeNodeTimelineSpans(visibleTaskRuns, detail.startDate, detail.endDate)
            : new Map()),
        [detail, visibleTaskRuns],
    );

    useEffect(() => {
        setSelectedTaskId(undefined);
        setSnapshotTaskId(null);
        setDagSelectedTaskId(null);
        setActiveLevels(new Set(DEFAULT_ACTIVE_LEVELS));
        setSearchText('');
    }, [selectedExecutionId, groupId]);

    useEffect(() => {
        if (defaultTaskId === undefined || selectedTaskId !== undefined) return;
        setSelectedTaskId(defaultTaskId);
    }, [defaultTaskId, selectedTaskId]);

    const logsQuery = useQuery({
        queryKey: ['operations-execution-logs', groupId, selectedExecutionId, selectedTaskId],
        enabled: groupId != null && Boolean(detail) && selectedTaskId !== undefined && activeTab === 'logs',
        queryFn: () => getOperationsExecutionLogs(groupId ?? 0, selectedExecutionId ?? '', selectedTaskId ?? ''),
        refetchInterval: autoRefresh && isExecutionActive && activeTab === 'logs' ? 5_000 : false,
    });

    const rerunMutation = useMutation({
        mutationFn: (payload: OperationsExecutionRerunRequest) => rerunOperationsExecution(
            groupId ?? 0,
            selectedExecutionId ?? '',
            payload,
        ),
        onSuccess: (response) => {
            setRerunDialogOpen(false);
            showSuccess('已触发重跑');
            void queryClient.invalidateQueries({ queryKey: ['operations-instance-diagnosis'] });
            void queryClient.invalidateQueries({ queryKey: ['operations-execution', groupId, selectedExecutionId] });
            if (response.newExecutionId) {
                const next = new URLSearchParams(searchParams);
                next.set('execution', response.newExecutionId);
                if (routeExecutionId) {
                    navigate({
                        pathname: `/operations/executions/${encodeURIComponent(response.newExecutionId)}`,
                        search: `?${next.toString()}`,
                    }, { replace: true });
                } else {
                    setSearchParams(next, { replace: true });
                }
            }
        },
        onError: (error) => {
            showError(error, '重跑触发失败');
        },
    });

    const stopMutation = useMutation({
        mutationFn: () => stopOperationsExecution(groupId ?? 0, selectedExecutionId ?? ''),
        onSuccess: () => {
            setStopDialogOpen(false);
            showSuccess('已发送停止请求');
            void queryClient.invalidateQueries({ queryKey: ['operations-instance-diagnosis'] });
            void queryClient.invalidateQueries({ queryKey: ['operations-execution', groupId, selectedExecutionId] });
            void queryClient.invalidateQueries({ queryKey: ['operations-execution-logs', groupId, selectedExecutionId] });
        },
        onError: (error) => {
            showError(error, '停止任务失败');
        },
    });

    const markSuccessMutation = useMutation({
        mutationFn: () => markOperationsExecutionSuccess(groupId ?? 0, selectedExecutionId ?? ''),
        onSuccess: () => {
            setMarkSuccessDialogOpen(false);
            showSuccess('已置为成功');
            void queryClient.invalidateQueries({ queryKey: ['operations-instance-diagnosis'] });
            void queryClient.invalidateQueries({ queryKey: ['operations-execution', groupId, selectedExecutionId] });
            void queryClient.invalidateQueries({ queryKey: ['operations-executions'] });
        },
        onError: (error) => {
            showError(error, '置成功失败');
        },
    });

    const logs = logsQuery.data ?? EMPTY_LOGS;
    const levelCounts = useMemo(() => computeInstanceLogLevelCounts(logs), [logs]);
    const logItems = useMemo<LogViewerItem[]>(() => logs
        .filter((log) => activeLevels.has((log.level ?? 'INFO').toUpperCase()))
        .map((log, index) => ({
            timestamp: log.timestamp ?? '',
            level: (log.level ?? 'INFO').toUpperCase(),
            taskId: log.taskId ?? 'flow',
            message: log.message ?? '',
            index,
        })), [activeLevels, logs]);

    const canOperate = systemAdmin || permissions.includes('offline.write');
    const canStop = Boolean(detail && (detail.stoppable ?? isStoppable(detail.status)) && canOperate);
    const canMarkSuccess = Boolean(detail && (detail.markableSuccess ?? isMarkableSuccess(detail.status)) && canOperate);
    const canRerun = Boolean(detail?.rerunnable && canOperate);
    const isForceSuccess = Boolean(detail && (detail.forceSuccess || detail.status === 'FORCE_SUCCESS'));
    const rawInputsEntries = useMemo(
        () => (detail ? Object.entries(detail.inputs ?? {}) : []),
        [detail],
    );
    const parameterCount = detail
        ? (detail.parameters.length > 0
            ? detail.parameters.length
            : detail.parameterResolutionStatus === 'UNAVAILABLE'
                ? rawInputsEntries.length
                : 0)
        : 0;
    const isRefreshing = diagnosisQuery.isRefetching || detailQuery.isRefetching || logsQuery.isRefetching;
    const refreshAll = () => {
        void diagnosisQuery.refetch();
        void detailQuery.refetch();
        if (selectedTaskId !== undefined && activeTab === 'logs') {
            void logsQuery.refetch();
        }
    };

    const drillToUpstream = (upstream: OperationsInstanceUpstreamItem) => {
        if (!upstream.accessible || groupId == null || !branch || !flowId || !period) return;
        setTrail((previous) => [...previous, { group: groupId, branch, flowId, period }]);
        setDrawerOpen(false);
        setActiveTab('overview');
        const next: Record<string, string> = {
            group: String(upstream.groupId),
            branch,
            flowId: upstream.flowId,
            period: upstream.scheduleKey,
        };
        if (upstream.executionId) {
            next.execution = upstream.executionId;
        }
        setSearchParams(next);
    };

    const jumpToTrailEntry = (index: number) => {
        const target = trail[index];
        if (!target) return;
        setTrail((previous) => previous.slice(0, index));
        setActiveTab('overview');
        setSearchParams({
            group: String(target.group),
            branch: target.branch,
            flowId: target.flowId,
            period: target.period,
        });
    };

    const pageBusy = useDelayedBusy(
        (locatorExecutionId != null && locateQuery.isLoading) || (hasInstanceAddress && diagnosisQuery.isLoading),
    );

    if (groupId == null) {
        return (
            <div className="operations-execution-detail-page">
                <div className="operations-execution-empty">请先选择项目组。</div>
            </div>
        );
    }

    if (locatorExecutionId != null && locateQuery.isError) {
        const status = isAxiosError(locateQuery.error) ? locateQuery.error.response?.status : undefined;
        const serverMessage = isAxiosError(locateQuery.error)
            ? (locateQuery.error.response?.data as { message?: string } | undefined)?.message
            : undefined;
        return (
            <div className="operations-execution-detail-page">
                <div className="operations-execution-empty" role="alert">
                    <p>{status === 404
                        ? '执行记录不存在或不属于当前项目组。'
                        : (serverMessage || '实例定位失败，请稍后重试。')}</p>
                    <div style={{ display: 'flex', gap: 8, justifyContent: 'center' }}>
                        {status !== 404 && (
                            <Button variant="outline" onClick={() => void locateQuery.refetch()}>重试</Button>
                        )}
                        <Button variant="outline" onClick={() => navigate('/operations')}>返回执行列表</Button>
                    </div>
                </div>
            </div>
        );
    }

    if (hasInstanceAddress && diagnosisQuery.isError) {
        return (
            <div className="operations-execution-detail-page">
                <div className="operations-execution-empty">调度实例加载失败。</div>
            </div>
        );
    }

    if (!diagnosis) {
        if (!pageBusy) {
            return <div className="operations-execution-detail-page" />;
        }
        return (
            <div className="operations-execution-detail-page" role="status">
                <span className="sr-only">正在加载调度实例</span>
                <div className="operations-execution-skeleton" aria-hidden="true">
                    <span className="skeleton-line operations-execution-skeleton-bar" />
                    <div className="operations-execution-skeleton-metrics">
                        {Array.from({ length: 6 }).map((_, index) => (
                            <span key={index} className="skeleton-line operations-execution-skeleton-metric" />
                        ))}
                    </div>
                    <div className="operations-execution-skeleton-logs">
                        {Array.from({ length: 8 }).map((_, index) => (
                            <span key={index} className="skeleton-line operations-execution-skeleton-log" />
                        ))}
                    </div>
                </div>
            </div>
        );
    }

    const formattedPlannedFireAt = formatBrowserDateTime(diagnosis.plannedFireAt);
    const formattedExecutionPlannedAt = detail ? formatBrowserDateTime(detail.plannedAt) : '—';
    const hasDistinctExecutionPlannedAt = Boolean(
        detail && diagnosis.plannedFireAt && detail.plannedAt && formattedPlannedFireAt !== formattedExecutionPlannedAt,
    );
    const showExecutionStatusMetric = Boolean(
        detail && (executions.length > 1 || (detail.status ?? '').toUpperCase() !== (diagnosis.state ?? '').toUpperCase()),
    );
    const diagnosisReasonTone = getInstanceStateTone(diagnosis.state);

    const resolvedFlowPath = detail?.flowPath ?? diagnosis?.flowPath ?? null;
    const isCrossGroup = currentGroupId != null && groupId != null && currentGroupId !== groupId;
    const executedNodeCount = Math.max(0, overviewNodes.length - skippedTaskCount - notRunTaskCount);
    const nodeCountBreakdown: string[] = [];
    if (skippedTaskCount > 0) nodeCountBreakdown.push(`${skippedTaskCount} 已跳过`);
    if (notRunTaskCount > 0) nodeCountBreakdown.push(`${notRunTaskCount} 未执行`);
    const nodeCountDisplay = nodeCountBreakdown.length > 0
        ? `${executedNodeCount} / ${overviewNodes.length}（${nodeCountBreakdown.join('，')}）`
        : overviewNodes.length;

    return (
        <div className="operations-execution-detail-page operations-instance-page">
            <OperationsInstanceHeader
                diagnosis={diagnosis}
                trail={trail}
                resolvedFlowPath={resolvedFlowPath}
                isCrossGroup={isCrossGroup}
                isLivePolling={isLivePolling}
                autoRefresh={autoRefresh}
                isRefreshing={isRefreshing}
                canStop={canStop}
                canMarkSuccess={canMarkSuccess}
                canRerun={canRerun}
                stopPending={stopMutation.isPending}
                markSuccessPending={markSuccessMutation.isPending}
                rerunPending={rerunMutation.isPending}
                onBack={() => navigate('/operations')}
                onJumpToTrail={jumpToTrailEntry}
                onOpenInOffline={() => {
                    if (!resolvedFlowPath) return;
                    const params = new URLSearchParams();
                    params.set('flowPath', resolvedFlowPath);
                    if (diagnosis.branch) {
                        params.set('branch', diagnosis.branch);
                    }
                    navigate(`/offline?${params.toString()}`);
                }}
                onOpenUpstreams={() => setDrawerOpen(true)}
                onToggleAutoRefresh={() => setAutoRefresh((current) => !current)}
                onRefreshAll={refreshAll}
                onOpenStopDialog={() => setStopDialogOpen(true)}
                onOpenMarkSuccessDialog={() => setMarkSuccessDialogOpen(true)}
                onOpenRerunDialog={() => setRerunDialogOpen(true)}
            />

            <main className="operations-execution-detail-main">
                {diagnosis.reason && executions.length > 0 && (
                    <div className={`operations-instance-reason operations-instance-reason--${diagnosisReasonTone}`} role="status">
                        {diagnosisReasonTone === 'failed' || diagnosisReasonTone === 'warning' ? (
                            <TriangleAlert size={15} className="operations-instance-reason__icon" aria-hidden="true" />
                        ) : (
                            <Info size={15} className="operations-instance-reason__icon" aria-hidden="true" />
                        )}
                        <span>{diagnosis.reason}</span>
                    </div>
                )}

                {executions.length > 1 && (
                    <section className="operations-instance-executions" aria-label="本期执行">
                        <span className="operations-instance-executions-label">本期共 {executions.length} 次执行</span>
                        {executions.map((item) => {
                            const rerunBadge = getRerunBadgeMeta(item);
                            return (
                                <button
                                    key={item.id}
                                    type="button"
                                    className={`operations-instance-execution-chip${item.id === selectedExecutionId ? ' is-active' : ''}`}
                                    onClick={() => {
                                        const next = new URLSearchParams(searchParams);
                                        next.set('execution', item.id);
                                        setSearchParams(next, { replace: true });
                                    }}
                                >
                                    <span className="operations-instance-execution-chip-time">
                                        {formatBrowserDateTime(item.createdAt)}
                                    </span>
                                    <InstanceStatusPill state={item.status} />
                                    {rerunBadge ? (
                                        <span
                                            className={`operations-instance-rerun-badge operations-instance-rerun-badge--${rerunBadge.kind}`}
                                            title={rerunBadge.title}
                                        >
                                            {rerunBadge.label}
                                        </span>
                                    ) : null}
                                </button>
                            );
                        })}
                    </section>
                )}

                {executions.length === 0 && !selectedExecutionId ? (
                    <section className="operations-instance-empty" aria-label="无执行实例">
                        <InstanceStatusPill state={diagnosis.state} />
                        <p>{diagnosis.reason ?? '本期尚未产生执行。'}</p>
                        {diagnosis.plannedFireAt && (
                            <p className="operations-instance-empty-fire">
                                计划点火时间：{formattedPlannedFireAt}
                            </p>
                        )}
                    </section>
                ) : detailQuery.isLoading || !detail ? (
                    <div className="operations-execution-log-loading operations-execution-log-loading--standalone" role="status">
                        {Array.from({ length: 8 }).map((_, index) => (
                            <span key={index} />
                        ))}
                    </div>
                ) : detailQuery.isError ? (
                    <div className="operations-execution-empty-inline" role="alert">执行详情加载失败。</div>
                ) : (
                    <>
                        {executions.length === 1 && (() => {
                            const rerunBadge = getRerunBadgeMeta(executions[0]);
                            if (!rerunBadge) return null;
                            return (
                                <section className="operations-instance-executions" aria-label="本期执行">
                                    <span className="operations-instance-executions-label">
                                        {rerunBadge.kind === 'auto' ? '本次执行为自动重试' : '本次执行为手动重跑'}
                                    </span>
                                    <span
                                        className={`operations-instance-rerun-badge operations-instance-rerun-badge--${rerunBadge.kind}`}
                                        title={rerunBadge.title}
                                    >
                                        {rerunBadge.label}
                                    </span>
                                </section>
                            );
                        })()}
                        {isForceSuccess && (() => {
                            const metaParts: string[] = [];
                            if (detail.forceSuccessBy) metaParts.push(`操作人：${detail.forceSuccessBy}`);
                            if (detail.forceSuccessAt) metaParts.push(`操作时间：${formatBrowserDateTime(detail.forceSuccessAt)}`);
                            const metaSuffix = metaParts.length > 0 ? `（${metaParts.join('，')}）` : '';
                            return (
                                <div
                                    className="operations-instance-reason operations-instance-reason--forced-success"
                                    role="status"
                                >
                                    <CheckCheck size={15} className="operations-instance-reason__icon" aria-hidden="true" />
                                    <span>{`已人工置成功${metaSuffix}。下游等待任务已放行，原始失败节点与报错日志保持不变。`}</span>
                                </div>
                            );
                        })()}
                        <section className="operations-execution-summary" aria-label="执行摘要">
                            {showExecutionStatusMetric && (
                                <DetailMetric label="状态" value={<InstanceStatusPill state={detail.status} />} />
                            )}
                            {hasDistinctExecutionPlannedAt ? (
                                <>
                                    <DetailMetric label="计划点火时间" value={formattedPlannedFireAt} />
                                    <DetailMetric label="计划执行时间" value={formattedExecutionPlannedAt} />
                                </>
                            ) : (
                                <DetailMetric
                                    label="计划时间"
                                    value={detail.plannedAt ? formattedExecutionPlannedAt : formattedPlannedFireAt}
                                />
                            )}
                            <DetailMetric label="开始时间" value={formatBrowserDateTime(detail.startDate)} />
                            <DetailMetric label="结束时间" value={formatBrowserDateTime(detail.endDate)} />
                            <DetailMetric label="耗时" value={formatDuration(detail.durationMs)} emphasized />
                            <DetailMetric label="节点数" value={nodeCountDisplay} />
                        </section>

                        <section className="operations-execution-board">
                            <div className="operations-execution-panel-header">
                                <div className="operations-execution-panel-tabs" role="tablist" aria-label="执行详情视图">
                                    <button
                                        type="button"
                                        role="tab"
                                        aria-selected={activeTab === 'overview'}
                                        className={`operations-execution-panel-tab${activeTab === 'overview' ? ' is-active' : ''}`}
                                        onClick={() => setActiveTab('overview')}
                                    >
                                        <LayoutList size={14} />
                                        运行概览
                                        {overviewNodes.length > 0 ? (
                                            <span className="operations-execution-panel-tab__badge">{overviewNodes.length}</span>
                                        ) : null}
                                    </button>
                                    <button
                                        type="button"
                                        role="tab"
                                        aria-selected={activeTab === 'logs'}
                                        className={`operations-execution-panel-tab${activeTab === 'logs' ? ' is-active' : ''}`}
                                        onClick={() => setActiveTab('logs')}
                                    >
                                        <Terminal size={14} />
                                        执行日志
                                    </button>
                                    <button
                                        type="button"
                                        role="tab"
                                        aria-selected={activeTab === 'parameters'}
                                        className={`operations-execution-panel-tab${activeTab === 'parameters' ? ' is-active' : ''}`}
                                        onClick={() => setActiveTab('parameters')}
                                    >
                                        <SlidersHorizontal size={14} />
                                        运行参数
                                        {parameterCount > 0 ? (
                                            <span className="operations-execution-panel-tab__badge">{parameterCount}</span>
                                        ) : null}
                                    </button>
                                </div>

                                {activeTab === 'overview' && hasOverviewDag && (
                                    <div className="operations-overview-view-switch" role="group" aria-label="概览视图切换">
                                        <button
                                            type="button"
                                            aria-pressed={overviewMode === 'list'}
                                            className={`operations-overview-view-btn${overviewMode === 'list' ? ' is-active' : ''}`}
                                            onClick={() => setOverviewMode('list')}
                                        >
                                            <LayoutList size={13} aria-hidden="true" />
                                            列表
                                        </button>
                                        <button
                                            type="button"
                                            aria-pressed={overviewMode === 'dag'}
                                            className={`operations-overview-view-btn${overviewMode === 'dag' ? ' is-active' : ''}`}
                                            onClick={() => setOverviewMode('dag')}
                                        >
                                            <Network size={13} aria-hidden="true" />
                                            DAG 图
                                        </button>
                                    </div>
                                )}

                                {activeTab === 'logs' && (
                                    <div className="operations-execution-log-tools">
                                        <div className="operations-execution-levels" aria-label="日志级别">
                                            {LEVELS.map((level) => {
                                                const count = levelCounts[level] ?? 0;
                                                const active = activeLevels.has(level);
                                                const zero = count === 0;
                                                const dimmed = !active;
                                                return (
                                                    <button
                                                        key={level}
                                                        type="button"
                                                        aria-pressed={active}
                                                        className={`operations-execution-level operations-execution-level--${level.toLowerCase()}${zero ? ' is-zero' : ''}${dimmed ? ' is-dimmed' : ''}${active && !zero ? ' is-active' : ''}`}
                                                        onClick={() => {
                                                            setActiveLevels((previous) => {
                                                                const next = new Set(previous);
                                                                if (next.has(level)) {
                                                                    next.delete(level);
                                                                } else {
                                                                    next.add(level);
                                                                }
                                                                return next;
                                                            });
                                                        }}
                                                    >
                                                        {level} {count}
                                                    </button>
                                                );
                                            })}
                                        </div>

                                        <div className="operations-execution-log-actions">
                                            <label className="operations-execution-log-search">
                                                <Search size={14} />
                                                <input
                                                    type="search"
                                                    value={searchText}
                                                    onChange={(event) => setSearchText(event.target.value)}
                                                    placeholder="搜索日志"
                                                />
                                            </label>
                                        </div>
                                    </div>
                                )}
                            </div>

                            {activeTab === 'overview' ? (
                                <OperationsInstanceOverviewTab
                                    overviewMode={overviewMode}
                                    hasOverviewDag={hasOverviewDag}
                                    overviewNodes={overviewNodes}
                                    overviewEdges={overviewEdges}
                                    blockedUpstreamIds={blockedUpstreamIds}
                                    isExecutionActive={isExecutionActive}
                                    dagSelectedTaskId={dagSelectedTaskId}
                                    timelineSpans={timelineSpans}
                                    qualityLogs={qualityLogsQuery.data ?? []}
                                    onSelectDagTask={setDagSelectedTaskId}
                                    onInspectNode={setSnapshotTaskId}
                                    onViewLogs={(taskId) => {
                                        setSelectedTaskId(taskId);
                                        setActiveTab('logs');
                                    }}
                                />
                            ) : activeTab === 'logs' ? (
                                <OperationsInstanceLogsTab
                                    visibleTaskRuns={visibleTaskRuns}
                                    selectedTaskId={selectedTaskId}
                                    logsLoading={logsQuery.isLoading}
                                    logsError={logsQuery.isError}
                                    logItems={logItems}
                                    logsTotal={logs.length}
                                    searchText={searchText}
                                    onSelectTask={setSelectedTaskId}
                                    onRetryLogs={() => void logsQuery.refetch()}
                                />
                            ) : (
                                <OperationsInstanceParametersTab
                                    detail={detail}
                                    rawInputsEntries={rawInputsEntries}
                                />
                            )}
                        </section>
                    </>
                )}
            </main>

            <OperationsUpstreamDrawer
                open={drawerOpen}
                upstreams={diagnosis.upstreams}
                onClose={handleCloseDrawer}
                onDrillToUpstream={drillToUpstream}
            />

            <OperationsNodeSnapshotDialog
                open={snapshotTaskId != null}
                groupId={groupId}
                executionId={selectedExecutionId}
                taskId={snapshotTaskId}
                onClose={() => setSnapshotTaskId(null)}
            />
            <OperationsRerunDialog
                open={rerunDialogOpen}
                groupId={groupId}
                executionId={selectedExecutionId}
                detail={detail}
                pending={rerunMutation.isPending}
                onOpenChange={setRerunDialogOpen}
                onConfirm={(payload) => rerunMutation.mutate(payload)}
            />
            <ConfirmDialog
                open={stopDialogOpen}
                onOpenChange={(open) => {
                    if (!open && !stopMutation.isPending) setStopDialogOpen(false);
                }}
                title="确认停止任务"
                description={`将向 Kestra 发送停止指令，中断任务「${diagnosis.flowId}」的当前执行。已执行完成的节点不会自动回滚。`}
                confirmText="确认停止"
                variant="destructive"
                icon="warning"
                isLoading={stopMutation.isPending}
                onConfirm={() => stopMutation.mutate()}
            />
            <ConfirmDialog
                open={markSuccessDialogOpen}
                onOpenChange={(open) => {
                    if (!open && !markSuccessMutation.isPending) setMarkSuccessDialogOpen(false);
                }}
                title="确认置成功"
                description={`将任务「${diagnosis.flowId}」的本次执行状态置为「人工置成功」。下游等待任务将自动放行，原始失败节点与报错日志会完整保留；置成功后本次执行不可再重跑。`}
                confirmText="确认置成功"
                variant="success"
                icon="success"
                isLoading={markSuccessMutation.isPending}
                onConfirm={() => markSuccessMutation.mutate()}
            />
        </div>
    );
}
