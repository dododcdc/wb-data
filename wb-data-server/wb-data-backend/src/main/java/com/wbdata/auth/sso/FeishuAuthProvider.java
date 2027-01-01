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
 * 飞书 / Lark 网页扫码 OAuth2 v2（含 PKCE S256）认证源实现。
 */
public class FeishuAuthProvider implements ExternalAuthProvider {

    public static final String DOMAIN_FEISHU = "feishu";
    public static final String DOMAIN_LARK = "lark";

    private static final String FEISHU_AUTH_ENDPOINT = "https://accounts.feishu.cn/open-apis/authen/v1/authorize";
    private static final String FEISHU_TOKEN_ENDPOINT = "https://open.feishu.cn/open-apis/authen/v2/oauth/token";
    private static final String FEISHU_USERINFO_ENDPOINT = "https://open.feishu.cn/open-apis/authen/v1/user_info";

    private static final String LARK_AUTH_ENDPOINT = "https://accounts.larksuite.com/open-apis/authen/v1/authorize";
    private static final String LARK_TOKEN_ENDPOINT = "https://open.larksuite.com/open-apis/authen/v2/oauth/token";
    private static final String LARK_USERINFO_ENDPOINT = "https://open.larksuite.com/open-apis/authen/v1/user_info";

    public record Config(
            String providerId,
            String displayName,
            boolean enabled,
            String appId,
            String appSecret,
            String redirectUri,
            String domain,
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
                String appId,
                String appSecret,
                String redirectUri,
                String domain,
                boolean autoLinkByUsername,
                boolean autoCreateUser,
                int readTimeoutSeconds) {
            this(providerId, displayName, enabled, appId, appSecret, redirectUri, domain,
                    autoLinkByUsername, autoCreateUser, readTimeoutSeconds, null, null, null);
        }
    }

    private final Config config;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public FeishuAuthProvider(Config config, ObjectMapper objectMapper, HttpClient httpClient) {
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
        return hasText(config.displayName()) ? config.displayName().trim() : "使用飞书登录";
    }

    @Override
    public String protocol() {
        return "FEISHU";
    }

    @Override
    public boolean isEnabled() {
        return config.enabled()
                && hasText(config.appId())
                && hasText(config.appSecret())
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
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "飞书登录未启用");
        }
        String authEndpoint = resolveAuthEndpoint();
        requireHttpUrl(authEndpoint, "飞书授权地址");
        requireHttpUrl(config.redirectUri(), "飞书回调地址");

        Map<String, String> query = new LinkedHashMap<>();
        query.put("client_id", config.appId().trim());
        query.put("redirect_uri", config.redirectUri().trim());
        query.put("response_type", "code");
        query.put("state", state);
        if (hasText(codeChallenge)) {
            query.put("code_challenge", codeChallenge);
            query.put("code_challenge_method", "S256");
        }

        String delimiter = authEndpoint.contains("?") ? "&" : "?";
        return new ExternalAuthStartResult(providerId(), authEndpoint + delimiter + encodeQuery(query), state);
    }

    @Override
    public ExternalIdentity exchangeAuthorizationCode(String code, String expectedNonce, String codeVerifier) {
        if (!isEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "飞书登录未启用");
        }
        String accessToken = exchangeAccessToken(code, codeVerifier);
        JsonNode user = fetchUserInfo(accessToken);

        String subject = firstNonBlank(textOrNull(user, "union_id"), textOrNull(user, "open_id"));
        if (!hasText(subject)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "飞书未返回有效的用户唯一标识");
        }
        String email = firstNonBlank(textOrNull(user, "enterprise_email"), textOrNull(user, "email"));
        String displayName = firstNonBlank(textOrNull(user, "name"), textOrNull(user, "en_name"));
        String username = firstNonBlank(emailLocalPart(email), textOrNull(user, "user_id"), textOrNull(user, "en_name"));
        return new ExternalIdentity(providerId(), subject, username, displayName, email, hasText(email));
    }

    private String exchangeAccessToken(String code, String codeVerifier) {
        URI uri = requireHttpUrl(resolveTokenEndpoint(), "飞书令牌端点");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("grant_type", "authorization_code");
        payload.put("client_id", config.appId().trim());
        payload.put("client_secret", config.appSecret().trim());
        payload.put("code", code);
        payload.put("redirect_uri", config.redirectUri().trim());
        if (hasText(codeVerifier)) {
            payload.put("code_verifier", codeVerifier);
        }

        try {
            String body = objectMapper.writeValueAsString(payload);
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(Math.max(2, config.readTimeoutSeconds())))
                    .build();
            HttpResponse<String> response = sendBounded(httpClient, request, "连接飞书令牌端点失败");
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "飞书授权码换取令牌失败");
            }
            JsonNode doc = objectMapper.readTree(response.body());
            int apiCode = doc.path("code").asInt(0);
            if (apiCode != 0) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "飞书授权码换取令牌失败");
            }
            String token = textOrNull(doc, "access_token");
            if (!hasText(token)) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "飞书令牌响应缺少 access_token");
            }
            return token;
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "连接飞书令牌端点失败", ex);
        }
    }

    private JsonNode fetchUserInfo(String accessToken) {
        URI uri = requireHttpUrl(resolveUserInfoEndpoint(), "飞书用户信息端点");
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .GET()
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(Math.max(2, config.readTimeoutSeconds())))
                    .build();
            HttpResponse<String> response = sendBounded(httpClient, request, "拉取飞书用户信息失败");
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "拉取飞书用户信息失败");
            }
            JsonNode doc = objectMapper.readTree(response.body());
            if (doc.path("code").asInt(-1) != 0 || !doc.has("data") || !doc.get("data").isObject()) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "飞书用户信息响应无效");
            }
            return doc.get("data");
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "拉取飞书用户信息失败", ex);
        }
    }

    private boolean isLark() {
        return DOMAIN_LARK.equalsIgnoreCase(config.domain() == null ? "" : config.domain().trim());
    }

    private String resolveAuthEndpoint() {
        if (hasText(config.authEndpointOverride())) {
            return config.authEndpointOverride().trim();
        }
        return isLark() ? LARK_AUTH_ENDPOINT : FEISHU_AUTH_ENDPOINT;
    }

    private String resolveTokenEndpoint() {
        if (hasText(config.tokenEndpointOverride())) {
            return config.tokenEndpointOverride().trim();
        }
        return isLark() ? LARK_TOKEN_ENDPOINT : FEISHU_TOKEN_ENDPOINT;
    }

    private String resolveUserInfoEndpoint() {
        if (hasText(config.userInfoEndpointOverride())) {
            return config.userInfoEndpointOverride().trim();
        }
        return isLark() ? LARK_USERINFO_ENDPOINT : FEISHU_USERINFO_ENDPOINT;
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
