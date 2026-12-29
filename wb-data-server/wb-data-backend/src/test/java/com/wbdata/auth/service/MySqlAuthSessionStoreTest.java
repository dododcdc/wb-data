package com.wbdata.auth.service;

import com.wbdata.auth.entity.WbAuthSession;
import com.wbdata.auth.mapper.WbAuthSessionMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MySqlAuthSessionStoreTest {

    @Test
    void savesAndReadsSessionUsingUtcTimestampsAndDeletesExpiredRows() {
        WbAuthSessionMapper mapper = mock(WbAuthSessionMapper.class);
        MySqlAuthSessionStore store = new MySqlAuthSessionStore(mapper);

        Instant expiresAt = Instant.parse("2026-12-29T18:30:45Z");
        AuthSessionStore.PersistedSession session = new AuthSessionStore.PersistedSession(
                "a".repeat(64), 42L, 3L, expiresAt);

        store.save(session);

        ArgumentCaptor<WbAuthSession> insertCaptor = ArgumentCaptor.forClass(WbAuthSession.class);
        verify(mapper).insert(insertCaptor.capture());
        WbAuthSession inserted = insertCaptor.getValue();
        assertThat(inserted.getTokenHash()).isEqualTo("a".repeat(64));
        assertThat(inserted.getUserId()).isEqualTo(42L);
        assertThat(inserted.getAuthVersion()).isEqualTo(3L);
        assertThat(inserted.getExpiresAt()).isEqualTo(LocalDateTime.of(2026, 12, 29, 18, 30, 45));
        assertThat(inserted.getCreatedAt()).isNotNull();

        when(mapper.selectById("a".repeat(64))).thenReturn(inserted);
        Optional<AuthSessionStore.PersistedSession> found = store.findByTokenHash("a".repeat(64));
        assertThat(found).contains(session);

        // Null authVersion defaults safely to 0L; missing row returns empty.
        WbAuthSession nullVersion = new WbAuthSession();
        nullVersion.setTokenHash("b".repeat(64));
        nullVersion.setUserId(7L);
        nullVersion.setAuthVersion(null);
        nullVersion.setExpiresAt(LocalDateTime.ofInstant(expiresAt, ZoneOffset.UTC));
        when(mapper.selectById("b".repeat(64))).thenReturn(nullVersion);
        assertThat(store.findByTokenHash("b".repeat(64)))
                .get()
                .extracting(AuthSessionStore.PersistedSession::authVersion)
                .isEqualTo(0L);
        assertThat(store.findByTokenHash("missing")).isEmpty();

        store.deleteByTokenHash("a".repeat(64));
        verify(mapper).deleteById("a".repeat(64));

        Instant cutoff = Instant.parse("2026-12-30T00:00:00Z");
        when(mapper.deleteExpired(LocalDateTime.of(2026, 12, 30, 0, 0, 0))).thenReturn(5);
        assertThat(store.deleteExpired(cutoff)).isEqualTo(5);
    }
}
