package com.wbdata.auth.context;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.wbdata.auth.controller.AuthController;
import com.wbdata.auth.service.AuthContextService;
import com.wbdata.auth.service.AuthService;
import com.wbdata.auth.service.AuthTokenService;
import com.wbdata.auth.service.AuthUserAccountPort;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuthFilterTest {

    @Test
    void internalTransferRenderSkipsBearerAuthentication() {
        TestableAuthFilter filter = new TestableAuthFilter();
        MockHttpServletRequest request = new MockHttpServletRequest(
                "POST",
                "/api/v1/internal/offline/transfer/render"
        );

        assertThat(filter.shouldNotFilter(request)).isTrue();
        assertThat(filter.shouldNotFilter(new MockHttpServletRequest(
                "POST",
                "/api/v1/internal/offline/credentials/datasource"
        ))).isTrue();
        assertThat(filter.shouldNotFilter(new MockHttpServletRequest(
                "POST",
                "/api/v1/internal/offline/credentials/git"
        ))).isTrue();
        assertThat(filter.shouldNotFilter(new MockHttpServletRequest(
                "GET",
                "/api/v1/auth/providers"
        ))).isTrue();
        assertThat(filter.shouldNotFilter(new MockHttpServletRequest(
                "POST",
                "/api/v1/auth/sso/oidc/authorize"
        ))).isTrue();
        assertThat(filter.shouldNotFilter(new MockHttpServletRequest(
                "POST",
                "/api/v1/auth/sso/oidc/callback"
        ))).isTrue();
    }

    @Test
    void ordinaryApiRequestsStillRequireBearerAuthentication() {
        TestableAuthFilter filter = new TestableAuthFilter();
        MockHttpServletRequest request = new MockHttpServletRequest(
                "GET",
                "/api/v1/groups/4/offline/flows"
        );

        assertThat(filter.shouldNotFilter(request)).isFalse();
    }

    @Test
    void rejectedTokenIsNotWrittenToLogsOrResponse() throws Exception {
        TestableAuthFilter filter = new TestableAuthFilter();
        String token = "rejected-sensitive-token";
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        request.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse response = new MockHttpServletResponse();
        Logger logger = (Logger) LoggerFactory.getLogger(AuthFilter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            filter.doFilter(request, response, (req, res) -> {
                throw new AssertionError("Invalid token reached controller");
            });

            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getContentAsString()).doesNotContain(token);
            assertThat(appender.list).isNotEmpty();
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                    .allSatisfy(message -> assertThat(message).doesNotContain(token));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void logoutMakesSubsequentAuthenticatedRequestUnauthorized() throws Exception {
        AuthUserAccountPort accounts = mock(AuthUserAccountPort.class);
        AuthUserAccountPort.AuthUserAccount user = new AuthUserAccountPort.AuthUserAccount(
                1L, "user-1", "User 1", "hash", "USER", "ACTIVE", 0L);
        when(accounts.findById(1L)).thenReturn(Optional.of(user));
        AuthTokenService tokens = new AuthTokenService(accounts);
        AuthContextService contexts = mock(AuthContextService.class);
        AuthFilter filter = new AuthFilter(tokens);
        AuthController controller = new AuthController(mock(AuthService.class), contexts, tokens);
        String token = tokens.issueToken(user).accessToken();
        MockHttpServletRequest logout = new MockHttpServletRequest("POST", "/api/v1/auth/logout");
        logout.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse logoutResponse = new MockHttpServletResponse();

        filter.doFilter(logout, logoutResponse, (req, res) -> {
            assertThat(AuthContext.require().id()).isEqualTo(1L);
            controller.logout(logout);
        });
        assertThat(logoutResponse.getStatus()).isEqualTo(200);
        assertThat(AuthContext.current()).isNull();

        MockHttpServletRequest me = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        me.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse meResponse = new MockHttpServletResponse();
        filter.doFilter(me, meResponse, (req, res) -> {
            throw new AssertionError("Revoked token reached controller");
        });
        assertThat(meResponse.getStatus()).isEqualTo(401);
    }

    @Test
    void mustChangePasswordBlocksBusinessApisButAllowsAuthSelfServiceEndpoints() throws Exception {
        AuthUserAccountPort accounts = mock(AuthUserAccountPort.class);
        AuthUserAccountPort.AuthUserAccount user = new AuthUserAccountPort.AuthUserAccount(
                9L, "bob", "Bob", "hash", "USER", "ACTIVE", 0L, true);
        when(accounts.findById(9L)).thenReturn(Optional.of(user));
        AuthTokenService tokens = new AuthTokenService(accounts);
        AuthFilter filter = new AuthFilter(tokens);
        String token = tokens.issueToken(user).accessToken();

        for (String[] blockedCase : new String[][]{
                {"GET", "/api/v1/datasources"},
                {"POST", "/api/v1/auth/context"},
                {"GET", "/api/v1/auth/logout"},
                {"GET", "/api/v1/auth/context/../users"},
        }) {
            MockHttpServletRequest blocked = new MockHttpServletRequest(blockedCase[0], blockedCase[1]);
            blocked.addHeader("Authorization", "Bearer " + token);
            MockHttpServletResponse blockedResponse = new MockHttpServletResponse();
            filter.doFilter(blocked, blockedResponse, (req, res) -> {
                throw new AssertionError("Should be blocked before password change: " + blockedCase[0] + " " + blockedCase[1]);
            });
            assertThat(blockedResponse.getStatus())
                    .as("Expected 403 for %s %s", blockedCase[0], blockedCase[1])
                    .isEqualTo(403);
            assertThat(blockedResponse.getContentAsString()).contains("PASSWORD_CHANGE_REQUIRED");
        }

        for (String[] allowedCase : new String[][]{
                {"GET", "/api/v1/auth/me"},
                {"GET", "/api/v1/auth/context"},
                {"POST", "/api/v1/auth/change-password"},
                {"POST", "/api/v1/auth/logout"},
        }) {
            MockHttpServletRequest req = new MockHttpServletRequest(allowedCase[0], allowedCase[1]);
            req.addHeader("Authorization", "Bearer " + token);
            MockHttpServletResponse res = new MockHttpServletResponse();
            boolean[] reached = {false};
            filter.doFilter(req, res, (r, s) -> reached[0] = true);
            assertThat(reached[0]).as("Expected allowed: %s %s", allowedCase[0], allowedCase[1]).isTrue();
        }
    }

    private static final class TestableAuthFilter extends AuthFilter {
        private TestableAuthFilter() {
            super(mock(AuthTokenService.class));
        }
    }
}
