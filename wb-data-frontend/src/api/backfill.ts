import request from '../utils/request';
import { groupScopedPath } from './groupScoped';

export interface BackfillCandidateFlow {
    flowId: string;
    flowPath: string;
    branch: string;
    namespace: string;
    hasSchedule: boolean;
    scheduleEnabled: boolean;
    schedulePeriod: string | null;
    scheduleCron: string | null;
    scheduleTimezone: string | null;
    downstreamCount: number;
}

export interface BackfillPreviewFlowNode {
    flowId: string;
    flowPath: string;
    topoOrder: number;
    depth: number;
    root: boolean;
    selected: boolean;
    schedulePeriod: string | null;
    scheduleCron: string | null;
    timezone: string;
    instanceCount: number;
    upstreamFlowIds: string[];
}

export interface BackfillPreviewFlowEdge {
    source: string;
    target: string;
}

export interface BackfillPreviewTimePoint {
    periodIndex: number;
    scheduleKey: string;
    plannedTime: string;
}

export interface BackfillPlannedInstance {
    itemKey: string;
    flowId: string;
    periodIndex: number;
    topoOrder: number;
    scheduleKey: string;
    plannedTime: string;
    upstreamItemKeys: string[];
}

export interface BackfillTimeRange {
    startTime: string;
    endTime: string;
}

export type BackfillIntradayFilterMode = 'ALL' | 'LAST_N' | 'SELECTED_TIMES';

export interface BackfillIntradayFilter {
    mode: BackfillIntradayFilterMode;
    lastCount?: number;
    dailyTimes?: string[];
}

export interface BackfillPreviewRequest {
    branch: string;
    rootFlowId?: string;
    rootFlowIds: string[];
    includeDownstream: boolean;
    maxDownstreamDepth?: number;
    selectedFlowIds?: string[];
    startTime?: string;
    endTime?: string;
    timeRanges: BackfillTimeRange[];
    intradayFilter?: BackfillIntradayFilter;
    runOrder: 'ASC' | 'DESC';
}

export interface BackfillPreviewResponse {
    branch: string;
    namespace: string;
    rootFlowId: string;
    rootFlowPath: string;
    rootFlowIds: string[];
    schedulePeriod: string;
    scheduleCron: string | null;
    timezone: string;
    fallbackManualDaily: boolean;
    supportsIntradayFilter: boolean;
    dailyTimeSlots: string[];
    maxPeriods: number;
    maxTotalInstances: number;
    flows: BackfillPreviewFlowNode[];
    edges: BackfillPreviewFlowEdge[];
    timePoints: BackfillPreviewTimePoint[];
    instances: BackfillPlannedInstance[];
    totalInstances: number;
    warnings: string[];
}

export interface CreateBackfillRequest {
    name?: string;
    branch: string;
    rootFlowId?: string;
    rootFlowIds: string[];
    includeDownstream: boolean;
    maxDownstreamDepth?: number;
    selectedFlowIds?: string[];
    startTime?: string;
    endTime?: string;
    timeRanges: BackfillTimeRange[];
    intradayFilter?: BackfillIntradayFilter;
    excludedPlannedTimes?: string[];
    excludedItemKeys?: string[];
    runOrder: 'ASC' | 'DESC';
    maxConcurrency: number;
    failurePolicy: 'STOP_ON_FAILURE' | 'CONTINUE_ON_FAILURE';
    bypassExternalGate: boolean;
}

export type BackfillBatchStatus =
    | 'RUNNING'
    | 'PAUSED'
    | 'COMPLETED'
    | 'PARTIAL_FAILED'
    | 'FAILED'
    | 'CANCELLED';

export type BackfillItemStatus =
    | 'PENDING'
    | 'RUNNING'
    | 'SUCCESS'
    | 'FAILED'
    | 'SKIPPED'
    | 'CANCELLED';

export interface BackfillBatchSummary {
    id: number;
    name: string;
    branch: string;
    namespace: string;
    rootFlowId: string;
    rootFlowPath: string;
    rootFlowIds?: string[];
    includeDownstream: boolean;
    selectedFlowIds: string[];
    schedulePeriod: string;
    timezone: string;
    startTime: string;
    endTime: string;
    periodCount: number;
    runOrder: 'ASC' | 'DESC';
    maxConcurrency: number;
    failurePolicy: 'STOP_ON_FAILURE' | 'CONTINUE_ON_FAILURE';
    bypassExternalGate: boolean;
    status: BackfillBatchStatus;
    totalItems: number;
    pendingItems: number;
    runningItems: number;
    successItems: number;
    failedItems: number;
    skippedItems: number;
    cancelledItems: number;
    createdBy: number;
    createdByName: string | null;
    createdAt: string | null;
    startedAt: string | null;
    finishedAt: string | null;
}

export interface BackfillBatchListResponse {
    records: BackfillBatchSummary[];
    total: number;
    page: number;
    pageSize: number;
}

export interface BackfillItem {
    id: number;
    periodIndex: number;
    scheduleKey: string;
    plannedTime: string;
    topoOrder: number;
    flowId: string;
    flowPath: string;
    namespace: string;
    itemKey?: string | null;
    upstreamFlowIds: string[];
    upstreamItemKeys?: string[];
    status: BackfillItemStatus;
    executionId: string | null;
    errorMessage: string | null;
    startedAt: string | null;
    finishedAt: string | null;
}

export interface BackfillCreatorSummary {
    userId: number;
    displayName: string;
    count: number;
}

export interface BackfillBatchDetail {
    batch: BackfillBatchSummary;
    items: BackfillItem[];
}

export function listBackfillCandidates(groupId: number, branch: string): Promise<BackfillCandidateFlow[]> {
    return request.get(groupScopedPath(groupId, '/operations/backfills/candidates'), {
        params: { branch },
    });
}

export function previewBackfill(
    groupId: number,
    payload: BackfillPreviewRequest,
): Promise<BackfillPreviewResponse> {
    return request.post(groupScopedPath(groupId, '/operations/backfills/preview'), payload);
}

export function listBackfillCreators(groupId: number): Promise<BackfillCreatorSummary[]> {
    return request.get(groupScopedPath(groupId, '/operations/backfills/creators'));
}

export function listBackfillBatches(
    groupId: number,
    params?: {
        status?: string;
        branch?: string;
        keyword?: string;
        createdBy?: number;
        createdFrom?: string;
        createdTo?: string;
        page?: number;
        pageSize?: number;
    },
): Promise<BackfillBatchListResponse> {
    return request.get(groupScopedPath(groupId, '/operations/backfills'), { params });
}

export function getBackfillBatchDetail(groupId: number, batchId: number): Promise<BackfillBatchDetail> {
    return request.get(groupScopedPath(groupId, `/operations/backfills/${batchId}`));
}

export function createBackfillBatch(
    groupId: number,
    payload: CreateBackfillRequest,
): Promise<BackfillBatchDetail> {
    return request.post(groupScopedPath(groupId, '/operations/backfills'), payload);
}

export function pauseBackfillBatch(groupId: number, batchId: number): Promise<BackfillBatchDetail> {
    return request.post(groupScopedPath(groupId, `/operations/backfills/${batchId}/pause`));
}

export function resumeBackfillBatch(groupId: number, batchId: number): Promise<BackfillBatchDetail> {
    return request.post(groupScopedPath(groupId, `/operations/backfills/${batchId}/resume`));
}

export function cancelBackfillBatch(groupId: number, batchId: number): Promise<BackfillBatchDetail> {
    return request.post(groupScopedPath(groupId, `/operations/backfills/${batchId}/cancel`));
}

export function retryFailedBackfillBatch(groupId: number, batchId: number): Promise<BackfillBatchDetail> {
    return request.post(groupScopedPath(groupId, `/operations/backfills/${batchId}/retry-failed`));
}
