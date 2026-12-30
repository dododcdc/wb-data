import request from '@/utils/request';
import type {
    AuthContextResponse,
    AuthProvidersResponse,
    ChangePasswordRequest,
    LoginRequest,
    LoginResponse,
    SsoAuthorizeResponse,
    SsoCallbackResponse,
} from '@/types/auth';

export const login = (data: LoginRequest) => {
    return request.post<unknown, LoginResponse>('/api/v1/auth/login', data);
};

export const getAuthProviders = () => {
    return request.get<unknown, AuthProvidersResponse>('/api/v1/auth/providers');
};

export const startSsoLogin = (providerId: string, returnTo?: string) => {
    return request.post<unknown, SsoAuthorizeResponse>(
        `/api/v1/auth/sso/${encodeURIComponent(providerId)}/authorize`,
        returnTo ? { returnTo } : {},
        { withCredentials: true },
    );
};

export const completeSsoLogin = (providerId: string, code: string, state: string) => {
    return request.post<unknown, SsoCallbackResponse>(
        `/api/v1/auth/sso/${encodeURIComponent(providerId)}/callback`,
        { code, state },
        { withCredentials: true },
    );
};

export const logout = () => {
    return request.post<unknown, void>('/api/v1/auth/logout');
};

export const changePassword = (data: ChangePasswordRequest) => {
    return request.post<unknown, LoginResponse>('/api/v1/auth/change-password', data);
};

export const getAuthContext = (groupId?: number, signal?: AbortSignal) => {
    return request.get<unknown, AuthContextResponse>('/api/v1/auth/context', {
        params: groupId != null ? { groupId } : undefined,
        signal,
    });
};

export const selectGroupContext = (groupId: number) => {
    return request.post<unknown, AuthContextResponse>('/api/v1/auth/context', undefined, {
        params: { groupId },
    });
};
