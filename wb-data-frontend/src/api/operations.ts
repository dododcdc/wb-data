import request from '../utils/request';
import { groupScopedPath } from './groupScoped';
import type { OwnerStatus } from './groupSettings';
import type { ExecutionParameterValue } from './offline';

export interface OperationsExecutionListQuery {
    groupId: number;
    branch?: string | null;
    flowId?: string | null;
    status?: string | null;
    ownerUserId?: number | null;
    from?: string | null;
    to?: string | null;
    page?: number | null;
    pageSize?: number | null;
}

export type OperationsRerunType = 'NONE' | 'MANUAL' | 'AUTO';

export interface OperationsExecutionListItem {
    id: string;
    namespace: string;
    flowId: string;
    branch: string;
    status: string;
    plannedAt: string | null;
    createdAt: string | null;
    startDate: string | null;
    endDate: string | null;
    durationMs: number | null;
    rerunnable: boolean;
    stoppable?: boolean;
    markableSuccess?: boolean;
    rerun: boolean;
    rerunType?: OperationsRerunType;
    retryAttempt?: number | null;
    partialRerun?: boolean;
    rerunSelectedTaskCount?: number | null;
    rerunTotalTaskCount?: number | null;
    ownerUserId?: number | null;
    ownerName?: string | null;
    ownerUsername?: string | null;
    ownerStatus?: OwnerStatus | null;
    businessPeriod?: string | null;
}

export interface OperationsExecutionStatusCounts {
    total: number;
    success: number;
    failed: number;
    active: number;
    stopped: number;
}

export interface OperationsExecutionListResponse {
    branches: string[];
    selectedBranch: string | null;
    from: string | null;
    to: string | null;
    page: number;
    pageSize: number;
    total: number;
    totalPages: number;
    executions: OperationsExecutionListItem[];
    statusCounts?: OperationsExecutionStatusCounts;
}

export interface OperationsExecutionTaskRun {
    taskId: string;
    status: string;
    startDate: string | null;
    endDate: string | null;
    durationMs: number | null;
}

export interface OperationsExecutionGraphNode {
    taskId: string;
    kind: string;
    dataSourceType: string | null;
    status: string;
    startDate: string | null;
    endDate: string | null;
    durationMs: number | null;
    hasCodeSnapshot: boolean;
}

export interface OperationsTransferEndpointSnapshot {
    dataSourceId: number | null;
    dataSourceName: string | null;
    dataSourceType: string | null;
    database: string | null;
    table: string | null;
    whereRaw: string | null;
    whereRendered: string | null;
}

export interface OperationsTransferMappingSnapshot {
    target: string;
    kind: string | null;
    source: string | null;
    expressionRaw: string | null;
    expressionRendered: string | null;
    valueRaw: string | null;
    valueRendered: string | null;
}

export interface OperationsTransferSnapshot {
    source: OperationsTransferEndpointSnapshot | null;
    target: OperationsTransferEndpointSnapshot | null;
    writeMode: string | null;
    fieldMappings: OperationsTransferMappingSnapshot[];
    partitions: OperationsTransferMappingSnapshot[];
    preSqlRaw: string[];
    preSqlRendered: string[];
    postSqlRaw: string[];
    postSqlRendered: string[];
}

export interface OperationsExecutionNodeSnapshot {
    executionId: string;
    taskId: string;
    kind: string;
    dataSourceType: string | null;
    dataSourceId: number | null;
    dataSourceName: string | null;
    scriptPath: string | null;
    snapshotSource: 'EXECUTION_COMMIT' | 'CURRENT_ONLINE' | 'UNAVAILABLE' | string;
    snapshotCommitSha: string | null;
    exactSnapshot: boolean;
    snapshotNotice: string | null;
    contentAvailable: boolean;
    rawContent: string | null;
    renderedContent: string | null;
    renderNote: string | null;
    renderError: string | null;
    referencedParameters: ExecutionParameterValue[];
    transfer: OperationsTransferSnapshot | null;
}

export interface OperationsExecutionDetail {
    id: string;
    namespace: string;
    flowId: string;
    branch: string;
    status: string;
    plannedAt: string | null;
    createdAt: string | null;
    startDate: string | null;
    endDate: string | null;
    durationMs: number | null;
    rerunnable: boolean;
    stoppable?: boolean;
    markableSuccess?: boolean;
    forceSuccess?: boolean;
    forceSuccessBy?: string | null;
    forceSuccessAt?: string | null;
    flowPath?: string | null;
    taskRuns: OperationsExecutionTaskRun[];
    graphNodes?: OperationsExecutionGraphNode[];
    graphEdges?: OperationsRerunGraphEdge[];
    inputs: Record<string, string>;
    labels: Record<string, string>;
    parameterResolutionStatus: 'NONE' | 'AVAILABLE' | 'PENDING' | 'UNAVAILABLE';
    parameters: ExecutionParameterValue[];
    parameterSnapshotChanged?: boolean | null;
    rerun?: boolean;
    rerunType?: OperationsRerunType;
    retryAttempt?: number | null;
    partialRerun?: boolean;
    rerunSelectedTaskCount?: number | null;
    rerunTotalTaskCount?: number | null;
    ownerUserId?: number | null;
    ownerName?: string | null;
    ownerUsername?: string | null;
    ownerStatus?: OwnerStatus | null;
}

export interface OperationsRerunGraphNode {
    taskId: string;
    kind: string;
    dataSourceType: string | null;
    executionStatus: string;
}

export interface OperationsRerunGraphEdge {
    source: string;
    target: string;
}

export interface OperationsExecutionRerunContext {
    executionId: string;
    namespace: string;
    flowId: string;
    partialRerunSupported: boolean;
    graphChanged: boolean;
    fallbackReason: string | null;
    nodes: OperationsRerunGraphNode[];
    edges: OperationsRerunGraphEdge[];
    defaultSelectedTaskIds: string[];
    requiredTaskIds: string[];
}

export interface OperationsExecutionLogEntry {
    timestamp: string | null;
    taskId: string | null;
    level: string | null;
    message: string | null;
}

export interface OperationsExecutionRerunResponse {
    originalExecutionId: string;
    newExecutionId: string;
    namespace: string;
    flowId: string;
    status: string;
    createdAt: string | null;
}

export interface OperationsExecutionRerunRequest {
    reuseManualOverrides: boolean;
    selectedTaskIds?: string[];
}

function buildListSearchParams(query?: OperationsExecutionListQuery) {
    const params = new URLSearchParams();
    if (!query) return params;

    const entries: Array<[keyof OperationsExecutionListQuery, string | null | undefined]> = [
        ['branch', query.branch],
        ['flowId', query.flowId],
        ['status', query.status],
        ['from', query.from],
        ['to', query.to],
    ];

    for (const [key, value] of entries) {
        const normalized = value?.trim();
        if (normalized) params.set(key, normalized);
    }

    if (query.ownerUserId != null) params.set('ownerUserId', String(query.ownerUserId));
    if (query.page != null) params.set('page', String(query.page));
    if (query.pageSize != null) params.set('pageSize', String(query.pageSize));

    return params;
}

export const listOperationsExecutions = (query: OperationsExecutionListQuery) => {
    const params = buildListSearchParams(query);
    const suffix = params.size > 0 ? `?${params.toString()}` : '';
    const path = groupScopedPath(query.groupId, '/operations/executions');
    return request.get<unknown, OperationsExecutionListResponse>(`${path}${suffix}`);
};

export const getOperationsExecution = (groupId: number, executionId: string) => {
    return request.get<unknown, OperationsExecutionDetail>(
        groupScopedPath(groupId, `/operations/executions/${encodeURIComponent(executionId)}`)
    );
};

export const getOperationsExecutionRerunContext = (groupId: number, executionId: string) => {
    return request.get<unknown, OperationsExecutionRerunContext>(
        groupScopedPath(groupId, `/operations/executions/${encodeURIComponent(executionId)}/rerun-context`)
    );
};

export const getOperationsExecutionLogs = (groupId: number, executionId: string, taskId?: string | null) => {
    const params = new URLSearchParams();
    const normalizedTaskId = taskId?.trim();
    if (normalizedTaskId) params.set('taskId', normalizedTaskId);
    const suffix = params.size > 0 ? `?${params.toString()}` : '';

    return request.get<unknown, OperationsExecutionLogEntry[]>(
        `${groupScopedPath(groupId, `/operations/executions/${encodeURIComponent(executionId)}/logs`)}${suffix}`
    );
};

export const getOperationsExecutionNodeSnapshot = (groupId: number, executionId: string, taskId: string) => {
    return request.get<unknown, OperationsExecutionNodeSnapshot>(
        groupScopedPath(
            groupId,
            `/operations/executions/${encodeURIComponent(executionId)}/nodes/${encodeURIComponent(taskId)}/snapshot`,
        )
    );
};

export interface OperationsInstanceExecutionItem {
    id: string;
    status: string;
    plannedAt: string | null;
    createdAt: string | null;
    startDate: string | null;
    endDate: string | null;
    durationMs: number | null;
    rerun: boolean;
    rerunType?: OperationsRerunType;
    retryAttempt?: number | null;
    partialRerun?: boolean;
    rerunSelectedTaskCount?: number | null;
    rerunTotalTaskCount?: number | null;
    ownerUserId?: number | null;
    ownerName?: string | null;
    ownerUsername?: string | null;
    ownerStatus?: OwnerStatus | null;
}

export interface OperationsInstanceUpstreamItem {
    groupId: number;
    groupName: string | null;
    flowId: string;
    namespace: string;
    scheduleKey: string;
    state: string;
    satisfied: boolean;
    accessible: boolean;
    executionId: string | null;
    plannedAt?: string | null;
    startDate?: string | null;
    endDate?: string | null;
    durationMs?: number | null;
}

export interface OperationsInstanceDiagnosis {
    flowId: string;
    branch: string;
    namespace: string;
    scheduleKey: string | null;
    period: string | null;
    cron: string | null;
    timezone: string | null;
    scheduleEnabled: boolean;
    plannedFireAt: string | null;
    state: string;
    reason: string | null;
    executions: OperationsInstanceExecutionItem[];
    upstreams: OperationsInstanceUpstreamItem[];
    prevScheduleKey: string | null;
    nextScheduleKey: string | null;
    flowPath?: string | null;
}

export interface OperationsInstanceDiagnosisQuery {
    branch?: string | null;
    flowId?: string | null;
    scheduleKey?: string | null;
    executionId?: string | null;
    targetExecutionId?: string | null;
}

export const getOperationsInstanceDiagnosis = (groupId: number, query: OperationsInstanceDiagnosisQuery) => {
    const params = new URLSearchParams();
    if (query.branch?.trim()) params.set('branch', query.branch.trim());
    if (query.flowId?.trim()) params.set('flowId', query.flowId.trim());
    if (query.scheduleKey?.trim()) params.set('scheduleKey', query.scheduleKey.trim());
    if (query.executionId?.trim()) params.set('executionId', query.executionId.trim());
    if (query.targetExecutionId?.trim()) params.set('targetExecutionId', query.targetExecutionId.trim());
    const suffix = params.size > 0 ? `?${params.toString()}` : '';
    return request.get<unknown, OperationsInstanceDiagnosis>(
        `${groupScopedPath(groupId, '/operations/instances/diagnosis')}${suffix}`
    );
};

export const rerunOperationsExecution = (
    groupId: number,
    executionId: string,
    payload: OperationsExecutionRerunRequest,
) => {
    return request.post<unknown, OperationsExecutionRerunResponse>(
        groupScopedPath(groupId, `/operations/executions/${encodeURIComponent(executionId)}/rerun`),
        payload
    );
};

export const stopOperationsExecution = (
    groupId: number,
    executionId: string,
) => {
    return request.post<unknown, void>(
        groupScopedPath(groupId, `/operations/executions/${encodeURIComponent(executionId)}/stop`)
    );
};

export const markOperationsExecutionSuccess = (
    groupId: number,
    executionId: string,
) => {
    return request.post<unknown, void>(
        groupScopedPath(groupId, `/operations/executions/${encodeURIComponent(executionId)}/mark-success`)
    );
};
