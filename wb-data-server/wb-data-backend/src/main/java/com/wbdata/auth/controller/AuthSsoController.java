package com.wbdata.auth.controller;

import com.wbdata.auth.config.LoginSecurityProperties;
import com.wbdata.auth.dto.AuthProvidersResponse;
import com.wbdata.auth.dto.SsoAuthorizeRequest;
import com.wbdata.auth.dto.SsoAuthorizeResponse;
import com.wbdata.auth.dto.SsoCallbackRequest;
import com.wbdata.auth.dto.SsoCallbackResponse;
import com.wbdata.auth.service.LoginRateLimiter;
import com.wbdata.auth.sso.SsoAuthService;
import com.wbdata.common.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;

@Tag(name = "外部身份认证", description = "OIDC / 企业 SSO 认证源发现与授权码登录")
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthSsoController {

    static final String SSO_TX_COOKIE_NAME = "wb_sso_tx";
    static final String SSO_COOKIE_PATH = "/api/v1/auth/sso";

    private final SsoAuthService ssoAuthService;
    private final LoginRateLimiter loginRateLimiter;
    private final LoginSecurityProperties loginSecurityProperties;

    @Operation(summary = "查询当前已启用的登录方式与外部认证源")
    @GetMapping("/providers")
    public Result<AuthProvidersResponse> listProviders() {
        return Result.success(ssoAuthService.listProviders());
    }

    @Operation(summary = "发起外部单点登录授权（返回跳转 URL 并设置浏览器防 CSRF 绑定 Cookie）")
    @PostMapping("/sso/{providerId}/authorize")
    public Result<SsoAuthorizeResponse> authorize(
            @PathVariable String providerId,
            @RequestBody(required = false) SsoAuthorizeRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        String returnTo = request != null ? request.returnTo() : null;
        SsoAuthService.StartLoginOutcome outcome = ssoAuthService.startAuthorize(providerId, returnTo);
        ResponseCookie txCookie = ResponseCookie.from(SSO_TX_COOKIE_NAME, outcome.browserBindingToken())
                .httpOnly(true)
                .secure(isSecureRequest(httpRequest))
                .sameSite("Lax")
                .path(SSO_COOKIE_PATH)
                .maxAge(Duration.ofSeconds(outcome.maxAgeSeconds()))
                .build();
        httpResponse.addHeader(HttpHeaders.SET_COOKIE, txCookie.toString());
        return Result.success(new SsoAuthorizeResponse(
                outcome.startResult().providerId(),
                outcome.startResult().authorizationUrl(),
                outcome.startResult().state()
        ));
    }

    @Operation(summary = "完成外部单点登录回调并签发 WB-Data 会话令牌")
    @PostMapping("/sso/{providerId}/callback")
    public Result<SsoCallbackResponse> callback(
            @PathVariable String providerId,
            @Valid @RequestBody SsoCallbackRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        String browserBindingToken = readCookie(httpRequest, SSO_TX_COOKIE_NAME);
        try {
            SsoCallbackResponse response = ssoAuthService.completeCallback(
                    providerId,
                    request.code(),
                    request.state(),
                    browserBindingToken,
                    loginRateLimiter.resolveClientIp(httpRequest)
            );
            return Result.success(response);
        } finally {
            ResponseCookie clearCookie = ResponseCookie.from(SSO_TX_COOKIE_NAME, "")
                    .httpOnly(true)
                    .secure(isSecureRequest(httpRequest))
                    .sameSite("Lax")
                    .path(SSO_COOKIE_PATH)
                    .maxAge(Duration.ZERO)
                    .build();
            httpResponse.addHeader(HttpHeaders.SET_COOKIE, clearCookie.toString());
        }
    }

    private boolean isSecureRequest(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        if (request.isSecure()) {
            return true;
        }
        if (loginSecurityProperties.isTrustProxyHeaders()) {
            String proto = request.getHeader("X-Forwarded-Proto");
            return proto != null && "https".equalsIgnoreCase(proto.trim());
        }
        return false;
    }

    private static String readCookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request != null ? request.getCookies() : null;
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }
}
