package com.wbdata.auth.service;

import com.wbdata.auth.config.LoginSecurityProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoginRateLimiterTest {

    private static final class MutableClock extends Clock {
        private Instant current = Instant.parse("2026-12-19T00:00:00Z");

        void advance(Duration duration) {
            current = current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    @Test
    void locksUsernameAfterMaxFailuresAndClearsOnExpiryOrSuccess() {
        LoginSecurityProperties props = new LoginSecurityProperties();
        props.setMaxFailuresPerUsername(3);
        props.setUsernameLockMinutes(10);
        props.setMaxFailuresPerIp(100);
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = new LoginRateLimiter(props, clock);

        limiter.recordFailure("Alice", "1.2.3.4");
        limiter.recordFailure("alice", "1.2.3.4");
        assertThatCode(() -> limiter.checkAllowed("alice", "1.2.3.4")).doesNotThrowAnyException();

        limiter.recordFailure("ALICE", "1.2.3.4");
        assertThatThrownBy(() -> limiter.checkAllowed("alice", "5.6.7.8"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));

        // Different user from a clean IP is unaffected.
        assertThatCode(() -> limiter.checkAllowed("bob", "5.6.7.8")).doesNotThrowAnyException();

        clock.advance(Duration.ofMinutes(11));
        assertThatCode(() -> limiter.checkAllowed("alice", "1.2.3.4")).doesNotThrowAnyException();

        // Repeated failures while already locked must not extend the lock indefinitely.
        limiter.recordFailure("bob", "1.2.3.4");
        limiter.recordFailure("bob", "1.2.3.4");
        limiter.recordFailure("bob", "1.2.3.4");
        clock.advance(Duration.ofMinutes(9));
        limiter.recordFailure("bob", "1.2.3.4");
        clock.advance(Duration.ofMinutes(2));
        assertThatCode(() -> limiter.checkAllowed("bob", "1.2.3.4")).doesNotThrowAnyException();

        limiter.recordFailure("alice", "1.2.3.4");
        limiter.recordFailure("alice", "1.2.3.4");
        limiter.recordSuccess("alice");
        limiter.recordFailure("alice", "1.2.3.4");
        assertThatCode(() -> limiter.checkAllowed("alice", "1.2.3.4")).doesNotThrowAnyException();
    }

    @Test
    void locksClientIpAfterMaxFailuresAcrossDifferentUsernames() {
        LoginSecurityProperties props = new LoginSecurityProperties();
        props.setMaxFailuresPerUsername(10);
        props.setMaxFailuresPerIp(3);
        props.setIpWindowMinutes(5);
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = new LoginRateLimiter(props, clock);

        limiter.recordFailure("u1", "203.0.113.10");
        limiter.recordFailure("u2", "203.0.113.10");
        limiter.recordFailure("u3", "203.0.113.10");

        assertThatThrownBy(() -> limiter.checkAllowed("u4", "203.0.113.10"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
    }

    @Test
    void resolvesProxyIpOnlyWhenTrustedAndRejectsSpoofedGarbage() {
        LoginSecurityProperties untrusted = new LoginSecurityProperties();
        untrusted.setTrustProxyHeaders(false);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.2");
        request.addHeader("CF-Connecting-IP", "198.51.100.7");

        assertThat(new LoginRateLimiter(untrusted).resolveClientIp(request)).isEqualTo("10.0.0.2");

        LoginSecurityProperties trusted = new LoginSecurityProperties();
        trusted.setTrustProxyHeaders(true);
        assertThat(new LoginRateLimiter(trusted).resolveClientIp(request)).isEqualTo("198.51.100.7");

        MockHttpServletRequest badHeader = new MockHttpServletRequest();
        badHeader.setRemoteAddr("10.0.0.3");
        badHeader.addHeader("CF-Connecting-IP", "not-an-ip\nbad");
        assertThat(new LoginRateLimiter(trusted).resolveClientIp(badHeader)).isEqualTo("10.0.0.3");
    }

    @Test
    void prefersXRealIpAndRightmostXForwardedForToPreventSpoofing() {
        LoginSecurityProperties trusted = new LoginSecurityProperties();
        trusted.setTrustProxyHeaders(true);
        LoginRateLimiter limiter = new LoginRateLimiter(trusted);

        // Attacker prepends a spoofed IP to X-Forwarded-For; Nginx overwrites X-Real-IP with real peer IP.
        MockHttpServletRequest behindNginx = new MockHttpServletRequest();
        behindNginx.setRemoteAddr("172.18.0.6");
        behindNginx.addHeader("X-Forwarded-For", "1.1.1.1, 203.0.113.42");
        behindNginx.addHeader("X-Real-IP", "203.0.113.42");
        assertThat(limiter.resolveClientIp(behindNginx)).isEqualTo("203.0.113.42");

        // Without X-Real-IP, rightmost valid X-Forwarded-For entry wins over attacker-prepended leftmost IP.
        MockHttpServletRequest xffOnly = new MockHttpServletRequest();
        xffOnly.setRemoteAddr("172.18.0.6");
        xffOnly.addHeader("X-Forwarded-For", "1.1.1.1, 198.51.100.99");
        assertThat(limiter.resolveClientIp(xffOnly)).isEqualTo("198.51.100.99");
    }

    @Test
    void enforcesIpFailureLockoutAndSsoAuthorizeBurstLimit() {
        LoginSecurityProperties props = new LoginSecurityProperties();
        props.setMaxFailuresPerIp(2);
        props.setIpWindowMinutes(5);
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = new LoginRateLimiter(props, clock);

        limiter.recordIpFailure("198.51.100.1");
        assertThatCode(() -> limiter.checkIpAllowed("198.51.100.1", "SSO_LOGIN_FAILED")).doesNotThrowAnyException();
        limiter.recordIpFailure("198.51.100.1");
        assertThatThrownBy(() -> limiter.checkIpAllowed("198.51.100.1", "SSO_LOGIN_FAILED"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));

        for (int i = 0; i < 30; i++) {
            assertThatCode(() -> limiter.checkAndRecordSsoAuthorize("198.51.100.2")).doesNotThrowAnyException();
        }
        assertThatThrownBy(() -> limiter.checkAndRecordSsoAuthorize("198.51.100.2"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));

        clock.advance(Duration.ofMinutes(2));
        assertThatCode(() -> limiter.checkAndRecordSsoAuthorize("198.51.100.2")).doesNotThrowAnyException();
    }
}
