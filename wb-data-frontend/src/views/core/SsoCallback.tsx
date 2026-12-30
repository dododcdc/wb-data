import { useEffect, useRef, useState } from 'react';
import { useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { ArrowLeft, Loader2 } from 'lucide-react';

import { completeSsoLogin } from '@/api/auth';
import type { SsoCallbackResponse } from '@/types/auth';
import { useAuthStore } from '@/utils/auth';
import { getErrorMessage } from '@/utils/error';
import './RouteState.css';

export const SSO_PENDING_PROVIDER_KEY = 'wb_sso_pending_provider';

function sanitizeReturnPath(raw: string | null | undefined): string {
    if (!raw || !raw.startsWith('/') || raw.startsWith('//') || raw.startsWith('/login')) {
        return '/';
    }
    return raw;
}

export default function SsoCallback() {
    const navigate = useNavigate();
    const { providerId: pathProviderId } = useParams<{ providerId?: string }>();
    const [searchParams] = useSearchParams();
    const [errorMessage, setErrorMessage] = useState<string | null>(null);
    const exchangeRef = useRef<{ key: string; promise: Promise<SsoCallbackResponse> } | null>(null);

    const code = searchParams.get('code')?.trim() ?? '';
    const state = searchParams.get('state')?.trim() ?? '';
    const idpError = searchParams.get('error')?.trim() ?? '';
    const idpErrorDesc = searchParams.get('error_description')?.trim() ?? '';
    const queryProvider = searchParams.get('provider')?.trim() ?? '';

    useEffect(() => {
        if (idpError) {
            const detail = idpErrorDesc ? `（${idpErrorDesc}）` : '';
            setErrorMessage(`外部身份认证未完成：${idpError}${detail}`);
            return;
        }
        if (!code || !state) {
            setErrorMessage('单点登录回调缺少授权码或状态参数，请重新发起登录。');
            return;
        }

        const storedProvider = typeof window !== 'undefined'
            ? window.sessionStorage.getItem(SSO_PENDING_PROVIDER_KEY)
            : null;
        const providerId = pathProviderId || queryProvider || storedProvider || 'oidc';
        const exchangeKey = `${providerId}:${code}:${state}`;
        let exchangePromise = exchangeRef.current?.key === exchangeKey
            ? exchangeRef.current.promise
            : null;
        if (!exchangePromise) {
            exchangePromise = completeSsoLogin(providerId, code, state);
            exchangeRef.current = { key: exchangeKey, promise: exchangePromise };
        }

        let cancelled = false;
        void exchangePromise
            .then((res) => {
                if (typeof window !== 'undefined') {
                    window.sessionStorage.removeItem(SSO_PENDING_PROVIDER_KEY);
                }
                if (!cancelled) {
                    useAuthStore.getState().setToken(res.login.accessToken);
                    useAuthStore.getState().setUserInfo(res.login.user);
                    navigate(sanitizeReturnPath(res.returnTo), { replace: true });
                }
            })
            .catch((error: unknown) => {
                if (typeof window !== 'undefined') {
                    window.sessionStorage.removeItem(SSO_PENDING_PROVIDER_KEY);
                }
                if (!cancelled) {
                    setErrorMessage(getErrorMessage(error, '企业单点登录校验失败，请重新尝试或联系系统管理员。'));
                }
            });

        return () => {
            cancelled = true;
        };
    }, [code, idpError, idpErrorDesc, navigate, pathProviderId, queryProvider, state]);

    if (errorMessage) {
        return (
            <div className="route-error-screen" role="alert">
                <section className="route-state-card route-state-card-error animate-enter">
                    <div className="route-state-code">SSO</div>
                    <div className="route-state-copy">
                        <span className="route-state-kicker">Single Sign-On</span>
                        <h1>企业单点登录失败</h1>
                        <p>{errorMessage}</p>
                    </div>
                    <div className="route-state-actions">
                        <button
                            type="button"
                            className="route-state-primary"
                            onClick={() => navigate('/login', { replace: true })}
                        >
                            <ArrowLeft size={16} aria-hidden="true" />
                            返回登录页
                        </button>
                    </div>
                </section>
            </div>
        );
    }

    return (
        <div className="route-error-screen" role="status">
            <section className="route-state-card animate-enter">
                <div className="route-state-code">
                    <Loader2 size={24} className="animate-spin" aria-hidden="true" />
                </div>
                <div className="route-state-copy">
                    <span className="route-state-kicker">Single Sign-On</span>
                    <h1>正在完成企业单点登录</h1>
                    <p>正在校验身份凭据并进入工作区，请稍候...</p>
                </div>
            </section>
        </div>
    );
}
