package com.wbdata.auth.service;

import com.wbdata.auth.config.LoginSecurityProperties;
import com.wbdata.auth.entity.WbRateLimitBucket;
import com.wbdata.auth.mapper.WbRateLimitBucketMapper;
import com.wbdata.common.concurrency.HaProperties;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class MultiReplicaAuthStateTest {

    @Test
    void logoutOnReplicaAImmediatelyInvalidatesTokenOnReplicaB() {
        AuthUserAccountPort accounts = mock(AuthUserAccountPort.class);
        AuthUserAccountPort.AuthUserAccount alice = new AuthUserAccountPort.AuthUserAccount(
                7L, "alice", "Alice", "hash", "USER", "ACTIVE", 1L, false);
        when(accounts.findById(7L)).thenReturn(Optional.of(alice));

        Map<String, AuthSessionStore.PersistedSession> db = new ConcurrentHashMap<>();
        AuthSessionStore sharedStore = new AuthSessionStore() {
            @Override
            public void save(PersistedSession session) {
                db.put(session.tokenHash(), session);
            }

            @Override
            public Optional<PersistedSession> findByTokenHash(String tokenHash) {
                return Optional.ofNullable(db.get(tokenHash));
            }

            @Override
            public void deleteByTokenHash(String tokenHash) {
                db.remove(tokenHash);
            }

            @Override
            public void deleteByUserId(Long userId) {
                db.values().removeIf(s -> userId.equals(s.userId()));
            }

            @Override
            public int deleteExpired(Instant cutoff) {
                return 0;
            }
        };

        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-30T10:00:00Z"), ZoneOffset.UTC);
        AuthTokenService replicaA = new AuthTokenService(accounts, sharedStore, fixedClock);
        AuthTokenService replicaB = new AuthTokenService(accounts, sharedStore, fixedClock);

        String token = replicaA.issueToken(alice).accessToken();
        assertThat(replicaB.resolveToken(token)).isNotNull();

        replicaA.invalidateToken(token);
        assertThat(replicaB.resolveToken(token)).isNull();
    }

    @Test
    void sharedRateLimitStoreUsesInsertIgnoreBeforeForUpdateAndEnforcesLockoutAcrossReplicas() {
        Map<String, WbRateLimitBucket> table = new ConcurrentHashMap<>();
        WbRateLimitBucketMapper mapper = mock(WbRateLimitBucketMapper.class);

        when(mapper.findOne(anyString(), anyString()))
                .thenAnswer(inv -> table.get(inv.getArgument(0) + ":" + inv.getArgument(1)));
        when(mapper.insertPlaceholderIfAbsent(anyString(), anyString(), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenAnswer(inv -> {
                    String scope = inv.getArgument(0);
                    String key = inv.getArgument(1);
                    LocalDateTime epoch = inv.getArgument(2);
                    LocalDateTime now = inv.getArgument(3);
                    WbRateLimitBucket placeholder = new WbRateLimitBucket();
                    placeholder.setScope(scope);
                    placeholder.setBucketKey(key);
                    placeholder.setHitCount(0);
                    placeholder.setWindowExpiresAt(epoch);
                    placeholder.setUpdatedAt(now);
                    return table.putIfAbsent(scope + ":" + key, placeholder) == null ? 1 : 0;
                });
        when(mapper.findForUpdate(anyString(), anyString()))
                .thenAnswer(inv -> table.get(inv.getArgument(0) + ":" + inv.getArgument(1)));
        when(mapper.updateBucket(any(WbRateLimitBucket.class))).thenAnswer(inv -> {
            WbRateLimitBucket row = inv.getArgument(0);
            table.put(row.getScope() + ":" + row.getBucketKey(), row);
            return 1;
        });
        when(mapper.deleteOne(anyString(), anyString())).thenAnswer(inv -> {
            table.remove(inv.getArgument(0) + ":" + inv.getArgument(1));
            return 1;
        });

        Clock clock = Clock.fixed(Instant.parse("2026-12-30T10:00:00Z"), ZoneOffset.UTC);
        MySqlLoginRateLimitStore sharedStore = new MySqlLoginRateLimitStore(mapper, clock);
        LoginSecurityProperties props = new LoginSecurityProperties();
        props.setMaxFailuresPerUsername(2);
        props.setMaxFailuresPerIp(10);
        HaProperties haProps = new HaProperties();

        LoginRateLimiter replicaA = new LoginRateLimiter(props, clock, sharedStore, haProps);
        LoginRateLimiter replicaB = new LoginRateLimiter(props, clock, sharedStore, haProps);

        replicaA.recordFailure("alice", "10.0.0.1");

        // Verify INSERT IGNORE precedes SELECT ... FOR UPDATE (prevents InnoDB gap-lock deadlock)
        InOrder order = inOrder(mapper);
        order.verify(mapper).insertPlaceholderIfAbsent(eq("LOGIN_USER"), eq("alice"), any(), any());
        order.verify(mapper).findForUpdate("LOGIN_USER", "alice");
        order.verify(mapper).updateBucket(any());

        replicaB.recordFailure("alice", "10.0.0.2");

        assertThatThrownBy(() -> replicaA.checkAllowed("alice", "10.0.0.3"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        assertThatThrownBy(() -> replicaB.checkAllowed("alice", "10.0.0.3"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));

        replicaA.recordSuccess("alice");
        replicaB.checkAllowed("alice", "10.0.0.3");
    }
}
