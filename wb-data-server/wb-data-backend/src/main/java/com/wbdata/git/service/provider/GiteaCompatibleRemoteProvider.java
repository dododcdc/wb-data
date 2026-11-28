package com.wbdata.git.service.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Codeberg / Forgejo / Gitea 兼容远程提供商（基于 Gitea/Forgejo REST API v1）。
 */
public class GiteaCompatibleRemoteProvider implements GitRemoteProvider {

    private static final Map<String, String> DISPLAY_NAMES = Map.of(
            "codeberg", "Codeberg",
            "forgejo", "Forgejo",
            "gitea", "Gitea"
    );

    private final String provider;
    private final String displayName;
    private final String username;
    private final String token;
    private final String baseUrl;
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;

    public GiteaCompatibleRemoteProvider(String provider, String username, String token, String baseUrl) {
        this(provider, username, token, baseUrl, new RestTemplate(), new ObjectMapper());
    }

    public GiteaCompatibleRemoteProvider(
            String provider,
            String username,
            String token,
            String baseUrl,
            RestTemplate restTemplate,
            ObjectMapper objectMapper
    ) {
        String normalizedProvider = provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT);
        if (!DISPLAY_NAMES.containsKey(normalizedProvider)) {
            throw new IllegalArgumentException("Unsupported Gitea-compatible provider: " + provider);
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("baseUrl must not be blank");
        }
        this.provider = normalizedProvider;
        this.displayName = DISPLAY_NAMES.get(normalizedProvider);
        this.username = username;
        this.token = token;
        this.baseUrl = baseUrl.trim().replaceFirst("/+$", "");
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public String provider() {
        return provider;
    }

    private String apiBase() {
        return baseUrl + "/api/v1";
    }

    private HttpHeaders authHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        headers.set(HttpHeaders.AUTHORIZATION, "token " + token);
        return headers;
    }

    @Override
    public void validateToken() {
        try {
            String url = apiBase() + "/user";
            restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(authHeaders()), String.class);
        } catch (HttpClientErrorException ex) {
            if (ex.getStatusCode() == HttpStatus.UNAUTHORIZED) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Token 无效");
            }
            if (ex.getStatusCode() == HttpStatus.FORBIDDEN) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, displayName + " Token 权限不足");
            }
            if (ex.getStatusCode() == HttpStatus.NOT_FOUND) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "实例地址无效，未找到 " + displayName + " API");
            }
            throw ex;
        }
    }

    @Override
    public String getUsername() {
        if (username != null && !username.isBlank()) {
            return username;
        }
        try {
            String url = apiBase() + "/user";
            ResponseEntity<String> response = restTemplate.exchange(
                    url, HttpMethod.GET, new HttpEntity<>(authHeaders()), String.class);
            JsonNode node = objectMapper.readTree(response.getBody());
            JsonNode loginNode = node.get("login");
            if (loginNode != null && !loginNode.asText().isBlank()) {
                return loginNode.asText();
            }
            JsonNode usernameNode = node.get("username");
            if (usernameNode != null && !usernameNode.asText().isBlank()) {
                return usernameNode.asText();
            }
            throw new IllegalStateException("Missing login/username in response");
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "获取 " + displayName + " 用户信息失败", ex);
        }
    }

    @Override
    public boolean repositoryExists(String repoName) {
        try {
            String url = UriComponentsBuilder.fromHttpUrl(apiBase())
                    .pathSegment("repos", username, repoName)
                    .toUriString();
            restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(authHeaders()), String.class);
            return true;
        } catch (HttpClientErrorException ex) {
            if (ex.getStatusCode() == HttpStatus.NOT_FOUND) {
                return false;
            }
            if (ex.getStatusCode() == HttpStatus.UNAUTHORIZED) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, displayName + " Token 无效或已过期");
            }
            if (ex.getStatusCode() == HttpStatus.FORBIDDEN) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, displayName + " Token 权限不足");
            }
            throw ex;
        }
    }

    @Override
    public void createRepository(String repoName, boolean isPrivate) {
        Map<String, Object> body = Map.of(
                "name", repoName,
                "private", isPrivate,
                "description", "wb-data offline repo",
                "auto_init", false
        );

        try {
            String url = apiBase() + "/user/repos";
            restTemplate.postForEntity(url, new HttpEntity<>(body, authHeaders()), String.class);
        } catch (HttpClientErrorException ex) {
            if (ex.getStatusCode() == HttpStatus.CONFLICT) {
                return;
            }
            if (ex.getStatusCode() == HttpStatus.UNPROCESSABLE_ENTITY) {
                String bodyStr = ex.getResponseBodyAsString();
                if (bodyStr != null && bodyStr.toLowerCase(Locale.ROOT).contains("already exists")) {
                    return;
                }
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "创建仓库失败，请检查仓库名与配置");
            }
            if (ex.getStatusCode() == HttpStatus.UNAUTHORIZED) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, displayName + " Token 无效或已过期");
            }
            if (ex.getStatusCode() == HttpStatus.FORBIDDEN) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, displayName + " Token 权限不足");
            }
            if (ex.getStatusCode() == HttpStatus.NOT_FOUND) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法创建仓库，请检查实例地址和 Token 权限");
            }
            throw ex;
        }
    }

    @Override
    public String buildDisplayUrl(String repoName) {
        return baseUrl + "/" + username + "/" + repoName + ".git";
    }
}
