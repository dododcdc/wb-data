package com.wbdata.offline.kestra;

import com.wbdata.offline.service.OfflineFlowInspector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.offline.config.OfflineKestraProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Kestra API 的 HTTP 传输层：认证、请求发送、错误映射与端点路径拼装。
 * JSON payload 解析见 {@link KestraPayloadParser}，multipart 构造见 {@link KestraMultipartBodies}。
 */
@Slf4j
@Service
public class KestraHttpClient implements KestraClient {

    private static final int FULL_SEARCH_PAGE_SIZE = 100;
    private static final int FLOW_LIST_PAGE_SIZE = 1000;
    private static final int DELETE_BATCH_SIZE = 200;
    private static final int MAX_FULL_SEARCH_PAGES = 100;
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration EXPORT_REQUEST_TIMEOUT = Duration.ofSeconds(120);
    private static final int MAX_ZIP_ENTRY_BYTES = 10 * 1024 * 1024;
    private static final int MAX_ZIP_TOTAL_BYTES = 256 * 1024 * 1024;

    private final OfflineKestraProperties properties;
    private final ObjectMapper objectMapper;
    private final KestraPayloadParser payloadParser;
    private final HttpClient httpClient;
    private final OfflineFlowInspector flowInspector = new OfflineFlowInspector();
    private final ReentrantLock taskTypesLock = new ReentrantLock();
    private volatile Set<String> cachedTaskTypes;

    @Autowired
    public KestraHttpClient(OfflineKestraProperties properties, ObjectMapper objectMapper) {
        this(
                properties,
                objectMapper,
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .proxy(new NoProxySelector())
                        .build()
        );
    }

    KestraHttpClient(OfflineKestraProperties properties, ObjectMapper objectMapper, HttpClient httpClient) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.payloadParser = new KestraPayloadParser(objectMapper);
        this.httpClient = httpClient;
    }

    @Override
    public void upsertFlow(String source) {
        ensureCredentialsConfigured();
        OfflineFlowInspector.FlowIdentity identity = flowInspector.parseIdentity(source);
        HttpResponse<byte[]> createResponse = send(
                "POST",
                "/api/v1/" + properties.getTenant() + "/flows",
                source.getBytes(StandardCharsets.UTF_8),
                "application/x-yaml",
                "application/json"
        );
        if (isSuccessful(createResponse.statusCode())) {
            return;
        }
        if (!shouldRetryFlowUpdate(createResponse)) {
            throw toKestraException(createResponse, "创建任务失败");
        }

        HttpResponse<byte[]> updateResponse = send(
                "PUT",
                "/api/v1/" + properties.getTenant() + "/flows/"
                        + encode(identity.namespace()) + "/" + encode(identity.flowId()),
                source.getBytes(StandardCharsets.UTF_8),
                "application/x-yaml",
                "application/json"
        );
        if (!isSuccessful(updateResponse.statusCode())) {
            throw toKestraException(updateResponse, "更新任务失败");
        }
    }

    @Override
    public void deleteFlow(String namespace, String flowId) {
        ensureCredentialsConfigured();
        HttpResponse<byte[]> response = send(
                "DELETE",
                "/api/v1/" + properties.getTenant() + "/flows/" + encode(namespace) + "/" + encode(flowId),
                null,
                null,
                "application/json"
        );
        if (!(response.statusCode() == 200 || response.statusCode() == 204 || response.statusCode() == 404)) {
            throw toKestraException(response, "删除任务失败");
        }
    }

    @Override
    public List<String> validateFlow(String source) {
        ensureCredentialsConfigured();
        HttpResponse<byte[]> response = send(
                "POST",
                "/api/v1/" + properties.getTenant() + "/flows/validate",
                source.getBytes(StandardCharsets.UTF_8),
                "application/x-yaml",
                "application/json"
        );
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "校验任务失败");
        }
        return payloadParser.readViolations(response.body());
    }

    @Override
    public void upsertNamespaceFile(String namespace, String path, String content) {
        ensureCredentialsConfigured();
        String boundary = "----wb-data-file-" + UUID.randomUUID().toString().replace("-", "");
        byte[] body = KestraMultipartBodies.fileUploadBody(boundary, path, content);
        HttpResponse<byte[]> response = send(
                "POST",
                "/api/v1/" + properties.getTenant() + "/namespaces/" + encode(namespace) + "/files?path=" + encodeQueryParam(path),
                body,
                "multipart/form-data; boundary=" + boundary,
                "application/json"
        );
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "上传命名空间文件失败");
        }
    }

    @Override
    public void putNamespaceKv(String namespace, String key, String value) {
        ensureCredentialsConfigured();
        byte[] body = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        HttpResponse<byte[]> response = send(
                "PUT",
                "/api/v1/" + properties.getTenant() + "/namespaces/" + encode(namespace) + "/kv/" + encode(key),
                body,
                "text/plain",
                "application/json"
        );
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "写入命名空间环境变量失败");
        }
    }

    @Override
    public String getNamespaceKv(String namespace, String key) {
        ensureCredentialsConfigured();
        HttpResponse<byte[]> response = send(
                "GET",
                "/api/v1/" + properties.getTenant() + "/namespaces/" + encode(namespace) + "/kv/" + encode(key),
                null,
                null,
                "application/json"
        );
        if (response.statusCode() == 404) {
            return null;
        }
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "读取命名空间环境变量失败");
        }
        try {
            JsonNode root = objectMapper.readTree(response.body());
            JsonNode value = root == null ? null : root.get("value");
            return value != null && !value.isNull() ? value.asText() : null;
        } catch (IOException ex) {
            throw new IllegalStateException("解析命名空间环境变量响应失败", ex);
        }
    }

    @Override
    public void deleteNamespaceKv(String namespace, String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        ensureCredentialsConfigured();
        HttpResponse<byte[]> response = send(
                "DELETE",
                "/api/v1/" + properties.getTenant() + "/namespaces/" + encode(namespace) + "/kv/" + encode(key),
                null,
                null,
                "application/json"
        );
        if (!(response.statusCode() == 200 || response.statusCode() == 204 || response.statusCode() == 404)) {
            throw toKestraException(response, "删除命名空间 KV 失败");
        }
    }

    @Override
    public List<String> listNamespaceFlowIds(String namespace) {
        ensureCredentialsConfigured();
        List<String> allIds = new ArrayList<>();
        for (int page = 1; page <= MAX_FULL_SEARCH_PAGES; page++) {
            String path = "/api/v1/" + properties.getTenant()
                    + "/flows/search?filters[namespace][EQUALS]=" + encodeQueryParam(namespace)
                    + "&page=" + page
                    + "&size=" + FLOW_LIST_PAGE_SIZE;
            HttpResponse<byte[]> response = send("GET", path, null, null, "application/json");
            if (response.statusCode() == 404) {
                return List.of();
            }
            if (!isSuccessful(response.statusCode())) {
                throw toKestraException(response, "分页查询命名空间任务列表失败");
            }
            KestraPayloadParser.FlowIdSearchPage result = payloadParser.readFlowIdSearchPage(response.body());
            if (result.ids().isEmpty()) {
                break;
            }
            allIds.addAll(result.ids());
            if (allIds.size() >= result.total() || result.ids().size() < FLOW_LIST_PAGE_SIZE) {
                break;
            }
        }
        return Collections.unmodifiableList(allIds);
    }

    @Override
    public void deleteFlowsBatch(String namespace, java.util.Collection<String> flowIds) {
        if (flowIds == null || flowIds.isEmpty()) {
            return;
        }
        List<String> validIds = flowIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (validIds.isEmpty()) {
            return;
        }
        ensureCredentialsConfigured();
        String path = "/api/v1/" + properties.getTenant() + "/flows/delete/by-ids";
        for (int start = 0; start < validIds.size(); start += DELETE_BATCH_SIZE) {
            List<String> chunk = validIds.subList(start, Math.min(start + DELETE_BATCH_SIZE, validIds.size()));
            List<Map<String, String>> payload = chunk.stream()
                    .map(id -> Map.of("namespace", namespace, "id", id))
                    .toList();
            byte[] body;
            try {
                body = objectMapper.writeValueAsBytes(payload);
            } catch (IOException ex) {
                throw new IllegalStateException("序列化批量删除任务请求失败", ex);
            }
            HttpResponse<byte[]> response = send("DELETE", path, body, "application/json", "application/json");
            if (isSuccessful(response.statusCode())) {
                continue;
            }
            if (response.statusCode() == 404 || response.statusCode() == 405) {
                deleteFlowsIndividually(namespace, chunk);
                continue;
            }
            throw toKestraException(response, "批量删除任务失败");
        }
    }

    private void deleteFlowsIndividually(String namespace, List<String> chunk) {
        int threads = Math.min(8, Math.max(1, chunk.size()));
        if (threads == 1) {
            deleteFlow(namespace, chunk.getFirst());
            return;
        }
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            List<java.util.concurrent.Future<?>> futures = new ArrayList<>(chunk.size());
            for (String flowId : chunk) {
                futures.add(pool.submit(() -> deleteFlow(namespace, flowId)));
            }
            for (java.util.concurrent.Future<?> future : futures) {
                future.get();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("删除命名空间任务被中断", ex);
        } catch (java.util.concurrent.ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("批量回退删除任务失败", cause);
        } finally {
            pool.shutdownNow();
        }
    }

    @Override
    public KestraExecutionSnapshot createExecution(String namespace,
                                                    String flowId,
                                                    Map<String, String> inputs,
                                                    Map<String, String> labels) {
        ensureCredentialsConfigured();
        String boundary = "----wb-data-" + UUID.randomUUID().toString().replace("-", "");
        byte[] body = KestraMultipartBodies.executionBody(boundary, inputs);
        HttpResponse<byte[]> response = send(
                "POST",
                buildCreateExecutionPath(namespace, flowId, labels),
                body,
                "multipart/form-data; boundary=" + boundary,
                "application/json"
        );
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "创建执行失败");
        }
        return payloadParser.readExecution(response.body());
    }

    private String buildCreateExecutionPath(String namespace,
                                            String flowId,
                                            Map<String, String> labels) {
        String path = "/api/v1/" + properties.getTenant()
                + "/executions/" + encode(namespace) + "/" + encode(flowId);
        if (labels == null || labels.isEmpty()) {
            return path;
        }
        String query = labels.entrySet().stream()
                .map(entry -> "labels=" + encodeQueryParam(entry.getKey() + ":" + entry.getValue()))
                .collect(java.util.stream.Collectors.joining("&"));
        return path + "?" + query;
    }

    @Override
    public List<KestraExecutionSnapshot> searchExecutions(Map<String, String> filters) {
        List<KestraExecutionSnapshot> executions = new ArrayList<>();
        int page = 1;
        while (page <= MAX_FULL_SEARCH_PAGES) {
            KestraExecutionPage pageResult = searchExecutionsPage(filters, page, FULL_SEARCH_PAGE_SIZE, null);
            List<KestraExecutionSnapshot> results = pageResult.results();
            if (results.isEmpty()) {
                break;
            }
            executions.addAll(results);
            if (executions.size() >= pageResult.total() || results.size() < FULL_SEARCH_PAGE_SIZE) {
                break;
            }
            page++;
        }
        if (page > MAX_FULL_SEARCH_PAGES) {
            log.warn("Kestra 全量检索触发上限保护: maxPages={}, loaded={}", MAX_FULL_SEARCH_PAGES, executions.size());
        }
        return executions;
    }

    @Override
    public KestraExecutionPage searchExecutionsPage(Map<String, String> filters, int page, int size, String sort) {
        ensureCredentialsConfigured();
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, size);
        HttpResponse<byte[]> response = send(
                "GET",
                buildExecutionSearchPath(filters, safePage, safeSize, sort),
                null,
                null,
                "application/json"
        );
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "查询执行列表失败");
        }
        try {
            JsonNode root = payloadParser.readTree(response.body());
            JsonNode results = root.path("results");
            List<KestraExecutionSnapshot> executions = new ArrayList<>();
            if (results.isArray()) {
                for (JsonNode item : results) {
                    executions.add(payloadParser.readExecution(item));
                }
            }
            long total = root.path("total").asLong(executions.size());
            return new KestraExecutionPage(executions, total);
        } catch (IOException ex) {
            throw new IllegalStateException("解析 Kestra 执行列表失败", ex);
        }
    }

    @Override
    public String getFlowSource(String namespace, String flowId) {
        return getFlowSource(namespace, flowId, null);
    }

    @Override
    public String getFlowSource(String namespace, String flowId, Integer revision) {
        ensureCredentialsConfigured();
        String path = "/api/v1/" + properties.getTenant()
                + "/flows/" + encode(namespace) + "/" + encode(flowId) + "?source=true";
        if (revision != null && revision > 0) {
            path += "&revision=" + revision;
        }
        HttpResponse<byte[]> response = send(
                "GET",
                path,
                null,
                null,
                "application/json"
        );
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "查询执行脚本失败");
        }
        return payloadParser.readFlowSource(response.body());
    }

    @Override
    public String getNamespaceFile(String namespace, String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        ensureCredentialsConfigured();
        String normalizedPath = path.trim();
        if (!normalizedPath.startsWith("/")) {
            normalizedPath = "/" + normalizedPath;
        }
        HttpResponse<byte[]> response = send(
                "GET",
                "/api/v1/" + properties.getTenant()
                        + "/namespaces/" + encode(namespace)
                        + "/files?path=" + encodeQueryParam(normalizedPath),
                null,
                null,
                "*/*"
        );
        if (response.statusCode() == 404) {
            return null;
        }
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "查询命名空间文件失败");
        }
        return new String(response.body(), StandardCharsets.UTF_8);
    }

    @Override
    public Map<String, String> exportNamespaceFlowSources(String namespace) {
        ensureCredentialsConfigured();
        HttpResponse<byte[]> response = send(
                "GET",
                "/api/v1/" + properties.getTenant() + "/flows/export/by-query?filters[namespace][EQUALS]=" + encodeQueryParam(namespace),
                null,
                null,
                "*/*",
                EXPORT_REQUEST_TIMEOUT
        );
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "批量导出命名空间任务失败");
        }
        return readExportedFlowZip(response.body(), namespace);
    }

    private Map<String, String> readExportedFlowZip(byte[] body, String expectedNamespace) {
        if (body == null || body.length == 0) {
            return Map.of();
        }
        Map<String, String> sources = new LinkedHashMap<>();
        long totalBytes = 0;
        byte[] buffer = new byte[8192];
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(body), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                int entryBytes = 0;
                int read;
                while ((read = zis.read(buffer)) != -1) {
                    entryBytes += read;
                    totalBytes += read;
                    if (entryBytes > MAX_ZIP_ENTRY_BYTES || totalBytes > MAX_ZIP_TOTAL_BYTES) {
                        throw new IllegalStateException("Kestra 导出压缩包体积超出限制");
                    }
                    out.write(buffer, 0, read);
                }
                String source = out.toString(StandardCharsets.UTF_8);
                try {
                    OfflineFlowInspector.FlowIdentity identity = flowInspector.parseIdentity(source);
                    if (identity != null
                            && expectedNamespace.equals(identity.namespace())
                            && identity.flowId() != null
                            && !identity.flowId().isBlank()) {
                        sources.put(identity.flowId(), source);
                    }
                } catch (RuntimeException ignored) {
                    // Ignore malformed YAML entries; caller treats missing expected flowId as verification mismatch.
                }
            }
            return Collections.unmodifiableMap(sources);
        } catch (IOException ex) {
            throw new IllegalStateException("解析 Kestra 导出任务压缩包失败", ex);
        }
    }

    @Override
    public KestraExecutionSnapshot getExecution(String executionId) {
        ensureCredentialsConfigured();
        HttpResponse<byte[]> response = send(
                "GET",
                "/api/v1/" + properties.getTenant() + "/executions/" + encode(executionId),
                null,
                null,
                "application/json"
        );
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "查询执行详情失败");
        }
        return payloadParser.readExecution(response.body());
    }

    @Override
    public Map<String, String> getExecutionOutputs(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return Map.of();
        }
        ensureCredentialsConfigured();
        HttpResponse<byte[]> response = send(
                "GET",
                "/api/v1/" + properties.getTenant() + "/outputs/executions/" + encode(executionId),
                null,
                null,
                "application/json"
        );
        if (response.statusCode() == 404) {
            return Map.of();
        }
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "查询执行输出失败");
        }
        return payloadParser.readExecutionOutputs(response.body());
    }

    @Override
    public List<KestraLogEntry> getLogs(String executionId, String taskId) {
        ensureCredentialsConfigured();
        HttpResponse<byte[]> response = send(
                "GET",
                "/api/v1/" + properties.getTenant() + "/logs/" + encode(executionId),
                null,
                null,
                "application/json"
        );
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "查询执行日志失败");
        }
        return payloadParser.readLogs(response.body(), taskId);
    }

    @Override
    public void killExecution(String executionId) {
        ensureCredentialsConfigured();
        HttpResponse<byte[]> response = send(
                "DELETE",
                "/api/v1/" + properties.getTenant() + "/executions/" + encode(executionId) + "/actions/kill",
                null,
                null,
                "text/json"
        );
        if (!(response.statusCode() == 200 || response.statusCode() == 202 || response.statusCode() == 204)) {
            throw toKestraException(response, "停止执行失败");
        }
    }

    @Override
    public void setExecutionLabels(String executionId, Map<String, String> labels) {
        ensureCredentialsConfigured();
        List<Map<String, String>> entries = new ArrayList<>();
        if (labels != null) {
            labels.forEach((key, value) -> {
                if (key != null && !key.isBlank()) {
                    entries.add(Map.of("key", key, "value", value == null ? "" : value));
                }
            });
        }
        byte[] body;
        try {
            body = objectMapper.writeValueAsBytes(entries);
        } catch (IOException ex) {
            throw new IllegalStateException("序列化执行标签失败", ex);
        }
        HttpResponse<byte[]> response = send(
                "POST",
                "/api/v1/" + properties.getTenant() + "/executions/" + encode(executionId) + "/actions/labels",
                body,
                "application/json",
                "application/json"
        );
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "更新执行标签失败");
        }
    }

    @Override
    public void changeExecutionStatus(String executionId, String status) {
        ensureCredentialsConfigured();
        HttpResponse<byte[]> response = send(
                "POST",
                "/api/v1/" + properties.getTenant() + "/executions/" + encode(executionId)
                        + "/actions/change-status?status=" + encodeQueryParam(status),
                null,
                null,
                "application/json"
        );
        if (!isSuccessful(response.statusCode())) {
            throw toKestraException(response, "修改执行状态失败");
        }
    }

    @Override
    public boolean supportsTaskType(String taskType) {
        return getTaskTypes().contains(taskType);
    }

    private Set<String> getTaskTypes() {
        Set<String> snapshot = cachedTaskTypes;
        if (snapshot != null) {
            return snapshot;
        }

        taskTypesLock.lock();
        try {
            if (cachedTaskTypes != null) {
                return cachedTaskTypes;
            }
            Set<String> collected = new java.util.LinkedHashSet<>();
            long loadedPlugins = 0;
            final int pluginPageSize = 1000;
            for (int page = 1; page <= 20; page++) {
                String path = page == 1 ? "/api/v1/plugins" : "/api/v1/plugins?page=" + page + "&size=" + pluginPageSize;
                HttpResponse<byte[]> response = send(
                        "GET",
                        path,
                        null,
                        null,
                        "application/json"
                );
                if (!isSuccessful(response.statusCode())) {
                    throw toKestraException(response, "查询 Kestra 插件列表失败");
                }
                KestraPayloadParser.PluginTaskTypesPage parsed = payloadParser.readTaskTypesPage(response.body());
                collected.addAll(parsed.taskTypes());
                loadedPlugins += parsed.pluginCount();
                if (!parsed.paginated() || parsed.pluginCount() == 0 || loadedPlugins >= parsed.total()) {
                    break;
                }
            }
            Set<String> loaded = Set.copyOf(collected);
            cachedTaskTypes = loaded;
            return loaded;
        } finally {
            taskTypesLock.unlock();
        }
    }

    private HttpResponse<byte[]> send(String method,
                                      String path,
                                      byte[] body,
                                      String contentType,
                                      String accept) {
        return send(method, path, body, contentType, accept, DEFAULT_REQUEST_TIMEOUT);
    }

    private HttpResponse<byte[]> send(String method,
                                      String path,
                                      byte[] body,
                                      String contentType,
                                      String accept,
                                      Duration timeout) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(properties.getBaseUrl().replaceAll("/$", "") + path))
                    .timeout(timeout)
                    .header("Authorization", basicAuthorization())
                    .header("Accept", accept);
            if (contentType != null) {
                builder.header("Content-Type", contentType);
            }
            if (body == null) {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            }
            return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException ex) {
            throw new IllegalStateException("调用 Kestra API 失败", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("调用 Kestra API 被中断", ex);
        }
    }

    private ResponseStatusException toKestraException(HttpResponse<byte[]> response, String defaultMessage) {
        String message = cleanKestraErrorMessage(new String(response.body(), StandardCharsets.UTF_8), defaultMessage);
        HttpStatus status = HttpStatus.resolve(response.statusCode());
        if (status == null) {
            status = HttpStatus.BAD_GATEWAY;
        }
        return new ResponseStatusException(status, message);
    }

    private static final Pattern INVALID_ENTITY_FIELD_PATTERN =
            Pattern.compile("Invalid entity:\\s*([A-Za-z0-9_.\\[\\]]+)\\s*:\\s*must match");
    private static final Pattern INVALID_TYPE_PATTERN = Pattern.compile("Invalid type:\\s*([A-Za-z0-9_.$-]+)");
    private static final Pattern DEFINED_TYPE_PATTERN =
            Pattern.compile("defined type:\\s*'([^']+)'|defined type:\\s*([A-Za-z0-9_.$-]+)");

    private String cleanKestraErrorMessage(String raw, String defaultMessage) {
        return cleanKestraErrorMessage(raw, defaultMessage, 0);
    }

    private String cleanKestraErrorMessage(String raw, String defaultMessage, int depth) {
        if (raw == null || raw.isBlank() || depth > 4) {
            return defaultMessage;
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("{")) {
            try {
                JsonNode node = objectMapper.readTree(trimmed);
                if (node == null || !node.isObject()) {
                    return defaultMessage;
                }
                List<String> details = new ArrayList<>();
                JsonNode errors = node.path("_embedded").path("errors");
                if (!errors.isArray()) {
                    errors = node.path("errors");
                }
                if (errors.isArray()) {
                    for (JsonNode error : errors) {
                        if (details.size() >= 2) {
                            break;
                        }
                        String field = error.path("path").isTextual() ? error.path("path").asText().trim() : "";
                        String rawDetail = error.path("message").isTextual()
                                ? error.path("message").asText().trim()
                                : (error.path("detail").isTextual() ? error.path("detail").asText().trim() : "");
                        String detail = cleanKestraErrorMessage(rawDetail, "", depth + 1);
                        if (isUsableErrorDetail(detail)) {
                            String humanized = humanizeKestraMessage(detail, field);
                            String entry = field.isEmpty() || humanized.length() != detail.length()
                                    || humanized.startsWith(field)
                                    ? humanized
                                    : field + ": " + humanized;
                            if (!humanized.isEmpty() && !details.contains(entry)) {
                                details.add(entry);
                            }
                        }
                    }
                }
                JsonNode messageNode = node.get("message");
                if (messageNode == null || !messageNode.isTextual() || messageNode.asText().isBlank()) {
                    messageNode = node.get("detail");
                }
                if (messageNode == null || !messageNode.isTextual() || messageNode.asText().isBlank()) {
                    messageNode = node.get("title");
                }
                String message = messageNode != null && messageNode.isTextual() ? messageNode.asText().trim() : "";
                if (message.startsWith("{") || message.startsWith("\"")) {
                    String nested = cleanKestraErrorMessage(message, "", depth + 1);
                    message = isUsableErrorDetail(nested) ? nested : "";
                } else if (message.contains("\n")) {
                    message = message.split("\\R", 2)[0].trim();
                }
                if (!message.isEmpty() && !isGenericErrorMessage(message)) {
                    String humanized = humanizeKestraMessage(message, extractPatternField(message));
                    if (!humanized.isEmpty()) {
                        return humanized;
                    }
                }
                if (!details.isEmpty()) {
                    return String.join("；", details);
                }
                if (!message.isEmpty()) {
                    String humanized = humanizeKestraMessage(message, "");
                    if (!humanized.isEmpty()) {
                        return humanized;
                    }
                }
                return defaultMessage;
            } catch (Exception ignored) {
                return defaultMessage;
            }
        }
        if (trimmed.startsWith("\"")) {
            try {
                JsonNode node = objectMapper.readTree(trimmed);
                if (node != null && node.isTextual()) {
                    return cleanKestraErrorMessage(node.asText(), defaultMessage, depth + 1);
                }
            } catch (Exception ignored) {
                return defaultMessage;
            }
            return defaultMessage;
        }
        if (trimmed.startsWith("<")) {
            return defaultMessage;
        }
        String compact = trimmed.replaceAll("\\s+", " ");
        return compact.length() <= 500 ? compact : compact.substring(0, 500);
    }

    private boolean isUsableErrorDetail(String detail) {
        if (detail == null || detail.isBlank()) {
            return false;
        }
        String value = detail.trim();
        return !value.startsWith("{") && !value.startsWith("\"") && !value.contains("\"_links\"");
    }

    private boolean isGenericErrorMessage(String message) {
        String normalized = message.trim().replaceAll(":+$", "").trim().toLowerCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case "invalid entity", "bad request", "unprocessable entity", "unprocessable content",
                    "internal server error", "validation failed" -> true;
            default -> false;
        };
    }

    private String extractPatternField(String message) {
        Matcher matcher = INVALID_ENTITY_FIELD_PATTERN.matcher(message);
        return matcher.find() ? matcher.group(1) : "";
    }

    private String humanizeKestraMessage(String message, String fieldPath) {
        if (message.contains("must match") && message.contains("a-zA-Z0-9._-")) {
            if (isFlowIdField(fieldPath)) {
                return "任务标识（id）不合法：仅支持字母、数字、下划线、点、短横线，且需以字母或数字开头";
            }
            return "字段 " + fieldPath + " 格式不合法：仅支持字母、数字、下划线、点、短横线，且需以字母或数字开头";
        }
        if (message.contains("must match")) {
            return isFlowIdField(fieldPath) || fieldPath == null || fieldPath.isBlank()
                    ? "参数格式不符合要求"
                    : "字段 " + fieldPath + " 格式不符合要求";
        }
        if (message.contains("No plugin registered for the defined type") || message.contains("Invalid type:")) {
            String pluginType = extractPluginType(message);
            return "Kestra 插件类型不可用（请检查 Kestra 插件版本是否与后端一致）"
                    + (pluginType.isEmpty() ? "" : "：" + pluginType);
        }
        String firstLine = message.split("\\R", 2)[0].trim();
        return isUsableErrorDetail(firstLine) ? firstLine : "";
    }

    private boolean isFlowIdField(String fieldPath) {
        if (fieldPath == null || fieldPath.isBlank()) {
            return true;
        }
        return fieldPath.equals("id") || fieldPath.endsWith(".id") || fieldPath.matches(".*\\[\\d+\\]\\.id$");
    }

    private String extractPluginType(String message) {
        Matcher invalidType = INVALID_TYPE_PATTERN.matcher(message);
        if (invalidType.find()) {
            return invalidType.group(1);
        }
        Matcher definedType = DEFINED_TYPE_PATTERN.matcher(message);
        if (definedType.find()) {
            return definedType.group(1) != null ? definedType.group(1) : definedType.group(2);
        }
        return "";
    }

    private boolean isSuccessful(int statusCode) {
        return statusCode >= 200 && statusCode < 300;
    }

    private boolean shouldRetryFlowUpdate(HttpResponse<byte[]> response) {
        if (response.statusCode() == 409) {
            return true;
        }
        String body = new String(response.body(), StandardCharsets.UTF_8);
        return body.contains("Flow id already exists");
    }

    private String basicAuthorization() {
        String token = Base64.getEncoder().encodeToString(
                (properties.getUsername() + ":" + properties.getPassword()).getBytes(StandardCharsets.UTF_8)
        );
        return "Basic " + token;
    }

    private String encode(String value) {
        return UriUtils.encodePathSegment(value, StandardCharsets.UTF_8);
    }

    private String encodeQueryParam(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String buildExecutionSearchPath(Map<String, String> filters, int page, int size, String sort) {
        StringBuilder path = new StringBuilder("/api/v1/")
                .append(properties.getTenant())
                .append("/executions/search?page=")
                .append(page)
                .append("&size=")
                .append(size);
        if (sort != null && !sort.isBlank()) {
            path.append("&sort=").append(encodeQueryParam(sort));
        }
        if (filters != null) {
            filters.forEach((key, value) -> {
                if (value != null && !value.isBlank()) {
                    String queryKey = normalizeExecutionFilterKey(key);
                    path.append("&")
                            .append(queryKey)
                            .append("=")
                            .append(encodeQueryParam(value));
                }
            });
        }
        return path.toString();
    }

    private String normalizeExecutionFilterKey(String key) {
        if (key == null) {
            return "";
        }
        return switch (key) {
            case "startDate" -> "filters[startDate][GREATER_THAN_OR_EQUAL_TO]";
            case "endDate" -> "filters[endDate][LESS_THAN_OR_EQUAL_TO]";
            case "namespace" -> "filters[namespace][EQUALS]";
            case "flowId" -> "filters[flowId][EQUALS]";
            default -> key;
        };
    }

    private void ensureCredentialsConfigured() {
        if (properties.getUsername() == null || properties.getUsername().isBlank()
                || properties.getPassword() == null || properties.getPassword().isBlank()) {
            throw new IllegalStateException("Kestra 凭据未配置，请设置 wbdata.offline.kestra.username/password");
        }
    }

    private static final class NoProxySelector extends ProxySelector {
        @Override
        public List<Proxy> select(URI uri) {
            return List.of(Proxy.NO_PROXY);
        }

        @Override
        public void connectFailed(URI uri, java.net.SocketAddress sa, IOException ioe) {
        }
    }
}
