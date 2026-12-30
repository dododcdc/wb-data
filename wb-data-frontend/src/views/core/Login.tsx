import { useEffect, useMemo, useRef, useState } from 'react';
import { AxiosError } from 'axios';
import { useLocation, useNavigate } from 'react-router-dom';
import { useForm } from 'react-hook-form';
import { z } from 'zod';
import { zodResolver } from '@hookform/resolvers/zod';
import {
    ArrowRight,
    Eye,
    EyeOff,
    KeyRound,
    Loader2,
    Pause,
    Play,
} from 'lucide-react';

import { getAuthProviders, login, startSsoLogin } from '@/api/auth';
import { BrandLogo } from '@/components/BrandLogo';
import type { ExternalAuthProviderInfo } from '@/types/auth';
import { useAuthStore } from '@/utils/auth';
import { getErrorMessage } from '@/utils/error';
import { LoginAsciiBackdrop } from './LoginAsciiBackdrop';
import { SSO_PENDING_PROVIDER_KEY } from './SsoCallback';
import './Login.css';

const loginSchema = z.object({
    username: z
        .string({ error: '请输入用户名' })
        .min(1, '请输入用户名')
        .max(64, '用户名不能超过 64 个字符')
        .refine((value) => value.trim().length > 0, '请输入用户名'),
    password: z
        .string({ error: '请输入密码' })
        .min(1, '请输入密码')
        .refine((value) => value.trim().length > 0, '请输入密码'),
});

type LoginFormValues = z.infer<typeof loginSchema>;

interface LoginServerError {
    kind: 'credentials' | 'service';
    message: string;
    retryable: boolean;
}

const CREDENTIAL_ERROR_RE = /用户名或密码|密码错误|账号或密码/;
const RETRYABLE_ERROR_RE = /稍后重试|网络|超时|timeout|繁忙|暂时不可用/i;

function classifyLoginError(error: unknown): LoginServerError {
    if (error instanceof AxiosError) {
        const status = error.response?.status;
        if (status === 401) {
            const rawMessage = getErrorMessage(error, '用户名或密码错误');
            const message = rawMessage === '登录已过期，请重新登录' ? '用户名或密码错误' : rawMessage;
            return { kind: 'credentials', message, retryable: false };
        }
        const message = getErrorMessage(error, '登录失败，请稍后重试');
        const retryable =
            status === undefined
            || status >= 500
            || status === 429
            || error.code === 'ECONNABORTED'
            || RETRYABLE_ERROR_RE.test(message);
        return { kind: 'service', message, retryable };
    }

    const message = getErrorMessage(error, '登录失败，请稍后重试');
    if (CREDENTIAL_ERROR_RE.test(message)) {
        return { kind: 'credentials', message, retryable: false };
    }
    return { kind: 'service', message, retryable: RETRYABLE_ERROR_RE.test(message) };
}

const REDUCED_MOTION_QUERY = '(prefers-reduced-motion: reduce)';

function prefersReducedMotion(): boolean {
    return typeof window !== 'undefined'
        && typeof window.matchMedia === 'function'
        && window.matchMedia(REDUCED_MOTION_QUERY).matches;
}

export default function Login() {
    const navigate = useNavigate();
    const location = useLocation();
    const token = useAuthStore((s) => s.token);
    const [showPassword, setShowPassword] = useState(false);
    const [serverError, setServerError] = useState<LoginServerError | null>(null);
    const [errorSeq, setErrorSeq] = useState(0);
    const [isPasswordShaking, setIsPasswordShaking] = useState(false);
    const shakeRafRef = useRef<number | null>(null);
    const [isVisualPaused, setIsVisualPaused] = useState(prefersReducedMotion);
    const [localLoginEnabled, setLocalLoginEnabled] = useState(true);
    const [ssoProviders, setSsoProviders] = useState<ExternalAuthProviderInfo[]>([]);
    const [ssoPendingId, setSsoPendingId] = useState<string | null>(null);

    useEffect(() => {
        let cancelled = false;
        void getAuthProviders()
            .then((res) => {
                if (cancelled || !res) return;
                const enabledProviders = Array.isArray(res.providers) ? res.providers : [];
                setSsoProviders(enabledProviders);
                setLocalLoginEnabled(res.localLoginEnabled || enabledProviders.length === 0);
            })
            .catch(() => {
                // 发现接口不可达时保持默认本地登录表单，不阻塞管理员兜底登录
            });
        return () => {
            cancelled = true;
        };
    }, []);

    useEffect(() => {
        return () => {
            if (shakeRafRef.current !== null && typeof window !== 'undefined') {
                window.cancelAnimationFrame(shakeRafRef.current);
            }
        };
    }, []);

    useEffect(() => {
        if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return;
        const mql = window.matchMedia(REDUCED_MOTION_QUERY);
        const onChange = (event: MediaQueryListEvent) => {
            setIsVisualPaused(event.matches);
        };
        mql.addEventListener?.('change', onChange);
        return () => {
            mql.removeEventListener?.('change', onChange);
        };
    }, []);

    const redirectPath = useMemo(() => {
        const from = (location.state as { from?: { pathname?: string; search?: string; hash?: string } } | null)?.from;
        if (!from) return '/';
        const target = `${from.pathname || ''}${from.search || ''}${from.hash || ''}`;
        return target.startsWith('/login') || !target.startsWith('/') ? '/' : target;
    }, [location.state]);

    const {
        register,
        handleSubmit,
        formState: { errors, isSubmitting },
    } = useForm<LoginFormValues>({
        resolver: zodResolver(loginSchema),
        defaultValues: { username: '', password: '' },
        reValidateMode: 'onChange',
    });

    useEffect(() => {
        if (token) {
            navigate(redirectPath, { replace: true });
        }
    }, [token, navigate, redirectPath]);

    if (token) return null;

    async function onSubmit(values: LoginFormValues) {
        setServerError(null);
        setIsPasswordShaking(false);
        try {
            const res = await login(values);
            useAuthStore.getState().setToken(res.accessToken);
            useAuthStore.getState().setUserInfo(res.user);

            // AuthGuard owns the initial context load as well as later refreshes.
            navigate(redirectPath, { replace: true });
        } catch (error) {
            const classified = classifyLoginError(error);
            setServerError(classified);
            setErrorSeq((seq) => seq + 1);
            if (classified.kind === 'credentials') {
                if (typeof window !== 'undefined' && typeof window.requestAnimationFrame === 'function') {
                    if (shakeRafRef.current !== null) {
                        window.cancelAnimationFrame(shakeRafRef.current);
                    }
                    shakeRafRef.current = window.requestAnimationFrame(() => {
                        shakeRafRef.current = null;
                        setIsPasswordShaking(true);
                    });
                } else {
                    setIsPasswordShaking(true);
                }
            }
        }
    }

    const clearServerError = () => {
        if (serverError) setServerError(null);
        if (isPasswordShaking) setIsPasswordShaking(false);
    };

    const handleSsoLogin = async (providerId: string) => {
        if (ssoPendingId) return;
        setServerError(null);
        setSsoPendingId(providerId);
        try {
            const res = await startSsoLogin(providerId, redirectPath);
            if (typeof window !== 'undefined') {
                window.sessionStorage.setItem(SSO_PENDING_PROVIDER_KEY, providerId);
                window.location.assign(res.authorizationUrl);
            }
        } catch (error) {
            setSsoPendingId(null);
            setServerError(classifyLoginError(error));
            setErrorSeq((seq) => seq + 1);
        }
    };

    const passwordHasCredentialError = serverError?.kind === 'credentials';
    const passwordDescribedBy = [
        errors.password ? 'password-error' : null,
        passwordHasCredentialError ? 'login-server-error' : null,
    ].filter(Boolean).join(' ') || undefined;

    return (
        <main className="login-page" aria-labelledby="login-heading">
            <LoginAsciiBackdrop paused={isVisualPaused} />
            <div className="login-paper-veil" aria-hidden="true" />

            <div className="login-layout">
                <header className="login-topbar">
                    <BrandLogo variant="lockup" size="md" />
                </header>

                <section className="login-main">
                    <div className="login-form-panel">
                        <div className="login-intro">
                            <h1 id="login-heading" className="login-title">
                                登录工作区
                            </h1>
                            <p className="login-subtitle">
                                一站式数据研发、自助查询与离线调度中心
                            </p>
                        </div>

                        {localLoginEnabled ? (
                            <form onSubmit={handleSubmit(onSubmit)} className="login-form" noValidate>
                                <div className="login-field-group">
                                    <label htmlFor="username" className="login-label">
                                        用户名
                                    </label>
                                    <div className={`login-input-wrap ${errors.username ? 'is-error' : ''}`}>
                                        <input
                                            id="username"
                                            type="text"
                                            aria-label="用户名"
                                            aria-invalid={!!errors.username}
                                            aria-describedby={errors.username ? 'username-error' : undefined}
                                            autoComplete="username"
                                            disabled={isSubmitting || ssoPendingId !== null}
                                            className="login-input"
                                            {...register('username', { onChange: clearServerError })}
                                        />
                                    </div>
                                    {errors.username?.message && (
                                        <p id="username-error" className="login-error-text" role="alert">
                                            {errors.username.message}
                                        </p>
                                    )}
                                </div>

                                <div className="login-field-group">
                                    <label htmlFor="password" className="login-label">
                                        密码
                                    </label>
                                    <div
                                        className={`login-input-wrap ${errors.password || passwordHasCredentialError ? 'is-error' : ''} ${isPasswordShaking ? 'is-shaking' : ''}`}
                                        onAnimationEnd={() => setIsPasswordShaking(false)}
                                    >
                                        <input
                                            id="password"
                                            type={showPassword ? 'text' : 'password'}
                                            aria-label="密码"
                                            aria-invalid={!!errors.password || passwordHasCredentialError}
                                            aria-describedby={passwordDescribedBy}
                                            autoComplete="current-password"
                                            disabled={isSubmitting || ssoPendingId !== null}
                                            className="login-input login-input--password"
                                            {...register('password', { onChange: clearServerError })}
                                        />
                                        <button
                                            type="button"
                                            onClick={() => setShowPassword((prev) => !prev)}
                                            aria-label={showPassword ? '隐藏密码' : '显示密码'}
                                            aria-pressed={showPassword}
                                            className="login-eye-btn"
                                        >
                                            {showPassword ? <EyeOff size={16} /> : <Eye size={16} />}
                                        </button>
                                    </div>
                                    {errors.password?.message && (
                                        <p id="password-error" className="login-error-text" role="alert">
                                            {errors.password.message}
                                        </p>
                                    )}
                                </div>

                                <button
                                    type="submit"
                                    disabled={isSubmitting || ssoPendingId !== null}
                                    className="login-submit-btn"
                                >
                                    {isSubmitting ? (
                                        <>
                                            <Loader2 size={16} className="login-spinner" aria-hidden="true" />
                                            <span>登录中...</span>
                                        </>
                                    ) : (
                                        <>
                                            <span>登录</span>
                                            <ArrowRight size={16} className="login-submit-arrow" aria-hidden="true" />
                                        </>
                                    )}
                                </button>

                                <div className="login-feedback-slot">
                                    {serverError && (
                                        <div key={errorSeq} id="login-server-error" className="login-feedback" role="alert">
                                            <span className="login-feedback__msg">
                                                <span className="login-feedback__dot" aria-hidden="true" />
                                                <span>{serverError.message}</span>
                                            </span>
                                            {serverError.retryable && (
                                                <button
                                                    type="button"
                                                    onClick={() => {
                                                        void handleSubmit(onSubmit)();
                                                    }}
                                                    disabled={isSubmitting}
                                                    className="login-feedback__retry"
                                                >
                                                    重试
                                                </button>
                                            )}
                                        </div>
                                    )}
                                </div>
                            </form>
                        ) : null}

                        {ssoProviders.length > 0 ? (
                            <div className="login-sso-section">
                                {localLoginEnabled ? (
                                    <div className="login-sso-divider" aria-hidden="true">
                                        <span>或使用企业账号登录</span>
                                    </div>
                                ) : null}
                                <div className="login-sso-list">
                                    {ssoProviders.map((provider) => {
                                        const isLoading = ssoPendingId === provider.id;
                                        return (
                                            <button
                                                key={provider.id}
                                                type="button"
                                                className="login-sso-btn"
                                                disabled={isSubmitting || ssoPendingId !== null}
                                                onClick={() => { void handleSsoLogin(provider.id); }}
                                            >
                                                {isLoading ? (
                                                    <Loader2 size={16} className="login-spinner" aria-hidden="true" />
                                                ) : (
                                                    <KeyRound size={16} aria-hidden="true" />
                                                )}
                                                <span>{isLoading ? '正在跳转认证...' : provider.displayName}</span>
                                            </button>
                                        );
                                    })}
                                </div>
                                {!localLoginEnabled && serverError ? (
                                    <div className="login-feedback-slot login-feedback-slot--sso">
                                        <div key={errorSeq} id="login-server-error" className="login-feedback" role="alert">
                                            <span className="login-feedback__msg">
                                                <span className="login-feedback__dot" aria-hidden="true" />
                                                <span>{serverError.message}</span>
                                            </span>
                                        </div>
                                    </div>
                                ) : null}
                            </div>
                        ) : null}
                    </div>
                </section>

                <footer className="login-bottombar">
                    <span className="login-footer-note">
                        如需开通账号或重置密码，请联系项目组或系统管理员
                    </span>

                    <button
                        type="button"
                        className="login-motion-btn"
                        onClick={() => setIsVisualPaused((prev) => !prev)}
                        aria-pressed={isVisualPaused}
                        aria-label={isVisualPaused ? '播放背景动效' : '暂停背景动效'}
                        title={isVisualPaused ? '播放背景动效' : '暂停背景动效'}
                    >
                        {isVisualPaused ? <Play size={13} aria-hidden="true" /> : <Pause size={13} aria-hidden="true" />}
                    </button>
                </footer>
            </div>
        </main>
    );
}
