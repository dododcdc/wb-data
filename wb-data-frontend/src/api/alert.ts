import request from '../utils/request';
import { groupScopedPath } from './groupScoped';

export type AlertChannelType = 'FEISHU' | 'WECOM' | 'DINGTALK' | 'WEBHOOK';
export type AlertScopeType = 'SELECTED_FLOWS' | 'ALL_FLOWS';
export type AlertEventType = 'FAILED' | 'GATE_FAILED' | 'TIMEOUT' | 'SLA_BREACH' | 'GIT_SYNC_FAILED' | 'QUALITY_WARN' | 'RECOVERY' | 'KILLED' | 'TEST';
export type AlertDeliveryStatus = 'PENDING' | 'SUCCESS' | 'FAILED';

export interface AlertChannel {
    id: number;
    groupId: number;
    name: string;
    channelType: AlertChannelType;
    endpointUrlMasked: string;
    hasSecret: boolean;
    enabled: boolean;
    referencedRuleCount: number;
    createdAt: string | null;
    updatedAt: string | null;
}

export interface SaveAlertChannelPayload {
    name: string;
    channelType: AlertChannelType;
    endpointUrl?: string;
    secret?: string;
    clearSecret?: boolean;
    enabled?: boolean;
}

export interface AlertChannelTestResult {
    success: boolean;
    httpStatus: number | null;
    message: string;
    deliveryLogId: number | null;
}

export interface AlertRuleChannelSummary {
    id: number;
    name: string;
    channelType: AlertChannelType;
    enabled: boolean;
}

export interface AlertRule {
    id: number;
    groupId: number;
    name: string;
    enabled: boolean;
    scopeType: AlertScopeType;
    branch: string | null;
    flowPaths: string[];
    onFailed: boolean;
    excludeGateFailed: boolean;
    onTimeout: boolean;
    timeoutMinutes: number | null;
    onRecovery: boolean;
    onKilled: boolean;
    onSlaBreach: boolean;
    slaDeadlineTime: string | null;
    onGitSyncFailed: boolean;
    channelIds: number[];
    channels: AlertRuleChannelSummary[];
    mentionOwner: boolean;
    cooldownMinutes: number | null;
    quietHoursStart: string | null;
    quietHoursEnd: string | null;
    quietHoursTimezone: string | null;
    createdAt: string | null;
    updatedAt: string | null;
}

export interface SaveAlertRulePayload {
    name: string;
    enabled?: boolean;
    scopeType: AlertScopeType;
    branch?: string | null;
    flowPaths?: string[];
    onFailed: boolean;
    excludeGateFailed?: boolean;
    onTimeout: boolean;
    timeoutMinutes?: number | null;
    onRecovery: boolean;
    onKilled: boolean;
    onSlaBreach?: boolean;
    slaDeadlineTime?: string | null;
    onGitSyncFailed?: boolean;
    channelIds: number[];
    mentionOwner?: boolean;
    cooldownMinutes?: number | null;
    quietHoursStart?: string | null;
    quietHoursEnd?: string | null;
    quietHoursTimezone?: string | null;
}

export interface AlertFlowCandidate {
    flowPath: string;
    flowId: string | null;
    branch: string | null;
    ownerUserId: number | null;
    ownerName: string | null;
}

export interface AlertDeliveryLogItem {
    id: number;
    groupId: number;
    ruleId: number | null;
    ruleName: string | null;
    channelId: number | null;
    channelName: string | null;
    channelType: AlertChannelType | null;
    eventType: AlertEventType;
    branch: string | null;
    flowId: string | null;
    flowPath: string | null;
    flowName: string | null;
    executionId: string | null;
    ownerName: string | null;
    status: AlertDeliveryStatus;
    retryCount: number;
    httpStatus: number | null;
    errorMessage: string | null;
    payloadSummary: string | null;
    triggeredAt: string | null;
    sentAt: string | null;
}

export interface AlertDeliveryLogPage {
    records: AlertDeliveryLogItem[];
    total: number;
    page: number;
    pageSize: number;
}

export interface AlertDeliveryQuery {
    eventType?: string;
    status?: string;
    ruleId?: number;
    keyword?: string;
    from?: string;
    to?: string;
    page?: number;
    pageSize?: number;
}

export const ALERT_CHANNEL_TYPE_OPTIONS: Array<{ value: AlertChannelType; label: string; secretHint: string }> = [
    { value: 'FEISHU', label: '飞书机器人', secretHint: '可选：飞书自定义机器人开启「签名校验」后的密钥' },
    { value: 'WECOM', label: '企业微信机器人', secretHint: '可选：企业微信群机器人一般无需额外密钥，留空即可' },
    { value: 'DINGTALK', label: '钉钉机器人', secretHint: '可选：钉钉自定义机器人「加签」安全设置生成的 SEC 密钥' },
    { value: 'WEBHOOK', label: '自定义 Webhook', secretHint: '可选：将作为 Authorization Bearer 令牌并附带 X-WB-Data-Signature 签名头' },
];

export const ALERT_EVENT_TYPE_LABELS: Record<AlertEventType, string> = {
    FAILED: '执行失败',
    GATE_FAILED: '门禁阻断',
    TIMEOUT: '运行超时',
    SLA_BREACH: 'SLA 破线',
    GIT_SYNC_FAILED: '同步失败',
    QUALITY_WARN: '质量告警',
    RECOVERY: '恢复成功',
    KILLED: '执行中止',
    TEST: '测试通知',
};

export function getAlertChannelTypeLabel(type: string | null | undefined): string {
    const matched = ALERT_CHANNEL_TYPE_OPTIONS.find((item) => item.value === type);
    return matched ? matched.label : (type || '未知渠道');
}

export function getAlertEventTypeLabel(type: string | null | undefined): string {
    if (!type) return '未知事件';
    return ALERT_EVENT_TYPE_LABELS[type as AlertEventType] ?? type;
}

export function listAlertChannels(groupId: number) {
    return request.get<unknown, AlertChannel[]>(groupScopedPath(groupId, '/alerts/channels'));
}

export function createAlertChannel(groupId: number, payload: SaveAlertChannelPayload) {
    return request.post<unknown, AlertChannel>(groupScopedPath(groupId, '/alerts/channels'), payload, {
        headers: { 'Content-Type': 'application/json' },
    });
}

export function updateAlertChannel(groupId: number, channelId: number, payload: SaveAlertChannelPayload) {
    return request.put<unknown, AlertChannel>(groupScopedPath(groupId, `/alerts/channels/${channelId}`), payload, {
        headers: { 'Content-Type': 'application/json' },
    });
}

export function deleteAlertChannel(groupId: number, channelId: number) {
    return request.delete<unknown, void>(groupScopedPath(groupId, `/alerts/channels/${channelId}`));
}

export function testAlertChannel(groupId: number, channelId: number) {
    return request.post<unknown, AlertChannelTestResult>(groupScopedPath(groupId, `/alerts/channels/${channelId}/test`));
}

export function listAlertRules(groupId: number, params?: { keyword?: string; enabled?: boolean }) {
    return request.get<unknown, AlertRule[]>(groupScopedPath(groupId, '/alerts/rules'), { params });
}

export function listAlertFlowCandidates(groupId: number, params?: { branch?: string; keyword?: string }) {
    return request.get<unknown, AlertFlowCandidate[]>(groupScopedPath(groupId, '/alerts/rules/flow-candidates'), { params });
}

export function createAlertRule(groupId: number, payload: SaveAlertRulePayload) {
    return request.post<unknown, AlertRule>(groupScopedPath(groupId, '/alerts/rules'), payload, {
        headers: { 'Content-Type': 'application/json' },
    });
}

export function updateAlertRule(groupId: number, ruleId: number, payload: SaveAlertRulePayload) {
    return request.put<unknown, AlertRule>(groupScopedPath(groupId, `/alerts/rules/${ruleId}`), payload, {
        headers: { 'Content-Type': 'application/json' },
    });
}

export function toggleAlertRuleEnabled(groupId: number, ruleId: number, enabled: boolean) {
    return request.patch<unknown, AlertRule>(
        groupScopedPath(groupId, `/alerts/rules/${ruleId}/enabled`),
        { enabled },
        { headers: { 'Content-Type': 'application/json' } },
    );
}

export function deleteAlertRule(groupId: number, ruleId: number) {
    return request.delete<unknown, void>(groupScopedPath(groupId, `/alerts/rules/${ruleId}`));
}

export function listAlertDeliveries(groupId: number, query: AlertDeliveryQuery = {}) {
    return request.get<unknown, AlertDeliveryLogPage>(groupScopedPath(groupId, '/alerts/deliveries'), {
        params: query,
    });
}
