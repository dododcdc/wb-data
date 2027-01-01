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

    public record OidcRuntimeConfig(
            String providerId,
            String displayName,
            boolean enabled,
            String issuerUri,
            String authorizationUri,
            String tokenUri,
            String userinfoUri,
            String jwksUri,
            String clientId,
            String clientSecret,
            String redirectUri,
            String scopes,
            String usernameClaim,
            String displayNameClaim,
            String emailClaim,
            boolean autoLinkByUsername,
            boolean autoCreateUser,
            int readTimeoutSeconds,
            long clockSkewSeconds
    ) {
        public boolean isReady() {
            return enabled && hasText(clientId) && hasText(redirectUri) && hasText(issuerUri);
        }

        public OidcDiscoveryClient.OidcEndpointConfig toEndpointConfig() {
            return new OidcDiscoveryClient.OidcEndpointConfig(
                    issuerUri, authorizationUri, tokenUri, userinfoUri, jwksUri);
        }
    }

    public ExternalAuthProvider forRuntimeConfig(OidcRuntimeConfig cfg) {
        return new ExternalAuthProvider() {
            @Override
            public String providerId() {
                return cfg.providerId();
            }

            @Override
            public String displayName() {
                return hasText(cfg.displayName()) ? cfg.displayName().trim() : "企业单点登录 (OIDC)";
            }

            @Override
            public String protocol() {
                return "OIDC";
            }

            @Override
            public boolean isEnabled() {
                return cfg.isReady();
            }

            @Override
            public UserExternalIdentityPort.ProvisioningPolicy provisioningPolicy() {
                return new UserExternalIdentityPort.ProvisioningPolicy(
                        cfg.autoLinkByUsername(), cfg.autoCreateUser());
            }

            @Override
            public ExternalAuthStartResult buildAuthorizationRequest(String state, String nonce, String codeChallenge) {
                return buildAuthorizationRequestForConfig(cfg, state, nonce, codeChallenge);
            }

            @Override
            public ExternalIdentity exchangeAuthorizationCode(String code, String expectedNonce, String codeVerifier) {
                return exchangeAuthorizationCodeForConfig(cfg, code, expectedNonce, codeVerifier);
            }
        };
    }

    private OidcRuntimeConfig envRuntimeConfig() {
        SsoSecurityProperties.OidcProperties cfg = properties.getOidc();
        return new OidcRuntimeConfig(
                cfg.normalizedProviderId(),
                displayName(),
                cfg.isEnabled(),
                cfg.getIssuerUri(),
                cfg.getAuthorizationUri(),
                cfg.getTokenUri(),
                cfg.getUserinfoUri(),
                cfg.getJwksUri(),
                cfg.getClientId(),
                cfg.getClientSecret(),
                cfg.getRedirectUri(),
                cfg.getScopes(),
                cfg.getUsernameClaim(),
                cfg.getDisplayNameClaim(),
                cfg.getEmailClaim(),
                cfg.isAutoLinkByUsername(),
                cfg.isAutoCreateUser(),
                cfg.getReadTimeoutSeconds(),
                cfg.getClockSkewSeconds()
        );
    }

    @Override
    public ExternalAuthStartResult buildAuthorizationRequest(String state, String nonce, String codeChallenge) {
        return buildAuthorizationRequestForConfig(envRuntimeConfig(), state, nonce, codeChallenge);
    }

    ExternalAuthStartResult buildAuthorizationRequestForConfig(
            OidcRuntimeConfig cfg,
            String state,
            String nonce,
            String codeChallenge) {
        if (!cfg.isReady()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "OIDC 单点登录未启用");
        }
        OidcDiscoveryClient.OidcProviderMetadata metadata = discoveryClient.resolveMetadata(cfg.toEndpointConfig());
        requireHttpUrl(metadata.authorizationEndpoint(), "OIDC authorization_endpoint");
        requireHttpUrl(cfg.redirectUri(), "OIDC redirect-uri");

        Map<String, String> query = new LinkedHashMap<>();
        query.put("response_type", "code");
        query.put("client_id", cfg.clientId().trim());
        query.put("redirect_uri", cfg.redirectUri().trim());
        query.put("scope", hasText(cfg.scopes()) ? cfg.scopes().trim() : "openid profile email");
        query.put("state", state);
        query.put("nonce", nonce);
        query.put("code_challenge", codeChallenge);
        query.put("code_challenge_method", "S256");

        String delimiter = metadata.authorizationEndpoint().contains("?") ? "&" : "?";
        String authorizationUrl = metadata.authorizationEndpoint() + delimiter + encodeForm(query);
        return new ExternalAuthStartResult(cfg.providerId(), authorizationUrl, state);
    }

    @Override
    public ExternalIdentity exchangeAuthorizationCode(String code, String expectedNonce, String codeVerifier) {
        return exchangeAuthorizationCodeForConfig(envRuntimeConfig(), code, expectedNonce, codeVerifier);
    }

    ExternalIdentity exchangeAuthorizationCodeForConfig(
            OidcRuntimeConfig cfg,
            String code,
            String expectedNonce,
            String codeVerifier) {
        if (!cfg.isReady()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "OIDC 单点登录未启用");
        }
        OidcDiscoveryClient.OidcProviderMetadata metadata = discoveryClient.resolveMetadata(cfg.toEndpointConfig());

        JsonNode tokenResponse = exchangeToken(metadata.tokenEndpoint(), cfg, code, codeVerifier);
        String idToken = textOrNull(tokenResponse, "id_token");
        String accessToken = textOrNull(tokenResponse, "access_token");

        JsonNode idClaims = jwtVerifier.verifyIdToken(
                idToken,
                metadata.jwksUri(),
                new OidcJwtVerifier.IdTokenExpectations(
                        metadata.issuer(),
                        cfg.clientId().trim(),
                        expectedNonce,
                        cfg.clockSkewSeconds()
                )
        );

        String sub = textOrNull(idClaims, "sub");
        String username = extractClaim(idClaims, cfg.usernameClaim());
        String displayName = extractClaim(idClaims, cfg.displayNameClaim());
        String email = extractClaim(idClaims, cfg.emailClaim());
        Boolean emailVerified = booleanOrNull(idClaims, "email_verified");

        if ((username == null || displayName == null || email == null || emailVerified == null)
                && hasText(metadata.userinfoEndpoint())
                && hasText(accessToken)) {
            JsonNode userInfo = fetchUserInfo(metadata.userinfoEndpoint(), accessToken, cfg.readTimeoutSeconds());
            if (userInfo != null) {
                String userInfoSub = textOrNull(userInfo, "sub");
                if (userInfoSub == null || !userInfoSub.equals(sub)) {
                    throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "OIDC UserInfo sub 缺失或与 id_token 不一致");
                }
                if (username == null) {
                    username = extractClaim(userInfo, cfg.usernameClaim());
                }
                if (displayName == null) {
                    displayName = extractClaim(userInfo, cfg.displayNameClaim());
                }
                if (email == null) {
                    email = extractClaim(userInfo, cfg.emailClaim());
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
        return new ExternalIdentity(cfg.providerId(), sub, username, displayName, email, verifiedEmail);
    }

    private JsonNode exchangeToken(
            String tokenEndpoint,
            OidcRuntimeConfig cfg,
            String code,
            String codeVerifier) {
        URI uri = requireHttpUrl(tokenEndpoint, "OIDC token_endpoint");
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", cfg.redirectUri().trim());
        form.put("client_id", cfg.clientId().trim());
        if (hasText(cfg.clientSecret())) {
            form.put("client_secret", cfg.clientSecret().trim());
        }
        if (hasText(codeVerifier)) {
            form.put("code_verifier", codeVerifier);
        }

        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .POST(HttpRequest.BodyPublishers.ofString(encodeForm(form), StandardCharsets.UTF_8))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(Math.max(2, cfg.readTimeoutSeconds())))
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

    private JsonNode fetchUserInfo(String userinfoEndpoint, String accessToken, int readTimeoutSeconds) {
        URI uri = requireHttpUrl(userinfoEndpoint, "OIDC userinfo_endpoint");
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .GET()
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(Math.max(2, readTimeoutSeconds)))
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
