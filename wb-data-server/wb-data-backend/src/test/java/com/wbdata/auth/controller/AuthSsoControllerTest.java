package com.wbdata.auth.controller;

import com.wbdata.auth.config.LoginSecurityProperties;
import com.wbdata.auth.dto.AuthProvidersResponse;
import com.wbdata.auth.dto.ExternalAuthProviderResponse;
import com.wbdata.auth.dto.LoginResponse;
import com.wbdata.auth.dto.SsoAuthorizeRequest;
import com.wbdata.auth.dto.SsoCallbackRequest;
import com.wbdata.auth.dto.SsoCallbackResponse;
import com.wbdata.auth.service.LoginRateLimiter;
import com.wbdata.auth.sso.ExternalAuthStartResult;
import com.wbdata.auth.sso.SsoAuthService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AuthSsoControllerTest {

    @Test
    void authorizeSetsHttpOnlyCookieAndCallbackClearsItOnBothSuccessAndFailure() {
        SsoAuthService ssoAuthService = mock(SsoAuthService.class);
        LoginSecurityProperties loginProps = new LoginSecurityProperties();
        loginProps.setTrustProxyHeaders(true);
        AuthSsoController controller = new AuthSsoController(
                ssoAuthService, new LoginRateLimiter(loginProps), loginProps);

        when(ssoAuthService.listProviders()).thenReturn(new AuthProvidersResponse(
                true, List.of(new ExternalAuthProviderResponse("oidc", "企业 SSO", "OIDC"))));
        assertThat(controller.listProviders().getData().providers()).hasSize(1);

        when(ssoAuthService.startAuthorize("oidc", "/query", "10.0.0.9")).thenReturn(new SsoAuthService.StartLoginOutcome(
                new ExternalAuthStartResult("oidc", "https://idp.example.com/auth?state=s1", "s1"),
                "tx-secret-1",
                300));

        MockHttpServletRequest authReq = new MockHttpServletRequest("POST", "/api/v1/auth/sso/oidc/authorize");
        authReq.addHeader("X-Forwarded-Proto", "https");
        authReq.addHeader("X-Real-IP", "10.0.0.9");
        MockHttpServletResponse authRes = new MockHttpServletResponse();

        var authorizeData = controller.authorize("oidc", new SsoAuthorizeRequest("/query"), authReq, authRes).getData();
        assertThat(authorizeData.authorizationUrl()).contains("https://idp.example.com/auth");
        String setCookie = authRes.getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).contains("wb_sso_tx=tx-secret-1", "HttpOnly", "Secure", "SameSite=Lax", "Path=/api/v1/auth/sso");

        // Callback succeeds and clears cookie
        when(ssoAuthService.completeCallback("oidc", "code-1", "s1", "tx-secret-1", "10.0.0.9"))
                .thenReturn(new SsoCallbackResponse(
                        new LoginResponse("wb-token", "Bearer", Instant.now().plusSeconds(3600), null), "/query"));
        MockHttpServletRequest cbReq = new MockHttpServletRequest("POST", "/api/v1/auth/sso/oidc/callback");
        cbReq.setCookies(new Cookie("wb_sso_tx", "tx-secret-1"));
        cbReq.addHeader("X-Real-IP", "10.0.0.9");
        MockHttpServletResponse cbRes = new MockHttpServletResponse();

        var cbData = controller.callback("oidc", new SsoCallbackRequest("code-1", "s1"), cbReq, cbRes).getData();
        assertThat(cbData.returnTo()).isEqualTo("/query");
        assertThat(cbRes.getHeader(HttpHeaders.SET_COOKIE)).contains("wb_sso_tx=", "Max-Age=0");

        // Callback failure still clears cookie
        when(ssoAuthService.completeCallback("oidc", "bad", "s2", "tx-secret-2", "10.0.0.9"))
                .thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid"));
        MockHttpServletRequest failReq = new MockHttpServletRequest("POST", "/api/v1/auth/sso/oidc/callback");
        failReq.setCookies(new Cookie("wb_sso_tx", "tx-secret-2"));
        failReq.addHeader("X-Real-IP", "10.0.0.9");
        MockHttpServletResponse failRes = new MockHttpServletResponse();

        assertThatThrownBy(() -> controller.callback("oidc", new SsoCallbackRequest("bad", "s2"), failReq, failRes))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(failRes.getHeader(HttpHeaders.SET_COOKIE)).contains("wb_sso_tx=", "Max-Age=0");
    }
}
