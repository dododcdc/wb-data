package com.wbdata.offline.kestra;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.offline.config.OfflineKestraProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

class KestraHttpClientTest {

    @Test
    void createExecutionSendsUtf8InputsAsMultipartFields() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, """
                        {
                          "id": "exec-1",
                          "namespace": "demo",
                          "flowId": "daily",
                          "state": {"current": "CREATED"},
                          "inputs": {"name": "李雷", "note": "a&b=1"},
                          "outputs": {"start_sha": "abc123", "end_sha": "abc123"}
                        }
                        """));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        KestraExecutionSnapshot execution = client.createExecution(
                "demo",
                "daily",
                Map.of("name", "李雷\n第二行", "note", "a&b=1"),
                Map.of("wbdataParameterOverrideKeys", "name---note"));

        HttpRequest request = requestCaptor.getValue();
        String contentType = request.headers().firstValue("Content-Type").orElseThrow();
        String boundary = contentType.substring(contentType.indexOf("boundary=") + "boundary=".length());
        String body = new String(readBody(request), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(request.uri()).isEqualTo(
                URI.create("http://localhost:8090/api/v1/main/executions/demo/daily"
                        + "?labels=wbdataParameterOverrideKeys%3Aname---note"));
        assertThat(body)
                .contains("--" + boundary)
                .contains("name=\"name\"")
                .contains("李雷\n第二行")
                .contains("name=\"note\"")
                .contains("a&b=1")
                .endsWith("--" + boundary + "--\r\n");
        assertThat(execution.inputs()).containsEntry("name", "李雷");
        assertThat(execution.outputs()).containsEntry("start_sha", "abc123");
    }

    @Test
    void createExecutionPreservesKestraFailureStatusAndMessage() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(422, "invalid input count"));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThatThrownBy(() -> client.createExecution("demo", "daily", Map.of("count", "bad")))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> assertThat(((ResponseStatusException) error).getStatusCode().value())
                        .isEqualTo(422))
                .hasMessageContaining("invalid input count");
    }

    @Test
    void createExecutionExtractsFriendlyMessageFromKestraValidationJson() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        String body = "{\"message\":\"Invalid entity: id: must match \\\"^[a-zA-Z0-9][a-zA-Z0-9._-]*\\\"\\n\","
                + "\"logref\":null,\"path\":null,\"_links\":{\"self\":{\"href\":\"/api/v1/main/flows\"}},"
                + "\"_embedded\":{\"errors\":[{\"message\":\"must match\",\"path\":\"id\"}]}}";
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(422, body));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThatThrownBy(() -> client.createExecution("demo", "daily", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> {
                    String reason = ((ResponseStatusException) error).getReason();
                    assertThat(reason).isEqualTo("任务标识（id）不合法：仅支持字母、数字、下划线、点、短横线，且需以字母或数字开头");
                    assertThat(reason).doesNotContain("_links", "logref");
                });
    }

    @Test
    void createExecutionUnwrapsDoubleEncodedKestraMessageJson() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        String inner = "{\"message\":\"Invalid type: io.wbdata.kestra.core.IncrementalGitSync: No plugin registered for the defined type\","
                + "\"_links\":{\"self\":{\"href\":\"/api/v1/main/flows\"}}}";
        String body = new ObjectMapper().writeValueAsString(java.util.Map.of("message", inner, "logref", "x"));
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(422, body));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThatThrownBy(() -> client.createExecution("demo", "daily", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> {
                    String reason = ((ResponseStatusException) error).getReason();
                    assertThat(reason).contains("IncrementalGitSync");
                    assertThat(reason).doesNotContain("_links", "\"message\"", "{");
                });
    }

    @Test
    void createExecutionUsesTopLevelMessageFromPlainKestraJson() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(422, "{\"message\":\"Flow flow_demo already exists\",\"_links\":{\"self\":{\"href\":\"/x\"}}}"))
        ;
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThatThrownBy(() -> client.createExecution("demo", "daily", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Flow flow_demo already exists")
                .satisfies(error -> assertThat(((ResponseStatusException) error).getReason()).doesNotContain("_links"));
    }

    @Test
    void createExecutionFallsBackToEmbeddedErrorsWhenTopMessageGeneric() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        String body = "{\"message\":\"Invalid entity\",\"path\":null,"
                + "\"_links\":{\"self\":{\"href\":\"/api/v1/main/flows\"}},"
                + "\"_embedded\":{\"errors\":[{\"message\":\"must match \\\"^[a-zA-Z0-9][a-zA-Z0-9._-]*\\\"\","
                + "\"path\":\"id\",\"_links\":{}}]}}";
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(422, body));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThatThrownBy(() -> client.createExecution("demo", "daily", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> {
                    String reason = ((ResponseStatusException) error).getReason();
                    assertThat(reason).isEqualTo("任务标识（id）不合法：仅支持字母、数字、下划线、点、短横线，且需以字母或数字开头");
                });
    }

    @Test
    void createExecutionHumanizesPluginTypeInEmbeddedErrorsWithoutInternalChain() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        String detail = "No plugin registered for the defined type: 'io.wbdata.kestra.core.IncrementalGitSync'\n"
                + "io.kestra.core.models.flows.FlowWithSource[\"tasks\"]->java.util.ArrayList[3]";
        String body = new ObjectMapper().writeValueAsString(Map.of(
                "message", "Invalid entity",
                "_links", Map.of("self", Map.of("href", "/api/v1/main/flows")),
                "_embedded", Map.of("errors", List.of(Map.of("path", "tasks[0].type", "message", detail)))));
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(422, body));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThatThrownBy(() -> client.createExecution("demo", "daily", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> {
                    String reason = ((ResponseStatusException) error).getReason();
                    assertThat(reason).contains("Kestra 插件类型不可用").contains("IncrementalGitSync");
                    assertThat(reason).doesNotContain("_links", "{", "FlowWithSource", "Invalid entity");
                });
    }

    @Test
    void createExecutionDoesNotBlameFlowIdForNonIdFieldPatternError() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        String body = "{\"message\":\"Invalid entity: namespace: must match \\\"^[a-zA-Z0-9][a-zA-Z0-9._-]*\\\"\","
                + "\"_embedded\":{\"errors\":[{\"path\":\"namespace\",\"message\":\"must match \\\"^[a-zA-Z0-9][a-zA-Z0-9._-]*\\\"\"}]}}";
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(422, body));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThatThrownBy(() -> client.createExecution("demo", "daily", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> {
                    String reason = ((ResponseStatusException) error).getReason();
                    assertThat(reason).contains("namespace").doesNotContain("任务标识（id）", "{", "_links");
                });
    }

    @Test
    void createExecutionDropsRawJsonWhenNestedMessageHasNoDetail() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        String inner = "{\"_links\":{\"self\":{\"href\":\"/api/v1/main/flows\"}}}";
        String body = new ObjectMapper().writeValueAsString(Map.of("message", inner));
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(422, body));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThatThrownBy(() -> client.createExecution("demo", "daily", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> {
                    String reason = ((ResponseStatusException) error).getReason();
                    assertThat(reason).doesNotContain("{", "_links", "\"message\"");
                });
    }

    @Test
    void createExecutionDoesNotLeakHtmlErrorPageIntoMessage() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(502, "<html><body><h1>502 Bad Gateway</h1></body></html>"));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThatThrownBy(() -> client.createExecution("demo", "daily", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> {
                    String reason = ((ResponseStatusException) error).getReason();
                    assertThat(reason).isEqualTo("创建执行失败").doesNotContain("<", "html");
                });
    }

    @Test
    void createExecutionUnwrapsDoubleEncodedMessageInsideEmbeddedErrors() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        String encodedDetail = "{\"message\":\"Invalid type: io.wbdata.kestra.core.MissingPlugin: No plugin registered\"}";
        String body = new ObjectMapper().writeValueAsString(Map.of(
                "message", "",
                "_embedded", Map.of("errors", List.of(Map.of("path", "tasks[0].type", "message", encodedDetail)))));
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(422, body));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThatThrownBy(() -> client.createExecution("demo", "daily", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> {
                    String reason = ((ResponseStatusException) error).getReason();
                    assertThat(reason).contains("Kestra 插件类型不可用").contains("MissingPlugin");
                    assertThat(reason).doesNotContain("{", "_links", "\"message\"");
                });
    }

    @Test
    void validateFlow_postsYamlToKestraValidateEndpoint() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, """
                        [
                          {"constraints": null},
                          {"constraints": "Invalid cron"}
                        ]
                        """));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        List<String> violations = client.validateFlow("id: demo\nnamespace: ns\n");

        HttpRequest request = requestCaptor.getValue();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.uri()).isEqualTo(URI.create("http://localhost:8090/api/v1/main/flows/validate"));
        assertThat(request.headers().firstValue("Content-Type")).contains("application/x-yaml");
        assertThat(violations).containsExactly("Invalid cron");
    }

    @Test
    void deleteFlow_deletesNamespaceFlowAndIgnoresMissingFlow() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(404, ""));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        client.deleteFlow("system", "sync-flows-g4-main");

        HttpRequest request = requestCaptor.getValue();
        assertThat(request.method()).isEqualTo("DELETE");
        assertThat(request.uri()).isEqualTo(URI.create("http://localhost:8090/api/v1/main/flows/system/sync-flows-g4-main"));
    }

    @Test
    void supportsTaskType_mapsDockerPluginToDockerTaskRunner() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, """
                        [
                          {
                            "name": "plugin-docker",
                            "group": "io.kestra.plugin.docker",
                            "tasks": [
                              {"cls": "io.kestra.plugin.docker.Run"}
                            ],
                            "taskRunners": []
                          }
                        ]
                        """));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThat(client.supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker")).isTrue();
    }

    @Test
    void supportsTaskType_readsTaskRunnerClassesWhenKestraExposesThem() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, """
                        [
                          {
                            "name": "plugin-script-shell",
                            "tasks": [],
                            "taskRunners": [
                              {"cls": "io.kestra.plugin.scripts.runner.docker.Docker"}
                            ]
                          }
                        ]
                        """));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThat(client.supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker")).isTrue();
    }

    @Test
    void supportsTaskType_fetchesPluginCatalogOnceAcrossConcurrentCalls() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch inFlight = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(inv -> {
            calls.incrementAndGet();
            inFlight.countDown();
            release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return response(200, """
                    [
                      {
                        "name": "plugin-script-shell",
                        "tasks": [],
                        "taskRunners": [{"cls": "io.kestra.plugin.scripts.runner.docker.Docker"}]
                      }
                    ]
                    """);
        });
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> client.supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker"));
            assertThat(inFlight.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var second = pool.submit(() -> client.supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker"));
            release.countDown();

            assertThat(first.get(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(second.get(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void supportsTaskType_retriesAfterInitialPluginCatalogFailure() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(503, "unavailable"))
                .thenReturn(response(200, """
                        [
                          {
                            "name": "plugin-script-shell",
                            "tasks": [],
                            "taskRunners": [{"cls": "io.kestra.plugin.scripts.runner.docker.Docker"}]
                          }
                        ]
                        """));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThatThrownBy(() -> client.supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker"))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(client.supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker")).isTrue();
        Mockito.verify(httpClient, Mockito.times(2)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    void getExecution_parsesOriginalIdAndAttemptNumber() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, """
                        {
                          "id": "exec-retry-2",
                          "originalId": "exec-origin-1",
                          "namespace": "g4-main",
                          "flowId": "daily",
                          "state": {"current": "SUCCESS"},
                          "metadata": {
                            "attemptNumber": 2,
                            "originalCreatedDate": "2026-11-24T00:00:00Z"
                          }
                        }
                        """));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        KestraExecutionSnapshot snapshot = client.getExecution("exec-retry-2");

        assertThat(snapshot.id()).isEqualTo("exec-retry-2");
        assertThat(snapshot.originalId()).isEqualTo("exec-origin-1");
        assertThat(snapshot.attemptNumber()).isEqualTo(2);
        assertThat(snapshot.status()).isEqualTo("SUCCESS");
    }

    @Test
    void setExecutionLabels_postsJsonArrayToLabelsEndpoint() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, "{}"));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        Map<String, String> labels = new java.util.LinkedHashMap<>();
        labels.put("wbdataForceSuccess", "true");
        labels.put("wbdataForceSuccessBy", "系统管理员");
        client.setExecutionLabels("exec-1", labels);

        HttpRequest request = requestCaptor.getValue();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.uri()).isEqualTo(URI.create("http://localhost:8090/api/v1/main/executions/exec-1/actions/labels"));
        assertThat(request.headers().firstValue("Content-Type")).contains("application/json");
        String body = new String(readBody(request), java.nio.charset.StandardCharsets.UTF_8);
        var tree = new ObjectMapper().readTree(body);
        assertThat(tree.isArray()).isTrue();
        assertThat(tree).hasSize(2);
        assertThat(tree.get(0).get("key").asText()).isEqualTo("wbdataForceSuccess");
        assertThat(tree.get(0).get("value").asText()).isEqualTo("true");
        assertThat(tree.get(1).get("key").asText()).isEqualTo("wbdataForceSuccessBy");
        assertThat(tree.get(1).get("value").asText()).isEqualTo("系统管理员");
    }

    @Test
    void changeExecutionStatus_postsStatusQueryParamAndMapsErrors() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, "{}"))
                .thenReturn(response(409, "conflict"));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        client.changeExecutionStatus("exec-1", "SUCCESS");

        HttpRequest request = requestCaptor.getValue();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.uri()).isEqualTo(
                URI.create("http://localhost:8090/api/v1/main/executions/exec-1/actions/change-status?status=SUCCESS"));

        assertThatThrownBy(() -> client.changeExecutionStatus("exec-1", "SUCCESS"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> assertThat(((ResponseStatusException) error).getStatusCode().value())
                        .isEqualTo(409))
                .hasMessageContaining("conflict");
    }

    @Test
    void searchExecutionsPage_sendsSortAndCsvInFiltersInSingleRequest() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, """
                        {
                          "results": [
                            {
                              "id": "exec-2",
                              "namespace": "g4-main",
                              "flowId": "crm_daily",
                              "state": {"current": "FAILED", "startDate": "2026-11-26T10:00:00Z"}
                            }
                          ],
                          "total": 42
                        }
                        """));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        Map<String, String> filters = new java.util.LinkedHashMap<>();
        filters.put("filters[namespace][IN]", "g4-main,g4-dev");
        filters.put("filters[flowId][REGEX]", "(?i).*crm.*");
        KestraExecutionPage page = client.searchExecutionsPage(filters, 2, 20, "state.startDate:desc");

        HttpRequest request = requestCaptor.getValue();
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.uri().toString()).isEqualTo(
                "http://localhost:8090/api/v1/main/executions/search?page=2&size=20"
                        + "&sort=state.startDate%3Adesc"
                        + "&filters[namespace][IN]=g4-main%2Cg4-dev"
                        + "&filters[flowId][REGEX]=%28%3Fi%29.*crm.*");
        assertThat(page.total()).isEqualTo(42L);
        assertThat(page.results()).extracting(KestraExecutionSnapshot::id).containsExactly("exec-2");
    }

    @Test
    void searchExecutionsPage_clampsZeroOrNegativePageAndSizeToOne() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, """
                        {
                          "results": [],
                          "total": 12
                        }
                        """));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        KestraExecutionPage page = client.searchExecutionsPage(Map.of("filters[state][EQUALS]", "FAILED"), 0, 0, null);

        assertThat(requestCaptor.getValue().uri().toString())
                .isEqualTo("http://localhost:8090/api/v1/main/executions/search?page=1&size=1&filters[state][EQUALS]=FAILED");
        assertThat(page.total()).isEqualTo(12L);
        assertThat(page.results()).isEmpty();
    }

    @Test
    void searchExecutions_stopsAfterTotalReachedAcrossPages() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        StringBuilder firstHundred = new StringBuilder("[");
        for (int i = 0; i < 100; i++) {
            if (i > 0) {
                firstHundred.append(',');
            }
            firstHundred.append("""
                    {"id":"exec-%d","namespace":"g4-main","flowId":"daily","state":{"current":"SUCCESS"}}"""
                    .formatted(i));
        }
        firstHundred.append(']');
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, "{\"results\":" + firstHundred + ",\"total\":101}"))
                .thenReturn(response(200, """
                        {"results":[{"id":"exec-100","namespace":"g4-main","flowId":"daily","state":{"current":"SUCCESS"}}],"total":101}
                        """));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        List<KestraExecutionSnapshot> all = client.searchExecutions(Map.of("filters[namespace][EQUALS]", "g4-main"));

        assertThat(all).hasSize(101);
        assertThat(all.getFirst().id()).isEqualTo("exec-0");
        assertThat(all.getLast().id()).isEqualTo("exec-100");
        Mockito.verify(httpClient, Mockito.times(2)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    void exportNamespaceFlowSources_extractsMatchingNamespaceFlowsFromZip() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        byte[] zip = zipEntries(Map.of(
                "g4-main-daily.yml", "id: daily\nnamespace: g4-main\ntasks: []\n",
                "g4-main-hourly.yml", "id: hourly\nnamespace: g4-main\ntasks: []\n",
                "other-ns-job.yml", "id: leak\nnamespace: other-ns\ntasks: []\n"
        ));
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, zip))
                .thenReturn(response(200, zipEntries(Map.of())));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        Map<String, String> flows = client.exportNamespaceFlowSources("g4-main");

        HttpRequest request = requestCaptor.getValue();
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.timeout()).contains(java.time.Duration.ofSeconds(120));
        assertThat(request.uri()).isEqualTo(
                URI.create("http://localhost:8090/api/v1/main/flows/export/by-query?filters[namespace][EQUALS]=g4-main"));
        assertThat(flows).containsExactlyInAnyOrderEntriesOf(Map.of(
                "daily", "id: daily\nnamespace: g4-main\ntasks: []\n",
                "hourly", "id: hourly\nnamespace: g4-main\ntasks: []\n"
        ));
        assertThat(client.exportNamespaceFlowSources("g4-empty")).isEmpty();
    }

    @Test
    void deleteNamespaceKv_sendsDeleteAndIgnores404() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(404, ""));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        client.deleteNamespaceKv("g4-main", "wbdata_synced_sha");

        HttpRequest request = requestCaptor.getValue();
        assertThat(request.method()).isEqualTo("DELETE");
        assertThat(request.uri()).isEqualTo(
                URI.create("http://localhost:8090/api/v1/main/namespaces/g4-main/kv/wbdata_synced_sha"));
    }

    @Test
    void listNamespaceFlowIds_collectsPagedSearchResultsWithoutFullExport() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        StringBuilder page1Ids = new StringBuilder();
        for (int i = 0; i < 1000; i++) {
            if (i > 0) page1Ids.append(',');
            page1Ids.append("{\"id\":\"f_").append(i).append("\"}");
        }
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, "{\"results\":[" + page1Ids + "],\"total\":1001}"))
                .thenReturn(response(200, "{\"results\":[{\"id\":\"f_1000\"}],\"total\":1001}"));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        List<String> ids = client.listNamespaceFlowIds("g4-main");

        assertThat(ids).hasSize(1001);
        assertThat(ids.getFirst()).isEqualTo("f_0");
        assertThat(ids.getLast()).isEqualTo("f_1000");
        assertThat(requestCaptor.getAllValues()).hasSize(2);
    }

    @Test
    void deleteFlowsBatch_usesBatchEndpointAndFallsBackOn405() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, "[]"))
                .thenReturn(response(405, "Method Not Allowed"))
                .thenReturn(response(204, ""));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        client.deleteFlowsBatch("g4-main", List.of("a", "b"));
        assertThat(requestCaptor.getValue().method()).isEqualTo("DELETE");
        assertThat(requestCaptor.getValue().uri()).isEqualTo(
                URI.create("http://localhost:8090/api/v1/main/flows/delete/by-ids"));

        client.deleteFlowsBatch("g4-main", List.of("fallback_flow"));
        assertThat(requestCaptor.getAllValues().getLast().uri()).isEqualTo(
                URI.create("http://localhost:8090/api/v1/main/flows/g4-main/fallback_flow"));
    }

    private OfflineKestraProperties properties() {
        OfflineKestraProperties properties = new OfflineKestraProperties();
        properties.setBaseUrl("http://localhost:8090");
        properties.setTenant("main");
        properties.setUsername("admin@kestra.io");
        properties.setPassword("Admin1234!");
        return properties;
    }

    private HttpResponse<byte[]> response(int status, String body) {
        return response(status, body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private byte[] zipEntries(Map<String, String> entries) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, java.nio.charset.StandardCharsets.UTF_8)) {
            for (var entry : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(entry.getKey()));
                zos.write(entry.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private HttpResponse<byte[]> response(int status, byte[] bodyBytes) {
        return new HttpResponse<>() {
            @Override
            public int statusCode() {
                return status;
            }

            @Override
            public HttpRequest request() {
                return null;
            }

            @Override
            public Optional<HttpResponse<byte[]>> previousResponse() {
                return Optional.empty();
            }

            @Override
            public HttpHeaders headers() {
                return HttpHeaders.of(java.util.Map.of(), (name, value) -> true);
            }

            @Override
            public byte[] body() {
                return bodyBytes;
            }

            @Override
            public Optional<javax.net.ssl.SSLSession> sslSession() {
                return Optional.empty();
            }

            @Override
            public URI uri() {
                return null;
            }

            @Override
            public HttpClient.Version version() {
                return HttpClient.Version.HTTP_1_1;
            }
        };
    }

    private byte[] readBody(HttpRequest request) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        CompletableFuture<byte[]> completed = new CompletableFuture<>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                output.writeBytes(chunk);
            }

            @Override
            public void onError(Throwable throwable) {
                completed.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                completed.complete(output.toByteArray());
            }
        });
        return completed.join();
    }

    @Test
    void getExecutionParsesFlowRevisionAndGetFlowSourceSupportsRevision() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, """
                        {
                          "id": "exec-rev",
                          "namespace": "g4-main",
                          "flowId": "daily_etl",
                          "flowRevision": 3,
                          "state": {"current": "FAILED"}
                        }
                        """))
                .thenReturn(response(200, """
                        {"source": "id: daily_etl\\nnamespace: g4-main\\n"}
                        """));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        KestraExecutionSnapshot execution = client.getExecution("exec-rev");
        String source = client.getFlowSource("g4-main", "daily_etl", execution.flowRevision());

        assertThat(execution.flowRevision()).isEqualTo(3);
        assertThat(source).contains("id: daily_etl");
        assertThat(requestCaptor.getAllValues().get(1).uri().toString())
                .isEqualTo("http://localhost:8090/api/v1/main/flows/g4-main/daily_etl?source=true&revision=3");
    }

    @Test
    void getNamespaceFileReturnsUtf8ContentAndNullOn404() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, "SELECT 1;\n"))
                .thenReturn(response(404, "not found"));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        String found = client.getNamespaceFile("g4-main", "scripts/demo/node_1.sql");
        String missing = client.getNamespaceFile("g4-main", "/scripts/demo/missing.sql");

        assertThat(found).isEqualTo("SELECT 1;\n");
        assertThat(missing).isNull();
        assertThat(requestCaptor.getAllValues().get(0).uri().toString())
                .isEqualTo("http://localhost:8090/api/v1/main/namespaces/g4-main/files?path=%2Fscripts%2Fdemo%2Fnode_1.sql");
    }

    @Test
    void putNamespaceKvWritesPlainTextValue() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, ""));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        client.putNamespaceKv("g4-dev", "wbdata_env", "dev");
        client.putNamespaceKv("g4-dev", "wbdata_env", "dev:v2 测试");

        HttpRequest request = requestCaptor.getAllValues().get(0);
        assertThat(request.method()).isEqualTo("PUT");
        assertThat(request.uri()).isEqualTo(URI.create("http://localhost:8090/api/v1/main/namespaces/g4-dev/kv/wbdata_env"));
        assertThat(request.headers().firstValue("Content-Type")).hasValueSatisfying(ct -> {
            org.assertj.core.api.Assertions.assertThat(ct).startsWith("text/plain");
        });
        assertThat(new String(readBody(request), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("dev");
        assertThat(new String(readBody(requestCaptor.getAllValues().get(1)),
                java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("dev:v2 测试");
    }

    @Test
    void getNamespaceKvReadsValueAndReturnsNullOn404() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, "{\"type\":\"STRING\",\"value\":\"dev:v2 测试\",\"revision\":3}"))
                .thenReturn(response(404, "{\"message\":\"Not Found\"}"))
                .thenReturn(response(500, "{\"message\":\"boom\"}"));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThat(client.getNamespaceKv("g4-dev", "wbdata_env")).isEqualTo("dev:v2 测试");
        assertThat(client.getNamespaceKv("g4-dev", "wbdata_env")).isNull();
        assertThatThrownBy(() -> client.getNamespaceKv("g4-dev", "wbdata_env"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);

        HttpRequest first = requestCaptor.getAllValues().get(0);
        assertThat(first.method()).isEqualTo("GET");
        assertThat(first.uri()).isEqualTo(URI.create("http://localhost:8090/api/v1/main/namespaces/g4-dev/kv/wbdata_env"));
        assertThat(first.headers().firstValue("Accept")).hasValue("application/json");
    }

    @Test
    void supportsKestra2xPaginatedPluginsActionsStructuredFiltersAndProblemJson() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, """
                        {
                          "results": [
                            {
                              "group": "io.kestra.plugin.core",
                              "tasks": [{"cls": "io.kestra.plugin.core.log.Log"}],
                              "taskRunners": [{"cls": "io.kestra.plugin.scripts.runner.docker.Docker"}]
                            }
                          ],
                          "total": 2
                        }
                        """))
                .thenReturn(response(200, """
                        {
                          "results": [
                            {
                              "group": "io.wbdata.kestra",
                              "tasks": [{"cls": "io.wbdata.kestra.core.WaitUpstream"}]
                            }
                          ],
                          "total": 2
                        }
                        """))
                .thenReturn(response(202, ""))
                .thenReturn(response(200, """
                        {"results": [{"id": "flow_1"}], "total": 1}
                        """))
                .thenReturn(response(200, """
                        {"results": [], "total": 0}
                        """))
                .thenReturn(response(404, """
                        {"type":"https://kestra.io/docs/api-reference/problems/not-found","title":"Resource not found","status":404,"detail":"Requested Flow is not found."}
                        """))
                .thenReturn(response(403, """
                        {"type":"https://kestra.io/docs/api-reference/problems/forbidden","title":"Access denied","status":403}
                        """));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        assertThat(client.supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker")).isTrue();
        assertThat(client.supportsTaskType("io.wbdata.kestra.core.WaitUpstream")).isTrue();

        client.killExecution("exec-2x");
        assertThat(client.listNamespaceFlowIds("g4-main")).containsExactly("flow_1");

        Map<String, String> legacyDateFilters = new java.util.LinkedHashMap<>();
        legacyDateFilters.put("filters[namespace][EQUALS]", "g4-main");
        legacyDateFilters.put("startDate", "2026-01-01T00:00:00Z");
        legacyDateFilters.put("endDate", "2026-01-02T00:00:00Z");
        client.searchExecutionsPage(legacyDateFilters, 1, 10, "state.startDate:desc");

        assertThatThrownBy(() -> client.getExecution("missing-exec"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Requested Flow is not found.");
        assertThatThrownBy(() -> client.getExecution("forbidden-exec"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Access denied");

        List<HttpRequest> requests = requestCaptor.getAllValues();
        assertThat(requests.get(0).uri()).isEqualTo(URI.create("http://localhost:8090/api/v1/plugins"));
        assertThat(requests.get(1).uri()).isEqualTo(URI.create("http://localhost:8090/api/v1/plugins?page=2&size=1000"));
        assertThat(requests.get(2).method()).isEqualTo("DELETE");
        assertThat(requests.get(2).uri()).isEqualTo(
                URI.create("http://localhost:8090/api/v1/main/executions/exec-2x/actions/kill"));
        assertThat(requests.get(3).uri().toString())
                .contains("/flows/search?filters[namespace][EQUALS]=g4-main");
        assertThat(requests.get(4).uri().toString())
                .contains("filters[startDate][GREATER_THAN_OR_EQUAL_TO]=2026-01-01T00%3A00%3A00Z")
                .contains("filters[endDate][LESS_THAN_OR_EQUAL_TO]=2026-01-02T00%3A00%3A00Z");
    }

    @Test
    void getExecutionOutputs_fetchesKestra2xOutputsEndpointAndHandles404() throws Exception {
        HttpClient httpClient = Mockito.mock(HttpClient.class);
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response(200, "{\"start_sha\":\"aaa111\",\"end_sha\":\"bbb222\",\"sync_mode\":\"INCREMENTAL\"}"))
                .thenReturn(response(404, "{}"));
        KestraHttpClient client = new KestraHttpClient(properties(), new ObjectMapper(), httpClient);

        Map<String, String> outputs = client.getExecutionOutputs("exec-2x-out");
        Map<String, String> missing = client.getExecutionOutputs("exec-missing");

        assertThat(outputs).containsEntry("start_sha", "aaa111")
                .containsEntry("end_sha", "bbb222")
                .containsEntry("sync_mode", "INCREMENTAL");
        assertThat(missing).isEmpty();
        assertThat(requestCaptor.getAllValues().get(0).uri())
                .isEqualTo(URI.create("http://localhost:8090/api/v1/main/outputs/executions/exec-2x-out"));
    }
}
