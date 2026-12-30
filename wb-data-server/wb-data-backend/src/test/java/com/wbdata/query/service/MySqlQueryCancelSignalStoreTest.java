package com.wbdata.query.service;

import com.wbdata.query.entity.WbQueryCancelSignal;
import com.wbdata.query.mapper.WbQueryCancelSignalMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class MySqlQueryCancelSignalStoreTest {

    @Test
    void publishesFindsConsumesAndCleansExpiredSignals() {
        WbQueryCancelSignalMapper mapper = mock(WbQueryCancelSignalMapper.class);
        Instant now = Instant.parse("2026-12-30T10:00:00Z");
        MySqlQueryCancelSignalStore store = new MySqlQueryCancelSignalStore(mapper, Clock.fixed(now, ZoneOffset.UTC));

        store.publish("q-1", 7L, false, Duration.ofMinutes(2));
        ArgumentCaptor<WbQueryCancelSignal> captor = ArgumentCaptor.forClass(WbQueryCancelSignal.class);
        verify(mapper).upsertSignal(captor.capture());
        WbQueryCancelSignal saved = captor.getValue();
        assertThat(saved.getQueryId()).isEqualTo("q-1");
        assertThat(saved.getRequesterUserId()).isEqualTo(7L);
        assertThat(saved.getRequesterIsAdmin()).isFalse();
        assertThat(saved.getExpiresAt()).isEqualTo(LocalDateTime.ofInstant(now.plusSeconds(120), ZoneOffset.UTC));

        when(mapper.selectList(any())).thenReturn(List.of(saved));
        List<QueryCancelSignalPort.CancelSignal> active = store.findActiveSignals(List.of("q-1"));
        assertThat(active).singleElement().satisfies(sig -> {
            assertThat(sig.queryId()).isEqualTo("q-1");
            assertThat(sig.requesterUserId()).isEqualTo(7L);
            assertThat(sig.requesterIsAdmin()).isFalse();
        });

        store.consumeOne("q-1", 99L);
        verify(mapper).deleteByQueryIdAndRequester("q-1", 99L);

        store.consumeAll("q-1");
        verify(mapper).deleteByQueryId("q-1");

        when(mapper.deleteExpired(LocalDateTime.ofInstant(now, ZoneOffset.UTC))).thenReturn(3);
        assertThat(store.cleanupExpiredSignals()).isEqualTo(3);
    }
}
