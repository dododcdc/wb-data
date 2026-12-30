package com.wbdata.auth.sso;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.wbdata.auth.config.SsoSecurityProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 负责拉取并缓存 OIDC Discovery 元数据（/.well-known/openid-configuration）与 JWKS 公钥集。
 */
@Component
public class OidcDiscoveryClient {

    private static final Duration METADATA_TTL = Duration.ofMinutes(15);
    private static final Duration JWKS_TTL = Duration.ofMinutes(10);
    private static final Duration JWKS_REFRESH_COOLDOWN = Duration.ofSeconds(15);

    private final SsoSecurityProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Cache<String, OidcProviderMetadata> metadataCache;
    private final Cache<String, JsonNode> jwksCache;
    private final ConcurrentHashMap<String, Instant> lastForcedJwksRefresh = new ConcurrentHashMap<>();

    public record OidcProviderMetadata(
            String issuer,
            String authorizationEndpoint,
            String tokenEndpoint,
            String userinfoEndpoint,
            String jwksUri
    ) {
    }

    @Autowired
    public OidcDiscoveryClient(SsoSecurityProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, buildHttpClient(properties));
    }

    OidcDiscoveryClient(SsoSecurityProperties properties, ObjectMapper objectMapper, HttpClient httpClient) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
        this.metadataCache = Caffeine.newBuilder().maximumSize(16).expireAfterWrite(METADATA_TTL).build();
        this.jwksCache = Caffeine.newBuilder().maximumSize(16).expireAfterWrite(JWKS_TTL).build();
    }

    public OidcProviderMetadata resolveMetadata() {
        SsoSecurityProperties.OidcProperties cfg = properties.getOidc();
        String cacheKey = String.join("|",
                safe(cfg.getIssuerUri()),
                safe(cfg.getAuthorizationUri()),
                safe(cfg.getTokenUri()),
                safe(cfg.getUserinfoUri()),
                safe(cfg.getJwksUri()));
        OidcProviderMetadata cached = metadataCache.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;
        }

        String discoveredIssuer = null;
        String discoveredAuth = null;
        String discoveredToken = null;
        String discoveredUserinfo = null;
        String discoveredJwks = null;

        boolean needsDiscovery = !hasText(cfg.getAuthorizationUri())
                || !hasText(cfg.getTokenUri())
                || !hasText(cfg.getJwksUri());

        if (needsDiscovery && hasText(cfg.getIssuerUri())) {
            JsonNode doc = fetchJson(buildDiscoveryUrl(cfg.getIssuerUri()), "拉取 OIDC Discovery 元数据失败");
            discoveredIssuer = textOrNull(doc, "issuer");
            discoveredAuth = textOrNull(doc, "authorization_endpoint");
            discoveredToken = textOrNull(doc, "token_endpoint");
            discoveredUserinfo = textOrNull(doc, "userinfo_endpoint");
            discoveredJwks = textOrNull(doc, "jwks_uri");
        }

        String issuer = firstNonBlank(discoveredIssuer, cfg.getIssuerUri());
        String authEndpoint = firstNonBlank(cfg.getAuthorizationUri(), discoveredAuth);
        String tokenEndpoint = firstNonBlank(cfg.getTokenUri(), discoveredToken);
        String userinfoEndpoint = firstNonBlank(cfg.getUserinfoUri(), discoveredUserinfo);
        String jwksUri = firstNonBlank(cfg.getJwksUri(), discoveredJwks);

        if (!hasText(authEndpoint) || !hasText(tokenEndpoint) || !hasText(jwksUri)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "OIDC 配置不完整，请检查 issuer-uri 或显式端点配置");
        }

        OidcProviderMetadata metadata = new OidcProviderMetadata(
                issuer, authEndpoint, tokenEndpoint, userinfoEndpoint, jwksUri);
        metadataCache.put(cacheKey, metadata);
        return metadata;
    }

    public JsonNode fetchJwks(String jwksUri, boolean forceRefresh) {
        if (!hasText(jwksUri)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "未配置 OIDC JWKS 地址");
        }
        if (forceRefresh) {
            Instant now = Instant.now();
            Instant last = lastForcedJwksRefresh.get(jwksUri);
            if (last == null || last.plus(JWKS_REFRESH_COOLDOWN).isBefore(now)) {
                lastForcedJwksRefresh.put(jwksUri, now);
                jwksCache.invalidate(jwksUri);
            }
        }
        JsonNode cached = jwksCache.getIfPresent(jwksUri);
        if (cached != null) {
            return cached;
        }
        JsonNode fetched = fetchJson(jwksUri, "拉取 OIDC JWKS 公钥集失败");
        jwksCache.put(jwksUri, fetched);
        return fetched;
    }

    private JsonNode fetchJson(String url, String errorPrefix) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .GET()
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(Math.max(2, properties.getOidc().getReadTimeoutSeconds())))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        errorPrefix + "（HTTP " + response.statusCode() + "）");
            }
            return objectMapper.readTree(response.body());
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, errorPrefix, ex);
        }
    }

    static String buildDiscoveryUrl(String issuerUri) {
        String trimmed = issuerUri.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed + "/.well-known/openid-configuration";
    }

    private static HttpClient buildHttpClient(SsoSecurityProperties properties) {
        int connectSec = Math.max(2, properties.getOidc().getConnectTimeoutSeconds());
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(connectSec))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }

    private static String firstNonBlank(String primary, String fallback) {
        return hasText(primary) ? primary.trim() : (hasText(fallback) ? fallback.trim() : null);
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node != null ? node.get(field) : null;
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText().trim() : null;
    }
}
