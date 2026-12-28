import request from '../utils/request';
import { groupScopedPath } from './groupScoped';
import type { QualityCheckRunResponse } from './quality';
import type { ColumnMetadata } from './query';

export interface CatalogTableSummary {
    tableKey: string;
    dataSourceId: number;
    dataSourceName: string;
    dataSourceType: string;
    database: string;
    table: string;
    producerCount: number;
    consumerCount: number;
    qualityRuleTaskCount: number;
    upstreamTableCount: number;
    downstreamTableCount: number;
    latestQualityStatus: 'PASSED' | 'WARNED' | 'BLOCKED' | 'ERROR' | null;
    latestQualityAt: string | null;
    latestQualityExecutionId: string | null;
    ownerName: string | null;
}

export interface CatalogBranchAssetCount {
    branch: string;
    flowCount: number;
}

export interface CatalogTableListResponse {
    branch: string;
    availableBranches?: string[];
    otherBranchesWithAssets?: CatalogBranchAssetCount[];
    scannedAt: string;
    scannedFlowCount: number;
    allTableCount: number;
    totalTables: number;
    producedTables: number;
    consumedTables: number;
    qualityCoveredTables: number;
    alertTables: number;
    page: number;
    pageSize: number;
    records: CatalogTableSummary[];
}

export interface CatalogFlowRef {
    flowId: string;
    flowPath: string;
    taskId: string;
    nodeKind: string;
    relation: 'PRODUCER' | 'CONSUMER' | 'QUALITY' | string;
    hasSchedule: boolean;
    scheduleEnabled: boolean;
    schedulePeriod: string | null;
    ownerName: string | null;
}

export interface CatalogLineageNode {
    tableKey: string;
    dataSourceId: number;
    dataSourceName: string;
    dataSourceType: string;
    database: string;
    table: string;
    depth: number;
    center: boolean;
    latestQualityStatus: 'PASSED' | 'WARNED' | 'BLOCKED' | 'ERROR' | null;
    producerCount: number;
    consumerCount: number;
}

export interface CatalogLineageEdge {
    sourceKey: string;
    targetKey: string;
    flowIds: string[];
    edgeKind: 'SQL' | 'TRANSFER' | string;
}

export interface CatalogTableDetailResponse {
    summary: CatalogTableSummary;
    branch: string;
    producers: CatalogFlowRef[];
    consumers: CatalogFlowRef[];
    qualityTasks: CatalogFlowRef[];
    lineageNodes: CatalogLineageNode[];
    lineageEdges: CatalogLineageEdge[];
    columns: ColumnMetadata[];
    ddl: string;
    metadataError: string | null;
    recentQualityLogs: QualityCheckRunResponse[];
}

export function listCatalogTables(
    groupId: number,
    params: {
        branch?: string;
        keyword?: string;
        dataSourceId?: number;
        qualityStatus?: string;
        refresh?: boolean;
        page?: number;
        pageSize?: number;
    } = {},
): Promise<CatalogTableListResponse> {
    return request.get(groupScopedPath(groupId, '/catalog/tables'), { params });
}

export function getCatalogTableDetail(
    groupId: number,
    params: {
        branch?: string;
        dataSourceId: number;
        database?: string;
        table: string;
    },
): Promise<CatalogTableDetailResponse> {
    return request.get(groupScopedPath(groupId, '/catalog/tables/detail'), { params });
}
