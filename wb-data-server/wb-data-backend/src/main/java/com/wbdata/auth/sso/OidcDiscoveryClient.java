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

import static com.wbdata.auth.sso.OidcHttpSupport.hasText;
import static com.wbdata.auth.sso.OidcHttpSupport.requireHttpUrl;
import static com.wbdata.auth.sso.OidcHttpSupport.sendBounded;
import static com.wbdata.auth.sso.OidcHttpSupport.textOrNull;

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

    public record OidcEndpointConfig(
            String issuerUri,
            String authorizationUri,
            String tokenUri,
            String userinfoUri,
            String jwksUri
    ) {
    }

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
        this(properties, objectMapper, OidcHttpSupport.newHttpClient(properties));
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
        return resolveMetadata(new OidcEndpointConfig(
                cfg.getIssuerUri(),
                cfg.getAuthorizationUri(),
                cfg.getTokenUri(),
                cfg.getUserinfoUri(),
                cfg.getJwksUri()));
    }

    public OidcProviderMetadata resolveMetadata(OidcEndpointConfig cfg) {
        if (cfg == null || !hasText(cfg.issuerUri())) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "OIDC 配置缺少 issuer-uri，无法安全校验 id_token 签发方");
        }
        String configuredIssuer = cfg.issuerUri().trim();
        requireHttpUrl(configuredIssuer, "OIDC issuer-uri");

        String cacheKey = String.join("|",
                configuredIssuer,
                safe(cfg.authorizationUri()),
                safe(cfg.tokenUri()),
                safe(cfg.userinfoUri()),
                safe(cfg.jwksUri()));
        OidcProviderMetadata cached = metadataCache.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;
        }

        String discoveredIssuer = null;
        String discoveredAuth = null;
        String discoveredToken = null;
        String discoveredUserinfo = null;
        String discoveredJwks = null;

        boolean needsDiscovery = !hasText(cfg.authorizationUri())
                || !hasText(cfg.tokenUri())
                || !hasText(cfg.jwksUri());

        if (needsDiscovery) {
            JsonNode doc = fetchJson(buildDiscoveryUrl(configuredIssuer), "拉取 OIDC Discovery 元数据失败");
            discoveredIssuer = textOrNull(doc, "issuer");
            if (discoveredIssuer == null || !discoveredIssuer.equals(configuredIssuer)) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "OIDC Discovery 返回的 issuer 与配置不匹配");
            }
            discoveredAuth = textOrNull(doc, "authorization_endpoint");
            discoveredToken = textOrNull(doc, "token_endpoint");
            discoveredUserinfo = textOrNull(doc, "userinfo_endpoint");
            discoveredJwks = textOrNull(doc, "jwks_uri");
        }

        String authEndpoint = firstNonBlank(cfg.authorizationUri(), discoveredAuth);
        String tokenEndpoint = firstNonBlank(cfg.tokenUri(), discoveredToken);
        String userinfoEndpoint = firstNonBlank(cfg.userinfoUri(), discoveredUserinfo);
        String jwksUri = firstNonBlank(cfg.jwksUri(), discoveredJwks);

        if (!hasText(authEndpoint) || !hasText(tokenEndpoint) || !hasText(jwksUri)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "OIDC 配置不完整，请检查 issuer-uri 或显式端点配置");
        }

        requireHttpUrl(authEndpoint, "OIDC authorization_endpoint");
        requireHttpUrl(tokenEndpoint, "OIDC token_endpoint");
        requireHttpUrl(jwksUri, "OIDC jwks_uri");
        if (hasText(userinfoEndpoint)) {
            requireHttpUrl(userinfoEndpoint, "OIDC userinfo_endpoint");
        }

        OidcProviderMetadata metadata = new OidcProviderMetadata(
                configuredIssuer, authEndpoint, tokenEndpoint, userinfoEndpoint, jwksUri);
        metadataCache.put(cacheKey, metadata);
        return metadata;
    }

    public JsonNode fetchJwks(String jwksUri, boolean forceRefresh) {
        requireHttpUrl(jwksUri, "OIDC jwks_uri");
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

    HttpClient httpClient() {
        return httpClient;
    }

    private JsonNode fetchJson(String url, String errorPrefix) {
        URI uri = requireHttpUrl(url, errorPrefix);
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .GET()
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(Math.max(2, properties.getOidc().getReadTimeoutSeconds())))
                    .build();
            HttpResponse<String> response = sendBounded(httpClient, request, errorPrefix);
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

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }

    private static String firstNonBlank(String primary, String fallback) {
        return hasText(primary) ? primary.trim() : (hasText(fallback) ? fallback.trim() : null);
    }
}
