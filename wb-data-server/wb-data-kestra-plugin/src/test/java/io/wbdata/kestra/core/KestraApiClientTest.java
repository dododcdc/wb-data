package io.wbdata.kestra.core;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.kestra.core.models.flows.State;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.SDK;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KestraApiClientTest {

    private HttpServer server;
    private String baseUrl;
    private final Map<String, String> flows = new ConcurrentHashMap<>();
    private final Map<String, String> kvs = new ConcurrentHashMap<>();
    private final AtomicReference<String> lastAuthHeader = new AtomicReference<>();
    private final AtomicReference<String> lastSearchQuery = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        server.createContext("/api/v1/main/flows", exchange -> {
            lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            String suffix = path.substring("/api/v1/main/flows".length());

            if ("POST".equals(method) && (suffix.isEmpty() || "/".equals(suffix))) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String id = IncrementalGitSync.extractFlowId("flow.yaml", body);
                flows.put("g4-main/" + id, body);
                respond(exchange, 200, "{\"id\":\"" + id + "\"}");
                return;
            }
            if (suffix.startsWith("/")) {
                String[] parts = suffix.substring(1).split("/");
                if (parts.length == 1 && "GET".equals(method)) {
                    String ns = parts[0];
                    StringBuilder json = new StringBuilder("[");
                    boolean first = true;
                    for (String key : flows.keySet()) {
                        if (key.startsWith(ns + "/")) {
                            if (!first) {
                                json.append(',');
                            }
                            first = false;
                            json.append("{\"id\":\"").append(key.substring(ns.length() + 1)).append("\"}");
                        }
                    }
                    json.append("]");
                    respond(exchange, 200, json.toString());
                    return;
                }
                if (parts.length == 2) {
                    String key = parts[0] + "/" + parts[1];
                    if ("PUT".equals(method)) {
                        if (!flows.containsKey(key)) {
                            respond(exchange, 404, "{\"message\":\"Not Found\"}");
                            return;
                        }
                        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        flows.put(key, body);
                        respond(exchange, 200, "{\"id\":\"" + parts[1] + "\"}");
                        return;
                    }
                    if ("DELETE".equals(method)) {
                        if (flows.remove(key) == null) {
                            respond(exchange, 404, "{\"message\":\"Not Found\"}");
                        } else {
                            respond(exchange, 204, "");
                        }
                        return;
                    }
                    if ("GET".equals(method)) {
                        if ("g2-main/hourly_src".equals(key)) {
                            respond(exchange, 200, """
                                    {
                                      "id": "hourly_src",
                                      "namespace": "g2-main",
                                      "labels": [
                                        {"key": "wbdataSchedulePeriod", "value": "HOURLY"}
                                      ],
                                      "triggers": [
                                        {
                                          "id": "schedule",
                                          "type": "io.kestra.plugin.core.trigger.Schedule",
                                          "cron": "0 1,5 * * *",
                                          "timezone": "Asia/Shanghai"
                                        }
                                      ]
                                    }
                                    """);
                            return;
                        }
                        respond(exchange, 404, "{\"message\":\"Not Found\"}");
                        return;
                    }
                }
            }
            respond(exchange, 404, "{}");
        });

        server.createContext("/api/v1/main/executions/search", exchange -> {
            lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastSearchQuery.set(exchange.getRequestURI().getRawQuery());
            respond(exchange, 200, """
                    {
                      "total": 1,
                      "results": [
                        {
                          "id": "exec-1",
                          "namespace": "g2-main",
                          "flowId": "hourly_src",
                          "state": {"current": "SUCCESS"},
                          "inputs": {"wbdata_planned_time": "2026-10-06T05:00:00+08:00[Asia/Shanghai]"},
                          "trigger": {
                            "type": "io.kestra.plugin.core.trigger.Schedule",
                            "variables": {"date": "2026-10-06T05:00:00+08:00[Asia/Shanghai]"}
                          }
                        }
                      ]
                    }
                    """);
        });

        server.createContext("/api/v1/main/namespaces", exchange -> {
            lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            String key = path.substring("/api/v1/main/namespaces/".length());
            if ("PUT".equals(method)) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                kvs.put(key, body);
                respond(exchange, 200, "");
                return;
            }
            if ("GET".equals(method)) {
                String val = kvs.get(key);
                if (val == null) {
                    respond(exchange, 404, "{\"detail\":\"Not Found\"}");
                } else {
                    // Stored body is JSON-quoted string (e.g. "\"1234567e12\""), mimicking Kestra KVType.STRING
                    respond(exchange, 200, "{\"type\":\"STRING\",\"value\":" + val + "}");
                }
                return;
            }
            respond(exchange, 404, "{}");
        });

        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void resolvesSdkBasicAuthAndSupportsFlowCrudAndExecutionSearch() throws Exception {
        RunContext rc = mock(RunContext.class);
        SDK sdk = mock(SDK.class);
        when(rc.sdk()).thenReturn(sdk);
        when(sdk.defaultAuthentication()).thenReturn(Optional.of(new SDK.Auth(
                Optional.of(baseUrl + "/"),
                Optional.empty(),
                Optional.of("admin@kestra.io"),
                Optional.of("s3cr3t")
        )));

        KestraApiClient client = KestraApiClient.fromRunContext(rc);

        // Create (PUT 404 -> POST) then update (PUT 200)
        client.upsertFlow("main", "g4-main", "flow_a", "id: flow_a\nnamespace: g4-main\ntasks: []\n");
        client.upsertFlow("main", "g4-main", "flow_a", "id: flow_a\nnamespace: g4-main\ndescription: v2\ntasks: []\n");
        assertThat(flows.get("g4-main/flow_a")).contains("description: v2");
        assertThat(lastAuthHeader.get()).isEqualTo("Basic " + Base64.getEncoder().encodeToString("admin@kestra.io:s3cr3t".getBytes(StandardCharsets.UTF_8)));

        // List & delete
        assertThat(client.listFlowIds("main", "g4-main")).containsExactly("flow_a");
        assertThat(client.deleteFlowIfExists("main", "g4-main", "flow_a")).isTrue();
        assertThat(client.deleteFlowIfExists("main", "g4-main", "flow_a")).isFalse();

        // KV read/write via REST API (JSON-quoted to prevent Ion numeric coercion on scientific-like SHAs)
        assertThat(client.getNamespaceKv("main", "g4-main", "wbdata_synced_sha")).isEmpty();
        client.putNamespaceKv("main", "g4-main", "wbdata_synced_sha", "1234567e12");
        assertThat(kvs.get("g4-main/kv/wbdata_synced_sha")).isEqualTo("\"1234567e12\"");
        assertThat(client.getNamespaceKv("main", "g4-main", "wbdata_synced_sha")).contains("1234567e12");

        // Flow schedule lookup
        Optional<KestraApiClient.FlowScheduleMetadata> meta = client.findFlowSchedule(
                "main", "g2-main", "hourly_src", WaitUpstream.SCHEDULE_PERIOD_LABEL);
        assertThat(meta).isPresent();
        assertThat(meta.get().hasScheduleTrigger()).isTrue();
        assertThat(meta.get().cron()).isEqualTo("0 1,5 * * *");
        assertThat(meta.get().timezone()).isEqualTo("Asia/Shanghai");
        assertThat(meta.get().schedulePeriodLabel()).isEqualTo("HOURLY");
        assertThat(client.findFlowSchedule("main", "g2-main", "missing", WaitUpstream.SCHEDULE_PERIOD_LABEL)).isEmpty();

        // Execution search uses Kestra 2.x structured filters + explicit timeRange=ALL
        List<KestraApiClient.ExecutionSummary> executions = client.findExecutionsByFlow("main", "g2-main", "hourly_src", 50);
        assertThat(executions).hasSize(1);
        assertThat(executions.getFirst().state()).isEqualTo(State.Type.SUCCESS);
        assertThat(executions.getFirst().inputs()).containsEntry("wbdata_planned_time", "2026-10-06T05:00:00+08:00[Asia/Shanghai]");
        assertThat(lastSearchQuery.get())
                .contains("filters[timeRange][EQUALS]=ALL")
                .contains("filters[namespace][EQUALS]=g2-main")
                .contains("filters[flowId][EQUALS]=hourly_src")
                .contains("sort=state.startDate%3Adesc");
    }

    @Test
    void prefersSdkApiTokenOverBasicAuth() throws Exception {
        RunContext rc = mock(RunContext.class);
        SDK sdk = mock(SDK.class);
        when(rc.sdk()).thenReturn(sdk);
        when(sdk.defaultAuthentication()).thenReturn(Optional.of(new SDK.Auth(
                Optional.of(baseUrl),
                Optional.of("tok-123"),
                Optional.of("ignored-user"),
                Optional.of("ignored-pass")
        )));

        KestraApiClient client = KestraApiClient.fromRunContext(rc);
        client.listFlowIds("main", "g4-main");
        assertThat(lastAuthHeader.get()).isEqualTo("Bearer tok-123");
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } else {
            exchange.close();
        }
    }
}
