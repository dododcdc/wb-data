package com.wbdata.auth.sso;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.auth.config.SsoSecurityProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

import static com.wbdata.auth.sso.OidcHttpSupport.booleanOrNull;
import static com.wbdata.auth.sso.OidcHttpSupport.hasText;
import static com.wbdata.auth.sso.OidcHttpSupport.requireHttpUrl;
import static com.wbdata.auth.sso.OidcHttpSupport.sendBounded;
import static com.wbdata.auth.sso.OidcHttpSupport.textOrNull;

/**
 * 标准 OpenID Connect（Authorization Code + PKCE S256）认证源实现。
 */
@Component
public class OidcAuthProvider implements ExternalAuthProvider {

    private final SsoSecurityProperties properties;
    private final OidcDiscoveryClient discoveryClient;
    private final OidcJwtVerifier jwtVerifier;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Autowired
    public OidcAuthProvider(
            SsoSecurityProperties properties,
            OidcDiscoveryClient discoveryClient,
            OidcJwtVerifier jwtVerifier,
            ObjectMapper objectMapper) {
        this(properties, discoveryClient, jwtVerifier, objectMapper, discoveryClient.httpClient());
    }

    OidcAuthProvider(
            SsoSecurityProperties properties,
            OidcDiscoveryClient discoveryClient,
            OidcJwtVerifier jwtVerifier,
            ObjectMapper objectMapper,
            HttpClient httpClient) {
        this.properties = properties;
        this.discoveryClient = discoveryClient;
        this.jwtVerifier = jwtVerifier;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
    }

    @Override
    public String providerId() {
        return properties.getOidc().normalizedProviderId();
    }

    @Override
    public String displayName() {
        String name = properties.getOidc().getDisplayName();
        return (name == null || name.isBlank()) ? "企业单点登录 (OIDC)" : name.trim();
    }

    @Override
    public String protocol() {
        return "OIDC";
    }

    @Override
    public boolean isEnabled() {
        SsoSecurityProperties.OidcProperties cfg = properties.getOidc();
        if (!cfg.isEnabled()) {
            return false;
        }
        return hasText(cfg.getClientId())
                && hasText(cfg.getRedirectUri())
                && hasText(cfg.getIssuerUri());
    }

    @Override
    public UserExternalIdentityPort.ProvisioningPolicy provisioningPolicy() {
        SsoSecurityProperties.OidcProperties cfg = properties.getOidc();
        return new UserExternalIdentityPort.ProvisioningPolicy(
                cfg.isAutoLinkByUsername(),
                cfg.isAutoCreateUser());
    }

    @Override
    public ExternalAuthStartResult buildAuthorizationRequest(String state, String nonce, String codeChallenge) {
        if (!isEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "OIDC 单点登录未启用");
        }
        SsoSecurityProperties.OidcProperties cfg = properties.getOidc();
        OidcDiscoveryClient.OidcProviderMetadata metadata = discoveryClient.resolveMetadata();
        requireHttpUrl(metadata.authorizationEndpoint(), "OIDC authorization_endpoint");
        requireHttpUrl(cfg.getRedirectUri(), "OIDC redirect-uri");

        Map<String, String> query = new LinkedHashMap<>();
        query.put("response_type", "code");
        query.put("client_id", cfg.getClientId().trim());
        query.put("redirect_uri", cfg.getRedirectUri().trim());
        query.put("scope", hasText(cfg.getScopes()) ? cfg.getScopes().trim() : "openid profile email");
        query.put("state", state);
        query.put("nonce", nonce);
        query.put("code_challenge", codeChallenge);
        query.put("code_challenge_method", "S256");

        String delimiter = metadata.authorizationEndpoint().contains("?") ? "&" : "?";
        String authorizationUrl = metadata.authorizationEndpoint() + delimiter + encodeForm(query);
        return new ExternalAuthStartResult(providerId(), authorizationUrl, state);
    }

    @Override
    public ExternalIdentity exchangeAuthorizationCode(String code, String expectedNonce, String codeVerifier) {
        if (!isEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "OIDC 单点登录未启用");
        }
        SsoSecurityProperties.OidcProperties cfg = properties.getOidc();
        OidcDiscoveryClient.OidcProviderMetadata metadata = discoveryClient.resolveMetadata();

        JsonNode tokenResponse = exchangeToken(metadata.tokenEndpoint(), cfg, code, codeVerifier);
        String idToken = textOrNull(tokenResponse, "id_token");
        String accessToken = textOrNull(tokenResponse, "access_token");

        JsonNode idClaims = jwtVerifier.verifyIdToken(
                idToken,
                metadata.jwksUri(),
                new OidcJwtVerifier.IdTokenExpectations(
                        metadata.issuer(),
                        cfg.getClientId().trim(),
                        expectedNonce,
                        cfg.getClockSkewSeconds()
                )
        );

        String sub = textOrNull(idClaims, "sub");
        String username = extractClaim(idClaims, cfg.getUsernameClaim());
        String displayName = extractClaim(idClaims, cfg.getDisplayNameClaim());
        String email = extractClaim(idClaims, cfg.getEmailClaim());
        Boolean emailVerified = booleanOrNull(idClaims, "email_verified");

        if ((username == null || displayName == null || email == null || emailVerified == null)
                && hasText(metadata.userinfoEndpoint())
                && hasText(accessToken)) {
            JsonNode userInfo = fetchUserInfo(metadata.userinfoEndpoint(), accessToken);
            if (userInfo != null) {
                String userInfoSub = textOrNull(userInfo, "sub");
                if (userInfoSub == null || !userInfoSub.equals(sub)) {
                    throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "OIDC UserInfo sub 缺失或与 id_token 不一致");
                }
                if (username == null) {
                    username = extractClaim(userInfo, cfg.getUsernameClaim());
                }
                if (displayName == null) {
                    displayName = extractClaim(userInfo, cfg.getDisplayNameClaim());
                }
                if (email == null) {
                    email = extractClaim(userInfo, cfg.getEmailClaim());
                }
                if (emailVerified == null) {
                    emailVerified = booleanOrNull(userInfo, "email_verified");
                }
            }
        }

        boolean verifiedEmail = Boolean.TRUE.equals(emailVerified);
        if (username == null && verifiedEmail) {
            username = email;
        }
        return new ExternalIdentity(providerId(), sub, username, displayName, email, verifiedEmail);
    }

    private JsonNode exchangeToken(
            String tokenEndpoint,
            SsoSecurityProperties.OidcProperties cfg,
            String code,
            String codeVerifier) {
        URI uri = requireHttpUrl(tokenEndpoint, "OIDC token_endpoint");
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", cfg.getRedirectUri().trim());
        form.put("client_id", cfg.getClientId().trim());
        if (hasText(cfg.getClientSecret())) {
            form.put("client_secret", cfg.getClientSecret().trim());
        }
        if (hasText(codeVerifier)) {
            form.put("code_verifier", codeVerifier);
        }

        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .POST(HttpRequest.BodyPublishers.ofString(encodeForm(form), StandardCharsets.UTF_8))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(Math.max(2, cfg.getReadTimeoutSeconds())))
                    .build();
            HttpResponse<String> response = sendBounded(httpClient, request, "连接 OIDC 令牌端点失败");
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "OIDC 授权码换取令牌失败");
            }
            return objectMapper.readTree(response.body());
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "连接 OIDC 令牌端点失败", ex);
        }
    }

    private JsonNode fetchUserInfo(String userinfoEndpoint, String accessToken) {
        URI uri = requireHttpUrl(userinfoEndpoint, "OIDC userinfo_endpoint");
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .GET()
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(Math.max(2, properties.getOidc().getReadTimeoutSeconds())))
                    .build();
            HttpResponse<String> response = sendBounded(httpClient, request, "拉取 OIDC UserInfo 失败");
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return null;
            }
            return objectMapper.readTree(response.body());
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            return null;
        }
    }

    private static String extractClaim(JsonNode claims, String claimName) {
        if (claims == null || !hasText(claimName)) {
            return null;
        }
        return textOrNull(claims, claimName.trim());
    }

    private static String encodeForm(Map<String, String> params) {
        return params.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}
