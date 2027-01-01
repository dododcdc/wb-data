import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import {
    Check,
    ChevronDown,
    ChevronRight,
    Copy,
    Pencil,
    Plus,
    Power,
    ShieldAlert,
    ShieldCheck,
    Trash2,
} from 'lucide-react';

import {
    AUTH_PROVIDER_PROTOCOLS,
    AUTH_PROVIDER_PROTOCOL_META,
    createSystemAuthProvider,
    deleteSystemAuthProvider,
    getProtocolLabel,
    getSystemAuthProviders,
    updateSystemAuthProvider,
    updateSystemAuthSettings,
    type AuthProviderConfigItem,
    type AuthProviderConfigPayload,
    type AuthProviderProtocol,
} from '@/api/authProviders';
import { AuthProviderIcon } from '@/components/AuthProviderIcon';
import { SimpleSelect } from '@/components/SimpleSelect';
import { Button } from '@/components/ui/button';
import { ConfirmDialog } from '@/components/ui/confirm-dialog';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { DataList, type DataListColumn } from '@/components/ui/list/DataList';
import { RowActions, type RowActionItem } from '@/components/ui/list/RowActions';
import { StatusPill } from '@/components/ui/list/StatusPill';
import { useOperationFeedback } from '@/hooks/useOperationFeedback';
import { getErrorMessage } from '@/utils/error';

const PROVIDER_KEY_RE = /^[a-z0-9][a-z0-9_-]{1,31}$/;

const FEISHU_DOMAIN_OPTIONS = [
    { label: '中国大陆飞书（feishu.cn）', value: 'feishu' },
    { label: '海外版 Lark（larksuite.com）', value: 'lark' },
];

function buildDefaultCallbackUrl(providerKey: string): string {
    const cleanKey = providerKey.trim().toLowerCase() || 'oidc';
    const origin = typeof window !== 'undefined' && window.location?.origin
        ? window.location.origin
        : 'http://localhost:5173';
    return `${origin}/login/sso/callback/${cleanKey}`;
}

function suggestNextProviderKey(protocol: AuthProviderProtocol, existingRows: AuthProviderConfigItem[]): string {
    const base = AUTH_PROVIDER_PROTOCOL_META[protocol].defaultKey;
    const used = new Set(existingRows.map((row) => row.providerKey.toLowerCase()));
    if (!used.has(base)) {
        return base;
    }
    for (let i = 2; i < 100; i += 1) {
        const candidate = `${base}-${i}`;
        if (!used.has(candidate)) {
            return candidate;
        }
    }
    return `${base}-${Date.now().toString(36).slice(-4)}`;
}

interface ProviderFormState {
    protocol: AuthProviderProtocol;
    providerKey: string;
    displayName: string;
    enabled: boolean;
    sortOrder: string;
    clientId: string;
    clientSecret: string;
    redirectUri: string;
    autoLinkByUsername: boolean;
    autoCreateUser: boolean;
    feishuDomain: 'feishu' | 'lark';
    dingtalkCorpId: string;
    wecomAgentId: string;
    oidcIssuerUri: string;
    oidcAuthorizationUri: string;
    oidcTokenUri: string;
    oidcUserinfoUri: string;
    oidcJwksUri: string;
    oidcScopes: string;
    oidcUsernameClaim: string;
    oidcDisplayNameClaim: string;
    oidcEmailClaim: string;
}

function createInitialForm(
    protocol: AuthProviderProtocol,
    existingRows: AuthProviderConfigItem[] = [],
): ProviderFormState {
    const meta = AUTH_PROVIDER_PROTOCOL_META[protocol];
    const suggestedKey = suggestNextProviderKey(protocol, existingRows);
    return {
        protocol,
        providerKey: suggestedKey,
        displayName: meta.defaultDisplayName,
        enabled: true,
        sortOrder: String(meta.defaultSortOrder),
        clientId: '',
        clientSecret: '',
        redirectUri: buildDefaultCallbackUrl(suggestedKey),
        autoLinkByUsername: true,
        autoCreateUser: false,
        feishuDomain: 'feishu',
        dingtalkCorpId: '',
        wecomAgentId: '',
        oidcIssuerUri: '',
        oidcAuthorizationUri: '',
        oidcTokenUri: '',
        oidcUserinfoUri: '',
        oidcJwksUri: '',
        oidcScopes: 'openid profile email',
        oidcUsernameClaim: 'preferred_username',
        oidcDisplayNameClaim: 'name',
        oidcEmailClaim: 'email',
    };
}

function fromConfigItem(item: AuthProviderConfigItem): ProviderFormState {
    const cfg = item.config ?? {};
    return {
        protocol: item.protocol,
        providerKey: item.providerKey,
        displayName: item.displayName,
        enabled: item.enabled,
        sortOrder: String(item.sortOrder ?? 100),
        clientId: item.clientId ?? '',
        clientSecret: '',
        redirectUri: item.redirectUri || buildDefaultCallbackUrl(item.providerKey),
        autoLinkByUsername: item.autoLinkByUsername,
        autoCreateUser: item.autoCreateUser,
        feishuDomain: cfg.domain === 'lark' ? 'lark' : 'feishu',
        dingtalkCorpId: cfg.corpId ?? '',
        wecomAgentId: cfg.agentId ?? '',
        oidcIssuerUri: cfg.issuerUri ?? '',
        oidcAuthorizationUri: cfg.authorizationUri ?? '',
        oidcTokenUri: cfg.tokenUri ?? '',
        oidcUserinfoUri: cfg.userinfoUri ?? '',
        oidcJwksUri: cfg.jwksUri ?? '',
        oidcScopes: cfg.scopes || 'openid profile email',
        oidcUsernameClaim: cfg.usernameClaim || 'preferred_username',
        oidcDisplayNameClaim: cfg.displayNameClaim || 'name',
        oidcEmailClaim: cfg.emailClaim || 'email',
    };
}

function buildProtocolConfigMap(form: ProviderFormState): Record<string, string> {
    if (form.protocol === 'FEISHU') {
        return { domain: form.feishuDomain };
    }
    if (form.protocol === 'DINGTALK') {
        const corpId = form.dingtalkCorpId.trim();
        return corpId ? { corpId } : {};
    }
    if (form.protocol === 'WECOM') {
        const agentId = form.wecomAgentId.trim();
        return agentId ? { agentId } : {};
    }
    const map: Record<string, string> = {};
    if (form.oidcIssuerUri.trim()) map.issuerUri = form.oidcIssuerUri.trim();
    if (form.oidcAuthorizationUri.trim()) map.authorizationUri = form.oidcAuthorizationUri.trim();
    if (form.oidcTokenUri.trim()) map.tokenUri = form.oidcTokenUri.trim();
    if (form.oidcUserinfoUri.trim()) map.userinfoUri = form.oidcUserinfoUri.trim();
    if (form.oidcJwksUri.trim()) map.jwksUri = form.oidcJwksUri.trim();
    if (form.oidcScopes.trim()) map.scopes = form.oidcScopes.trim();
    if (form.oidcUsernameClaim.trim()) map.usernameClaim = form.oidcUsernameClaim.trim();
    if (form.oidcDisplayNameClaim.trim()) map.displayNameClaim = form.oidcDisplayNameClaim.trim();
    if (form.oidcEmailClaim.trim()) map.emailClaim = form.oidcEmailClaim.trim();
    return map;
}

export default function SystemAuthProviderPage() {
    const queryClient = useQueryClient();
    const { showSuccess, showError } = useOperationFeedback();

    const [dialogOpen, setDialogOpen] = useState(false);
    const [editing, setEditing] = useState<AuthProviderConfigItem | null>(null);
    const [form, setForm] = useState<ProviderFormState>(() => createInitialForm('FEISHU'));
    const [showAdvanced, setShowAdvanced] = useState(false);
    const [formError, setFormError] = useState('');
    const [copiedKey, setCopiedKey] = useState<string | null>(null);
    const [deleteTarget, setDeleteTarget] = useState<AuthProviderConfigItem | null>(null);
    const [confirmDisableLocal, setConfirmDisableLocal] = useState(false);

    const overviewQuery = useQuery({
        queryKey: ['system-auth-providers'],
        queryFn: () => getSystemAuthProviders(),
    });

    const overview = overviewQuery.data;
    const rows = overview?.providers ?? [];

    const invalidate = () => {
        void queryClient.invalidateQueries({ queryKey: ['system-auth-providers'] });
    };

    const saveMutation = useMutation({
        mutationFn: () => {
            const parsedOrder = Number.parseInt(form.sortOrder, 10);
            const payload: AuthProviderConfigPayload = {
                providerKey: form.providerKey.trim().toLowerCase(),
                protocol: form.protocol,
                displayName: form.displayName.trim() || AUTH_PROVIDER_PROTOCOL_META[form.protocol].defaultDisplayName,
                enabled: form.enabled,
                sortOrder: Number.isFinite(parsedOrder) ? parsedOrder : undefined,
                clientId: form.clientId.trim(),
                clientSecret: form.clientSecret.trim() || undefined,
                redirectUri: form.redirectUri.trim(),
                config: buildProtocolConfigMap(form),
                autoLinkByUsername: form.autoLinkByUsername,
                autoCreateUser: form.autoCreateUser,
            };
            if (editing) {
                return updateSystemAuthProvider(editing.id, payload);
            }
            return createSystemAuthProvider(payload);
        },
        onSuccess: () => {
            showSuccess(editing ? '登录方式已更新' : '登录方式已创建');
            setDialogOpen(false);
            invalidate();
        },
        onError: (cause) => {
            setFormError(getErrorMessage(cause, '保存登录方式失败'));
        },
    });

    const toggleProviderMutation = useMutation({
        mutationFn: (item: AuthProviderConfigItem) => {
            const payload: AuthProviderConfigPayload = {
                providerKey: item.providerKey,
                protocol: item.protocol,
                displayName: item.displayName,
                enabled: !item.enabled,
                sortOrder: item.sortOrder,
                clientId: item.clientId ?? '',
                redirectUri: item.redirectUri ?? '',
                config: item.config ?? {},
                autoLinkByUsername: item.autoLinkByUsername,
                autoCreateUser: item.autoCreateUser,
            };
            return updateSystemAuthProvider(item.id, payload);
        },
        onSuccess: (_res, item) => {
            showSuccess(item.enabled ? `已停用「${item.displayName}」` : `已启用「${item.displayName}」`);
            invalidate();
        },
        onError: (cause) => {
            showError(cause, '切换登录方式状态失败');
        },
    });

    const deleteMutation = useMutation({
        mutationFn: (id: number) => deleteSystemAuthProvider(id),
        onSuccess: () => {
            showSuccess('登录方式已删除');
            setDeleteTarget(null);
            invalidate();
        },
        onError: (cause) => {
            showError(cause, '删除登录方式失败');
            setDeleteTarget(null);
        },
    });

    const settingsMutation = useMutation({
        mutationFn: (allowLocalLogin: boolean) => updateSystemAuthSettings(allowLocalLogin),
        onSuccess: (_res, allowLocalLogin) => {
            showSuccess(allowLocalLogin ? '已开启本地账号密码登录' : '已关闭本地账号密码登录');
            setConfirmDisableLocal(false);
            invalidate();
        },
        onError: (cause) => {
            showError(cause, '更新本地登录策略失败');
            setConfirmDisableLocal(false);
        },
    });

    const copyText = async (text: string, marker: string) => {
        try {
            await navigator.clipboard.writeText(text);
            setCopiedKey(marker);
            window.setTimeout(() => {
                setCopiedKey((current) => (current === marker ? null : current));
            }, 1800);
        } catch {
            showError(new Error('浏览器未授予剪贴板权限，请手动选中复制'), '复制失败');
        }
    };

    const openCreate = (protocol: AuthProviderProtocol = 'FEISHU') => {
        setEditing(null);
        setForm(createInitialForm(protocol, rows));
        setShowAdvanced(false);
        setFormError('');
        setDialogOpen(true);
    };

    const openEdit = (item: AuthProviderConfigItem) => {
        setEditing(item);
        setForm(fromConfigItem(item));
        setShowAdvanced(false);
        setFormError('');
        setDialogOpen(true);
    };

    const handleProtocolSwitch = (nextProtocol: AuthProviderProtocol) => {
        if (editing) return;
        const prevMeta = AUTH_PROVIDER_PROTOCOL_META[form.protocol];
        const nextMeta = AUTH_PROVIDER_PROTOCOL_META[nextProtocol];
        const nextKey = suggestNextProviderKey(nextProtocol, rows);
        const shouldResetName = !form.displayName || form.displayName === prevMeta.defaultDisplayName;
        const shouldResetCallback = !form.redirectUri
            || form.redirectUri === buildDefaultCallbackUrl(form.providerKey);
        setForm((prev) => ({
            ...prev,
            protocol: nextProtocol,
            providerKey: nextKey,
            displayName: shouldResetName ? nextMeta.defaultDisplayName : prev.displayName,
            sortOrder: String(nextMeta.defaultSortOrder),
            redirectUri: shouldResetCallback ? buildDefaultCallbackUrl(nextKey) : prev.redirectUri,
        }));
        setFormError('');
    };

    const handleProviderKeyChange = (nextKey: string) => {
        const prevDefaultCallback = buildDefaultCallbackUrl(form.providerKey);
        setForm((prev) => ({
            ...prev,
            providerKey: nextKey,
            redirectUri: !prev.redirectUri || prev.redirectUri === prevDefaultCallback
                ? buildDefaultCallbackUrl(nextKey)
                : prev.redirectUri,
        }));
    };

    const handleSubmit = () => {
        const normalizedKey = form.providerKey.trim().toLowerCase();
        if (!editing && !PROVIDER_KEY_RE.test(normalizedKey)) {
            setFormError('唯一标识须为 2-32 位小写字母、数字、连字符或下划线，且以字母或数字开头');
            setShowAdvanced(true);
            return;
        }
        if (form.enabled) {
            if (form.protocol === 'OIDC' && !form.oidcIssuerUri.trim()) {
                setFormError('请填写 OIDC Issuer URI');
                return;
            }
            if (!form.clientId.trim()) {
                setFormError(form.protocol === 'WECOM'
                    ? '请填写企业 ID (Corp ID)'
                    : form.protocol === 'FEISHU'
                        ? '请填写飞书 App ID'
                        : form.protocol === 'DINGTALK'
                            ? '请填写钉钉 AppKey (Client ID)'
                            : '请填写 Client ID');
                return;
            }
            if (form.protocol === 'WECOM' && !form.wecomAgentId.trim()) {
                setFormError('请填写企业微信自建应用 AgentId');
                return;
            }
            const hasSecret = Boolean(form.clientSecret.trim()) || Boolean(editing?.hasClientSecret);
            if (form.protocol !== 'OIDC' && !hasSecret) {
                setFormError('请填写应用密钥 (Secret)');
                return;
            }
            if (!form.redirectUri.trim()) {
                setFormError('请填写回调地址 (Redirect URI)');
                setShowAdvanced(true);
                return;
            }
        }
        setFormError('');
        saveMutation.mutate();
    };

    const hasAnyEnabledExternal = rows.some((item) => item.enabled)
        || (overview?.envFallbackProviders.length ?? 0) > 0;
    const protocolMeta = AUTH_PROVIDER_PROTOCOL_META[form.protocol];

    const columns: DataListColumn<AuthProviderConfigItem>[] = [
        {
            key: 'protocol',
            header: '登录方式',
            width: 150,
            cell: (row) => (
                <div className="flex items-center gap-2 font-medium">
                    <AuthProviderIcon protocol={row.protocol} size={18} />
                    <span>{getProtocolLabel(row.protocol)}</span>
                </div>
            ),
        },
        {
            key: 'displayName',
            header: '按钮名称 / 标识',
            primary: true,
            width: '24%',
            cell: (row) => (
                <div className="space-y-0.5">
                    <div className="font-medium">{row.displayName}</div>
                    <div className="text-xs text-muted-foreground font-mono">{row.providerKey}</div>
                </div>
            ),
        },
        {
            key: 'credentials',
            header: '应用凭据与回调',
            width: '32%',
            cell: (row) => {
                const callbackUrl = row.redirectUri || buildDefaultCallbackUrl(row.providerKey);
                const copyId = `row-${row.id}`;
                return (
                    <div className="space-y-1 text-xs">
                        <div className="flex items-center gap-2 text-muted-foreground">
                            <span className="font-mono truncate max-w-[180px]" title={row.clientId ?? ''}>
                                {row.clientId || '未填写 ID'}
                            </span>
                            <StatusPill tone={row.hasClientSecret ? 'success' : 'neutral'} dot={false}>
                                {row.hasClientSecret ? '已配密钥' : '未配密钥'}
                            </StatusPill>
                        </div>
                        <div className="flex items-center gap-1.5 text-muted-foreground">
                            <span className="font-mono truncate max-w-[240px]" title={callbackUrl}>
                                {callbackUrl}
                            </span>
                            <button
                                type="button"
                                className="inline-flex items-center text-muted-foreground hover:text-foreground cursor-pointer"
                                title="复制回调地址"
                                aria-label={`复制 ${row.displayName} 回调地址`}
                                onClick={() => { void copyText(callbackUrl, copyId); }}
                            >
                                {copiedKey === copyId ? <Check size={13} /> : <Copy size={13} />}
                            </button>
                        </div>
                    </div>
                );
            },
        },
        {
            key: 'policy',
            header: '账号策略',
            width: 170,
            cell: (row) => (
                <div className="flex flex-wrap gap-1">
                    {row.autoLinkByUsername ? (
                        <StatusPill tone="info" dot={false}>自动绑定</StatusPill>
                    ) : null}
                    {row.autoCreateUser ? (
                        <StatusPill tone="warning" dot={false}>自动开通</StatusPill>
                    ) : (
                        <StatusPill tone="neutral" dot={false}>仅限已有用户</StatusPill>
                    )}
                </div>
            ),
        },
        {
            key: 'status',
            header: '状态',
            width: 96,
            cell: (row) => (
                <StatusPill tone={row.enabled ? 'success' : 'neutral'}>
                    {row.enabled ? '已启用' : '未启用'}
                </StatusPill>
            ),
        },
        {
            key: 'actions',
            header: '操作',
            align: 'right',
            width: 120,
            cell: (row) => {
                const items: RowActionItem[] = [
                    {
                        key: 'toggle',
                        label: row.enabled ? `停用${row.displayName}` : `启用${row.displayName}`,
                        icon: Power,
                        onClick: () => toggleProviderMutation.mutate(row),
                    },
                    {
                        key: 'edit',
                        label: `编辑${row.displayName}`,
                        icon: Pencil,
                        onClick: () => openEdit(row),
                    },
                    {
                        key: 'delete',
                        label: `删除${row.displayName}`,
                        icon: Trash2,
                        tone: 'danger',
                        onClick: () => setDeleteTarget(row),
                    },
                ];
                return <RowActions items={items} maxVisible={2} menuLabel={`${row.displayName}的更多操作`} />;
            },
        },
    ];

    return (
        <section className="parameter-page">
            <div className="parameter-toolbar">
                <div className="parameter-toolbar-filters">
                    <span className="text-sm text-muted-foreground">
                        全平台企业级登录配置：管理员配置一次公司应用凭证后，全公司成员即可在登录页扫码登录，无需逐个用户配置。
                    </span>
                </div>
                <div className="parameter-toolbar-actions">
                    <Button type="button" onClick={() => openCreate('FEISHU')}>
                        <Plus aria-hidden="true" />
                        新增登录方式
                    </Button>
                </div>
            </div>

            {overview ? (
                <div className="mb-4 rounded-lg border border-border bg-card px-4 py-3 flex flex-wrap items-center justify-between gap-3">
                    <div className="flex items-start gap-2.5">
                        {overview.effectiveLocalLogin ? (
                            <ShieldCheck className="mt-0.5 h-4 w-4 shrink-0 text-emerald-600" aria-hidden="true" />
                        ) : (
                            <ShieldAlert className="mt-0.5 h-4 w-4 shrink-0 text-amber-600" aria-hidden="true" />
                        )}
                        <div className="space-y-0.5">
                            <div className="flex flex-wrap items-center gap-2 text-sm font-medium">
                                <span>本地账号密码登录</span>
                                <StatusPill tone={overview.effectiveLocalLogin ? 'success' : 'warning'}>
                                    {overview.effectiveLocalLogin ? '已开启' : '已关闭（仅外部登录）'}
                                </StatusPill>
                                {overview.forceLocalLoginByEnv ? (
                                    <StatusPill tone="info" dot={false}>
                                        环境变量应急强制开启
                                    </StatusPill>
                                ) : null}
                            </div>
                            <p className="text-xs text-muted-foreground">
                                {overview.forceLocalLoginByEnv
                                    ? '当前已设置 WB_DATA_SSO_FORCE_LOCAL_LOGIN=true，无论下方开关如何，登录页都会保留本地账号密码登录。'
                                    : hasAnyEnabledExternal
                                        ? '已启用外部登录方式；关闭本地登录后，登录页将仅展示第三方登录按钮（紧急情况可通过 WB_DATA_SSO_FORCE_LOCAL_LOGIN=true 恢复）。'
                                        : '启用至少一个外部登录方式后，才可关闭本地账号密码登录，防止管理员被锁死。'}
                            </p>
                            {overview.envFallbackProviders.length > 0 ? (
                                <p className="text-xs text-muted-foreground">
                                    当前还通过环境变量启用了兜底认证源：
                                    {overview.envFallbackProviders.map((p) => `${p.displayName} (${p.id})`).join('、')}
                                </p>
                            ) : null}
                        </div>
                    </div>
                    <Button
                        type="button"
                        size="sm"
                        variant={overview.allowLocalLogin ? 'outline' : 'default'}
                        disabled={
                            settingsMutation.isPending
                            || (overview.allowLocalLogin && !hasAnyEnabledExternal)
                        }
                        onClick={() => {
                            if (overview.allowLocalLogin) {
                                setConfirmDisableLocal(true);
                            } else {
                                settingsMutation.mutate(true);
                            }
                        }}
                    >
                        {overview.allowLocalLogin ? '关闭本地登录' : '开启本地登录'}
                    </Button>
                </div>
            ) : null}

            <div className="parameter-table-panel">
                <DataList
                    rows={rows}
                    columns={columns}
                    rowKey={(row) => row.id}
                    ariaLabel="外部登录方式列表"
                    minWidth="860px"
                    state={
                        overviewQuery.isLoading
                            ? 'loading'
                            : overviewQuery.error
                                ? 'error'
                                : rows.length === 0
                                    ? 'empty'
                                    : 'ready'
                    }
                    errorMessage={overviewQuery.error instanceof Error ? overviewQuery.error.message : ''}
                    emptyTitle="尚未配置第三方登录方式"
                    emptyDescription="管理员只需为公司接入一次应用凭证，全员即可在登录页扫码登录。"
                    emptyAction={(
                        <div className="flex flex-wrap items-center justify-center gap-2 pt-1">
                            {AUTH_PROVIDER_PROTOCOLS.map((protocol) => (
                                <Button
                                    key={protocol}
                                    type="button"
                                    size="sm"
                                    variant="outline"
                                    onClick={() => openCreate(protocol)}
                                >
                                    <AuthProviderIcon protocol={protocol} size={15} />
                                    配置{AUTH_PROVIDER_PROTOCOL_META[protocol].label}
                                </Button>
                            ))}
                        </div>
                    )}
                    errorAction={(
                        <Button type="button" size="sm" variant="outline" onClick={() => void overviewQuery.refetch()}>
                            重试
                        </Button>
                    )}
                />
            </div>

            <Dialog open={dialogOpen} onOpenChange={setDialogOpen}>
                <DialogContent style={{ maxWidth: '520px' }}>
                    <DialogHeader>
                        <DialogTitle>
                            {editing
                                ? (form.protocol === 'OIDC' ? '编辑标准 OIDC 登录' : `编辑${protocolMeta.label}登录`)
                                : (form.protocol === 'OIDC' ? '配置标准 OIDC 登录' : `配置${protocolMeta.label}登录`)}
                        </DialogTitle>
                        <DialogDescription>
                            {form.protocol === 'OIDC'
                                ? '企业级统一配置：填写贵公司身份提供商（如 Keycloak / Authing / Okta / Azure AD）的 OIDC 应用凭证，配置一次后全公司员工即可单点登录。'
                                : form.protocol === 'WECOM'
                                    ? '企业级统一配置：填写贵公司在企业微信管理后台创建的自建应用凭证，配置一次后全公司员工即可扫码登录。'
                                    : `企业级统一配置：填写贵公司在${protocolMeta.label}开放平台创建的应用凭证，配置一次后全公司员工即可扫码登录。`}
                        </DialogDescription>
                    </DialogHeader>

                    <div className="px-6 py-4 space-y-4 max-h-[68vh] overflow-y-auto">
                        {!editing ? (
                            <div className="grid grid-cols-2 sm:grid-cols-4 gap-2">
                                {AUTH_PROVIDER_PROTOCOLS.map((protocol) => {
                                    const meta = AUTH_PROVIDER_PROTOCOL_META[protocol];
                                    const selected = form.protocol === protocol;
                                    return (
                                        <button
                                            key={protocol}
                                            type="button"
                                            onClick={() => handleProtocolSwitch(protocol)}
                                            className={`flex items-center justify-center gap-1.5 rounded-md border px-3 py-2 text-xs font-medium transition-colors cursor-pointer ${
                                                selected
                                                    ? 'border-primary bg-primary/10 text-foreground'
                                                    : 'border-border bg-background text-muted-foreground hover:text-foreground hover:bg-muted/40'
                                            }`}
                                        >
                                            <AuthProviderIcon protocol={protocol} size={15} />
                                            <span>{meta.shortLabel}</span>
                                        </button>
                                    );
                                })}
                            </div>
                        ) : null}

                        {form.protocol === 'OIDC' ? (
                            <label className="block space-y-1 text-sm">
                                <span className="font-medium">Issuer URI</span>
                                <Input
                                    aria-label="OIDC Issuer URI"
                                    value={form.oidcIssuerUri}
                                    placeholder="例如 https://idp.example.com/realms/corp"
                                    onChange={(e) => setForm((prev) => ({ ...prev, oidcIssuerUri: e.target.value }))}
                                />
                            </label>
                        ) : null}

                        <label className="block space-y-1 text-sm">
                            <span className="font-medium">
                                {form.protocol === 'WECOM'
                                    ? '企业 ID (Corp ID)'
                                    : form.protocol === 'FEISHU'
                                        ? 'App ID'
                                        : form.protocol === 'DINGTALK'
                                            ? 'AppKey (Client ID)'
                                            : 'Client ID'}
                            </span>
                            <Input
                                aria-label="Client ID"
                                value={form.clientId}
                                placeholder={
                                    form.protocol === 'WECOM'
                                        ? '例如 ww1234567890abcdef'
                                        : form.protocol === 'FEISHU'
                                            ? '例如 cli_a1b2c3d4e5f6'
                                            : form.protocol === 'DINGTALK'
                                                ? '例如 dingxxxxxxxxxxxx'
                                                : '填入 OIDC Client ID'
                                }
                                onChange={(e) => setForm((prev) => ({ ...prev, clientId: e.target.value }))}
                            />
                        </label>

                        {form.protocol === 'WECOM' ? (
                            <label className="block space-y-1 text-sm">
                                <span className="font-medium">自建应用 AgentId</span>
                                <Input
                                    aria-label="企业微信 AgentId"
                                    value={form.wecomAgentId}
                                    placeholder="例如 1000002"
                                    onChange={(e) => setForm((prev) => ({ ...prev, wecomAgentId: e.target.value }))}
                                />
                            </label>
                        ) : null}

                        <label className="block space-y-1 text-sm">
                            <span className="font-medium">
                                {form.protocol === 'WECOM'
                                    ? '应用 Secret'
                                    : form.protocol === 'FEISHU'
                                        ? 'App Secret'
                                        : form.protocol === 'DINGTALK'
                                            ? 'AppSecret (Client Secret)'
                                            : 'Client Secret'}
                            </span>
                            <Input
                                aria-label="Client Secret"
                                type="password"
                                autoComplete="new-password"
                                value={form.clientSecret}
                                placeholder={
                                    editing?.hasClientSecret
                                        ? '已加密保存，留空保持不变'
                                        : form.protocol === 'OIDC'
                                            ? '机密客户端必填，公开 PKCE 客户端可留空'
                                            : '填入应用密钥（AES-256-GCM 加密存储）'
                                }
                                onChange={(e) => setForm((prev) => ({ ...prev, clientSecret: e.target.value }))}
                            />
                        </label>

                        <div className="rounded-md border border-border bg-muted/30 px-3 py-2.5 space-y-1.5">
                            <div className="flex items-center justify-between gap-2">
                                <span className="text-xs font-medium text-foreground">
                                    {form.protocol === 'OIDC'
                                        ? '回调地址（复制到身份提供商后台）'
                                        : form.protocol === 'WECOM'
                                            ? '回调地址（配置到企业微信管理后台）'
                                            : `回调地址（复制到${protocolMeta.label}开放平台）`}
                                </span>
                                <Button
                                    type="button"
                                    size="sm"
                                    variant="outline"
                                    className="h-6 px-2 text-xs"
                                    onClick={() => { void copyText(form.redirectUri, 'dialog-callback'); }}
                                >
                                    {copiedKey === 'dialog-callback' ? <Check size={12} /> : <Copy size={12} />}
                                    {copiedKey === 'dialog-callback' ? '已复制' : '复制'}
                                </Button>
                            </div>
                            <div className="font-mono text-xs text-muted-foreground break-all select-all">
                                {form.redirectUri}
                            </div>
                            <p className="text-xs text-muted-foreground leading-relaxed">
                                {protocolMeta.setupHint}
                            </p>
                        </div>

                        <label className="flex items-center gap-2 text-sm font-medium">
                            <input
                                type="checkbox"
                                checked={form.enabled}
                                onChange={(e) => setForm((prev) => ({ ...prev, enabled: e.target.checked }))}
                            />
                            <span>保存后立即启用（在登录页展示）</span>
                        </label>

                        <div className="border-t border-border pt-3">
                            <button
                                type="button"
                                className="inline-flex items-center gap-1 text-xs font-medium text-muted-foreground hover:text-foreground cursor-pointer"
                                onClick={() => setShowAdvanced((prev) => !prev)}
                            >
                                {showAdvanced ? <ChevronDown size={14} /> : <ChevronRight size={14} />}
                                <span>高级设置（按钮文案、自动建号、自定义回调等）</span>
                            </button>

                            {showAdvanced ? (
                                <div className="mt-3 space-y-3 rounded-md border border-border bg-muted/20 p-3">
                                    <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
                                        <label className="block space-y-1 text-xs">
                                            <span className="font-medium">登录页按钮文案</span>
                                            <Input
                                                aria-label="展示名称"
                                                value={form.displayName}
                                                placeholder={protocolMeta.defaultDisplayName}
                                                onChange={(e) => setForm((prev) => ({ ...prev, displayName: e.target.value }))}
                                            />
                                        </label>
                                        <label className="block space-y-1 text-xs">
                                            <span className="font-medium">唯一标识 (Provider Key)</span>
                                            <Input
                                                aria-label="认证源标识"
                                                value={form.providerKey}
                                                disabled={Boolean(editing)}
                                                placeholder={protocolMeta.defaultKey}
                                                onChange={(e) => handleProviderKeyChange(e.target.value)}
                                            />
                                        </label>
                                    </div>

                                    {form.protocol === 'FEISHU' ? (
                                        <div className="block space-y-1 text-xs">
                                            <span className="font-medium">服务区域</span>
                                            <SimpleSelect
                                                ariaLabel="飞书服务区域"
                                                options={FEISHU_DOMAIN_OPTIONS}
                                                value={form.feishuDomain}
                                                className="bg-background text-xs h-9"
                                                onChange={(val) => setForm((prev) => ({
                                                    ...prev,
                                                    feishuDomain: val === 'lark' ? 'lark' : 'feishu',
                                                }))}
                                            />
                                        </div>
                                    ) : null}

                                    {form.protocol === 'DINGTALK' ? (
                                        <label className="block space-y-1 text-xs">
                                            <span className="font-medium">限制企业 Corp ID（可选）</span>
                                            <Input
                                                aria-label="钉钉 Corp ID"
                                                value={form.dingtalkCorpId}
                                                placeholder="留空不限制组织；填写后仅允许该企业成员登录"
                                                onChange={(e) => setForm((prev) => ({ ...prev, dingtalkCorpId: e.target.value }))}
                                            />
                                        </label>
                                    ) : null}

                                    <div className="space-y-1.5 text-xs">
                                        <label className="flex items-center gap-2">
                                            <input
                                                type="checkbox"
                                                checked={form.autoLinkByUsername}
                                                onChange={(e) => setForm((prev) => ({ ...prev, autoLinkByUsername: e.target.checked }))}
                                            />
                                            <span>首次扫码时按用户名自动绑定已有本地账号</span>
                                        </label>
                                        <label className="flex items-center gap-2">
                                            <input
                                                type="checkbox"
                                                checked={form.autoCreateUser}
                                                onChange={(e) => setForm((prev) => ({ ...prev, autoCreateUser: e.target.checked }))}
                                            />
                                            <span>未命中本地账号时自动创建普通用户（免管理员预建号）</span>
                                        </label>
                                    </div>

                                    <div className="grid grid-cols-1 sm:grid-cols-3 gap-2.5">
                                        <label className="block space-y-1 text-xs sm:col-span-2">
                                            <span className="font-medium">自定义回调地址 (Redirect URI)</span>
                                            <Input
                                                aria-label="回调地址"
                                                value={form.redirectUri}
                                                onChange={(e) => setForm((prev) => ({ ...prev, redirectUri: e.target.value }))}
                                            />
                                        </label>
                                        <label className="block space-y-1 text-xs">
                                            <span className="font-medium">按钮排序</span>
                                            <Input
                                                aria-label="展示排序"
                                                type="number"
                                                value={form.sortOrder}
                                                onChange={(e) => setForm((prev) => ({ ...prev, sortOrder: e.target.value }))}
                                            />
                                        </label>
                                    </div>

                                    {form.protocol === 'OIDC' ? (
                                        <div className="space-y-2 border-t border-border pt-2.5">
                                            <div className="text-xs font-medium text-muted-foreground">OIDC 端点与 Claim 覆写（留空自动发现）</div>
                                            <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                                                <label className="block space-y-1 text-xs">
                                                    <span>Scopes</span>
                                                    <Input
                                                        value={form.oidcScopes}
                                                        onChange={(e) => setForm((prev) => ({ ...prev, oidcScopes: e.target.value }))}
                                                    />
                                                </label>
                                                <label className="block space-y-1 text-xs">
                                                    <span>Username Claim</span>
                                                    <Input
                                                        value={form.oidcUsernameClaim}
                                                        onChange={(e) => setForm((prev) => ({ ...prev, oidcUsernameClaim: e.target.value }))}
                                                    />
                                                </label>
                                                <label className="block space-y-1 text-xs">
                                                    <span>DisplayName Claim</span>
                                                    <Input
                                                        value={form.oidcDisplayNameClaim}
                                                        onChange={(e) => setForm((prev) => ({ ...prev, oidcDisplayNameClaim: e.target.value }))}
                                                    />
                                                </label>
                                                <label className="block space-y-1 text-xs">
                                                    <span>Email Claim</span>
                                                    <Input
                                                        value={form.oidcEmailClaim}
                                                        onChange={(e) => setForm((prev) => ({ ...prev, oidcEmailClaim: e.target.value }))}
                                                    />
                                                </label>
                                            </div>
                                            <Input
                                                aria-label="Authorization Endpoint"
                                                value={form.oidcAuthorizationUri}
                                                placeholder="Authorization Endpoint（可选）"
                                                onChange={(e) => setForm((prev) => ({ ...prev, oidcAuthorizationUri: e.target.value }))}
                                            />
                                            <Input
                                                aria-label="Token Endpoint"
                                                value={form.oidcTokenUri}
                                                placeholder="Token Endpoint（可选）"
                                                onChange={(e) => setForm((prev) => ({ ...prev, oidcTokenUri: e.target.value }))}
                                            />
                                            <Input
                                                aria-label="UserInfo Endpoint"
                                                value={form.oidcUserinfoUri}
                                                placeholder="UserInfo Endpoint（可选）"
                                                onChange={(e) => setForm((prev) => ({ ...prev, oidcUserinfoUri: e.target.value }))}
                                            />
                                            <Input
                                                aria-label="JWKS URI"
                                                value={form.oidcJwksUri}
                                                placeholder="JWKS URI（可选）"
                                                onChange={(e) => setForm((prev) => ({ ...prev, oidcJwksUri: e.target.value }))}
                                            />
                                        </div>
                                    ) : null}
                                </div>
                            ) : null}
                        </div>

                        {formError ? <p className="text-xs text-destructive" role="alert">{formError}</p> : null}
                    </div>

                    <DialogFooter>
                        <Button type="button" variant="outline" onClick={() => setDialogOpen(false)}>取消</Button>
                        <Button type="button" disabled={saveMutation.isPending} onClick={handleSubmit}>
                            {saveMutation.isPending ? '保存中…' : '保存'}
                        </Button>
                    </DialogFooter>
                </DialogContent>
            </Dialog>

            <ConfirmDialog
                open={deleteTarget != null}
                onOpenChange={(open) => {
                    if (!open) setDeleteTarget(null);
                }}
                title="删除外部登录方式"
                description={`确认删除「${deleteTarget?.displayName ?? ''} (${deleteTarget?.providerKey ?? ''})」？删除后登录页将不再展示该入口，已绑定的历史用户身份记录会保留在数据库中。`}
                confirmText="确认删除"
                variant="destructive"
                icon="error"
                isLoading={deleteMutation.isPending}
                onConfirm={async () => {
                    if (deleteTarget) await deleteMutation.mutateAsync(deleteTarget.id);
                }}
            />

            <ConfirmDialog
                open={confirmDisableLocal}
                onOpenChange={setConfirmDisableLocal}
                title="关闭本地账号密码登录"
                description="关闭后，所有用户（包括系统管理员）都将通过已启用的第三方登录进入平台。请先确认至少一个第三方登录已实测可用；如不慎锁死，可通过环境变量 WB_DATA_SSO_FORCE_LOCAL_LOGIN=true 重启恢复。"
                confirmText="确认关闭"
                variant="warning"
                icon="warning"
                isLoading={settingsMutation.isPending}
                onConfirm={async () => {
                    await settingsMutation.mutateAsync(false);
                }}
            />
        </section>
    );
}
