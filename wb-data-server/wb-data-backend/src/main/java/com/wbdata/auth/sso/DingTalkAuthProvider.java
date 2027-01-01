package com.wbdata.auth.sso;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import static com.wbdata.auth.sso.OidcHttpSupport.hasText;
import static com.wbdata.auth.sso.OidcHttpSupport.requireHttpUrl;
import static com.wbdata.auth.sso.OidcHttpSupport.sendBounded;
import static com.wbdata.auth.sso.OidcHttpSupport.textOrNull;

/**
 * 钉钉新版 OAuth2（login.dingtalk.com + api.dingtalk.com/v1.0）网页扫码登录认证源实现。
 */
public class DingTalkAuthProvider implements ExternalAuthProvider {

    private static final String DEFAULT_AUTH_ENDPOINT = "https://login.dingtalk.com/oauth2/auth";
    private static final String DEFAULT_TOKEN_ENDPOINT = "https://api.dingtalk.com/v1.0/oauth2/userAccessToken";
    private static final String DEFAULT_USERINFO_ENDPOINT = "https://api.dingtalk.com/v1.0/contact/users/me";

    public record Config(
            String providerId,
            String displayName,
            boolean enabled,
            String clientId,
            String clientSecret,
            String redirectUri,
            String corpId,
            boolean autoLinkByUsername,
            boolean autoCreateUser,
            int readTimeoutSeconds,
            String authEndpointOverride,
            String tokenEndpointOverride,
            String userInfoEndpointOverride
    ) {
        public Config(
                String providerId,
                String displayName,
                boolean enabled,
                String clientId,
                String clientSecret,
                String redirectUri,
                String corpId,
                boolean autoLinkByUsername,
                boolean autoCreateUser,
                int readTimeoutSeconds) {
            this(providerId, displayName, enabled, clientId, clientSecret, redirectUri, corpId,
                    autoLinkByUsername, autoCreateUser, readTimeoutSeconds, null, null, null);
        }
    }

    private final Config config;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public DingTalkAuthProvider(Config config, ObjectMapper objectMapper, HttpClient httpClient) {
        this.config = config;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
    }

    @Override
    public String providerId() {
        return config.providerId();
    }

    @Override
    public String displayName() {
        return hasText(config.displayName()) ? config.displayName().trim() : "使用钉钉登录";
    }

    @Override
    public String protocol() {
        return "DINGTALK";
    }

    @Override
    public boolean isEnabled() {
        return config.enabled()
                && hasText(config.clientId())
                && hasText(config.clientSecret())
                && hasText(config.redirectUri());
    }

    @Override
    public UserExternalIdentityPort.ProvisioningPolicy provisioningPolicy() {
        return new UserExternalIdentityPort.ProvisioningPolicy(
                config.autoLinkByUsername(), config.autoCreateUser());
    }

    @Override
    public ExternalAuthStartResult buildAuthorizationRequest(String state, String nonce, String codeChallenge) {
        if (!isEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "钉钉登录未启用");
        }
        String authEndpoint = hasText(config.authEndpointOverride())
                ? config.authEndpointOverride().trim()
                : DEFAULT_AUTH_ENDPOINT;
        requireHttpUrl(authEndpoint, "钉钉授权地址");
        requireHttpUrl(config.redirectUri(), "钉钉回调地址");

        Map<String, String> query = new LinkedHashMap<>();
        query.put("redirect_uri", config.redirectUri().trim());
        query.put("response_type", "code");
        query.put("client_id", config.clientId().trim());
        query.put("scope", hasText(config.corpId()) ? "openid corpid" : "openid");
        query.put("state", state);
        query.put("prompt", "consent");
        if (hasText(config.corpId())) {
            query.put("corpId", config.corpId().trim());
        }

        String delimiter = authEndpoint.contains("?") ? "&" : "?";
        return new ExternalAuthStartResult(providerId(), authEndpoint + delimiter + encodeQuery(query), state);
    }

    @Override
    public ExternalIdentity exchangeAuthorizationCode(String code, String expectedNonce, String codeVerifier) {
        if (!isEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "钉钉登录未启用");
        }
        JsonNode tokenDoc = exchangeUserAccessToken(code);
        String accessToken = textOrNull(tokenDoc, "accessToken");
        if (!hasText(accessToken)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "钉钉令牌响应缺少 accessToken");
        }

        // 若配置了企业 corpId，强制校验授权返回的 corpId 属于目标组织
        if (hasText(config.corpId())) {
            String returnedCorpId = textOrNull(tokenDoc, "corpId");
            if (!hasText(returnedCorpId) || !config.corpId().trim().equals(returnedCorpId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "非授权企业成员，无法通过钉钉登录");
            }
        }

        JsonNode user = fetchUserInfo(accessToken);
        String subject = firstNonBlank(textOrNull(user, "unionId"), textOrNull(user, "openId"));
        if (!hasText(subject)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "钉钉未返回有效的用户唯一标识");
        }
        String email = textOrNull(user, "email");
        String displayName = firstNonBlank(textOrNull(user, "nick"), textOrNull(user, "name"));
        String username = firstNonBlank(emailLocalPart(email), textOrNull(user, "mobile"));
        return new ExternalIdentity(providerId(), subject, username, displayName, email, hasText(email));
    }

    private JsonNode exchangeUserAccessToken(String code) {
        String endpoint = hasText(config.tokenEndpointOverride())
                ? config.tokenEndpointOverride().trim()
                : DEFAULT_TOKEN_ENDPOINT;
        URI uri = requireHttpUrl(endpoint, "钉钉令牌端点");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clientId", config.clientId().trim());
        payload.put("clientSecret", config.clientSecret().trim());
        payload.put("code", code);
        payload.put("grantType", "authorization_code");

        try {
            String body = objectMapper.writeValueAsString(payload);
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(Math.max(2, config.readTimeoutSeconds())))
                    .build();
            HttpResponse<String> response = sendBounded(httpClient, request, "连接钉钉令牌端点失败");
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "钉钉授权码换取令牌失败");
            }
            return objectMapper.readTree(response.body());
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "连接钉钉令牌端点失败", ex);
        }
    }

    private JsonNode fetchUserInfo(String accessToken) {
        String endpoint = hasText(config.userInfoEndpointOverride())
                ? config.userInfoEndpointOverride().trim()
                : DEFAULT_USERINFO_ENDPOINT;
        URI uri = requireHttpUrl(endpoint, "钉钉用户信息端点");
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .GET()
                    .header("x-acs-dingtalk-access-token", accessToken)
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(Math.max(2, config.readTimeoutSeconds())))
                    .build();
            HttpResponse<String> response = sendBounded(httpClient, request, "拉取钉钉用户信息失败");
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "拉取钉钉用户信息失败");
            }
            return objectMapper.readTree(response.body());
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "拉取钉钉用户信息失败", ex);
        }
    }

    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (hasText(candidate)) {
                return candidate.trim();
            }
        }
        return null;
    }

    private static String emailLocalPart(String email) {
        if (!hasText(email)) {
            return null;
        }
        int at = email.indexOf('@');
        if (at <= 0) {
            return null;
        }
        return email.substring(0, at).trim().toLowerCase(Locale.ROOT);
    }

    private static String encodeQuery(Map<String, String> params) {
        return params.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}
