package com.wbdata.auth.sso;

import com.wbdata.auth.config.SsoSecurityProperties;
import com.wbdata.auth.dto.AuthProvidersResponse;
import com.wbdata.auth.dto.ExternalAuthProviderResponse;
import com.wbdata.auth.dto.LoginResponse;
import com.wbdata.auth.dto.SsoCallbackResponse;
import com.wbdata.auth.service.AuthTokenService;
import com.wbdata.auth.service.LoginRateLimiter;
import com.wbdata.common.observability.SecurityAuditLogger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * 外部身份单点登录编排服务：负责 Provider 发现、一次性授权事务（state/nonce/PKCE/浏览器绑定）、
 * 回调校验、本地用户映射与 WB-Data 会话签发。
 */
@Slf4j
@Service
public class SsoAuthService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final List<ExternalAuthProvider> providers;
    private final SsoSecurityProperties properties;
    private final SsoStateStore stateStore;
    private final UserExternalIdentityPort externalIdentityPort;
    private final AuthTokenService authTokenService;
    private final LoginRateLimiter loginRateLimiter;

    public record StartLoginOutcome(
            ExternalAuthStartResult startResult,
            String browserBindingToken,
            int maxAgeSeconds
    ) {
    }

    public SsoAuthService(
            List<ExternalAuthProvider> providers,
            SsoSecurityProperties properties,
            SsoStateStore stateStore,
            UserExternalIdentityPort externalIdentityPort,
            AuthTokenService authTokenService,
            LoginRateLimiter loginRateLimiter) {
        this.providers = providers != null ? List.copyOf(providers) : List.of();
        this.properties = properties;
        this.stateStore = stateStore;
        this.externalIdentityPort = externalIdentityPort;
        this.authTokenService = authTokenService;
        this.loginRateLimiter = loginRateLimiter;
    }

    public boolean hasEnabledExternalProvider() {
        return providers.stream().anyMatch(ExternalAuthProvider::isEnabled);
    }

    public boolean isLocalLoginEffective() {
        return properties.isAllowLocalLogin() || !hasEnabledExternalProvider();
    }

    public AuthProvidersResponse listProviders() {
        List<ExternalAuthProviderResponse> enabledProviders = providers.stream()
                .filter(ExternalAuthProvider::isEnabled)
                .map(p -> new ExternalAuthProviderResponse(p.providerId(), p.displayName(), p.protocol()))
                .toList();
        boolean localLoginEnabled = properties.isAllowLocalLogin() || enabledProviders.isEmpty();
        return new AuthProvidersResponse(localLoginEnabled, enabledProviders);
    }

    public StartLoginOutcome startAuthorize(String providerId, String returnTo) {
        ExternalAuthProvider provider = requireEnabledProvider(providerId);
        String state = randomUrlSafe(24);
        String nonce = randomUrlSafe(24);
        String codeVerifier = randomUrlSafe(48);
        String codeChallenge = sha256Base64Url(codeVerifier);
        String browserBindingToken = randomUrlSafe(24);
        int ttlSeconds = Math.max(30, properties.getStateTtlSeconds());
        String safeReturnTo = sanitizeReturnTo(returnTo);

        ExternalAuthStartResult startResult = provider.buildAuthorizationRequest(state, nonce, codeChallenge);
        stateStore.save(new SsoStateStore.SsoAuthTransaction(
                state,
                provider.providerId(),
                nonce,
                codeVerifier,
                browserBindingToken,
                safeReturnTo,
                Instant.now().plusSeconds(ttlSeconds)
        ));
        return new StartLoginOutcome(startResult, browserBindingToken, ttlSeconds);
    }

    public SsoCallbackResponse completeCallback(
            String providerId,
            String code,
            String state,
            String browserBindingToken,
            String clientIp) {
        String safeIp = (clientIp == null || clientIp.isBlank()) ? "unknown" : clientIp.trim();
        loginRateLimiter.checkIpAllowed(safeIp, "SSO_LOGIN_FAILED");

        ExternalAuthProvider provider = requireEnabledProvider(providerId);
        if (code == null || code.isBlank() || state == null || state.isBlank()) {
            loginRateLimiter.recordIpFailure(safeIp);
            SecurityAuditLogger.record("SSO_LOGIN_FAILED", null, "sso:" + provider.providerId(), "FAILED",
                    "reason=missing_code_or_state ip=" + safeIp);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "单点登录回调缺少必要参数");
        }

        SsoStateStore.SsoAuthTransaction tx = stateStore.consume(state).orElse(null);
        if (tx == null || !provider.providerId().equals(tx.providerId())) {
            loginRateLimiter.recordIpFailure(safeIp);
            SecurityAuditLogger.record("SSO_LOGIN_FAILED", null, "sso:" + provider.providerId(), "FAILED",
                    "reason=invalid_or_expired_state ip=" + safeIp);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "单点登录会话已过期或无效，请重新发起登录");
        }

        if (browserBindingToken == null
                || !MessageDigest.isEqual(
                        tx.browserBindingToken().getBytes(StandardCharsets.UTF_8),
                        browserBindingToken.getBytes(StandardCharsets.UTF_8))) {
            loginRateLimiter.recordIpFailure(safeIp);
            SecurityAuditLogger.record("SSO_LOGIN_FAILED", null, "sso:" + provider.providerId(), "DENIED",
                    "reason=browser_binding_mismatch ip=" + safeIp);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "单点登录浏览器上下文校验失败，请重新发起登录");
        }

        ExternalIdentity identity;
        try {
            identity = provider.exchangeAuthorizationCode(code, tx.nonce(), tx.codeVerifier());
        } catch (ResponseStatusException ex) {
            loginRateLimiter.recordIpFailure(safeIp);
            SecurityAuditLogger.record("SSO_LOGIN_FAILED", null, "sso:" + provider.providerId(), "FAILED",
                    "reason=exchange_failed ip=" + safeIp);
            throw ex;
        }

        if (identity == null || identity.externalSubject() == null || identity.externalSubject().isBlank()) {
            loginRateLimiter.recordIpFailure(safeIp);
            SecurityAuditLogger.record("SSO_LOGIN_FAILED", null, "sso:" + provider.providerId(), "FAILED",
                    "reason=missing_subject ip=" + safeIp);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "外部认证源未返回有效的用户标识");
        }

        SsoSecurityProperties.OidcProperties oidcCfg = properties.getOidc();
        UserExternalIdentityPort.ResolutionResult resolution = externalIdentityPort.resolveOrProvision(
                identity,
                oidcCfg.isAutoLinkByUsername(),
                oidcCfg.isAutoCreateUser()
        );

        if (!resolution.isSuccess() || resolution.account() == null) {
            loginRateLimiter.recordIpFailure(safeIp);
            String target = "sso:" + provider.providerId() + "/" + identity.externalSubject();
            SecurityAuditLogger.record("SSO_LOGIN_FAILED", null, target, "DENIED",
                    "outcome=" + resolution.outcome() + " " + resolution.detail() + " ip=" + safeIp);
            throw switch (resolution.outcome()) {
                case ACCOUNT_DISABLED -> new ResponseStatusException(HttpStatus.FORBIDDEN, "账号已被禁用，请联系管理员");
                case SUBJECT_CONFLICT -> new ResponseStatusException(HttpStatus.FORBIDDEN, "本地账号已绑定其他外部身份，请联系系统管理员处理");
                case USER_NOT_PROVISIONED -> new ResponseStatusException(HttpStatus.FORBIDDEN, "该外部账号尚未在平台开通，请联系系统管理员");
                default -> new ResponseStatusException(HttpStatus.FORBIDDEN, "外部账号登录受限");
            };
        }

        if (resolution.outcome() == UserExternalIdentityPort.ResolutionOutcome.LINKED_BY_USERNAME) {
            SecurityAuditLogger.record("SSO_IDENTITY_LINKED", resolution.account().id(),
                    resolution.account().username(), "SUCCESS",
                    resolution.detail() + " ip=" + safeIp);
        } else if (resolution.outcome() == UserExternalIdentityPort.ResolutionOutcome.PROVISIONED_NEW_USER) {
            SecurityAuditLogger.record("SSO_USER_PROVISIONED", resolution.account().id(),
                    resolution.account().username(), "SUCCESS",
                    resolution.detail() + " ip=" + safeIp);
        }

        LoginResponse loginResponse = authTokenService.issueToken(resolution.account());
        SecurityAuditLogger.record("SSO_LOGIN_SUCCESS", resolution.account().id(),
                resolution.account().username(), "SUCCESS",
                "provider=" + provider.providerId() + " ip=" + safeIp);
        log.info("用户 {} 通过外部认证源 {} 登录成功", resolution.account().id(), provider.providerId());
        return new SsoCallbackResponse(loginResponse, tx.returnTo());
    }

    private ExternalAuthProvider requireEnabledProvider(String providerId) {
        String normalized = providerId == null ? "" : providerId.trim().toLowerCase(Locale.ROOT);
        return providers.stream()
                .filter(ExternalAuthProvider::isEnabled)
                .filter(p -> p.providerId().equalsIgnoreCase(normalized))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到已启用的单点登录认证源: " + providerId));
    }

    static String sanitizeReturnTo(String raw) {
        if (raw == null || raw.isBlank()) {
            return "/";
        }
        String trimmed = raw.trim();
        if (!trimmed.startsWith("/") || trimmed.startsWith("//") || trimmed.startsWith("/\\")
                || trimmed.startsWith("/login")) {
            return "/";
        }
        return trimmed;
    }

    private static String randomUrlSafe(int numBytes) {
        byte[] bytes = new byte[numBytes];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String sha256Base64Url(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
