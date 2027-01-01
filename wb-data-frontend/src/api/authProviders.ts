import request from '@/utils/request';
import type { ExternalAuthProviderInfo } from '@/types/auth';

export type AuthProviderProtocol = 'FEISHU' | 'DINGTALK' | 'WECOM' | 'OIDC';

export interface AuthProviderProtocolMeta {
    protocol: AuthProviderProtocol;
    label: string;
    shortLabel: string;
    defaultKey: string;
    defaultDisplayName: string;
    defaultSortOrder: number;
    summary: string;
    setupHint: string;
}

export const AUTH_PROVIDER_PROTOCOLS: AuthProviderProtocol[] = [
    'FEISHU',
    'DINGTALK',
    'WECOM',
    'OIDC',
];

export const AUTH_PROVIDER_PROTOCOL_META: Record<AuthProviderProtocol, AuthProviderProtocolMeta> = {
    FEISHU: {
        protocol: 'FEISHU',
        label: '飞书',
        shortLabel: '飞书',
        defaultKey: 'feishu',
        defaultDisplayName: '使用飞书登录',
        defaultSortOrder: 10,
        summary: '飞书 / Lark 网页扫码授权（OAuth2 + PKCE）',
        setupHint: '在飞书开放平台「安全设置 → 重定向 URL」中填入下方回调地址，并开通获取用户基本信息权限。',
    },
    DINGTALK: {
        protocol: 'DINGTALK',
        label: '钉钉',
        shortLabel: '钉钉',
        defaultKey: 'dingtalk',
        defaultDisplayName: '使用钉钉登录',
        defaultSortOrder: 20,
        summary: '钉钉新版网页扫码授权（login.dingtalk.com）',
        setupHint: '在钉钉开放平台「应用开发 → 分享与登录 → 回调域名」填入下方回调地址；填写 Corp ID 可限制仅本企业成员登录。',
    },
    WECOM: {
        protocol: 'WECOM',
        label: '企业微信',
        shortLabel: '企业微信',
        defaultKey: 'wecom',
        defaultDisplayName: '使用企业微信登录',
        defaultSortOrder: 30,
        summary: '企业微信自建应用扫码登录（仅允许本企业成员）',
        setupHint: '在企业微信管理后台自建应用的「企业微信授权登录 → Web 网页」中配置回调域名，并按企微要求完成域名归属校验（DNS TXT 或校验文件）。',
    },
    OIDC: {
        protocol: 'OIDC',
        label: '标准 OIDC',
        shortLabel: 'OIDC',
        defaultKey: 'oidc',
        defaultDisplayName: '企业单点登录 (OIDC)',
        defaultSortOrder: 40,
        summary: '标准 OpenID Connect（Keycloak / Authing / Okta / Azure AD / GitLab）',
        setupHint: '填写 Issuer URI 后自动通过 /.well-known/openid-configuration 发现端点与 JWKS 公钥集，也可按需显式覆写端点。',
    },
};

export function getProtocolLabel(protocol: string): string {
    const upper = protocol?.toUpperCase() as AuthProviderProtocol;
    return AUTH_PROVIDER_PROTOCOL_META[upper]?.label ?? protocol;
}

export interface AuthProviderConfigItem {
    id: number;
    providerKey: string;
    protocol: AuthProviderProtocol;
    displayName: string;
    enabled: boolean;
    sortOrder: number;
    clientId: string | null;
    hasClientSecret: boolean;
    redirectUri: string | null;
    config: Record<string, string>;
    autoLinkByUsername: boolean;
    autoCreateUser: boolean;
    updatedAt: string | null;
}

export interface SystemAuthProvidersResponse {
    allowLocalLogin: boolean;
    forceLocalLoginByEnv: boolean;
    effectiveLocalLogin: boolean;
    envFallbackProviders: ExternalAuthProviderInfo[];
    providers: AuthProviderConfigItem[];
}

export interface AuthProviderConfigPayload {
    providerKey?: string;
    protocol: AuthProviderProtocol;
    displayName: string;
    enabled: boolean;
    sortOrder?: number;
    clientId?: string;
    clientSecret?: string;
    redirectUri?: string;
    config?: Record<string, string>;
    autoLinkByUsername: boolean;
    autoCreateUser: boolean;
}

export const getSystemAuthProviders = () => {
    return request.get<unknown, SystemAuthProvidersResponse>('/api/v1/system/auth-providers');
};

export const createSystemAuthProvider = (payload: AuthProviderConfigPayload) => {
    return request.post<unknown, AuthProviderConfigItem>('/api/v1/system/auth-providers', payload);
};

export const updateSystemAuthProvider = (id: number, payload: AuthProviderConfigPayload) => {
    return request.put<unknown, AuthProviderConfigItem>(`/api/v1/system/auth-providers/${id}`, payload);
};

export const deleteSystemAuthProvider = (id: number) => {
    return request.delete<unknown, void>(`/api/v1/system/auth-providers/${id}`);
};

export const updateSystemAuthSettings = (allowLocalLogin: boolean) => {
    return request.put<unknown, SystemAuthProvidersResponse>('/api/v1/system/auth-providers/settings', {
        allowLocalLogin,
    });
};
