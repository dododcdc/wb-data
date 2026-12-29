package com.wbdata.offline.kestra;

import com.wbdata.offline.config.KestraPurgeProperties;
import com.wbdata.offline.config.OfflineKestraProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class KestraPurgeFlowSynchronizerTest {

    private KestraClient kestraClient;
    private OfflineKestraProperties kestraProperties;
    private KestraPurgeProperties purgeProperties;

    @BeforeEach
    void setUp() {
        kestraClient = mock(KestraClient.class);
        kestraProperties = new OfflineKestraProperties();
        kestraProperties.setBaseUrl("http://kestra:8080");
        kestraProperties.setUsername("admin@kestra.io");
        kestraProperties.setPassword("secret");
        purgeProperties = new KestraPurgeProperties();
    }

    @Test
    void reconcileIfNeeded_upsertsOnceWhenEnabled() {
        KestraPurgeFlowSynchronizer sync = new KestraPurgeFlowSynchronizer(kestraClient, kestraProperties, purgeProperties);

        sync.reconcileIfNeeded();
        sync.reconcileIfNeeded();

        verify(kestraClient, times(1)).upsertFlow(argThat(src ->
                src.contains("id: wb-data-kestra-purge")
                        && src.contains("io.kestra.plugin.core.execution.PurgeExecutions")
                        && src.contains("io.kestra.plugin.core.log.PurgeLogs")));
        assertTrue(sync.isSynced());
    }

    @Test
    void reconcileIfNeeded_deletesFlowWhenDisabled() {
        purgeProperties.setEnabled(false);
        KestraPurgeFlowSynchronizer sync = new KestraPurgeFlowSynchronizer(kestraClient, kestraProperties, purgeProperties);

        sync.reconcileIfNeeded();
        sync.reconcileIfNeeded();

        verify(kestraClient, times(1)).deleteFlow("system", "wb-data-kestra-purge");
        verify(kestraClient, never()).upsertFlow(anyString());
        assertTrue(sync.isSynced());
    }

    @Test
    void reconcileIfNeeded_retriesAfterTransientKestraFailure() {
        doThrow(new RuntimeException("connection refused"))
                .doNothing()
                .when(kestraClient).upsertFlow(anyString());
        KestraPurgeFlowSynchronizer sync = new KestraPurgeFlowSynchronizer(kestraClient, kestraProperties, purgeProperties);

        sync.reconcileIfNeeded();
        assertFalse(sync.isSynced());

        sync.reconcileIfNeeded();
        assertTrue(sync.isSynced());
        verify(kestraClient, times(2)).upsertFlow(anyString());
    }

    @Test
    void reconcileIfNeeded_skipsWhenCredentialsMissing() {
        kestraProperties.setPassword(null);
        KestraPurgeFlowSynchronizer sync = new KestraPurgeFlowSynchronizer(kestraClient, kestraProperties, purgeProperties);

        sync.reconcileIfNeeded();

        assertFalse(sync.isSynced());
        verifyNoInteractions(kestraClient);
    }
}
