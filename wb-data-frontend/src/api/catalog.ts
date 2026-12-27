import request from '../utils/request';
import { groupScopedPath } from './groupScoped';
import type { QualityCheckRunResponse } from './quality';
import type { ColumnMetadata } from './query';

export type CatalogLayer = 'ODS' | 'DWD' | 'DWS' | 'ADS' | 'DIM' | 'TMP' | 'OTHER';

export interface CatalogTableSummary {
    tableKey: string;
    dataSourceId: number;
    dataSourceName: string;
    dataSourceType: string;
    database: string;
    table: string;
    layer: CatalogLayer | string;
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

export interface CatalogTableListResponse {
    branch: string;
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
    layer: CatalogLayer | string;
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

export const CATALOG_LAYER_OPTIONS: Array<{ value: string; label: string }> = [
    { value: '__all__', label: '全部层级' },
    { value: 'ODS', label: 'ODS 贴源层' },
    { value: 'DWD', label: 'DWD 明细层' },
    { value: 'DWS', label: 'DWS 汇总层' },
    { value: 'ADS', label: 'ADS 应用层' },
    { value: 'DIM', label: 'DIM 维度层' },
    { value: 'TMP', label: 'TMP 临时层' },
    { value: 'OTHER', label: '其他' },
];

export function getCatalogLayerLabel(layer?: string | null): string {
    switch ((layer || '').toUpperCase()) {
        case 'ODS':
            return 'ODS';
        case 'DWD':
            return 'DWD';
        case 'DWS':
            return 'DWS';
        case 'ADS':
            return 'ADS';
        case 'DIM':
            return 'DIM';
        case 'TMP':
            return 'TMP';
        default:
            return '表';
    }
}

export function listCatalogTables(
    groupId: number,
    params: {
        keyword?: string;
        dataSourceId?: number;
        layer?: string;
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
        dataSourceId: number;
        database?: string;
        table: string;
    },
): Promise<CatalogTableDetailResponse> {
    return request.get(groupScopedPath(groupId, '/catalog/tables/detail'), { params });
}
