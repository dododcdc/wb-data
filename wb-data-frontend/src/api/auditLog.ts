import request from '../utils/request';

export type SecurityAuditResult = 'SUCCESS' | 'FAILED' | 'DENIED' | 'BLOCKED';

export interface SecurityAuditLogItem {
    id: number;
    event: string;
    actorUserId: number | null;
    actorUsername: string | null;
    actorDisplayName: string | null;
    target: string;
    result: string;
    detail: string;
    traceId: string | null;
    createdAt: string;
}

export interface SecurityAuditLogPage {
    records: SecurityAuditLogItem[];
    total: number;
    size: number;
    current: number;
    pages: number;
}

export interface GetSecurityAuditLogsParams {
    event?: string;
    result?: SecurityAuditResult | '';
    actorUserId?: number;
    actorKeyword?: string;
    keyword?: string;
    startTime?: string;
    endTime?: string;
    page?: number;
    size?: number;
}

function buildAuditFilterParams(params: GetSecurityAuditLogsParams): URLSearchParams {
    const query = new URLSearchParams();
    if (params.event) query.set('event', params.event);
    if (params.result) query.set('result', params.result);
    if (params.actorUserId != null) query.set('actorUserId', String(params.actorUserId));
    if (params.actorKeyword && params.actorKeyword.trim()) query.set('actorKeyword', params.actorKeyword.trim());
    if (params.keyword && params.keyword.trim()) query.set('keyword', params.keyword.trim());
    if (params.startTime) query.set('startTime', params.startTime);
    if (params.endTime) query.set('endTime', params.endTime);
    return query;
}

export const getSecurityAuditLogs = (params: GetSecurityAuditLogsParams = {}) => {
    const query = buildAuditFilterParams(params);
    query.set('page', String(params.page ?? 1));
    query.set('size', String(params.size ?? 30));
    return request.get<unknown, SecurityAuditLogPage>(`/api/v1/system/audit-logs?${query.toString()}`);
};

export const exportSecurityAuditLogsCsv = (params: GetSecurityAuditLogsParams = {}) => {
    const query = buildAuditFilterParams(params);
    const qs = query.toString();
    return request.get<unknown, Blob>(
        `/api/v1/system/audit-logs/export${qs ? `?${qs}` : ''}`,
        { responseType: 'blob', timeout: 60_000 },
    );
};
