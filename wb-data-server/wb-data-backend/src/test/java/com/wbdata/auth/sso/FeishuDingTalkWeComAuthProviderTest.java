package com.wbdata.auth.sso;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FeishuDingTalkWeComAuthProviderTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void feishu_buildsAuthorizeUrlWithPkceAndExchangesIdentity() {
        AtomicReference<String> tokenBody = new AtomicReference<>();
        server.createContext("/feishu/token", exchange -> {
            tokenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respondJson(exchange, 200, "{\"code\":0,\"access_token\":\"fs_tok_123\"}");
        });
        server.createContext("/feishu/userinfo", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer fs_tok_123");
            respondJson(exchange, 200,
                    "{\"code\":0,\"data\":{\"union_id\":\"on_u1\",\"name\":\"张三\",\"enterprise_email\":\"zhangsan@corp.com\",\"user_id\":\"u_zs\"}}");
        });

        FeishuAuthProvider provider = new FeishuAuthProvider(
                new FeishuAuthProvider.Config(
                        "feishu", "使用飞书登录", true,
                        "cli_app_1", "sec_1",
                        "https://data.example.com/login/sso/callback/feishu",
                        "feishu", true, false, 5,
                        null, baseUrl + "/feishu/token", baseUrl + "/feishu/userinfo"),
                objectMapper, httpClient);

        ExternalAuthStartResult start = provider.buildAuthorizationRequest("st-1", "nc-1", "chal-1");
        assertThat(start.authorizationUrl())
                .startsWith("https://accounts.feishu.cn/open-apis/authen/v1/authorize?")
                .contains("client_id=cli_app_1")
                .contains("code_challenge=chal-1")
                .contains("code_challenge_method=S256")
                .contains("state=st-1");

        ExternalIdentity identity = provider.exchangeAuthorizationCode("code-fs", "nc-1", "ver-1");
        assertThat(tokenBody.get()).contains("\"code_verifier\":\"ver-1\"").contains("\"client_secret\":\"sec_1\"");
        assertThat(identity.externalSubject()).isEqualTo("on_u1");
        assertThat(identity.username()).isEqualTo("zhangsan");
        assertThat(identity.displayName()).isEqualTo("张三");
        assertThat(identity.email()).isEqualTo("zhangsan@corp.com");
        assertThat(identity.emailVerified()).isTrue();
    }

    @Test
    void feishuLarkDomain_usesLarksuiteAuthorizeEndpoint() {
        FeishuAuthProvider provider = new FeishuAuthProvider(
                new FeishuAuthProvider.Config(
                        "lark", "Sign in with Lark", true,
                        "cli_lark", "sec_lark",
                        "https://data.example.com/login/sso/callback/lark",
                        "lark", true, false, 5),
                objectMapper, httpClient);

        ExternalAuthStartResult start = provider.buildAuthorizationRequest("st-2", "nc-2", "chal-2");
        assertThat(start.authorizationUrl()).startsWith("https://accounts.larksuite.com/open-apis/authen/v1/authorize?");
    }

    @Test
    void dingtalk_verifiesCorpIdAndExtractsIdentity() {
        server.createContext("/dd/token", exchange ->
                respondJson(exchange, 200, "{\"accessToken\":\"dd_tok_9\",\"corpId\":\"ding_corp_1\"}"));
        server.createContext("/dd/me", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("x-acs-dingtalk-access-token")).isEqualTo("dd_tok_9");
            respondJson(exchange, 200,
                    "{\"unionId\":\"dd_u_77\",\"nick\":\"李四\",\"email\":\"lisi@corp.com\"}");
        });

        DingTalkAuthProvider provider = new DingTalkAuthProvider(
                new DingTalkAuthProvider.Config(
                        "dingtalk", "使用钉钉登录", true,
                        "dd_key", "dd_secret",
                        "https://data.example.com/login/sso/callback/dingtalk",
                        "ding_corp_1", true, false, 5,
                        null, baseUrl + "/dd/token", baseUrl + "/dd/me"),
                objectMapper, httpClient);

        ExternalAuthStartResult start = provider.buildAuthorizationRequest("st-dd", "nc", "ch");
        assertThat(start.authorizationUrl())
                .startsWith("https://login.dingtalk.com/oauth2/auth?")
                .contains("corpId=ding_corp_1")
                .contains("scope=openid+corpid");

        ExternalIdentity identity = provider.exchangeAuthorizationCode("code-dd", "nc", "ver");
        assertThat(identity.externalSubject()).isEqualTo("dd_u_77");
        assertThat(identity.username()).isEqualTo("lisi");
        assertThat(identity.displayName()).isEqualTo("李四");
    }

    @Test
    void dingtalk_rejectsMismatchedCorpId() {
        server.createContext("/dd/token-bad", exchange ->
                respondJson(exchange, 200, "{\"accessToken\":\"dd_tok_9\",\"corpId\":\"other_corp\"}"));

        DingTalkAuthProvider provider = new DingTalkAuthProvider(
                new DingTalkAuthProvider.Config(
                        "dingtalk", "使用钉钉登录", true,
                        "dd_key", "dd_secret",
                        "https://data.example.com/login/sso/callback/dingtalk",
                        "ding_corp_1", true, false, 5,
                        null, baseUrl + "/dd/token-bad", baseUrl + "/dd/me"),
                objectMapper, httpClient);

        assertThatThrownBy(() -> provider.exchangeAuthorizationCode("code-dd", "nc", "ver"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void wecom_buildsCorpAppUrlAndExchangesMemberIdentity() {
        server.createContext("/cgi-bin/gettoken", exchange ->
                respondJson(exchange, 200, "{\"errcode\":0,\"access_token\":\"wc_tok_1\"}"));
        server.createContext("/cgi-bin/auth/getuserinfo", exchange ->
                respondJson(exchange, 200, "{\"errcode\":0,\"userid\":\"wangwu\"}"));
        server.createContext("/cgi-bin/user/get", exchange ->
                respondJson(exchange, 200,
                        "{\"errcode\":0,\"userid\":\"wangwu\",\"name\":\"王五\",\"biz_mail\":\"wangwu@corp.com\",\"status\":1}"));

        WeComAuthProvider provider = new WeComAuthProvider(
                new WeComAuthProvider.Config(
                        "wecom", "使用企业微信登录", true,
                        "ww_corp_1", "1000002", "wc_sec",
                        "https://data.example.com/login/sso/callback/wecom",
                        true, false, 5,
                        null, baseUrl),
                objectMapper, httpClient);

        ExternalAuthStartResult start = provider.buildAuthorizationRequest("st-wc", "nc", "ch");
        assertThat(start.authorizationUrl())
                .startsWith("https://login.work.weixin.qq.com/wwlogin/sso/login?")
                .contains("login_type=CorpApp")
                .contains("appid=ww_corp_1")
                .contains("agentid=1000002")
                .contains("state=st-wc");

        ExternalIdentity identity = provider.exchangeAuthorizationCode("code-wc", "nc", "ver");
        assertThat(identity.externalSubject()).isEqualTo("ww_corp_1:wangwu");
        assertThat(identity.username()).isEqualTo("wangwu");
        assertThat(identity.displayName()).isEqualTo("王五");
        assertThat(identity.email()).isEqualTo("wangwu@corp.com");
    }

    @Test
    void wecom_rejectsExternalNonCorpUser() {
        server.createContext("/cgi-bin/gettoken", exchange ->
                respondJson(exchange, 200, "{\"errcode\":0,\"access_token\":\"wc_tok_1\"}"));
        server.createContext("/cgi-bin/auth/getuserinfo", exchange ->
                respondJson(exchange, 200, "{\"errcode\":0,\"openid\":\"ext_open_1\"}"));

        WeComAuthProvider provider = new WeComAuthProvider(
                new WeComAuthProvider.Config(
                        "wecom", "使用企业微信登录", true,
                        "ww_corp_1", "1000002", "wc_sec",
                        "https://data.example.com/login/sso/callback/wecom",
                        true, false, 5,
                        null, baseUrl),
                objectMapper, httpClient);

        assertThatThrownBy(() -> provider.exchangeAuthorizationCode("code-ext", "nc", "ver"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void wecom_rejectsExitedMemberStatus5AndFailsClosedWhenMemberDetailErrors() {
        server.createContext("/cgi-bin/gettoken", exchange ->
                respondJson(exchange, 200, "{\"errcode\":0,\"access_token\":\"wc_tok_1\"}"));
        server.createContext("/cgi-bin/auth/getuserinfo", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            String uid = query != null && query.contains("code-exited") ? "left_user" : "err_user";
            respondJson(exchange, 200, "{\"errcode\":0,\"userid\":\"" + uid + "\"}");
        });
        server.createContext("/cgi-bin/user/get", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            if (query != null && query.contains("left_user")) {
                respondJson(exchange, 200, "{\"errcode\":0,\"userid\":\"left_user\",\"name\":\"已离职\",\"status\":5}");
            } else {
                respondJson(exchange, 200, "{\"errcode\":60011,\"errmsg\":\"no privilege\"}");
            }
        });

        WeComAuthProvider provider = new WeComAuthProvider(
                new WeComAuthProvider.Config(
                        "wecom", "使用企业微信登录", true,
                        "ww_corp_1", "1000002", "wc_sec",
                        "https://data.example.com/login/sso/callback/wecom",
                        true, false, 5,
                        null, baseUrl),
                objectMapper, httpClient);

        assertThatThrownBy(() -> provider.exchangeAuthorizationCode("code-exited", "nc", "ver"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));

        assertThatThrownBy(() -> provider.exchangeAuthorizationCode("code-err", "nc", "ver"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));
    }

    private static void respondJson(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
