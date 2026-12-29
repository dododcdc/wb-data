package com.wbdata.offline.kestra;

import com.wbdata.offline.config.KestraPurgeProperties;
import com.wbdata.offline.service.OfflineFlowInspector;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class KestraPurgeFlowBuilderTest {

    @Test
    @SuppressWarnings("unchecked")
    void build_defaultProperties_generatesSystemAndGlobalPurgeTasks() {
        KestraPurgeProperties props = new KestraPurgeProperties();
        String yaml = KestraPurgeFlowBuilder.build(props);

        OfflineFlowInspector.FlowIdentity identity = new OfflineFlowInspector().parseIdentity(yaml);
        assertEquals("system", identity.namespace());
        assertEquals("wb-data-kestra-purge", identity.flowId());

        Map<String, Object> parsed = new Yaml().load(yaml);
        assertEquals("wb-data-kestra-purge", parsed.get("id"));
        assertEquals("system", parsed.get("namespace"));

        List<Map<String, Object>> triggers = (List<Map<String, Object>>) parsed.get("triggers");
        assertEquals(1, triggers.size());
        assertEquals("io.kestra.plugin.core.trigger.Schedule", triggers.get(0).get("type"));
        assertEquals("50 3 * * *", triggers.get(0).get("cron"));

        List<Map<String, Object>> tasks = (List<Map<String, Object>>) parsed.get("tasks");
        assertEquals(4, tasks.size());

        Map<String, Object> systemExec = tasks.get(0);
        assertEquals("purge_system_executions", systemExec.get("id"));
        assertEquals("io.kestra.plugin.core.execution.PurgeExecutions", systemExec.get("type"));
        assertEquals("system", systemExec.get("namespace"));
        assertEquals("{{ now() | dateAdd(-14, 'DAYS') }}", systemExec.get("endDate"));
        assertEquals(KestraPurgeFlowBuilder.TERMINATED_STATES, systemExec.get("states"));
        assertEquals(Boolean.FALSE, systemExec.get("purgeLog"));
        assertEquals(Boolean.TRUE, systemExec.get("purgeStorage"));
        assertEquals(100, systemExec.get("batchSize"));

        Map<String, Object> systemLogs = tasks.get(1);
        assertEquals("purge_system_logs", systemLogs.get("id"));
        assertEquals("io.kestra.plugin.core.log.PurgeLogs", systemLogs.get("type"));
        assertEquals("system", systemLogs.get("namespace"));
        assertEquals("{{ now() | dateAdd(-14, 'DAYS') }}", systemLogs.get("endDate"));

        Map<String, Object> allExec = tasks.get(2);
        assertEquals("purge_all_executions", allExec.get("id"));
        assertNull(allExec.get("namespace"));
        assertEquals(KestraPurgeFlowBuilder.TERMINATED_STATES, allExec.get("states"));
        assertEquals("{{ now() | dateAdd(-90, 'DAYS') }}", allExec.get("endDate"));

        Map<String, Object> allLogs = tasks.get(3);
        assertEquals("purge_all_logs", allLogs.get("id"));
        assertNull(allLogs.get("namespace"));
        assertEquals("{{ now() | dateAdd(-90, 'DAYS') }}", allLogs.get("endDate"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void build_keepsShortWindowTargetedAtSystemEvenWhenFlowNamespaceIsCustomized() {
        KestraPurgeProperties props = new KestraPurgeProperties();
        props.setNamespace("ops.maintenance");

        Map<String, Object> parsed = new Yaml().load(KestraPurgeFlowBuilder.build(props));
        assertEquals("ops.maintenance", parsed.get("namespace"));
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) parsed.get("tasks");
        assertEquals("system", tasks.get(0).get("namespace"));
        assertEquals("system", tasks.get(1).get("namespace"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void build_whenSystemRetentionNotShorterThanGlobal_skipsRedundantSystemTasks() {
        KestraPurgeProperties props = new KestraPurgeProperties();
        props.setRetentionDays(30);
        props.setSystemRetentionDays(30);

        Map<String, Object> parsed = new Yaml().load(KestraPurgeFlowBuilder.build(props));
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) parsed.get("tasks");
        assertEquals(2, tasks.size());
        assertEquals("purge_all_executions", tasks.get(0).get("id"));
        assertEquals("purge_all_logs", tasks.get(1).get("id"));
    }

    @Test
    void build_rejectsInvalidCronAndIdentifiers() {
        KestraPurgeProperties sixFieldCron = new KestraPurgeProperties();
        sixFieldCron.setCron("0 50 3 * * *");
        assertThrows(IllegalArgumentException.class, () -> KestraPurgeFlowBuilder.build(sixFieldCron));

        KestraPurgeProperties badFlowId = new KestraPurgeProperties();
        badFlowId.setFlowId("bad/flow\nid");
        assertThrows(IllegalArgumentException.class, () -> KestraPurgeFlowBuilder.build(badFlowId));
    }
}
