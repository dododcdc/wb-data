import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { RefreshCw, Search } from 'lucide-react';

import {
    getAlertChannelTypeLabel,
    getAlertEventTypeLabel,
    listAlertDeliveries,
    listAlertRules,
    type AlertDeliveryLogItem,
} from '../../api/alert';
import { SimpleSelect } from '../../components/SimpleSelect';
import { Button } from '../../components/ui/button';
import { DataList, type DataListColumn } from '../../components/ui/list/DataList';
import { ListPagination } from '../../components/ui/list/ListPagination';
import { StatusPill } from '../../components/ui/list/StatusPill';
import { formatLocalDateTime, parseLocalDateTime } from '../../lib/dateTime';
import { getErrorMessage } from '../../utils/error';

interface AlertDeliveriesPanelProps {
    groupId: number;
    onOpenExecution: (executionId: string) => void;
}

const ALL_VALUE = '__all__';

function formatTriggeredTime(raw: string | null): string {
    if (!raw) return '—';
    const parsed = parseLocalDateTime(raw) ?? new Date(raw);
    if (Number.isNaN(parsed.getTime())) return raw;
    return formatLocalDateTime(parsed);
}

export function AlertDeliveriesPanel({ groupId, onOpenExecution }: AlertDeliveriesPanelProps) {
    const [eventType, setEventType] = useState(ALL_VALUE);
    const [status, setStatus] = useState(ALL_VALUE);
    const [ruleIdFilter, setRuleIdFilter] = useState(ALL_VALUE);
    const [keyword, setKeyword] = useState('');
    const [page, setPage] = useState(1);
    const [pageSize, setPageSize] = useState(20);

    const rulesQuery = useQuery({
        queryKey: ['alert-rules-filter-options', groupId],
        queryFn: () => listAlertRules(groupId),
    });

    const parsedRuleId = ruleIdFilter === ALL_VALUE ? undefined : Number(ruleIdFilter);

    const deliveriesQuery = useQuery({
        queryKey: ['alert-deliveries', groupId, eventType, status, ruleIdFilter, keyword.trim(), page, pageSize],
        queryFn: () => listAlertDeliveries(groupId, {
            eventType: eventType === ALL_VALUE ? undefined : eventType,
            status: status === ALL_VALUE ? undefined : status,
            ruleId: parsedRuleId && Number.isFinite(parsedRuleId) ? parsedRuleId : undefined,
            keyword: keyword.trim() || undefined,
            page,
            pageSize,
        }),
    });

    const ruleOptions = useMemo(() => [
        { value: ALL_VALUE, label: '全部规则' },
        ...(rulesQuery.data ?? []).map((rule) => ({
            value: String(rule.id),
            label: rule.name,
        })),
    ], [rulesQuery.data]);

    const columns: DataListColumn<AlertDeliveryLogItem>[] = useMemo(() => [
        {
            key: 'triggeredAt',
            header: '触发时间',
            mono: true,
            cell: (row) => formatTriggeredTime(row.triggeredAt),
        },
        {
            key: 'eventType',
            header: '事件类型',
            cell: (row) => {
                const tagClass = row.eventType === 'FAILED' || row.eventType === 'KILLED'
                    ? 'ops-alert-tag ops-alert-tag--danger'
                    : row.eventType === 'TIMEOUT' || row.eventType === 'GATE_FAILED'
                        ? 'ops-alert-tag ops-alert-tag--warning'
                        : row.eventType === 'RECOVERY'
                            ? 'ops-alert-tag ops-alert-tag--success'
                            : 'ops-alert-tag';
                return <span className={tagClass}>{getAlertEventTypeLabel(row.eventType)}</span>;
            },
        },
        {
            key: 'flow',
            header: '任务 / 分支',
            primary: true,
            cell: (row) => (
                <div>
                    <div>{row.flowName || row.flowId || '—'}</div>
                    {row.branch ? (
                        <div style={{ fontSize: '0.75rem', color: 'var(--color-text-muted)' }}>
                            {row.branch}{row.ownerName ? ` · ${row.ownerName}` : ''}
                        </div>
                    ) : null}
                </div>
            ),
        },
        {
            key: 'ruleName',
            header: '命中规则',
            cell: (row) => row.ruleName || '—',
        },
        {
            key: 'channel',
            header: '通知渠道',
            cell: (row) => (
                <div>
                    <div>{row.channelName || '—'}</div>
                    {row.channelType ? (
                        <div style={{ fontSize: '0.75rem', color: 'var(--color-text-muted)' }}>
                            {getAlertChannelTypeLabel(row.channelType)}
                        </div>
                    ) : null}
                </div>
            ),
        },
        {
            key: 'status',
            header: '发送状态',
            cell: (row) => (
                <div>
                    <StatusPill tone={row.status === 'SUCCESS' ? 'success' : row.status === 'FAILED' ? 'danger' : 'warning'}>
                        {row.status === 'SUCCESS' ? '发送成功' : row.status === 'FAILED' ? '发送失败' : '发送中'}
                    </StatusPill>
                    {row.retryCount > 0 ? (
                        <span style={{ marginLeft: '6px', fontSize: '0.74rem', color: 'var(--color-text-muted)' }}>
                            重试 {row.retryCount} 次
                        </span>
                    ) : null}
                    {row.errorMessage ? (
                        <div className="ops-delivery-error" title={row.errorMessage}>
                            {row.errorMessage}
                        </div>
                    ) : null}
                </div>
            ),
        },
        {
            key: 'execution',
            header: '执行实例',
            align: 'right',
            cell: (row) => row.executionId ? (
                <button
                    type="button"
                    className="ops-delivery-link"
                    title={`打开执行实例 ${row.executionId}`}
                    onClick={() => onOpenExecution(row.executionId!)}
                >
                    {row.executionId.length > 14 ? `${row.executionId.slice(0, 12)}…` : row.executionId}
                </button>
            ) : '—',
        },
    ], [onOpenExecution]);

    const records = deliveriesQuery.data?.records ?? [];
    const total = deliveriesQuery.data?.total ?? 0;
    const hasFilter = eventType !== ALL_VALUE || status !== ALL_VALUE || ruleIdFilter !== ALL_VALUE || Boolean(keyword.trim());
    const listState = deliveriesQuery.isLoading
        ? 'loading'
        : deliveriesQuery.error
            ? 'error'
            : records.length === 0
                ? (hasFilter ? 'filtered-empty' : 'empty')
                : 'ready';

    return (
        <div className="ops-alerts-panel">
            <div className="ops-alerts-toolbar">
                <SimpleSelect
                    id="alert-delivery-event-filter"
                    value={eventType}
                    className="ops-alerts-select"
                    options={[
                        { value: ALL_VALUE, label: '全部事件' },
                        { value: 'FAILED', label: '执行失败' },
                        { value: 'GATE_FAILED', label: '门禁阻断' },
                        { value: 'TIMEOUT', label: '运行超时' },
                        { value: 'RECOVERY', label: '恢复成功' },
                        { value: 'KILLED', label: '执行中止' },
                        { value: 'TEST', label: '测试通知' },
                    ]}
                    onChange={(val) => {
                        setEventType(val);
                        setPage(1);
                    }}
                />
                <SimpleSelect
                    id="alert-delivery-status-filter"
                    value={status}
                    className="ops-alerts-select"
                    options={[
                        { value: ALL_VALUE, label: '全部状态' },
                        { value: 'SUCCESS', label: '发送成功' },
                        { value: 'FAILED', label: '发送失败' },
                        { value: 'PENDING', label: '发送中' },
                    ]}
                    onChange={(val) => {
                        setStatus(val);
                        setPage(1);
                    }}
                />
                <SimpleSelect
                    id="alert-delivery-rule-filter"
                    value={ruleIdFilter}
                    className="ops-alerts-select"
                    options={ruleOptions}
                    onChange={(val) => {
                        setRuleIdFilter(val);
                        setPage(1);
                    }}
                />
                <div className="ops-alerts-search">
                    <Search size={14} />
                    <input
                        aria-label="搜索告警记录"
                        placeholder="搜索任务、规则、渠道或实例 ID..."
                        value={keyword}
                        onChange={(e) => {
                            setKeyword(e.target.value);
                            setPage(1);
                        }}
                    />
                </div>
                <div className="ops-alerts-toolbar__spacer">
                    <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        onClick={() => void deliveriesQuery.refetch()}
                        disabled={deliveriesQuery.isFetching}
                    >
                        <RefreshCw size={14} />
                        刷新
                    </Button>
                </div>
            </div>

            <div className="ops-alerts-table-wrap">
                <DataList<AlertDeliveryLogItem>
                    rows={records}
                    columns={columns}
                    rowKey={(row) => String(row.id)}
                    ariaLabel="告警记录列表"
                    state={listState}
                    isRefreshing={deliveriesQuery.isFetching && records.length > 0}
                    errorMessage={deliveriesQuery.error ? getErrorMessage(deliveriesQuery.error, '加载告警记录失败') : ''}
                    errorAction={(
                        <Button type="button" variant="outline" size="sm" onClick={() => void deliveriesQuery.refetch()}>
                            重试
                        </Button>
                    )}
                    hasFooter={total > 0}
                    emptyTitle="暂无告警发送记录"
                    emptyDescription="当已启用的告警规则命中失败/超时事件，或在通知渠道中执行测试发送后，记录会展示在这里。"
                    filteredEmptyTitle="未找到匹配的告警记录"
                    filteredEmptyDescription="请调整事件类型、发送状态、规则或关键词筛选条件。"
                    filteredEmptyAction={(
                        <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            onClick={() => {
                                setEventType(ALL_VALUE);
                                setStatus(ALL_VALUE);
                                setRuleIdFilter(ALL_VALUE);
                                setKeyword('');
                                setPage(1);
                            }}
                        >
                            重置筛选
                        </Button>
                    )}
                />
                <ListPagination
                    total={total}
                    currentPage={page}
                    pageSize={pageSize}
                    isFetching={deliveriesQuery.isFetching}
                    onPageChange={setPage}
                    onPageSizeChange={(nextSize) => {
                        setPageSize(nextSize);
                        setPage(1);
                    }}
                    ariaLabel="告警记录分页导航"
                />
            </div>
        </div>
    );
}
