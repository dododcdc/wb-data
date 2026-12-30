package com.wbdata.auth.sso;

import com.wbdata.auth.entity.WbSsoAuthState;
import com.wbdata.auth.mapper.WbSsoAuthStateMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MySqlSsoStateStoreTest {

    @Test
    void saveAndConsumeEnforcesSingleUseAndExpiryAcrossReplicas() {
        WbSsoAuthStateMapper mapper = mock(WbSsoAuthStateMapper.class);
        Instant now = Instant.parse("2026-12-30T10:00:00Z");
        MySqlSsoStateStore store = new MySqlSsoStateStore(mapper, Clock.fixed(now, ZoneOffset.UTC));

        SsoStateStore.SsoAuthTransaction tx = new SsoStateStore.SsoAuthTransaction(
                "state-1", "oidc", "nonce-1", "verifier-1", "tx-1", "/datasources", now.plusSeconds(300));
        store.save(tx);

        ArgumentCaptor<WbSsoAuthState> savedCaptor = ArgumentCaptor.forClass(WbSsoAuthState.class);
        verify(mapper).insert(savedCaptor.capture());
        WbSsoAuthState savedRow = savedCaptor.getValue();
        assertThat(savedRow.getState()).isEqualTo("state-1");
        assertThat(savedRow.getReturnTo()).isEqualTo("/datasources");

        // Replica B consumes atomically via SELECT FOR UPDATE + DELETE
        when(mapper.selectForUpdate("state-1")).thenReturn(savedRow, (WbSsoAuthState) null);
        Optional<SsoStateStore.SsoAuthTransaction> consumed = store.consume("state-1");
        assertThat(consumed).isPresent();
        assertThat(consumed.get().nonce()).isEqualTo("nonce-1");
        verify(mapper).deleteById("state-1");

        // Replay returns empty
        assertThat(store.consume("state-1")).isEmpty();

        // Expired state is deleted and returns empty
        WbSsoAuthState expired = new WbSsoAuthState();
        expired.setState("state-expired");
        expired.setProviderId("oidc");
        expired.setExpiresAt(LocalDateTime.ofInstant(now.minusSeconds(1), ZoneOffset.UTC));
        when(mapper.selectForUpdate("state-expired")).thenReturn(expired);
        assertThat(store.consume("state-expired")).isEmpty();
        verify(mapper).deleteById("state-expired");
    }
}
