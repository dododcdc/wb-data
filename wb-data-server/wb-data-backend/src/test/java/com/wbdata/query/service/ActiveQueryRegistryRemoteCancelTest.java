package com.wbdata.query.service;

import com.wbdata.common.concurrency.HaProperties;
import com.wbdata.query.enums.QueryCancelStatus;
import org.junit.jupiter.api.Test;

import java.sql.Statement;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ActiveQueryRegistryRemoteCancelTest {

    @Test
    void remoteCancelSignalCancelsQueryAcrossReplicasAndEnforcesOwnership() throws Exception {
        Map<String, QueryCancelSignalPort.CancelSignal> signalBus = new ConcurrentHashMap<>();
        QueryCancelSignalPort sharedSignalPort = new QueryCancelSignalPort() {
            @Override
            public void publish(String queryId, Long requesterUserId, boolean requesterIsAdmin, Duration ttl) {
                signalBus.put(queryId, new CancelSignal(queryId, requesterUserId, requesterIsAdmin));
            }

            @Override
            public List<CancelSignal> findActiveSignals(Collection<String> queryIds) {
                return queryIds.stream().map(signalBus::get).filter(s -> s != null).toList();
            }

            @Override
            public void consume(String queryId) {
                signalBus.remove(queryId);
            }
        };

        HaProperties haProps = new HaProperties();
        ActiveQueryRegistry replicaA = new ActiveQueryRegistry(sharedSignalPort, haProps);
        ActiveQueryRegistry replicaB = new ActiveQueryRegistry(sharedSignalPort, haProps);

        Statement stmt = mock(Statement.class);
        try (ActiveQueryRegistry.ActiveQueryHandle handle = replicaA.register("q-remote-1", 7L, 100L)) {
            handle.asExecutionListener().onStatementCreated(stmt);

            // Unauthorized user 99 on Replica B cannot cancel user 7's query on Replica A
            replicaB.cancel("q-remote-1", 99L, false);
            replicaA.pollRemoteCancelSignals();
            verify(stmt, never()).cancel();
            assertThat(handle.isCancelled()).isFalse();
            assertThat(signalBus).doesNotContainKey("q-remote-1");

            // Owner user 7 on Replica B cancels query running on Replica A
            var resp = replicaB.cancel("q-remote-1", 7L, false);
            assertThat(resp.status()).isEqualTo(QueryCancelStatus.CANCELLED);
            replicaA.pollRemoteCancelSignals();
            verify(stmt, times(1)).cancel();
            assertThat(handle.isCancelled()).isTrue();
            assertThat(signalBus).doesNotContainKey("q-remote-1");
        }
    }
}
