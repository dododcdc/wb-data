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
        AuthTokenService tokens = new AuthTokenService(accounts, store);
        AuthService service = new AuthService(accounts, encoder, tokens);

        AuthUserAccountPort.AuthUserAccount existing = new AuthUserAccountPort.AuthUserAccount(
                42L, "alice", "Alice", "old-hash", "USER", "ACTIVE", 1L);
        AuthUserAccountPort.AuthUserAccount updated = new AuthUserAccountPort.AuthUserAccount(
                42L, "alice", "Alice", "new-hash", "USER", "ACTIVE", 2L);

        when(accounts.findById(42L)).thenReturn(Optional.of(existing), Optional.of(updated));
        when(encoder.matches("OldPass123", "old-hash")).thenReturn(true);
        when(encoder.matches("NewPass456", "old-hash")).thenReturn(false);
        when(encoder.encode("NewPass456")).thenReturn("new-hash");
        when(accounts.updatePasswordAndBumpAuthVersion(42L, "new-hash")).thenReturn(updated);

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

        AuthUserAccountPort.AuthUserAccount existing = new AuthUserAccountPort.AuthUserAccount(
                42L, "alice", "Alice", "old-hash", "USER", "ACTIVE", 1L);
        when(accounts.findById(42L)).thenReturn(Optional.of(existing));
        when(encoder.matches("WrongPass1", "old-hash")).thenReturn(false);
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

        AuthUserAccountPort.AuthUserAccount existing = new AuthUserAccountPort.AuthUserAccount(
                42L, "alice", "Alice", "old-hash", "USER", "ACTIVE", 1L);
        when(accounts.findById(42L)).thenReturn(Optional.of(existing));
        when(encoder.matches("SamePass123", "old-hash")).thenReturn(true);
        AuthSession session = new AuthSession(42L, "alice", "Alice", "USER", Instant.now().plusSeconds(3600));

        assertThatThrownBy(() -> service.changePassword(
                session,
                new ChangePasswordRequest("SamePass123", "SamePass123"),
                "10.0.0.5"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
