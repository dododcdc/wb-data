import { useEffect, useMemo, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
    Handle,
    Position,
    type Edge,
    type Node,
    type NodeProps,
} from '@xyflow/react';
import {
    Activity,
    AlertTriangle,
    CalendarClock,
    ExternalLink,
    GitBranch,
    Info,
    List,
    LoaderCircle,
    Maximize2,
    RefreshCw,
    Search,
    X,
} from 'lucide-react';

import {
    getOperationsTopology,
    type OperationsTopologyEdge,
    type OperationsTopologyFlowNode,
} from '../../api/topology';
import { SimpleSelect } from '../../components/SimpleSelect';
import { buildDagEdgeMarker, buildDagLayoutKey } from '../../components/dag/dagCanvasConfig';
import { ReadOnlyDagCanvas } from '../../components/dag/ReadOnlyDagCanvas';
import {
    getExecutionStatusLabel,
    getTaskStatusIcon,
    isRunningStatus,
} from '../../components/execution/executionPresentation';
import { Button } from '../../components/ui/button';
import { DateTimePicker } from '../../components/ui/DateTimePicker';
import { StatusPill } from '../../components/ui/list/StatusPill';
import { autoLayout } from '../../lib/dagLayout';
import { formatBrowserDateTime, formatDurationCompact } from '../../lib/dateTime';
import { getErrorMessage } from '../../utils/error';
import { formatSchedulePeriodBadge, toDayBackfillRange } from '../../components/backfill/backfillMeta';
import type { BackfillCreatePreset } from '../../components/backfill/CreateBackfillDialog';
import './OperationsTopologyPanel.css';

const AUTO_LIST_THRESHOLD = 80;
const FIT_VIEW_OPTIONS = { padding: 0.16, maxZoom: 0.98 };
const UNSCHEDULED_BACKFILL_REASON = '未配置定时调度的任务暂不支持发起补数';

type StatusFilterBucket = 'ALL' | 'FAILED' | 'RUNNING' | 'STOPPED' | 'SUCCESS' | 'NOT_RUN';

interface OperationsTopologyPanelProps {
    groupId: number;
    canOperate: boolean;
    defaultBranch?: string;
    onOpenExecution: (executionId: string) => void;
    onViewFlowExecutions: (branch: string, flowId: string) => void;
    onTriggerBackfill: (preset: BackfillCreatePreset) => void;
}

interface TopologyDagNodeData extends Record<string, unknown> {
    flow: OperationsTopologyFlowNode;
    selected: boolean;
    dimmed: boolean;
    isRootCauseFailure: boolean;
    onSelect: () => void;
}

interface TopologyStatusMeta {
    bucket: Exclude<StatusFilterBucket, 'ALL'>;
    pillTone: 'success' | 'teal' | 'danger' | 'info' | 'neutral';
    cardClass: string;
    label: string;
    isAnimatedRunning: boolean;
}

function getTopologyStatusMeta(status: string): TopologyStatusMeta {
    const upper = (status || 'NOT_RUN').toUpperCase();
    if (upper === 'FORCE_SUCCESS') {
        return { bucket: 'SUCCESS', pillTone: 'teal', cardClass: 'is-success', label: getExecutionStatusLabel(upper), isAnimatedRunning: false };
    }
    if (upper === 'SUCCESS' || upper === 'WARNING') {
        return { bucket: 'SUCCESS', pillTone: 'success', cardClass: 'is-success', label: getExecutionStatusLabel(upper), isAnimatedRunning: false };
    }
    if (upper === 'FAILED') {
        return { bucket: 'FAILED', pillTone: 'danger', cardClass: 'is-failed', label: getExecutionStatusLabel(upper), isAnimatedRunning: false };
    }
    if (upper === 'RUNNING' || upper === 'CREATED' || upper === 'QUEUED' || upper === 'RETRYING' || upper === 'RESTARTED' || upper === 'PAUSED') {
        return {
            bucket: 'RUNNING',
            pillTone: 'info',
            cardClass: 'is-running',
            label: getExecutionStatusLabel(upper),
            isAnimatedRunning: isRunningStatus(upper),
        };
    }
    if (upper === 'KILLED' || upper === 'CANCELLED') {
        return { bucket: 'STOPPED', pillTone: 'neutral', cardClass: 'is-not-run', label: getExecutionStatusLabel(upper), isAnimatedRunning: false };
    }
    return { bucket: 'NOT_RUN', pillTone: 'neutral', cardClass: 'is-not-run', label: getExecutionStatusLabel('NOT_RUN'), isAnimatedRunning: false };
}

function canBackfillTopologyFlow(flow: OperationsTopologyFlowNode): boolean {
    return Boolean(flow.hasSchedule && flow.scheduleCron?.trim());
}

function computeLineageSet(targetId: string, edges: OperationsTopologyEdge[]): Set<string> {
    const upMap = new Map<string, string[]>();
    const downMap = new Map<string, string[]>();
    for (const e of edges) {
        const uList = downMap.get(e.source) ?? [];
        uList.push(e.target);
        downMap.set(e.source, uList);
        const dList = upMap.get(e.target) ?? [];
        dList.push(e.source);
        upMap.set(e.target, dList);
    }
    const result = new Set<string>([targetId]);
    const walk = (adj: Map<string, string[]>) => {
        const q = [targetId];
        while (q.length > 0) {
            const cur = q.shift()!;
            for (const nxt of adj.get(cur) ?? []) {
                if (!result.has(nxt)) {
                    result.add(nxt);
                    q.push(nxt);
                }
            }
        }
    };
    walk(upMap);
    walk(downMap);
    return result;
}

function TopologyDagNode({ data }: NodeProps<Node<TopologyDagNodeData>>) {
    const { flow, selected, dimmed, isRootCauseFailure, onSelect } = data;
    const StatusIcon = getTaskStatusIcon(flow.latestStatus);
    const statusMeta = getTopologyStatusMeta(flow.latestStatus);
    const toneClass = statusMeta.cardClass;
    const label = statusMeta.label;

    return (
        <div
            role="button"
            tabIndex={0}
            aria-pressed={selected}
            aria-label={`${flow.flowId}，状态 ${label}`}
            className={`ops-topo-card ${toneClass}${selected ? ' is-selected' : ''}${dimmed ? ' is-dimmed' : ''}`}
            onClick={(e) => {
                e.stopPropagation();
                onSelect();
            }}
            onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                    e.preventDefault();
                    e.stopPropagation();
                    onSelect();
                }
            }}
        >
            <Handle type="target" position={Position.Left} className="wb-reactflow-handle" />
            <div className="ops-topo-card__top">
                <span className="ops-topo-card__title">{flow.flowId}</span>
                {isRootCauseFailure ? (
                    <span className="ops-topo-root-cause-tag" title="上游未失败，疑似首个失败根因任务">
                        根因
                    </span>
                ) : null}
            </div>
            <div className="ops-topo-card__bottom">
                <span className={`ops-topo-status-badge ${toneClass}`}>
                    <StatusIcon
                        size={11}
                        className={statusMeta.isAnimatedRunning ? 'animate-spin' : undefined}
                    />
                    <span>{label}</span>
                </span>
                <span className="ops-topo-card__meta">
                    <span className="ops-topo-period-pill">
                        {formatSchedulePeriodBadge(flow.schedulePeriod)}
                    </span>
                    {flow.runCountOnDate > 1 ? (
                        <span className="ops-topo-runs-pill">当日 {flow.runCountOnDate} 次</span>
                    ) : null}
                </span>
            </div>
            <Handle type="source" position={Position.Right} className="wb-reactflow-handle" />
        </div>
    );
}

const NODE_TYPES = { topologyNode: TopologyDagNode };

export function OperationsTopologyPanel({
    groupId,
    canOperate,
    defaultBranch,
    onOpenExecution,
    onViewFlowExecutions,
    onTriggerBackfill,
}: OperationsTopologyPanelProps) {
    const [branch, setBranch] = useState(defaultBranch?.trim() || '');
    const [date, setDate] = useState('');
    const [keyword, setKeyword] = useState('');
    const [statusBucket, setStatusBucket] = useState<StatusFilterBucket>('ALL');
    const [onlyConnected, setOnlyConnected] = useState(false);
    const [viewMode, setViewMode] = useState<'graph' | 'list'>('graph');
    const [selectedFlowId, setSelectedFlowId] = useState<string | null>(null);
    const [rootCauseCursor, setRootCauseCursor] = useState(0);
    const [fitTrigger, setFitTrigger] = useState(0);

    const topologyQuery = useQuery({
        queryKey: ['operations-topology', groupId, branch, date],
        queryFn: () => getOperationsTopology(groupId, {
            branch: branch || undefined,
            date: date || undefined,
        }),
        placeholderData: (prev) => prev,
    });

    const data = topologyQuery.data ?? null;
    const effectiveDate = date || data?.date || '';
    const allFlows = useMemo(() => data?.flows ?? [], [data?.flows]);
    const allEdges = useMemo(() => data?.edges ?? [], [data?.edges]);

    // Sync default branch once loaded
    useEffect(() => {
        if (!branch && data?.branch) {
            setBranch(data.branch);
        }
    }, [branch, data?.branch]);

    // Identify root-cause failures: FAILED flows whose intra-group upstreams are NOT FAILED
    const rootCauseFailureIds = useMemo(() => {
        const failedSet = new Set(
            allFlows.filter((f) => getTopologyStatusMeta(f.latestStatus).bucket === 'FAILED').map((f) => f.flowId),
        );
        if (failedSet.size === 0) return [];
        const hasFailedUpstream = new Set<string>();
        for (const e of allEdges) {
            if (failedSet.has(e.source) && failedSet.has(e.target)) {
                hasFailedUpstream.add(e.target);
            }
        }
        return allFlows
            .filter((f) => failedSet.has(f.flowId) && !hasFailedUpstream.has(f.flowId))
            .map((f) => f.flowId);
    }, [allFlows, allEdges]);

    const rootCauseSet = useMemo(() => new Set(rootCauseFailureIds), [rootCauseFailureIds]);

    // Filter visible flows & edges
    const { visibleFlows, visibleEdges } = useMemo(() => {
        const q = keyword.trim().toLowerCase();
        const connectedIds = new Set<string>();
        for (const e of allEdges) {
            connectedIds.add(e.source);
            connectedIds.add(e.target);
        }

        const matched = allFlows.filter((f) => {
            if (onlyConnected && !connectedIds.has(f.flowId)) return false;
            if (statusBucket !== 'ALL' && getTopologyStatusMeta(f.latestStatus).bucket !== statusBucket) return false;
            if (q && !f.flowId.toLowerCase().includes(q) && !(f.flowPath || '').toLowerCase().includes(q)) return false;
            return true;
        });

        const matchedSet = new Set(matched.map((f) => f.flowId));
        const edges = allEdges.filter((e) => matchedSet.has(e.source) && matchedSet.has(e.target));
        return { visibleFlows: matched, visibleEdges: edges };
    }, [allFlows, allEdges, keyword, statusBucket, onlyConnected]);

    const tooLargeForGraph = visibleFlows.length > AUTO_LIST_THRESHOLD;
    useEffect(() => {
        if (tooLargeForGraph) {
            setViewMode('list');
        }
    }, [tooLargeForGraph]);

    const selectedFlow = useMemo(
        () => allFlows.find((f) => f.flowId === selectedFlowId) ?? null,
        [allFlows, selectedFlowId],
    );

    // Clear selection if branch changed and flow no longer exists
    useEffect(() => {
        if (selectedFlowId && allFlows.length > 0 && !allFlows.some((f) => f.flowId === selectedFlowId)) {
            setSelectedFlowId(null);
        }
    }, [allFlows, selectedFlowId]);

    const lineageSet = useMemo(
        () => (selectedFlowId ? computeLineageSet(selectedFlowId, visibleEdges) : null),
        [selectedFlowId, visibleEdges],
    );

    const onSelectFlowRef = useRef((flowId: string) => {
        setSelectedFlowId((cur) => (cur === flowId ? null : flowId));
    });

    // Pure dagre layout memo — does NOT re-run when clicking/selecting a node!
    const { basePositions, layoutKey } = useMemo(() => {
        const rawNodes: Node[] = visibleFlows.map((f) => ({
            id: f.flowId,
            position: { x: 0, y: 0 },
            data: {},
        }));
        const rawEdges: Edge[] = visibleEdges.map((e) => ({
            id: `${e.source}->${e.target}`,
            source: e.source,
            target: e.target,
        }));
        const positioned = rawNodes.length > 0
            ? autoLayout(rawNodes, rawEdges, 'LR', { nodeWidth: 248, nodeHeight: 76 })
            : [];
        const posMap = new Map<string, { x: number; y: number }>();
        for (const n of positioned) {
            posMap.set(n.id, n.position);
        }
        const key = buildDagLayoutKey(
            visibleFlows.map((f) => f.flowId),
            visibleEdges,
        );
        return { basePositions: posMap, layoutKey: key };
    }, [visibleFlows, visibleEdges]);

    const rfNodes = useMemo<Node<TopologyDagNodeData>[]>(() => (
        visibleFlows.map((flow) => ({
            id: flow.flowId,
            type: 'topologyNode',
            position: basePositions.get(flow.flowId) ?? { x: 0, y: 0 },
            data: {
                flow,
                selected: selectedFlowId === flow.flowId,
                dimmed: lineageSet != null && !lineageSet.has(flow.flowId),
                isRootCauseFailure: rootCauseSet.has(flow.flowId),
                onSelect: () => onSelectFlowRef.current(flow.flowId),
            },
        }))
    ), [visibleFlows, basePositions, selectedFlowId, lineageSet, rootCauseSet]);

    const rfEdges = useMemo<Edge[]>(() => {
        const flowMap = new Map(visibleFlows.map((f) => [f.flowId, f]));
        return visibleEdges.map((e) => {
            const inLineage = lineageSet == null || (lineageSet.has(e.source) && lineageSet.has(e.target));
            const srcStatus = flowMap.get(e.source)?.latestStatus ?? 'NOT_RUN';
            const srcFailed = getTopologyStatusMeta(srcStatus).bucket === 'FAILED';
            const color = !inLineage
                ? 'rgba(120, 113, 108, 0.2)'
                : srcFailed
                    ? '#dc2626'
                    : '#b45309';
            return {
                id: `${e.source}->${e.target}`,
                source: e.source,
                target: e.target,
                type: 'smoothstep',
                style: {
                    stroke: color,
                    strokeWidth: inLineage ? (srcFailed ? 2 : 1.7) : 1.2,
                    strokeDasharray: !inLineage ? '4 3' : undefined,
                },
                markerEnd: buildDagEdgeMarker(color),
            };
        });
    }, [visibleEdges, visibleFlows, lineageSet]);

    const branchOptions = useMemo(() => {
        const list = data?.syncedBranches ?? (branch ? [branch] : []);
        return list.map((b) => ({ value: b, label: b }));
    }, [data?.syncedBranches, branch]);

    const summary = data?.summary ?? { totalFlows: 0, success: 0, failed: 0, running: 0, stopped: 0, notRun: 0 };

    const handleLocateRootCause = () => {
        if (rootCauseFailureIds.length === 0) return;
        const target = rootCauseFailureIds[rootCauseCursor % rootCauseFailureIds.length];
        setStatusBucket('ALL');
        setKeyword('');
        setOnlyConnected(false);
        setSelectedFlowId(target);
        setRootCauseCursor((c) => c + 1);
    };

    const triggerQuickBackfill = (flow: OperationsTopologyFlowNode, includeDownstream: boolean) => {
        onTriggerBackfill({
            branch: data?.branch || branch,
            rootFlowIds: [flow.flowId],
            includeDownstream,
            ...toDayBackfillRange(effectiveDate),
        });
    };

    return (
        <div className="ops-topo-panel">
            <div className="ops-topo-toolbar">
                <SimpleSelect
                    id="topology-branch-select"
                    ariaLabel="选择分支"
                    value={branch || data?.branch || ''}
                    options={branchOptions}
                    placeholder="暂无已同步分支"
                    disabled={branchOptions.length === 0}
                    className="ops-topo-branch-select"
                    onChange={(val) => {
                        setBranch(val);
                        setSelectedFlowId(null);
                    }}
                />

                <div className="ops-topo-date-wrap">
                    <DateTimePicker
                        id="topology-date-picker"
                        mode="date"
                        value={effectiveDate}
                        className="datetime-picker__trigger--compact"
                        ariaLabel="业务日期"
                        onChange={setDate}
                    />
                </div>

                <div className="ops-topo-search">
                    <Search size={14} />
                    <input
                        aria-label="搜索全景图任务"
                        placeholder="搜索任务名或目录路径…"
                        value={keyword}
                        onChange={(e) => setKeyword(e.target.value)}
                    />
                    {keyword ? (
                        <button
                            type="button"
                            className="ops-topo-search__clear"
                            aria-label="清空搜索"
                            onClick={() => setKeyword('')}
                        >
                            <X size={12} />
                        </button>
                    ) : null}
                </div>

                <label className="ops-topo-toggle">
                    <input
                        type="checkbox"
                        checked={onlyConnected}
                        onChange={(e) => setOnlyConnected(e.target.checked)}
                    />
                    <span>仅看有依赖链路</span>
                </label>

                <div className="ops-topo-toolbar__spacer">
                    {rootCauseFailureIds.length > 0 ? (
                        <button
                            type="button"
                            className="ops-topo-root-cause-btn"
                            onClick={handleLocateRootCause}
                        >
                            <AlertTriangle size={13} />
                            定位失败根因 ({rootCauseFailureIds.length})
                        </button>
                    ) : null}

                    <div className="ops-topo-view-switch" role="group" aria-label="全景视图切换">
                        <button
                            type="button"
                            className={`ops-topo-view-btn${viewMode === 'graph' ? ' is-active' : ''}`}
                            onClick={() => setViewMode('graph')}
                        >
                            <GitBranch size={12} />
                            依赖图
                        </button>
                        <button
                            type="button"
                            className={`ops-topo-view-btn${viewMode === 'list' ? ' is-active' : ''}`}
                            onClick={() => setViewMode('list')}
                        >
                            <List size={12} />
                            列表
                        </button>
                    </div>

                    {viewMode === 'graph' ? (
                        <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            onClick={() => setFitTrigger((v) => v + 1)}
                        >
                            <Maximize2 size={13} />
                            居中
                        </Button>
                    ) : null}

                    <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        disabled={topologyQuery.isFetching}
                        onClick={() => void topologyQuery.refetch()}
                    >
                        <RefreshCw size={13} className={topologyQuery.isFetching ? 'animate-spin' : undefined} />
                        刷新
                    </Button>
                </div>
            </div>

            <div className="ops-topo-summary-strip" role="group" aria-label="当日任务状态筛选">
                <button
                    type="button"
                    className={`ops-topo-pill${statusBucket === 'ALL' ? ' is-active' : ''}`}
                    onClick={() => setStatusBucket('ALL')}
                >
                    全部 <strong>{summary.totalFlows}</strong>
                </button>
                <button
                    type="button"
                    className={`ops-topo-pill is-failed${statusBucket === 'FAILED' ? ' is-active' : ''}`}
                    onClick={() => setStatusBucket((s) => (s === 'FAILED' ? 'ALL' : 'FAILED'))}
                >
                    失败 <strong>{summary.failed}</strong>
                </button>
                <button
                    type="button"
                    className={`ops-topo-pill is-running${statusBucket === 'RUNNING' ? ' is-active' : ''}`}
                    onClick={() => setStatusBucket((s) => (s === 'RUNNING' ? 'ALL' : 'RUNNING'))}
                >
                    运行中 <strong>{summary.running}</strong>
                </button>
                <button
                    type="button"
                    className={`ops-topo-pill${statusBucket === 'STOPPED' ? ' is-active' : ''}`}
                    onClick={() => setStatusBucket((s) => (s === 'STOPPED' ? 'ALL' : 'STOPPED'))}
                >
                    已停止 <strong>{summary.stopped}</strong>
                </button>
                <button
                    type="button"
                    className={`ops-topo-pill is-success${statusBucket === 'SUCCESS' ? ' is-active' : ''}`}
                    onClick={() => setStatusBucket((s) => (s === 'SUCCESS' ? 'ALL' : 'SUCCESS'))}
                >
                    成功 <strong>{summary.success}</strong>
                </button>
                <button
                    type="button"
                    className={`ops-topo-pill${statusBucket === 'NOT_RUN' ? ' is-active' : ''}`}
                    onClick={() => setStatusBucket((s) => (s === 'NOT_RUN' ? 'ALL' : 'NOT_RUN'))}
                >
                    未执行 <strong>{summary.notRun}</strong>
                </button>
                {selectedFlow ? (
                    <button
                        type="button"
                        className="ops-topo-clear-selection"
                        onClick={() => setSelectedFlowId(null)}
                    >
                        <X size={12} />
                        清除高亮（当前：{selectedFlow.flowId}）
                    </button>
                ) : (
                    <span className="ops-topo-hint">点击任意任务可高亮其上下游血缘链，并一键向后补数</span>
                )}
            </div>

            <div className="ops-topo-stage">
                {topologyQuery.isLoading && !data ? (
                    <div className="ops-topo-empty">
                        <LoaderCircle size={18} className="animate-spin" />
                        <span>正在加载全局依赖全景图…</span>
                    </div>
                ) : topologyQuery.isError ? (
                    <div className="ops-topo-empty is-error" role="alert">
                        <AlertTriangle size={18} />
                        <span>{getErrorMessage(topologyQuery.error, '加载依赖全景图失败')}</span>
                        <Button type="button" variant="outline" size="sm" onClick={() => void topologyQuery.refetch()}>
                            重试
                        </Button>
                    </div>
                ) : (data?.syncedBranches.length ?? 0) === 0 ? (
                    <div className="ops-topo-empty">
                        <span>当前项目组尚未启用任何调度同步分支，请先在项目组设置中配置调度同步。</span>
                    </div>
                ) : visibleFlows.length === 0 ? (
                    <div className="ops-topo-empty">
                        <span>当前筛选条件下没有匹配的任务。</span>
                        {(keyword || statusBucket !== 'ALL' || onlyConnected) ? (
                            <Button
                                type="button"
                                variant="outline"
                                size="sm"
                                onClick={() => {
                                    setKeyword('');
                                    setStatusBucket('ALL');
                                    setOnlyConnected(false);
                                }}
                            >
                                重置筛选
                            </Button>
                        ) : null}
                    </div>
                ) : viewMode === 'graph' ? (
                    <ReadOnlyDagCanvas
                        wrapperClassName="wb-reactflow-wrap ops-topo-reactflow-wrap"
                        nodes={rfNodes}
                        edges={rfEdges}
                        nodeTypes={NODE_TYPES}
                        layoutKey={layoutKey}
                        fitTrigger={fitTrigger}
                        fitViewOptions={FIT_VIEW_OPTIONS}
                    />
                ) : (
                    <div className="ops-topo-list-wrap">
                        {tooLargeForGraph ? (
                            <div className="ops-topo-list-notice">
                                <Info size={13} />
                                <span>
                                    当前视图共 {visibleFlows.length} 个任务（超过 {AUTO_LIST_THRESHOLD} 个），已自动切换为高性能列表视图，您可缩小筛选范围或手动切回依赖图。
                                </span>
                            </div>
                        ) : null}
                        <table className="ops-topo-list-table">
                            <thead>
                                <tr>
                                    <th>任务</th>
                                    <th>周期</th>
                                    <th>负责人</th>
                                    <th>依赖关系</th>
                                    <th>当日状态 ({effectiveDate || '当日'})</th>
                                    <th>最近耗时</th>
                                    <th style={{ textAlign: 'right' }}>操作</th>
                                </tr>
                            </thead>
                            <tbody>
                                {visibleFlows.map((flow) => {
                                    const rowStatusMeta = getTopologyStatusMeta(flow.latestStatus);
                                    const rowCanBackfill = canBackfillTopologyFlow(flow);
                                    return (
                                    <tr
                                        key={flow.flowId}
                                        className={selectedFlowId === flow.flowId ? 'is-selected' : undefined}
                                        onClick={() => setSelectedFlowId(flow.flowId)}
                                    >
                                        <td>
                                            <div className="ops-topo-list-id">
                                                {flow.flowId}
                                                {rootCauseSet.has(flow.flowId) ? (
                                                    <span className="ops-topo-root-cause-tag">根因</span>
                                                ) : null}
                                            </div>
                                        </td>
                                        <td>
                                            <span className="ops-topo-period-pill">
                                                {formatSchedulePeriodBadge(flow.schedulePeriod)}
                                            </span>
                                        </td>
                                        <td>{flow.ownerName || flow.ownerUsername || '—'}</td>
                                        <td className="ops-topo-mono">
                                            上游 {flow.upstreamCount} · 下游 {flow.downstreamCount}
                                            {flow.externalUpstreamCount > 0 ? `（跨组 +${flow.externalUpstreamCount}）` : ''}
                                        </td>
                                        <td>
                                            <StatusPill tone={rowStatusMeta.pillTone}>
                                                {rowStatusMeta.label}
                                            </StatusPill>
                                        </td>
                                        <td className="ops-topo-mono">
                                            {formatDurationCompact(flow.latestDurationMs)}
                                        </td>
                                        <td style={{ textAlign: 'right', whiteSpace: 'nowrap' }}>
                                            {canOperate ? (
                                                <Button
                                                    type="button"
                                                    variant="outline"
                                                    size="sm"
                                                    disabled={!rowCanBackfill}
                                                    title={!rowCanBackfill ? UNSCHEDULED_BACKFILL_REASON : undefined}
                                                    onClick={(e) => {
                                                        e.stopPropagation();
                                                        triggerQuickBackfill(flow, flow.downstreamCount > 0);
                                                    }}
                                                >
                                                    <CalendarClock size={12} />
                                                    {flow.downstreamCount > 0 ? '向后补数' : '补数'}
                                                </Button>
                                            ) : null}
                                        </td>
                                    </tr>
                                    );
                                })}
                            </tbody>
                        </table>
                    </div>
                )}
            </div>

            {selectedFlow ? (() => {
                const selectedStatusMeta = getTopologyStatusMeta(selectedFlow.latestStatus);
                const selectedCanBackfill = canBackfillTopologyFlow(selectedFlow);
                return (
                <div className="ops-topo-inspector" aria-label="选中任务操作栏">
                    <div className="ops-topo-inspector__info">
                        <strong className="ops-topo-inspector__name">
                            {selectedFlow.flowId}
                        </strong>
                        <StatusPill tone={selectedStatusMeta.pillTone}>
                            {selectedStatusMeta.label}
                        </StatusPill>
                        <span className="ops-topo-period-pill">
                            {formatSchedulePeriodBadge(selectedFlow.schedulePeriod)}
                        </span>
                        <span className="ops-topo-inspector__meta">
                            上游 {selectedFlow.upstreamCount} · 下游 {selectedFlow.downstreamCount}
                            {selectedFlow.externalUpstreamCount > 0 ? ` · 跨组上游 ${selectedFlow.externalUpstreamCount}` : ''}
                        </span>
                        {selectedFlow.ownerName || selectedFlow.ownerUsername ? (
                            <span className="ops-topo-inspector__meta">
                                负责人 {selectedFlow.ownerName || selectedFlow.ownerUsername}
                            </span>
                        ) : null}
                        {selectedFlow.latestStartDate ? (
                            <span className="ops-topo-inspector__meta">
                                最近 {formatBrowserDateTime(selectedFlow.latestStartDate)}
                                {selectedFlow.latestDurationMs != null ? ` (${formatDurationCompact(selectedFlow.latestDurationMs)})` : ''}
                            </span>
                        ) : null}
                        {selectedFlow.runCountOnDate > 0 ? (
                            <span className="ops-topo-inspector__meta">
                                当日执行 {selectedFlow.runCountOnDate} 次
                                {selectedFlow.failedCountOnDate > 0 ? `（失败 ${selectedFlow.failedCountOnDate}）` : ''}
                            </span>
                        ) : null}
                    </div>

                    <div className="ops-topo-inspector__actions">
                        {selectedFlow.latestExecutionId ? (
                            <Button
                                type="button"
                                variant="outline"
                                size="sm"
                                onClick={() => onOpenExecution(selectedFlow.latestExecutionId!)}
                            >
                                <ExternalLink size={12} />
                                查看执行详情
                            </Button>
                        ) : null}
                        <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            onClick={() => onViewFlowExecutions(data?.branch || branch, selectedFlow.flowId)}
                        >
                            <Activity size={12} />
                            执行记录
                        </Button>
                        {canOperate ? (
                            <>
                                <Button
                                    type="button"
                                    variant="outline"
                                    size="sm"
                                    disabled={!selectedCanBackfill}
                                    title={!selectedCanBackfill ? UNSCHEDULED_BACKFILL_REASON : undefined}
                                    onClick={() => triggerQuickBackfill(selectedFlow, false)}
                                >
                                    <CalendarClock size={12} />
                                    仅补此任务
                                </Button>
                                {selectedFlow.downstreamCount > 0 ? (
                                    <Button
                                        type="button"
                                        size="sm"
                                        disabled={!selectedCanBackfill}
                                        title={!selectedCanBackfill ? UNSCHEDULED_BACKFILL_REASON : undefined}
                                        onClick={() => triggerQuickBackfill(selectedFlow, true)}
                                    >
                                        <CalendarClock size={12} />
                                        从此处向后补数
                                    </Button>
                                ) : null}
                            </>
                        ) : null}
                    </div>
                </div>
                );
            })() : null}
        </div>
    );
}
