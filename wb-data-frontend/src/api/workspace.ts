import request from '../utils/request';
import { groupScopedPath } from './groupScoped';
import type { OperationsExecutionListItem, OperationsExecutionStatusCounts } from './operations';

export interface WorkspaceDataSourceTypeCount {
    type: string;
    count: number;
}

export interface WorkspaceDataSourceBrief {
    id: number;
    name: string;
    type: string;
    description: string | null;
    databaseName: string | null;
    status: string;
}

export interface WorkspaceDataSourceSummary {
    total: number;
    enabledCount: number;
    byType: WorkspaceDataSourceTypeCount[];
    items: WorkspaceDataSourceBrief[];
}

export interface WorkspaceRecentFlowItem {
    path: string;
    name: string;
    directory: string;
    scheduleState: 'NONE' | 'DISABLED' | 'ENABLED' | string;
    schedulePeriod: 'HOURLY' | 'DAILY' | 'WEEKLY' | 'MONTHLY' | 'YEARLY' | 'CUSTOM' | string | null;
    dirty: boolean;
}

export interface WorkspaceOfflineSummary {
    repoInitialized: boolean;
    branch: string | null;
    workingTreeBranch: string | null;
    availableBranches: string[];
    dirty: boolean;
    ahead: boolean;
    hasRemote: boolean;
    hasUpstream: boolean;
    headCommitId: string | null;
    headCommitMessage: string | null;
    headCommitAt: string | null;
    flowCount: number;
    anyBranchFlowCount?: number;
    scheduledFlowCount: number;
    dirtyFlowCount: number;
    recentFlows: WorkspaceRecentFlowItem[];
}

export interface WorkspaceOperationsSummary {
    available: boolean;
    errorMessage: string | null;
    selectedBranch: string | null;
    branchSynced: boolean;
    availableBranches: string[];
    counts: OperationsExecutionStatusCounts;
    attentionExecutions: OperationsExecutionListItem[];
    recentExecutions: OperationsExecutionListItem[];
}

export interface WorkspaceParameterSummary {
    activeCount: number;
}

export interface WorkspaceGitSyncSummary {
    configured: boolean;
    enabledCount: number;
    latestBranch: string | null;
    latestStatus: string | null;
    latestSyncAt: string | null;
    latestMessage: string | null;
}

export interface WorkspaceMemberSummary {
    totalCount: number;
}

export interface WorkspaceSummaryResponse {
    groupId: number;
    groupName: string;
    role: string | null;
    onboarding: boolean;
    datasources: WorkspaceDataSourceSummary | null;
    offline: WorkspaceOfflineSummary | null;
    operations: WorkspaceOperationsSummary | null;
    parameters: WorkspaceParameterSummary | null;
    gitSync: WorkspaceGitSyncSummary | null;
    members: WorkspaceMemberSummary | null;
}

export type DashboardRange = '7d' | '14d' | '30d';

export interface DashboardKpiSummary {
    successRate: number | null;
    successRateDelta: number | null;
    failedCount: number;
    totalExecutions: number;
    avgDailyExecutions: number;
    activeCount: number;
    p95DurationMs: number | null;
    avgDurationMs: number | null;
    p95DurationDeltaMs: number | null;
    enabledDataSourceCount: number;
    scheduledFlowCount: number;
    rateSparkline: Array<number | null>;
    execSparkline: number[];
    p95Sparkline: Array<number | null>;
}

export interface DashboardDailyExecutionPoint {
    date: string;
    label: string;
    total: number;
    success: number;
    failed: number;
    stopped: number;
    successRate: number | null;
}

export interface DashboardSchedulePeriodBreakdown {
    daily: number;
    hourly: number;
    weekly: number;
    other: number;
    manual: number;
}

export interface DashboardScheduleDistribution {
    totalFlowCount: number;
    scheduledFlowCount: number;
    peakHour: number | null;
    peakCount: number;
    hourlyCounts: number[];
    periods: DashboardSchedulePeriodBreakdown;
}

export interface DashboardTaskDurationRankItem {
    flowId: string;
    p50DurationMs: number;
    p95DurationMs: number;
    deltaPercent: number | null;
    degraded: boolean;
    runCount: number;
}

export interface DashboardDataSourceUsageItem {
    id: number;
    name: string;
    type: string;
    offlineRefCount: number;
    queryCount: number;
    totalUsage: number;
}

export interface DashboardDataSourceUsageSummary {
    totalCount: number;
    enabledCount: number;
    byType: WorkspaceDataSourceTypeCount[];
    topItems: DashboardDataSourceUsageItem[];
}

export interface WorkspaceDashboardResponse {
    groupId: number;
    groupName: string;
    range: DashboardRange;
    selectedBranch: string | null;
    workingTreeBranch: string | null;
    availableBranches: string[];
    branchSynced: boolean;
    operationsAvailable: boolean;
    operationsErrorMessage: string | null;
    kpi: DashboardKpiSummary;
    dailyTrend: DashboardDailyExecutionPoint[];
    scheduleDistribution: DashboardScheduleDistribution;
    durationRanking: DashboardTaskDurationRankItem[];
    datasourceUsage: DashboardDataSourceUsageSummary | null;
}

export const getWorkspaceSummary = (groupId: number, branch?: string) => {
    return request.get<unknown, WorkspaceSummaryResponse>(
        groupScopedPath(groupId, '/workspace/summary'),
        branch ? { params: { branch } } : undefined,
    );
};

export const getWorkspaceDashboard = (
    groupId: number,
    branch?: string,
    range: DashboardRange = '14d',
) => {
    const params: Record<string, string> = { range };
    if (branch) {
        params.branch = branch;
    }
    return request.get<unknown, WorkspaceDashboardResponse>(
        groupScopedPath(groupId, '/workspace/dashboard'),
        { params },
    );
};
