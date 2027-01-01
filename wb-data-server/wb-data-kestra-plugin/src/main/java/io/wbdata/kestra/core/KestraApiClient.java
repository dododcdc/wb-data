package io.wbdata.kestra.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kestra.core.models.flows.State;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.SDK;

import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Kestra 2.x 标准控制面 REST 客户端。
 * <p>
 * 优先从 {@link RunContext#sdk()} 读取服务端统一配置的 {@code kestra.tasks.sdk.authentication}
 * （url / api-token / username / password），彻底摆脱对 1.x {@code DefaultRunContext} 与内部 DB Repository 的强耦合。
 */
public class KestraApiClient {

    public static final String DEFAULT_BASE_URL = "http://127.0.0.1:8080";
    public static final String DEFAULT_TENANT = "main";
    private static final String SCHEDULE_TRIGGER_TYPE = "io.kestra.plugin.core.trigger.Schedule";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final HttpClient SHARED_HTTP_CLIENT = createDefaultHttpClient();

    private final HttpClient httpClient;
    private final String baseUrl;
    private final String authorizationHeader;

    public KestraApiClient(String baseUrl, String authorizationHeader) {
        this(SHARED_HTTP_CLIENT, baseUrl, authorizationHeader);
    }

    public KestraApiClient(HttpClient httpClient, String baseUrl, String authorizationHeader) {
        this.httpClient = httpClient;
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.authorizationHeader = authorizationHeader == null || authorizationHeader.isBlank()
                ? null
                : authorizationHeader.trim();
    }

    public static KestraApiClient fromRunContext(RunContext runContext) {
        return fromRunContext(runContext, SHARED_HTTP_CLIENT, System::getenv);
    }

    static KestraApiClient fromRunContext(RunContext runContext,
                                          HttpClient httpClient,
                                          UnaryOperator<String> envLookup) {
        Optional<SDK.Auth> authOpt = Optional.empty();
        if (runContext != null && runContext.sdk() != null) {
            Optional<SDK.Auth> candidate = runContext.sdk().defaultAuthentication();
            if (candidate != null) {
                authOpt = candidate;
            }
        }
        String url = authOpt.flatMap(SDK.Auth::url)
                .filter(v -> !v.isBlank())
                .or(() -> firstNonBlankEnv(envLookup, "WB_DATA_KESTRA_SDK_URL", "KESTRA_URL"))
                .orElse(DEFAULT_BASE_URL);

        String authHeader = resolveAuthorizationHeader(authOpt.orElse(null), envLookup);
        return new KestraApiClient(httpClient, url, authHeader);
    }

    public void upsertFlow(String tenantId, String namespace, String flowId, String yamlSource)
            throws IOException, InterruptedException {
        String tenant = normalizeTenant(tenantId);
        String flowPath = "/api/v1/" + encodeSegment(tenant) + "/flows/"
                + encodeSegment(namespace) + "/" + encodeSegment(flowId);
        HttpResponse<String> putResponse = send("PUT", flowPath, yamlSource, "application/x-yaml", "application/json");
        if (isSuccess(putResponse.statusCode())) {
            return;
        }
        if (putResponse.statusCode() != 404) {
            throw toApiException("PUT", flowPath, putResponse);
        }

        String createPath = "/api/v1/" + encodeSegment(tenant) + "/flows";
        HttpResponse<String> postResponse = send("POST", createPath, yamlSource, "application/x-yaml", "application/json");
        if (isSuccess(postResponse.statusCode())) {
            return;
        }
        if (postResponse.statusCode() == 409
                || (postResponse.body() != null && postResponse.body().contains("Flow id already exists"))) {
            HttpResponse<String> retryPut = send("PUT", flowPath, yamlSource, "application/x-yaml", "application/json");
            if (isSuccess(retryPut.statusCode())) {
                return;
            }
            throw toApiException("PUT", flowPath, retryPut);
        }
        throw toApiException("POST", createPath, postResponse);
    }

    public boolean deleteFlowIfExists(String tenantId, String namespace, String flowId)
            throws IOException, InterruptedException {
        String tenant = normalizeTenant(tenantId);
        String flowPath = "/api/v1/" + encodeSegment(tenant) + "/flows/"
                + encodeSegment(namespace) + "/" + encodeSegment(flowId);
        HttpResponse<String> response = send("DELETE", flowPath, null, null, "application/json");
        if (isSuccess(response.statusCode())) {
            return true;
        }
        if (response.statusCode() == 404) {
            return false;
        }
        throw toApiException("DELETE", flowPath, response);
    }

    public List<String> listFlowIds(String tenantId, String namespace)
            throws IOException, InterruptedException {
        String tenant = normalizeTenant(tenantId);
        String path = "/api/v1/" + encodeSegment(tenant) + "/flows/" + encodeSegment(namespace);
        HttpResponse<String> response = send("GET", path, null, null, "application/json");
        if (response.statusCode() == 404) {
            return List.of();
        }
        if (!isSuccess(response.statusCode())) {
            throw toApiException("GET", path, response);
        }
        JsonNode root = OBJECT_MAPPER.readTree(response.body());
        JsonNode array = root.isArray() ? root : root.path("results");
        if (!array.isArray()) {
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        for (JsonNode item : array) {
            String id = textOrNull(item.path("id"));
            if (id != null && !id.isBlank()) {
                ids.add(id);
            }
        }
        return ids;
    }

    public Optional<String> getNamespaceKv(String tenantId, String namespace, String key)
            throws IOException, InterruptedException {
        String tenant = normalizeTenant(tenantId);
        String path = "/api/v1/" + encodeSegment(tenant) + "/namespaces/"
                + encodeSegment(namespace) + "/kv/" + encodeSegment(key);
        HttpResponse<String> response = send("GET", path, null, null, "application/json");
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        if (!isSuccess(response.statusCode())) {
            throw toApiException("GET", path, response);
        }
        JsonNode root = OBJECT_MAPPER.readTree(response.body());
        String value = textOrNull(root.path("value"));
        return (value == null || value.isBlank()) ? Optional.empty() : Optional.of(value);
    }

    public void putNamespaceKv(String tenantId, String namespace, String key, String value)
            throws IOException, InterruptedException {
        String tenant = normalizeTenant(tenantId);
        String path = "/api/v1/" + encodeSegment(tenant) + "/namespaces/"
                + encodeSegment(namespace) + "/kv/" + encodeSegment(key);
        // Kestra 2.x parses unquoted text/plain as Ion (coercing numeric/scientific SHAs to NUMBER).
        // JSON-quoting guarantees KVType.STRING.
        String quoted = OBJECT_MAPPER.writeValueAsString(value == null ? "" : value);
        HttpResponse<String> response = send("PUT", path, quoted, "text/plain", "application/json");
        if (!isSuccess(response.statusCode())) {
            throw toApiException("PUT", path, response);
        }
    }

    public Optional<FlowScheduleMetadata> findFlowSchedule(String tenantId,
                                                           String namespace,
                                                           String flowId,
                                                           String periodLabelKey)
            throws IOException, InterruptedException {
        String tenant = normalizeTenant(tenantId);
        String path = "/api/v1/" + encodeSegment(tenant) + "/flows/"
                + encodeSegment(namespace) + "/" + encodeSegment(flowId);
        HttpResponse<String> response = send("GET", path, null, null, "application/json");
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        if (!isSuccess(response.statusCode())) {
            throw toApiException("GET", path, response);
        }
        JsonNode root = OBJECT_MAPPER.readTree(response.body());
        String resolvedId = textOrNull(root.path("id"));
        String resolvedNs = textOrNull(root.path("namespace"));
        String cron = null;
        String timezone = null;
        boolean hasScheduleTrigger = false;

        JsonNode triggers = root.path("triggers");
        if (triggers.isArray()) {
            for (JsonNode trigger : triggers) {
                if (SCHEDULE_TRIGGER_TYPE.equals(textOrNull(trigger.path("type")))) {
                    hasScheduleTrigger = true;
                    cron = textOrNull(trigger.path("cron"));
                    timezone = textOrNull(trigger.path("timezone"));
                    break;
                }
            }
        }

        String periodLabel = extractLabelValue(root.path("labels"), periodLabelKey);
        return Optional.of(new FlowScheduleMetadata(
                resolvedId != null ? resolvedId : flowId,
                resolvedNs != null ? resolvedNs : namespace,
                hasScheduleTrigger,
                cron,
                timezone,
                periodLabel
        ));
    }

    public List<ExecutionSummary> findExecutionsByFlow(String tenantId,
                                                       String namespace,
                                                       String flowId,
                                                       int pageSize)
            throws IOException, InterruptedException {
        String tenant = normalizeTenant(tenantId);
        int safeSize = Math.max(1, pageSize);
        // Explicit timeRange=ALL avoids Kestra 2.x default 8-day cutoff for monthly/long-interval gates.
        String path = "/api/v1/" + encodeSegment(tenant) + "/executions/search"
                + "?page=1"
                + "&size=" + safeSize
                + "&sort=" + encodeQuery("state.startDate:desc")
                + "&filters[timeRange][EQUALS]=ALL"
                + "&filters[namespace][EQUALS]=" + encodeQuery(namespace)
                + "&filters[flowId][EQUALS]=" + encodeQuery(flowId);
        HttpResponse<String> response = send("GET", path, null, null, "application/json");
        if (!isSuccess(response.statusCode())) {
            throw toApiException("GET", path, response);
        }
        JsonNode root = OBJECT_MAPPER.readTree(response.body());
        JsonNode results = root.path("results");
        if (!results.isArray()) {
            return List.of();
        }
        List<ExecutionSummary> summaries = new ArrayList<>();
        for (JsonNode item : results) {
            String execId = textOrNull(item.path("id"));
            State.Type stateType = parseStateType(textOrNull(item.path("state").path("current")));
            Map<String, Object> inputs = parseFlatMap(item.path("inputs"));
            Object triggerDate = null;
            JsonNode triggerVars = item.path("trigger").path("variables");
            if (triggerVars.isObject() && triggerVars.hasNonNull("date")) {
                triggerDate = triggerVars.get("date").asText();
            }
            summaries.add(new ExecutionSummary(execId, stateType, inputs, triggerDate));
        }
        return summaries;
    }

    private HttpResponse<String> send(String method,
                                      String path,
                                      String body,
                                      String contentType,
                                      String accept) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(REQUEST_TIMEOUT);
        if (authorizationHeader != null) {
            builder.header("Authorization", authorizationHeader);
        }
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        if (accept != null) {
            builder.header("Accept", accept);
        }
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        builder.method(method, publisher);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static IOException toApiException(String method, String path, HttpResponse<String> response) {
        String snippet = response.body() == null ? "" : response.body().trim();
        if (snippet.length() > 400) {
            snippet = snippet.substring(0, 400) + "...";
        }
        return new IOException("Kestra API " + method + " " + path + " 失败 (HTTP "
                + response.statusCode() + ")" + (snippet.isEmpty() ? "" : ": " + snippet));
    }

    private static String resolveAuthorizationHeader(SDK.Auth auth, UnaryOperator<String> envLookup) {
        if (auth != null) {
            Optional<String> token = auth.apiToken().filter(v -> !v.isBlank());
            if (token.isPresent()) {
                return "Bearer " + token.get().trim();
            }
            Optional<String> user = auth.username().filter(v -> !v.isBlank());
            Optional<String> pass = auth.password().filter(v -> !v.isBlank());
            if (user.isPresent() && pass.isPresent()) {
                return basicHeader(user.get(), pass.get());
            }
        }
        Optional<String> envToken = firstNonBlankEnv(envLookup, "WB_DATA_KESTRA_SDK_API_TOKEN");
        if (envToken.isPresent()) {
            return "Bearer " + envToken.get();
        }
        Optional<String> envUser = firstNonBlankEnv(envLookup, "WB_DATA_KESTRA_SDK_USERNAME");
        Optional<String> envPass = firstNonBlankEnv(envLookup, "WB_DATA_KESTRA_SDK_PASSWORD");
        if (envUser.isPresent() && envPass.isPresent()) {
            return basicHeader(envUser.get(), envPass.get());
        }
        return null;
    }

    private static String basicHeader(String username, String password) {
        String raw = username + ":" + password;
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static Optional<String> firstNonBlankEnv(UnaryOperator<String> envLookup, String... keys) {
        if (envLookup == null) {
            return Optional.empty();
        }
        for (String key : keys) {
            String value = envLookup.apply(key);
            if (value != null && !value.isBlank()) {
                return Optional.of(value.trim());
            }
        }
        return Optional.empty();
    }

    private static String normalizeBaseUrl(String baseUrl) {
        String effective = (baseUrl == null || baseUrl.isBlank()) ? DEFAULT_BASE_URL : baseUrl.trim();
        while (effective.endsWith("/")) {
            effective = effective.substring(0, effective.length() - 1);
        }
        return effective;
    }

    static String normalizeTenant(String tenantId) {
        return (tenantId == null || tenantId.isBlank()) ? DEFAULT_TENANT : tenantId.trim();
    }

    private static boolean isSuccess(int statusCode) {
        return statusCode >= 200 && statusCode < 300;
    }

    private static String encodeSegment(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String encodeQuery(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        return node.asText();
    }

    private static String extractLabelValue(JsonNode labelsNode, String key) {
        if (labelsNode == null || labelsNode.isNull() || labelsNode.isMissingNode()) {
            return null;
        }
        if (labelsNode.isArray()) {
            for (JsonNode entry : labelsNode) {
                if (key.equals(textOrNull(entry.path("key")))) {
                    return textOrNull(entry.path("value"));
                }
            }
        } else if (labelsNode.isObject() && labelsNode.hasNonNull(key)) {
            return textOrNull(labelsNode.get(key));
        }
        return null;
    }

    private static Map<String, Object> parseFlatMap(JsonNode node) {
        if (node == null || !node.isObject() || node.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> map = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> {
            JsonNode val = entry.getValue();
            if (val != null && !val.isNull()) {
                map.put(entry.getKey(), val.isValueNode() ? val.asText() : val.toString());
            }
        });
        return map;
    }

    private static State.Type parseStateType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return State.Type.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static HttpClient createDefaultHttpClient() {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .proxy(new NoProxySelector())
                .build();
    }

    private static final class NoProxySelector extends ProxySelector {
        @Override
        public List<Proxy> select(URI uri) {
            return List.of(Proxy.NO_PROXY);
        }

        @Override
        public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
            // No-op
        }
    }

    public record FlowScheduleMetadata(
            String id,
            String namespace,
            boolean hasScheduleTrigger,
            String cron,
            String timezone,
            String schedulePeriodLabel
    ) {
    }

    public record ExecutionSummary(
            String id,
            State.Type state,
            Map<String, Object> inputs,
            Object triggerDate
    ) {
    }
}
