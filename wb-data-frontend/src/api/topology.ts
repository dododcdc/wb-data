import request from '../utils/request';
import { groupScopedPath } from './groupScoped';

export interface OperationsTopologySummary {
    totalFlows: number;
    success: number;
    failed: number;
    running: number;
    stopped: number;
    notRun: number;
}

export interface OperationsTopologyFlowNode {
    flowId: string;
    flowPath: string;
    hasSchedule: boolean;
    schedulePeriod: string | null;
    scheduleCron: string | null;
    scheduleEnabled: boolean;
    ownerUserId: number | null;
    ownerName: string | null;
    ownerUsername: string | null;
    upstreamCount: number;
    externalUpstreamCount: number;
    downstreamCount: number;
    latestStatus: string;
    latestExecutionId: string | null;
    latestStartDate: string | null;
    latestEndDate: string | null;
    latestDurationMs: number | null;
    runCountOnDate: number;
    failedCountOnDate: number;
}

export interface OperationsTopologyEdge {
    source: string;
    target: string;
}

export interface OperationsTopologyResponse {
    branch: string;
    syncedBranches: string[];
    namespace: string;
    date: string;
    timezone: string;
    summary: OperationsTopologySummary;
    flows: OperationsTopologyFlowNode[];
    edges: OperationsTopologyEdge[];
}

export function getOperationsTopology(
    groupId: number,
    params?: { branch?: string; date?: string },
): Promise<OperationsTopologyResponse> {
    return request.get(groupScopedPath(groupId, '/operations/topology'), { params });
}
