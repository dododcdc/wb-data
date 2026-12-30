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
    void remoteCancelSignalCancelsQueryAcrossReplicasWithoutUnauthorizedOverwriteAndPreservesSingleNodeNotFound() throws Exception {
        Map<String, QueryCancelSignalPort.CancelSignal> signalBus = new ConcurrentHashMap<>();
        QueryCancelSignalPort sharedSignalPort = new QueryCancelSignalPort() {
            @Override
            public void publish(String queryId, Long requesterUserId, boolean requesterIsAdmin, Duration ttl) {
                signalBus.put(queryId + ":" + requesterUserId, new CancelSignal(queryId, requesterUserId, requesterIsAdmin));
            }

            @Override
            public List<CancelSignal> findActiveSignals(Collection<String> queryIds) {
                return signalBus.values().stream()
                        .filter(s -> queryIds.contains(s.queryId()))
                        .toList();
            }

            @Override
            public void consumeAll(String queryId) {
                signalBus.values().removeIf(s -> queryId.equals(s.queryId()));
            }

            @Override
            public void consumeOne(String queryId, Long requesterUserId) {
                signalBus.remove(queryId + ":" + requesterUserId);
            }
        };

        // Single-node default (remoteQueryCancelEnabled=false) preserves NOT_FOUND for unknown queries
        HaProperties singleNodeProps = new HaProperties();
        assertThat(singleNodeProps.isRemoteQueryCancelActive()).isFalse();
        ActiveQueryRegistry singleNodeRegistry = new ActiveQueryRegistry(sharedSignalPort, singleNodeProps);
        assertThat(singleNodeRegistry.cancel("missing-query", 7L, false).status())
                .isEqualTo(QueryCancelStatus.NOT_FOUND);
        assertThat(signalBus).isEmpty();

        // Multi-replica mode (remoteQueryCancelEnabled=true)
        HaProperties haProps = new HaProperties();
        haProps.setRemoteQueryCancelEnabled(true);
        ActiveQueryRegistry replicaA = new ActiveQueryRegistry(sharedSignalPort, haProps);
        ActiveQueryRegistry replicaB = new ActiveQueryRegistry(sharedSignalPort, haProps);

        Statement stmt = mock(Statement.class);
        try (ActiveQueryRegistry.ActiveQueryHandle handle = replicaA.register("q-remote-1", 7L, 100L)) {
            handle.asExecutionListener().onStatementCreated(stmt);

            // Owner user 7 publishes cancel on Replica B, then attacker user 99 ALSO calls cancel in same poll window:
            // composite key (query_id, requester_user_id) prevents attacker from overwriting owner's signal!
            var ownerResp = replicaB.cancel("q-remote-1", 7L, false);
            assertThat(ownerResp.status()).isEqualTo(QueryCancelStatus.CANCELLED);
            replicaB.cancel("q-remote-1", 99L, false);
            assertThat(signalBus).hasSize(2);

            replicaA.pollRemoteCancelSignals();
            verify(stmt, times(1)).cancel();
            assertThat(handle.isCancelled()).isTrue();
            assertThat(signalBus).isEmpty();
        }
    }
}
