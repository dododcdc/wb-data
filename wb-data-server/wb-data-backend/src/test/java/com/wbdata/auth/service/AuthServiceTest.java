package com.wbdata.auth.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.wbdata.auth.dto.ChangePasswordRequest;
import com.wbdata.auth.dto.LoginRequest;
import com.wbdata.auth.dto.LoginResponse;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuthServiceTest {
    @Test
    void loginAuditContainsUserIdButNotCredentialsOrResponse() {
        AuthUserAccountPort accounts = mock(AuthUserAccountPort.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        AuthTokenService tokens = new AuthTokenService(accounts);
        AuthService service = new AuthService(accounts, encoder, tokens);
        AuthUserAccountPort.AuthUserAccount user = new AuthUserAccountPort.AuthUserAccount(
                42L, "alice", "Alice", "test-password-hash", "USER", "ACTIVE", 0L);
        when(accounts.findByUsername("alice")).thenReturn(Optional.of(user));
        when(encoder.matches("test-password", "test-password-hash")).thenReturn(true);
        Logger logger = (Logger) LoggerFactory.getLogger(AuthService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            LoginResponse response = service.login(new LoginRequest("alice", "test-password"));

            assertThat(appender.list).isNotEmpty();
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anySatisfy(message -> assertThat(message).contains("42", "登录成功"))
                    .allSatisfy(message -> assertThat(message).doesNotContain(
                            response.accessToken(), "test-password", "test-password-hash", "LoginResponse"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void loginTrimsWhitespaceInUsername() {
        AuthUserAccountPort accounts = mock(AuthUserAccountPort.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        AuthTokenService tokens = new AuthTokenService(accounts);
        AuthService service = new AuthService(accounts, encoder, tokens);
        AuthUserAccountPort.AuthUserAccount user = new AuthUserAccountPort.AuthUserAccount(
                42L, "alice", "Alice", "test-password-hash", "USER", "ACTIVE", 0L);
        when(accounts.findByUsername("alice")).thenReturn(Optional.of(user));
        when(encoder.matches("test-password", "test-password-hash")).thenReturn(true);

        LoginResponse response = service.login(new LoginRequest("  alice  ", "test-password"));
        assertThat(response).isNotNull();
        assertThat(response.user().username()).isEqualTo("alice");
    }

    @Test
    void changePasswordVerifiesCurrentPasswordRevokesOldSessionsAndIssuesFreshToken() {
        AuthUserAccountPort accounts = mock(AuthUserAccountPort.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        AuthSessionStore store = mock(AuthSessionStore.class);
        java.util.Map<String, AuthSessionStore.PersistedSession> persisted = new java.util.concurrent.ConcurrentHashMap<>();
        org.mockito.Mockito.doAnswer(inv -> {
            AuthSessionStore.PersistedSession s = inv.getArgument(0);
            persisted.put(s.tokenHash(), s);
            return null;
        }).when(store).save(org.mockito.ArgumentMatchers.any());
        when(store.findByTokenHash(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> Optional.ofNullable(persisted.get(inv.getArgument(0))));
        org.mockito.Mockito.doAnswer(inv -> {
            Long uid = inv.getArgument(0);
            persisted.values().removeIf(s -> uid.equals(s.userId()));
            return null;
        }).when(store).deleteByUserId(org.mockito.ArgumentMatchers.anyLong());
        AuthTokenService tokens = new AuthTokenService(accounts, store);
        AuthService service = new AuthService(accounts, encoder, tokens);

        AuthUserAccountPort.AuthUserAccount existing = new AuthUserAccountPort.AuthUserAccount(
                42L, "alice", "Alice", "old-hash", "USER", "ACTIVE", 1L);
        AuthUserAccountPort.AuthUserAccount updated = new AuthUserAccountPort.AuthUserAccount(
                42L, "alice", "Alice", "new-hash", "USER", "ACTIVE", 2L);

        when(accounts.findById(42L)).thenReturn(Optional.of(updated));
        when(encoder.matches("OldPass123", "old-hash")).thenReturn(true);
        when(encoder.matches("NewPass456", "old-hash")).thenReturn(false);
        when(encoder.encode("NewPass456")).thenReturn("new-hash");
        when(accounts.changePasswordIfVerified(
                org.mockito.ArgumentMatchers.eq(42L),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    java.util.function.Predicate<String> matchesCurrent = inv.getArgument(1);
                    java.util.function.Predicate<String> sameAsCurrent = inv.getArgument(2);
                    java.util.function.Supplier<String> encodedSupplier = inv.getArgument(3);
                    assertThat(matchesCurrent.test("old-hash")).isTrue();
                    assertThat(sameAsCurrent.test("old-hash")).isFalse();
                    assertThat(encodedSupplier.get()).isEqualTo("new-hash");
                    return AuthUserAccountPort.PasswordChangeResult.updated(updated);
                });

        LoginResponse oldLogin = tokens.issueToken(existing);
        AuthSession session = new AuthSession(42L, "alice", "Alice", "USER", Instant.now().plusSeconds(3600));

        LoginResponse refreshed = service.changePassword(
                session,
                new ChangePasswordRequest("OldPass123", "NewPass456"),
                "10.0.0.5");

        assertThat(refreshed.accessToken()).isNotBlank().isNotEqualTo(oldLogin.accessToken());
        verify(store).deleteByUserId(42L);
        assertThat(tokens.resolveToken(oldLogin.accessToken())).isNull();
        assertThat(tokens.resolveToken(refreshed.accessToken())).isNotNull();
    }

    @Test
    void changePasswordRejectsWrongCurrentPasswordWithBadRequest() {
        AuthUserAccountPort accounts = mock(AuthUserAccountPort.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        AuthTokenService tokens = new AuthTokenService(accounts);
        AuthService service = new AuthService(accounts, encoder, tokens);

        when(accounts.changePasswordIfVerified(
                org.mockito.ArgumentMatchers.eq(42L),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(AuthUserAccountPort.PasswordChangeResult.failed(
                        AuthUserAccountPort.PasswordChangeStatus.WRONG_CURRENT_PASSWORD));
        AuthSession session = new AuthSession(42L, "alice", "Alice", "USER", Instant.now().plusSeconds(3600));

        assertThatThrownBy(() -> service.changePassword(
                session,
                new ChangePasswordRequest("WrongPass1", "NewPass456"),
                "10.0.0.5"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void changePasswordRejectsSameNewPasswordWithBadRequest() {
        AuthUserAccountPort accounts = mock(AuthUserAccountPort.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        AuthTokenService tokens = new AuthTokenService(accounts);
        AuthService service = new AuthService(accounts, encoder, tokens);

        when(accounts.changePasswordIfVerified(
                org.mockito.ArgumentMatchers.eq(42L),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(AuthUserAccountPort.PasswordChangeResult.failed(
                        AuthUserAccountPort.PasswordChangeStatus.SAME_AS_CURRENT));
        AuthSession session = new AuthSession(42L, "alice", "Alice", "USER", Instant.now().plusSeconds(3600));

        assertThatThrownBy(() -> service.changePassword(
                session,
                new ChangePasswordRequest("SamePass123", "SamePass123"),
                "10.0.0.5"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void changePasswordRateLimitAuditsUnderUserChangePasswordWithActorId() {
        AuthUserAccountPort accounts = mock(AuthUserAccountPort.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        AuthTokenService tokens = new AuthTokenService(accounts);
        com.wbdata.auth.config.LoginSecurityProperties props = new com.wbdata.auth.config.LoginSecurityProperties();
        props.setMaxFailuresPerUsername(1);
        LoginRateLimiter limiter = new LoginRateLimiter(props);
        AuthService service = new AuthService(accounts, encoder, tokens, limiter);

        when(accounts.changePasswordIfVerified(
                org.mockito.ArgumentMatchers.eq(42L),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(AuthUserAccountPort.PasswordChangeResult.failed(
                        AuthUserAccountPort.PasswordChangeStatus.WRONG_CURRENT_PASSWORD));
        AuthSession session = new AuthSession(42L, "alice", "Alice", "USER", Instant.now().plusSeconds(3600));

        assertThatThrownBy(() -> service.changePassword(
                session, new ChangePasswordRequest("WrongPass1", "NewPass456"), "10.0.0.5"))
                .isInstanceOf(ResponseStatusException.class);

        java.util.List<com.wbdata.common.observability.SecurityAuditRecord> captured = new java.util.ArrayList<>();
        com.wbdata.common.observability.SecurityAuditLogger.registerSink(captured::add);
        try {
            assertThatThrownBy(() -> service.changePassword(
                    session, new ChangePasswordRequest("WrongPass1", "NewPass456"), "10.0.0.5"))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> {
                        ResponseStatusException rse = (ResponseStatusException) ex;
                        assertThat(rse.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                        assertThat(rse.getReason()).contains("密码修改尝试过于频繁");
                    });
            assertThat(captured).singleElement().satisfies(rec -> {
                assertThat(rec.event()).isEqualTo("USER_CHANGE_PASSWORD");
                assertThat(rec.actorUserId()).isEqualTo(42L);
                assertThat(rec.result()).isEqualTo("DENIED");
                assertThat(rec.detail()).contains("reason=rate_limited");
            });
        } finally {
            com.wbdata.common.observability.SecurityAuditLogger.clearSink();
        }
    }
}
