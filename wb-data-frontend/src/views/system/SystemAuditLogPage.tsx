import { useEffect, useState, type ComponentProps } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Copy, Download, Eye, RefreshCw, RotateCcw, Search, User } from 'lucide-react';
import {
    exportSecurityAuditLogsCsv,
    getSecurityAuditLogs,
    type SecurityAuditLogItem,
    type SecurityAuditResult,
} from '../../api/auditLog';
import { SimpleSelect } from '../../components/SimpleSelect';
import { Button } from '../../components/ui/button';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '../../components/ui/dialog';
import { Input } from '../../components/ui/input';
import { DataList, type DataListColumn } from '../../components/ui/list/DataList';
import { ListPagination } from '../../components/ui/list/ListPagination';
import { StatusPill } from '../../components/ui/list/StatusPill';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';

const EVENT_LABELS: Record<string, string> = {
    LOGIN_SUCCESS: '登录成功',
    LOGIN_FAILED: '登录失败',
    LOGIN_RATE_LIMITED: '登录触发限流',
    LOGIN_BLOCKED_DISABLED: '禁用账号尝试登录',
    SSO_LOGIN_SUCCESS: '企业单点登录成功',
    SSO_LOGIN_FAILED: '企业单点登录失败',
    SSO_IDENTITY_LINKED: '绑定外部身份账号',
    SSO_USER_PROVISIONED: '单点登录自动开通用户',
    AUTH_PROVIDER_CREATED: '新增外部登录方式',
    AUTH_PROVIDER_UPDATED: '更新外部登录方式',
    AUTH_PROVIDER_DELETED: '删除外部登录方式',
    AUTH_SETTINGS_UPDATED: '更新全局登录策略',
    LOGOUT: '退出登录',
    USER_CHANGE_PASSWORD: '用户自助修改密码',
    USER_CREATE: '新增用户',
    USER_UPDATE: '编辑用户',
    USER_STATUS_CHANGE: '用户状态变更',
    USER_RESET_PASSWORD: '管理员重置密码',
    DATASOURCE_CREATE: '新增数据源',
    DATASOURCE_UPDATE: '编辑数据源',
    DATASOURCE_DELETE: '删除数据源',
    DATASOURCE_STATUS_CHANGE: '数据源状态变更',
    DATASOURCE_TRANSFER_OWNER: '转移数据源负责人',
    QUERY_WRITE_EXECUTE: '自助查询写语句执行',
    QUERY_HIGH_RISK_PROMPTED: '高危 SQL 拦截提示',
    QUERY_READONLY_BLOCKED: '只读数据源写拦截',
    QUERY_MULTI_STATEMENT_BLOCKED: '多语句执行拦截',
    QUERY_EXPORT_NON_READONLY_BLOCKED: '非只读 SQL 导出拦截',
    'alert.channel.create': '新增告警渠道',
    'alert.channel.update': '编辑告警渠道',
    'alert.channel.delete': '删除告警渠道',
    'alert.channel.test': '测试告警渠道',
    'alert.rule.create': '新增告警规则',
    'alert.rule.update': '编辑告警规则',
    'alert.rule.toggle': '启停告警规则',
    'alert.rule.delete': '删除告警规则',
    OFFLINE_FLOW_PUSH: '离线任务推送发布',
    OFFLINE_REPO_PUSH: '离线仓库整库推送',
    OFFLINE_REPO_REBUILD: '离线远程仓库重建推送',
    OFFLINE_BRANCH_MERGE: '离线仓库分支合并',
    OFFLINE_BRANCH_DELETE: '离线仓库分支删除',
    OFFLINE_FLOW_ROLLBACK: '离线任务版本回滚',
    OFFLINE_FLOW_DELETE: '删除离线任务',
    OFFLINE_FOLDER_DELETE: '删除离线目录',
    OFFLINE_FLOW_TRANSFER_OWNER: '转移离线任务负责人',
    GIT_CONFIG_SAVE: '保存 Git 凭据配置',
    GIT_CONFIG_DELETE: '删除 Git 凭据配置',
    GIT_SYNC_CREATE: '新增 Git 同步配置',
    GIT_SYNC_CREATE_ALL: '批量新增分支同步配置',
    GIT_SYNC_STATUS_CHANGE: '启停 Git 同步配置',
    GIT_SYNC_ENV_CHANGE: '修改 Git 同步环境',
    GIT_SYNC_TRIGGER: '手动触发 Git 同步',
    GIT_SYNC_DELETE: '删除 Git 同步配置',
    GROUP_CREATE: '新增项目组',
    GROUP_UPDATE: '编辑项目组',
    GROUP_STATUS_CHANGE: '项目组状态变更',
    GROUP_DELETE: '删除项目组',
    GROUP_SETTINGS_UPDATE: '更新项目组信息',
    GROUP_MEMBER_ADD: '添加项目组成员',
    GROUP_MEMBER_BATCH_ADD: '批量添加项目组成员',
    GROUP_MEMBER_ROLE_CHANGE: '修改项目组成员角色',
    GROUP_MEMBER_REMOVE: '移除项目组成员',
    ASSET_HANDOVER_GROUP: '项目组资产交接',
    ASSET_HANDOVER_USER: '跨组用户资产交接',
    ENV_CREATE: '新增运行环境',
    ENV_UPDATE: '编辑运行环境',
    ENV_STATUS_CHANGE: '运行环境状态变更',
    SYSTEM_PARAM_CREATE: '新增系统公共参数组',
    SYSTEM_PARAM_UPDATE: '编辑系统公共参数组',
    SYSTEM_PARAM_STATUS_CHANGE: '系统公共参数组状态变更',
    GROUP_PARAM_CREATE: '新增项目组参数组',
    GROUP_PARAM_UPDATE: '编辑项目组参数组',
    GROUP_PARAM_STATUS_CHANGE: '项目组参数组状态变更',
    GROUP_PARAM_SHARING_UPDATE: '更新参数组共享配置',
    GROUP_PARAM_TRANSFER_OWNER: '转移参数组负责人',
    AUDIT_LOG_EXPORT: '导出安全审计日志',
};

const EVENT_FILTER_OPTIONS = [
    { label: '全部事件', value: '' },
    ...Object.entries(EVENT_LABELS).map(([value, label]) => ({
        label: `${label} (${value})`,
        value,
    })),
];

const RESULT_FILTER_OPTIONS = [
    { label: '全部结果', value: '' },
    { label: '成功 (SUCCESS)', value: 'SUCCESS' },
    { label: '失败 (FAILED)', value: 'FAILED' },
    { label: '拒绝 (DENIED)', value: 'DENIED' },
    { label: '拦截 (BLOCKED)', value: 'BLOCKED' },
];

function formatAuditTime(raw: string | null | undefined): string {
    if (!raw) return '--';
    return raw.replace('T', ' ').replace(/\.\d+$/, '');
}

function getResultBadge(result: string): { label: string; tone: ComponentProps<typeof StatusPill>['tone'] } {
    switch (result?.toUpperCase()) {
        case 'SUCCESS':
            return { label: '成功', tone: 'success' };
        case 'FAILED':
            return { label: '失败', tone: 'danger' };
        case 'DENIED':
            return { label: '拒绝', tone: 'warning' };
        case 'BLOCKED':
            return { label: '拦截', tone: 'warning' };
        default:
            return { label: result || '--', tone: 'neutral' };
    }
}

function useDebouncedTrimmed(rawValue: string, delayMs = 300): [string, (value: string) => void] {
    const [debounced, setDebounced] = useState(() => rawValue.trim());
    useEffect(() => {
        const trimmed = rawValue.trim();
        if (trimmed === debounced) return;
        const timer = window.setTimeout(() => {
            setDebounced(trimmed);
        }, delayMs);
        return () => window.clearTimeout(timer);
    }, [debounced, delayMs, rawValue]);
    return [debounced, setDebounced];
}

export default function SystemAuditLogPage() {
    const { showFeedback } = useOperationFeedback();
    const [page, setPage] = useState(1);
    const [pageSize, setPageSize] = useState(30);
    const [eventFilter, setEventFilter] = useState('');
    const [resultFilter, setResultFilter] = useState<SecurityAuditResult | ''>('');
    const [startTime, setStartTime] = useState('');
    const [endTime, setEndTime] = useState('');
    const [actorInput, setActorInput] = useState('');
    const [keywordInput, setKeywordInput] = useState('');
    const [actorKeyword, setActorKeyword] = useDebouncedTrimmed(actorInput);
    const [keyword, setKeyword] = useDebouncedTrimmed(keywordInput);
    const [exporting, setExporting] = useState(false);
    const [detailItem, setDetailItem] = useState<SecurityAuditLogItem | null>(null);

    useEffect(() => {
        setPage(1);
    }, [actorKeyword, keyword]);

    const hasActiveFilters = Boolean(
        eventFilter || resultFilter || actorInput.trim() || keywordInput.trim() || startTime || endTime,
    );

    const buildFilterParams = (liveText: boolean) => {
        const effectiveActor = liveText ? actorInput.trim() : actorKeyword;
        const effectiveKeyword = liveText ? keywordInput.trim() : keyword;
        return {
            event: eventFilter || undefined,
            result: resultFilter || undefined,
            actorKeyword: effectiveActor || undefined,
            keyword: effectiveKeyword || undefined,
            startTime: startTime || undefined,
            endTime: endTime || undefined,
        };
    };

    const logsQuery = useQuery({
        queryKey: ['system-audit-logs', { page, pageSize, eventFilter, resultFilter, actorKeyword, keyword, startTime, endTime }],
        queryFn: () => getSecurityAuditLogs({
            page,
            size: pageSize,
            ...buildFilterParams(false),
        }),
        placeholderData: (prev) => prev,
    });

    const handleResetFilters = () => {
        setEventFilter('');
        setResultFilter('');
        setStartTime('');
        setEndTime('');
        setActorInput('');
        setActorKeyword('');
        setKeywordInput('');
        setKeyword('');
        setPage(1);
    };

    const handleExportCsv = async () => {
        if (exporting) return;
        setExporting(true);
        try {
            const blob = await exportSecurityAuditLogsCsv(buildFilterParams(true));
            const url = URL.createObjectURL(blob);
            const anchor = document.createElement('a');
            const now = new Date();
            const stamp = `${now.getFullYear()}${String(now.getMonth() + 1).padStart(2, '0')}${String(now.getDate()).padStart(2, '0')}-${String(now.getHours()).padStart(2, '0')}${String(now.getMinutes()).padStart(2, '0')}`;
            anchor.href = url;
            anchor.download = `wb-data-audit-logs-${stamp}.csv`;
            document.body.appendChild(anchor);
            anchor.click();
            anchor.remove();
            URL.revokeObjectURL(url);
            showFeedback({ tone: 'success', title: '导出成功', detail: '安全审计日志 CSV 已开始下载（单次上限 10,000 条）。' }, 2500);
        } catch (error) {
            showFeedback({
                tone: 'error',
                title: '导出失败',
                detail: error instanceof Error && error.message ? error.message : '导出安全审计日志失败，请稍后重试。',
            }, 3000);
        } finally {
            setExporting(false);
        }
    };

    const handleCopyText = async (label: string, text: string) => {
        try {
            if (!navigator.clipboard?.writeText) {
                throw new Error('Clipboard API unavailable');
            }
            await navigator.clipboard.writeText(text);
            showFeedback({ tone: 'success', title: `已复制${label}`, detail: text }, 1800);
        } catch {
            showFeedback({ tone: 'error', title: '复制失败', detail: '请手动选中内容复制。' }, 2200);
        }
    };

    const rows = logsQuery.data?.records ?? [];
    const total = logsQuery.data?.total ?? 0;

    const columns: DataListColumn<SecurityAuditLogItem>[] = [
        {
            key: 'createdAt',
            header: '时间',
            mono: true,
            width: 168,
            cell: (row) => (
                <span className="text-xs text-muted-foreground whitespace-nowrap">
                    {formatAuditTime(row.createdAt)}
                </span>
            ),
        },
        {
            key: 'event',
            header: '事件类型',
            primary: true,
            width: '20%',
            cell: (row) => {
                const label = EVENT_LABELS[row.event];
                return (
                    <div className="flex flex-col min-w-0">
                        <span className="truncate font-medium text-foreground">
                            {label ?? row.event}
                        </span>
                        {label ? (
                            <span className="truncate font-mono text-[11px] text-muted-foreground">
                                {row.event}
                            </span>
                        ) : null}
                    </div>
                );
            },
        },
        {
            key: 'actor',
            header: '操作人',
            width: 150,
            cell: (row) => {
                if (row.actorUserId == null) {
                    return <span className="text-xs text-muted-foreground">匿名 / 系统</span>;
                }
                return (
                    <div className="flex flex-col min-w-0">
                        <span className="truncate text-sm text-foreground">
                            {row.actorDisplayName || row.actorUsername || `用户 #${row.actorUserId}`}
                        </span>
                        {row.actorUsername ? (
                            <span className="truncate text-[11px] text-muted-foreground">
                                @{row.actorUsername}
                            </span>
                        ) : null}
                    </div>
                );
            },
        },
        {
            key: 'target',
            header: '目标资源',
            mono: true,
            truncate: true,
            width: '18%',
            cell: (row) => (
                <span className="text-xs text-foreground" title={row.target}>
                    {row.target || '--'}
                </span>
            ),
        },
        {
            key: 'result',
            header: '结果',
            width: 84,
            cell: (row) => {
                const badge = getResultBadge(row.result);
                return <StatusPill tone={badge.tone}>{badge.label}</StatusPill>;
            },
        },
        {
            key: 'detail',
            header: '详情',
            truncate: true,
            width: '24%',
            cell: (row) => (
                <span className="text-xs text-muted-foreground" title={row.detail}>
                    {row.detail || '--'}
                </span>
            ),
        },
        {
            key: 'actions',
            header: '操作',
            align: 'right',
            width: 72,
            cell: (row) => (
                <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    className="h-7 px-2 text-xs"
                    aria-label={`查看审计记录 #${row.id}`}
                    onClick={() => setDetailItem(row)}
                >
                    <Eye size={14} className="mr-1" aria-hidden="true" />
                    详情
                </Button>
            ),
        },
    ];

    return (
        <section className="flex flex-col gap-3 h-full min-h-0">
            <div className="flex flex-wrap items-center justify-between gap-2.5">
                <div className="flex flex-wrap items-center gap-2 flex-1 min-w-0">
                    <div className="relative w-64 max-w-full">
                        <Search
                            size={14}
                            aria-hidden="true"
                            className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground"
                        />
                        <Input
                            aria-label="搜索审计日志"
                            value={keywordInput}
                            onChange={(e) => setKeywordInput(e.target.value)}
                            placeholder="搜索目标、详情、Trace ID..."
                            className="pl-8 h-8 text-sm"
                        />
                    </div>
                    <div className="relative w-44 max-w-full">
                        <User
                            size={14}
                            aria-hidden="true"
                            className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground"
                        />
                        <Input
                            aria-label="筛选操作人"
                            value={actorInput}
                            onChange={(e) => setActorInput(e.target.value)}
                            placeholder="操作人账号/姓名"
                            className="pl-8 h-8 text-sm"
                        />
                    </div>
                    <div className="w-56">
                        <SimpleSelect
                            value={eventFilter}
                            options={EVENT_FILTER_OPTIONS}
                            onChange={(val) => {
                                setEventFilter(val);
                                setPage(1);
                            }}
                        />
                    </div>
                    <div className="w-36">
                        <SimpleSelect
                            value={resultFilter}
                            options={RESULT_FILTER_OPTIONS}
                            onChange={(val) => {
                                setResultFilter(val as SecurityAuditResult | '');
                                setPage(1);
                            }}
                        />
                    </div>
                    <Input
                        type="datetime-local"
                        aria-label="开始时间"
                        title="开始时间"
                        value={startTime}
                        onChange={(e) => {
                            setStartTime(e.target.value);
                            setPage(1);
                        }}
                        className="h-8 w-44 text-xs"
                    />
                    <span className="text-xs text-muted-foreground" aria-hidden="true">至</span>
                    <Input
                        type="datetime-local"
                        aria-label="结束时间"
                        title="结束时间"
                        value={endTime}
                        onChange={(e) => {
                            setEndTime(e.target.value);
                            setPage(1);
                        }}
                        className="h-8 w-44 text-xs"
                    />
                    {hasActiveFilters ? (
                        <Button type="button" size="sm" variant="ghost" onClick={handleResetFilters}>
                            <RotateCcw size={14} className="mr-1" aria-hidden="true" />
                            重置筛选
                        </Button>
                    ) : null}
                </div>
                <div className="flex items-center gap-2 shrink-0">
                    <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={exporting}
                        onClick={() => { void handleExportCsv(); }}
                    >
                        <Download size={14} className="mr-1.5" aria-hidden="true" />
                        {exporting ? '导出中...' : '导出 CSV'}
                    </Button>
                    <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={logsQuery.isFetching}
                        onClick={() => void logsQuery.refetch()}
                    >
                        <RefreshCw
                            size={14}
                            className={`mr-1.5 ${logsQuery.isFetching ? 'animate-spin' : ''}`}
                            aria-hidden="true"
                        />
                        刷新
                    </Button>
                </div>
            </div>

            <div className="flex-1 min-h-0 flex flex-col">
                <DataList
                    rows={rows}
                    columns={columns}
                    rowKey={(row) => row.id}
                    ariaLabel="安全审计日志列表"
                    minWidth="860px"
                    state={
                        logsQuery.isLoading
                            ? 'loading'
                            : logsQuery.error
                                ? 'error'
                                : rows.length === 0
                                    ? 'empty'
                                    : 'ready'
                    }
                    errorMessage={logsQuery.error instanceof Error ? logsQuery.error.message : '加载安全审计日志失败'}
                    emptyTitle={hasActiveFilters ? '未找到匹配的审计日志' : '暂无安全审计记录'}
                    emptyDescription={
                        hasActiveFilters
                            ? '可尝试清空关键词或放宽事件、结果筛选条件。'
                            : '登录、改密、用户与数据源变更、写 SQL 与告警配置等操作将自动归档至此。'
                    }
                    errorAction={(
                        <Button type="button" size="sm" variant="outline" onClick={() => void logsQuery.refetch()}>
                            重试
                        </Button>
                    )}
                />
                <ListPagination
                    total={total}
                    currentPage={page}
                    pageSize={pageSize}
                    isFetching={logsQuery.isFetching}
                    onPageChange={setPage}
                    onPageSizeChange={(nextSize) => {
                        setPageSize(nextSize);
                        setPage(1);
                    }}
                    pageSizeOptions={[20, 30, 50, 100]}
                    ariaLabel="安全审计日志分页导航"
                />
            </div>

            <Dialog open={detailItem != null} onOpenChange={(open) => { if (!open) setDetailItem(null); }}>
                <DialogContent style={{ maxWidth: '580px' }}>
                    <DialogHeader>
                        <DialogTitle>安全审计详情</DialogTitle>
                        <DialogDescription>
                            记录编号 #{detailItem?.id ?? '--'} · {formatAuditTime(detailItem?.createdAt)}
                        </DialogDescription>
                    </DialogHeader>
                    {detailItem ? (
                        <div className="px-6 py-4 space-y-3 text-sm">
                            <div className="grid grid-cols-2 gap-3">
                                <div>
                                    <div className="text-xs text-muted-foreground mb-0.5">事件类型</div>
                                    <div className="font-medium text-foreground">
                                        {EVENT_LABELS[detailItem.event] ?? detailItem.event}
                                    </div>
                                    <div className="font-mono text-xs text-muted-foreground">{detailItem.event}</div>
                                </div>
                                <div>
                                    <div className="text-xs text-muted-foreground mb-0.5">执行结果</div>
                                    <div>
                                        <StatusPill tone={getResultBadge(detailItem.result).tone}>
                                            {getResultBadge(detailItem.result).label} ({detailItem.result})
                                        </StatusPill>
                                    </div>
                                </div>
                                <div>
                                    <div className="text-xs text-muted-foreground mb-0.5">操作人</div>
                                    <div className="text-foreground">
                                        {detailItem.actorUserId == null
                                            ? '匿名 / 系统'
                                            : `${detailItem.actorDisplayName || detailItem.actorUsername || '用户'} (#${detailItem.actorUserId}${detailItem.actorUsername ? ` / @${detailItem.actorUsername}` : ''})`}
                                    </div>
                                </div>
                                <div>
                                    <div className="text-xs text-muted-foreground mb-0.5">Trace ID</div>
                                    <div className="flex items-center gap-1.5 min-w-0">
                                        <code className="text-xs truncate">{detailItem.traceId || '--'}</code>
                                        {detailItem.traceId ? (
                                            <Button
                                                type="button"
                                                size="icon-xs"
                                                variant="ghost"
                                                aria-label="复制 Trace ID"
                                                onClick={() => void handleCopyText('Trace ID', detailItem.traceId!)}
                                            >
                                                <Copy size={12} />
                                            </Button>
                                        ) : null}
                                    </div>
                                </div>
                            </div>
                            <div>
                                <div className="text-xs text-muted-foreground mb-1">目标资源</div>
                                <div className="rounded-md border border-border bg-muted/40 px-3 py-2 font-mono text-xs break-all">
                                    {detailItem.target || '--'}
                                </div>
                            </div>
                            <div>
                                <div className="flex items-center justify-between mb-1">
                                    <span className="text-xs text-muted-foreground">事件详情</span>
                                    {detailItem.detail && detailItem.detail !== '-' ? (
                                        <Button
                                            type="button"
                                            size="sm"
                                            variant="ghost"
                                            className="h-6 px-2 text-xs"
                                            onClick={() => void handleCopyText('事件详情', detailItem.detail)}
                                        >
                                            <Copy size={12} className="mr-1" />
                                            复制详情
                                        </Button>
                                    ) : null}
                                </div>
                                <pre className="rounded-md border border-border bg-muted/40 p-3 font-mono text-xs whitespace-pre-wrap break-all max-h-56 overflow-auto">
                                    {detailItem.detail || '--'}
                                </pre>
                            </div>
                        </div>
                    ) : null}
                    <DialogFooter>
                        <Button type="button" variant="outline" onClick={() => setDetailItem(null)}>
                            关闭
                        </Button>
                    </DialogFooter>
                </DialogContent>
            </Dialog>
        </section>
    );
}
