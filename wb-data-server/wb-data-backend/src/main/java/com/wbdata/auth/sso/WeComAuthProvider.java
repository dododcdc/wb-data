package com.wbdata.auth.sso;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.wbdata.auth.sso.OidcHttpSupport.encodeQuery;
import static com.wbdata.auth.sso.OidcHttpSupport.firstNonBlank;
import static com.wbdata.auth.sso.OidcHttpSupport.hasText;
import static com.wbdata.auth.sso.OidcHttpSupport.requireHttpUrl;
import static com.wbdata.auth.sso.OidcHttpSupport.sendBounded;
import static com.wbdata.auth.sso.OidcHttpSupport.textOrNull;

/**
 * 企业微信（WeCom）Web 扫码登录（wwlogin/sso/login + qyapi）认证源实现。
 */
public class WeComAuthProvider implements ExternalAuthProvider {

    private static final String DEFAULT_AUTH_ENDPOINT = "https://login.work.weixin.qq.com/wwlogin/sso/login";
    private static final String DEFAULT_API_BASE = "https://qyapi.weixin.qq.com";

    public record Config(
            String providerId,
            String displayName,
            boolean enabled,
            String corpId,
            String agentId,
            String appSecret,
            String redirectUri,
            boolean autoLinkByUsername,
            boolean autoCreateUser,
            int readTimeoutSeconds,
            String authEndpointOverride,
            String apiBaseOverride
    ) {
        public Config(
                String providerId,
                String displayName,
                boolean enabled,
                String corpId,
                String agentId,
                String appSecret,
                String redirectUri,
                boolean autoLinkByUsername,
                boolean autoCreateUser,
                int readTimeoutSeconds) {
            this(providerId, displayName, enabled, corpId, agentId, appSecret, redirectUri,
                    autoLinkByUsername, autoCreateUser, readTimeoutSeconds, null, null);
        }
    }

    private final Config config;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public WeComAuthProvider(Config config, ObjectMapper objectMapper, HttpClient httpClient) {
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
        return hasText(config.displayName()) ? config.displayName().trim() : "使用企业微信登录";
    }

    @Override
    public String protocol() {
        return "WECOM";
    }

    @Override
    public boolean isEnabled() {
        return config.enabled()
                && hasText(config.corpId())
                && hasText(config.agentId())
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
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "企业微信登录未启用");
        }
        String authEndpoint = hasText(config.authEndpointOverride())
                ? config.authEndpointOverride().trim()
                : DEFAULT_AUTH_ENDPOINT;
        requireHttpUrl(authEndpoint, "企业微信授权地址");
        requireHttpUrl(config.redirectUri(), "企业微信回调地址");

        Map<String, String> query = new LinkedHashMap<>();
        query.put("login_type", "CorpApp");
        query.put("appid", config.corpId().trim());
        query.put("agentid", config.agentId().trim());
        query.put("redirect_uri", config.redirectUri().trim());
        query.put("state", state);

        String delimiter = authEndpoint.contains("?") ? "&" : "?";
        return new ExternalAuthStartResult(providerId(), authEndpoint + delimiter + encodeQuery(query), state);
    }

    @Override
    public ExternalIdentity exchangeAuthorizationCode(String code, String expectedNonce, String codeVerifier) {
        if (!isEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "企业微信登录未启用");
        }
        String accessToken = fetchAppAccessToken();
        String userId = fetchMemberUserId(accessToken, code);
        JsonNode member = fetchMemberDetail(accessToken, userId);

        // 企业微信成员状态：1=已激活，2=已禁用，4=未激活，5=退出企业（离职）
        int memberStatus = member.path("status").asInt(1);
        if (memberStatus == 2 || memberStatus == 5) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "企业微信账号已禁用或已离职，无法登录");
        }

        String subject = config.corpId().trim() + ":" + userId;
        String email = firstNonBlank(textOrNull(member, "biz_mail"), textOrNull(member, "email"));
        String displayName = firstNonBlank(textOrNull(member, "name"), textOrNull(member, "alias"), userId);
        String username = firstNonBlank(textOrNull(member, "alias"), userId);
        return new ExternalIdentity(providerId(), subject, username, displayName, email, hasText(email));
    }

    private String fetchAppAccessToken() {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("corpid", config.corpId().trim());
        query.put("corpsecret", config.appSecret().trim());
        JsonNode doc = getJson(apiBase() + "/cgi-bin/gettoken?" + encodeQuery(query), "获取企业微信应用令牌失败");
        if (doc.path("errcode").asInt(-1) != 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "获取企业微信应用令牌失败");
        }
        String token = textOrNull(doc, "access_token");
        if (!hasText(token)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "企业微信令牌响应缺少 access_token");
        }
        return token;
    }

    private String fetchMemberUserId(String accessToken, String code) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("access_token", accessToken);
        query.put("code", code);
        JsonNode doc = getJson(apiBase() + "/cgi-bin/auth/getuserinfo?" + encodeQuery(query), "校验企业微信登录授权码失败");
        if (doc.path("errcode").asInt(-1) != 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "企业微信授权码校验失败");
        }
        String userId = firstNonBlank(textOrNull(doc, "userid"), textOrNull(doc, "UserId"));
        if (!hasText(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "非本企业成员，无法通过企业微信登录");
        }
        return userId;
    }

    private JsonNode fetchMemberDetail(String accessToken, String userId) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("access_token", accessToken);
        query.put("userid", userId);
        JsonNode doc = getJson(apiBase() + "/cgi-bin/user/get?" + encodeQuery(query), "拉取企业微信成员详情失败");
        if (doc.path("errcode").asInt(-1) != 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "校验企业微信成员状态失败");
        }
        return doc;
    }

    private JsonNode getJson(String url, String errorPrefix) {
        URI uri = requireHttpUrl(url, errorPrefix);
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .GET()
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(Math.max(2, config.readTimeoutSeconds())))
                    .build();
            HttpResponse<String> response = sendBounded(httpClient, request, errorPrefix);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, errorPrefix);
            }
            return objectMapper.readTree(response.body());
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, errorPrefix, ex);
        }
    }

    private String apiBase() {
        String base = hasText(config.apiBaseOverride()) ? config.apiBaseOverride().trim() : DEFAULT_API_BASE;
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }
}
