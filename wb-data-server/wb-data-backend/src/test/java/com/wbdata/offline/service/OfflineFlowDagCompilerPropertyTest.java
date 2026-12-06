package com.wbdata.offline.service;

import com.wbdata.offline.enums.OfflineCrossGroupDependency;
import com.wbdata.offline.enums.OfflineFailurePolicy;
import com.wbdata.offline.enums.OfflineSchedulePeriod;
import com.wbdata.offline.schedule.dto.OfflineFlowDependencyRef;
import com.wbdata.offline.schedule.dto.OfflineFlowSchedule;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OfflineFlowDagCompilerPropertyTest {

    private final OfflineFlowYamlSupport support = new OfflineFlowYamlSupport();
    private final OfflineFlowGraphYaml graphYaml = new OfflineFlowGraphYaml(
            new FlowYamlCodec(),
            new OfflineFlowDependencyYaml(new FlowYamlCodec(), new OfflineFlowScheduleYaml(new FlowYamlCodec())),
            new OfflineNodeTaskCompiler()
    );

    @Property(tries = 120)
    void compileGraphRoundTripsDagNodesAndEdgesInTopologicalOrder(
            @ForAll("validDags") DagFixture dag) {
        String empty = support.buildEmptyFlowYaml("demo_flow", "pg-1");
        String compiled = support.compileGraph(empty, dag.nodes(), dag.edges(), Map.of());
        OfflineFlowYamlSupport.FlowGraph parsed = support.parseGraph(compiled);

        assertThat(parsed.nodes()).extracting(OfflineFlowNode::taskId)
                .containsExactlyInAnyOrderElementsOf(dag.nodes().stream().map(OfflineFlowNode::taskId).toList());
        assertThat(new LinkedHashSet<>(parsed.edges()))
                .isEqualTo(new LinkedHashSet<>(dag.edges()));

        Map<String, Integer> order = new LinkedHashMap<>();
        for (int i = 0; i < parsed.nodes().size(); i++) {
            order.put(parsed.nodes().get(i).taskId(), i);
        }
        for (OfflineFlowYamlSupport.FlowEdge edge : parsed.edges()) {
            assertThat(order.get(edge.source())).isLessThan(order.get(edge.target()));
        }
    }

    @Property(tries = 80)
    void addingBackEdgeOrOrphanEdgeIsDetectedAndRejectedWithoutNpe(
            @ForAll("validDags") DagFixture dag) {
        String empty = support.buildEmptyFlowYaml("demo_flow", "pg-1");

        // Orphan edge must return false from isAcyclicGraph and 400 from compileGraph (never NPE)
        String firstId = dag.nodes().getFirst().taskId();
        List<OfflineFlowYamlSupport.FlowEdge> orphanEdges = List.of(
                new OfflineFlowYamlSupport.FlowEdge("missing_node", firstId));
        assertThat(graphYaml.isAcyclicGraph(dag.nodes(), orphanEdges)).isFalse();
        assertThatThrownBy(() -> support.compileGraph(empty, dag.nodes(), orphanEdges, Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode().value())
                .isEqualTo(400);

        // Self-loop / back-edge cycle must be rejected
        List<OfflineFlowYamlSupport.FlowEdge> cyclicEdges = new ArrayList<>(dag.edges());
        cyclicEdges.add(new OfflineFlowYamlSupport.FlowEdge(firstId, firstId));
        assertThat(graphYaml.isAcyclicGraph(dag.nodes(), cyclicEdges)).isFalse();
        assertThatThrownBy(() -> support.compileGraph(empty, dag.nodes(), cyclicEdges, Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode().value())
                .isEqualTo(400);
    }

    @Property(tries = 60)
    void duplicateAndReservedTaskIdsAreRejected(
            @ForAll("reservedTaskIds") String reservedId) {
        String empty = support.buildEmptyFlowYaml("demo_flow", "pg-1");
        OfflineFlowNode reserved = new OfflineFlowNode(reservedId, "SHELL", "scripts/demo/a.sh", null, null, null);
        assertThatThrownBy(() -> support.compileGraph(empty, List.of(reserved), List.of(), Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode().value())
                .isEqualTo(400);

        OfflineFlowNode dup1 = new OfflineFlowNode("node_a", "SHELL", "scripts/demo/a1.sh", null, null, null);
        OfflineFlowNode dup2 = new OfflineFlowNode("node_a", "SHELL", "scripts/demo/a2.sh", null, null, null);
        assertThatThrownBy(() -> support.compileGraph(empty, List.of(dup1, dup2), List.of(), Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode().value())
                .isEqualTo(400);
    }

    @Property(tries = 80)
    void dependencyGateApplicationIsIdempotentAndStrippedInDebugMode(
            @ForAll("validDags") DagFixture dag,
            @ForAll boolean hasDep,
            @ForAll OfflineFailurePolicy policy) {
        String base = support.buildEmptyFlowYaml("demo_flow", "pg-4");
        String withGraph = support.compileGraph(base, dag.nodes(), dag.edges(), Map.of());
        String scheduled = support.applySchedule(withGraph, new OfflineFlowSchedule(
                "0 2 * * *",
                "Asia/Shanghai",
                true,
                OfflineSchedulePeriod.DAILY,
                false,
                null,
                null
        ));
        List<OfflineFlowDependencyRef> deps = hasDep
                ? List.of(new OfflineFlowDependencyRef(4L, "ods_src"))
                : List.of();
        String once = support.applyDependencyConfig(scheduled, deps, policy, OfflineCrossGroupDependency.ALLOW);
        String twice = support.applyDependencyGate(once);

        assertThat(twice).isEqualTo(once);
        boolean expectGate = !deps.isEmpty() || policy == OfflineFailurePolicy.PAUSE;
        assertThat(once.contains(OfflineFlowDependencyYaml.GATE_TASK_ID)).isEqualTo(expectGate);

        String debug = support.buildDebugFlow(
                once, "wb-debug-g4-bmain-00000000-u1", "_flows/demo/flow.yaml",
                4L, 1L, "main", "rev1", "ALL", List.of());
        assertThat(debug).doesNotContain(OfflineFlowDependencyYaml.GATE_TASK_ID, "triggers:");
    }

    @Provide
    Arbitrary<String> reservedTaskIds() {
        return Arbitraries.of("flow_dag", OfflineFlowDependencyYaml.GATE_TASK_ID);
    }

    @Provide
    Arbitrary<DagFixture> validDags() {
        return Combinators.combine(
                Arbitraries.integers().between(1, 8),
                Arbitraries.longs().between(0L, Long.MAX_VALUE)
        ).as((count, seed) -> {
            List<OfflineFlowNode> nodes = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String id = "node_" + i;
                nodes.add(new OfflineFlowNode(id, "SHELL", "scripts/demo/" + id + ".sh", null, null, null));
            }
            Set<OfflineFlowYamlSupport.FlowEdge> edges = new LinkedHashSet<>();
            long state = seed ^ 0x9e3779b97f4a7c15L;
            for (int i = 0; i < count; i++) {
                for (int j = i + 1; j < count; j++) {
                    state = state * 6364136223846793005L + 1442695040888963407L;
                    if (((state >>> 62) & 1L) == 1L) {
                        edges.add(new OfflineFlowYamlSupport.FlowEdge("node_" + i, "node_" + j));
                    }
                }
            }
            return new DagFixture(nodes, List.copyOf(edges));
        });
    }

    private record DagFixture(List<OfflineFlowNode> nodes, List<OfflineFlowYamlSupport.FlowEdge> edges) {
    }
}
