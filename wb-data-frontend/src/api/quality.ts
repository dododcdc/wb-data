import request from '../utils/request';
import { groupScopedPath } from './groupScoped';

export type QualityRuleType =
    | 'ROW_COUNT'
    | 'UNIQUE_CHECK'
    | 'NULL_COUNT'
    | 'NULL_RATE'
    | 'VALUE_RANGE'
    | 'CUSTOM_SQL';

export type QualityOperator = 'EQ' | 'NE' | 'GT' | 'GTE' | 'LT' | 'LTE' | 'BETWEEN';

export type QualitySeverity = 'BLOCK' | 'WARN';

export interface QualityRuleConfig {
    id: string;
    name: string;
    type: QualityRuleType;
    columns: string[];
    customSql: string;
    operator: QualityOperator;
    expectedValue: number | null;
    expectedMin: number | null;
    expectedMax: number | null;
    severity: QualitySeverity;
    enabled: boolean;
}

export interface QualityNodeConfig {
    version: number;
    database: string;
    table: string;
    whereClause: string;
    timeoutSeconds: number;
    alertChannelIds: number[];
    rules: QualityRuleConfig[];
}

export interface QualityRuleResult {
    ruleId: string;
    ruleName: string;
    ruleType: string;
    severity: QualitySeverity | string;
    status: 'PASSED' | 'WARNED' | 'BLOCKED' | 'ERROR';
    actualValue: number | null;
    expectedText: string;
    executedSql: string;
    durationMs: number;
    errorMessage: string | null;
}

export interface QualityCheckRunResponse {
    id: number | null;
    executionId: string | null;
    flowId: string;
    taskId: string;
    dataSourceId: number;
    dataSourceName: string | null;
    database: string | null;
    table: string | null;
    whereClause: string | null;
    overallStatus: 'PASSED' | 'WARNED' | 'BLOCKED' | 'ERROR';
    totalRules: number;
    passedRules: number;
    warnedRules: number;
    blockedRules: number;
    alertSent: boolean;
    durationMs: number;
    createdAt: string | null;
    results: QualityRuleResult[];
}

export interface QualityCheckLogListResponse {
    records: QualityCheckRunResponse[];
    total: number;
    page: number;
    pageSize: number;
}

export interface QualityTestRunRequest {
    dataSourceId: number;
    config: QualityNodeConfig;
    parameters?: Record<string, string>;
}

export function createRuleFromTemplate(type: QualityRuleType, seq: number): QualityRuleConfig {
    const id = `rule-${Date.now().toString(36)}-${seq}`;
    switch (type) {
        case 'ROW_COUNT':
            return {
                id,
                name: '表行数非空',
                type: 'ROW_COUNT',
                columns: [],
                customSql: '',
                operator: 'GT',
                expectedValue: 0,
                expectedMin: null,
                expectedMax: null,
                severity: 'BLOCK',
                enabled: true,
            };
        case 'UNIQUE_CHECK':
            return {
                id,
                name: '主键唯一性检查',
                type: 'UNIQUE_CHECK',
                columns: [],
                customSql: '',
                operator: 'EQ',
                expectedValue: 0,
                expectedMin: null,
                expectedMax: null,
                severity: 'BLOCK',
                enabled: true,
            };
        case 'NULL_COUNT':
            return {
                id,
                name: '关键列非空检查',
                type: 'NULL_COUNT',
                columns: [],
                customSql: '',
                operator: 'EQ',
                expectedValue: 0,
                expectedMin: null,
                expectedMax: null,
                severity: 'BLOCK',
                enabled: true,
            };
        case 'NULL_RATE':
            return {
                id,
                name: '字段空值率检查',
                type: 'NULL_RATE',
                columns: [],
                customSql: '',
                operator: 'LTE',
                expectedValue: 5,
                expectedMin: null,
                expectedMax: null,
                severity: 'WARN',
                enabled: true,
            };
        case 'VALUE_RANGE':
            return {
                id,
                name: '数值合法范围检查',
                type: 'VALUE_RANGE',
                columns: [],
                customSql: '',
                operator: 'EQ',
                expectedValue: 0,
                expectedMin: 0,
                expectedMax: null,
                severity: 'WARN',
                enabled: true,
            };
        case 'CUSTOM_SQL':
            return {
                id,
                name: '自定义 SQL 断言',
                type: 'CUSTOM_SQL',
                columns: [],
                customSql: 'SELECT COUNT(*) FROM your_table',
                operator: 'EQ',
                expectedValue: 0,
                expectedMin: null,
                expectedMax: null,
                severity: 'BLOCK',
                enabled: true,
            };
    }
}

export function createDefaultQualityConfig(): QualityNodeConfig {
    return {
        version: 1,
        database: '',
        table: '',
        whereClause: '',
        timeoutSeconds: 60,
        alertChannelIds: [],
        rules: [createRuleFromTemplate('ROW_COUNT', 1)],
    };
}

export function serializeQualityConfig(config: QualityNodeConfig): string {
    return `${JSON.stringify(config, null, 2)}\n`;
}

export function getQualityStatusMeta(status: string): { label: string; tone: 'success' | 'warning' | 'danger' | 'neutral' } {
    switch (status) {
        case 'PASSED':
            return { label: '全部通过', tone: 'success' };
        case 'WARNED':
            return { label: '告警放行', tone: 'warning' };
        case 'BLOCKED':
            return { label: '阻断失败', tone: 'danger' };
        case 'ERROR':
            return { label: '执行异常', tone: 'danger' };
        default:
            return { label: status, tone: 'neutral' };
    }
}

export function parseQualityConfig(raw: string | null | undefined): QualityNodeConfig {
    if (!raw || !raw.trim()) {
        return createDefaultQualityConfig();
    }
    try {
        const parsed = JSON.parse(raw) as Partial<QualityNodeConfig>;
        if (!parsed || typeof parsed !== 'object') {
            return createDefaultQualityConfig();
        }
        const rawRules: unknown[] = Array.isArray(parsed.rules) ? parsed.rules : [];
        const rules: QualityRuleConfig[] = rawRules
            .filter((r): r is Partial<QualityRuleConfig> => Boolean(r && typeof r === 'object'))
            .map((r, idx) => ({
                    id: typeof r.id === 'string' && r.id.trim() ? r.id : `rule-${idx + 1}`,
                    name: typeof r.name === 'string' ? r.name : `规则 ${idx + 1}`,
                    type: (r.type as QualityRuleType) || 'ROW_COUNT',
                    columns: Array.isArray(r.columns) ? r.columns.filter((c): c is string => typeof c === 'string') : [],
                    customSql: typeof r.customSql === 'string' ? r.customSql : '',
                    operator: (r.operator as QualityOperator) || 'GT',
                    expectedValue: typeof r.expectedValue === 'number' && !Number.isNaN(r.expectedValue) ? r.expectedValue : null,
                    expectedMin: typeof r.expectedMin === 'number' && !Number.isNaN(r.expectedMin) ? r.expectedMin : null,
                    expectedMax: typeof r.expectedMax === 'number' && !Number.isNaN(r.expectedMax) ? r.expectedMax : null,
                severity: r.severity === 'WARN' ? 'WARN' : 'BLOCK',
                enabled: r.enabled !== false,
            }));
        return {
            version: 1,
            database: typeof parsed.database === 'string' ? parsed.database : '',
            table: typeof parsed.table === 'string' ? parsed.table : '',
            whereClause: typeof parsed.whereClause === 'string' ? parsed.whereClause : '',
            timeoutSeconds: typeof parsed.timeoutSeconds === 'number' && parsed.timeoutSeconds >= 5 ? parsed.timeoutSeconds : 60,
            alertChannelIds: Array.isArray(parsed.alertChannelIds)
                ? parsed.alertChannelIds.filter((id): id is number => typeof id === 'number')
                : [],
            rules,
        };
    } catch {
        return createDefaultQualityConfig();
    }
}

export function testRunQualityCheck(
    groupId: number,
    payload: QualityTestRunRequest,
): Promise<QualityCheckRunResponse> {
    return request.post(groupScopedPath(groupId, '/quality/test-run'), payload, {
        timeout: 120_000,
    });
}

export function listExecutionQualityLogs(
    groupId: number,
    executionId: string,
): Promise<QualityCheckRunResponse[]> {
    return request.get(groupScopedPath(groupId, `/quality/executions/${encodeURIComponent(executionId)}`));
}

export function listQualityCheckLogs(
    groupId: number,
    params?: {
        status?: string;
        keyword?: string;
        page?: number;
        pageSize?: number;
    },
): Promise<QualityCheckLogListResponse> {
    return request.get(groupScopedPath(groupId, '/quality/logs'), { params });
}
