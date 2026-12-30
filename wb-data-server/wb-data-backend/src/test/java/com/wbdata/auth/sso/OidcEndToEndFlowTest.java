package com.wbdata.auth.sso;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.wbdata.auth.config.LoginSecurityProperties;
import com.wbdata.auth.config.SsoSecurityProperties;
import com.wbdata.auth.dto.LoginRequest;
import com.wbdata.auth.dto.LoginResponse;
import com.wbdata.auth.dto.SsoCallbackResponse;
import com.wbdata.auth.service.AuthService;
import com.wbdata.auth.service.AuthTokenService;
import com.wbdata.auth.service.AuthUserAccountPort;
import com.wbdata.auth.service.LoginRateLimiter;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.common.observability.SecurityAuditRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OidcEndToEndFlowTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<SecurityAuditRecord> auditRecords = new ArrayList<>();
    private HttpServer mockIdp;
    private String issuerUrl;
    private KeyPair rsaKeyPair;
    private KeyPair ecKeyPair;
    private final AtomicReference<String> signingAlg = new AtomicReference<>("RS256");
    private final AtomicReference<String> discoveryIssuerOverride = new AtomicReference<>(null);
    private final AtomicReference<String> idTokenNonceOverride = new AtomicReference<>(null);
    private final AtomicReference<String> idTokenIssOverride = new AtomicReference<>(null);
    private final AtomicReference<String> idTokenAzpOverride = new AtomicReference<>(null);
    private final AtomicReference<Long> idTokenExpOverride = new AtomicReference<>(null);
    private final AtomicBoolean omitPreferredUsername = new AtomicBoolean(false);
    private final AtomicBoolean emailVerifiedFlag = new AtomicBoolean(true);
    private final AtomicReference<String> userInfoSubOverride = new AtomicReference<>(null);
    private final AtomicBoolean omitUserInfoSub = new AtomicBoolean(false);
    private final AtomicReference<String> lastCodeChallenge = new AtomicReference<>(null);
    private final AtomicReference<String> lastNonce = new AtomicReference<>(null);

    @BeforeEach
    void setUp() throws Exception {
        auditRecords.clear();
        SecurityAuditLogger.registerSink(auditRecords::add);

        KeyPairGenerator rsaGen = KeyPairGenerator.getInstance("RSA");
        rsaGen.initialize(2048);
        rsaKeyPair = rsaGen.generateKeyPair();

        KeyPairGenerator ecGen = KeyPairGenerator.getInstance("EC");
        ecGen.initialize(new ECGenParameterSpec("secp256r1"));
        ecKeyPair = ecGen.generateKeyPair();

        mockIdp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = mockIdp.getAddress().getPort();
        issuerUrl = "http://127.0.0.1:" + port;

        mockIdp.createContext("/.well-known/openid-configuration", exchange -> {
            String iss = discoveryIssuerOverride.get() != null ? discoveryIssuerOverride.get() : issuerUrl;
            Map<String, Object> doc = Map.of(
                    "issuer", iss,
                    "authorization_endpoint", issuerUrl + "/authorize",
                    "token_endpoint", issuerUrl + "/token",
                    "userinfo_endpoint", issuerUrl + "/userinfo",
                    "jwks_uri", issuerUrl + "/jwks"
            );
            respondJson(exchange, 200, doc);
        });

        mockIdp.createContext("/jwks", exchange -> {
            RSAPublicKey rsaPub = (RSAPublicKey) rsaKeyPair.getPublic();
            ECPublicKey ecPub = (ECPublicKey) ecKeyPair.getPublic();
            Map<String, Object> rsaJwk = Map.of(
                    "kty", "RSA",
                    "use", "sig",
                    "kid", "rsa-1",
                    "alg", "RS256",
                    "n", base64UrlUnsigned(rsaPub.getModulus()),
                    "e", base64UrlUnsigned(rsaPub.getPublicExponent())
            );
            Map<String, Object> ecJwk = Map.of(
                    "kty", "EC",
                    "use", "sig",
                    "kid", "ec-1",
                    "crv", "P-256",
                    "alg", "ES256",
                    "x", base64UrlFixed(ecPub.getW().getAffineX(), 32),
                    "y", base64UrlFixed(ecPub.getW().getAffineY(), 32)
            );
            respondJson(exchange, 200, Map.of("keys", List.of(rsaJwk, ecJwk)));
        });

        mockIdp.createContext("/token", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> form = parseForm(body);
            String expectedChallenge = lastCodeChallenge.get();
            if (expectedChallenge != null) {
                String computedChallenge = SsoAuthService.sha256Base64Url(form.get("code_verifier"));
                if (!expectedChallenge.equals(computedChallenge)) {
                    respondJson(exchange, 400, Map.of("error", "invalid_grant"));
                    return;
                }
            }
            if (!"wb-client".equals(form.get("client_id")) || !"wb-secret".equals(form.get("client_secret"))) {
                respondJson(exchange, 401, Map.of("error", "invalid_client"));
                return;
            }
            try {
                String idToken = createSignedIdToken();
                respondJson(exchange, 200, Map.of(
                        "access_token", "idp-access-token",
                        "token_type", "Bearer",
                        "id_token", idToken
                ));
            } catch (Exception ex) {
                respondJson(exchange, 500, Map.of("error", ex.getMessage()));
            }
        });

        mockIdp.createContext("/userinfo", exchange -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            if (!omitUserInfoSub.get()) {
                payload.put("sub", userInfoSubOverride.get() != null ? userInfoSubOverride.get() : "oidc-sub-42");
            }
            payload.put("name", "Alice From UserInfo");
            payload.put("email", "alice@corp.example.com");
            payload.put("email_verified", emailVerifiedFlag.get());
            respondJson(exchange, 200, payload);
        });

        mockIdp.start();
    }

    @AfterEach
    void tearDown() {
        SecurityAuditLogger.clearSink();
        if (mockIdp != null) {
            mockIdp.stop(0);
        }
    }

    @Test
    void fullOidcFlowWorksForBothRs256AndEs256AndPreventsReplayAndCsrf() {
        SsoSecurityProperties props = enabledOidcProps();
        OidcDiscoveryClient discovery = new OidcDiscoveryClient(props, objectMapper);
        OidcJwtVerifier verifier = new OidcJwtVerifier(discovery, objectMapper);
        OidcAuthProvider oidcProvider = new OidcAuthProvider(props, discovery, verifier, objectMapper);
        SsoStateStore stateStore = new InMemorySsoStateStore(props);

        AuthUserAccountPort.AuthUserAccount alice = new AuthUserAccountPort.AuthUserAccount(
                7L, "alice", "Alice", "hash", "USER", "ACTIVE", 0L, false);
        UserExternalIdentityPort identityPort = mock(UserExternalIdentityPort.class);
        when(identityPort.resolveOrProvision(any(), eq(new UserExternalIdentityPort.ProvisioningPolicy(true, false))))
                .thenReturn(new UserExternalIdentityPort.ResolutionResult(
                        UserExternalIdentityPort.ResolutionOutcome.LINKED_BY_USERNAME, alice, "provider=oidc"));

        AuthTokenService tokenService = mock(AuthTokenService.class);
        when(tokenService.issueToken(alice)).thenReturn(new LoginResponse("wb-token-1", "Bearer", Instant.now().plusSeconds(3600), null));

        SsoAuthService service = new SsoAuthService(
                List.of(oidcProvider), props, stateStore, identityPort, tokenService,
                new LoginRateLimiter(new LoginSecurityProperties()));

        // 1. RS256 full flow with UserInfo enrichment & returnTo validation
        SsoAuthService.StartLoginOutcome started = service.startAuthorize("oidc", "/datasources?tab=mysql", "10.0.0.5");
        Map<String, String> authQuery = parseQuery(started.startResult().authorizationUrl());
        assertThat(authQuery.get("code_challenge_method")).isEqualTo("S256");
        assertThat(authQuery.get("client_id")).isEqualTo("wb-client");
        lastCodeChallenge.set(authQuery.get("code_challenge"));
        lastNonce.set(authQuery.get("nonce"));

        SsoCallbackResponse cb = service.completeCallback(
                "oidc", "auth-code-1", started.startResult().state(), started.browserBindingToken(), "10.0.0.5");
        assertThat(cb.login().accessToken()).isEqualTo("wb-token-1");
        assertThat(cb.returnTo()).isEqualTo("/datasources?tab=mysql");
        assertThat(auditRecords).extracting(SecurityAuditRecord::event)
                .contains("SSO_IDENTITY_LINKED", "SSO_LOGIN_SUCCESS");

        // 2. Replay of consumed state is rejected
        assertThatThrownBy(() -> service.completeCallback(
                "oidc", "auth-code-1", started.startResult().state(), started.browserBindingToken(), "10.0.0.5"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        // 3. Mismatched browser binding cookie (Login CSRF) is rejected
        SsoAuthService.StartLoginOutcome csrfStart = service.startAuthorize("oidc", "https://evil.example.com", "10.0.0.5");
        assertThatThrownBy(() -> service.completeCallback(
                "oidc", "auth-code-2", csrfStart.startResult().state(), "wrong-cookie-token", "10.0.0.5"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        // 4. ES256 flow succeeds and open-redirect returnTo is sanitized to "/"
        signingAlg.set("ES256");
        SsoAuthService.StartLoginOutcome esStart = service.startAuthorize("oidc", "//evil.example.com/phish", "10.0.0.5");
        Map<String, String> esQuery = parseQuery(esStart.startResult().authorizationUrl());
        lastCodeChallenge.set(esQuery.get("code_challenge"));
        lastNonce.set(esQuery.get("nonce"));

        SsoCallbackResponse esCb = service.completeCallback(
                "oidc", "auth-code-3", esStart.startResult().state(), esStart.browserBindingToken(), "10.0.0.5");
        assertThat(esCb.returnTo()).isEqualTo("/");
        assertThat(esCb.login().accessToken()).isEqualTo("wb-token-1");
    }

    @Test
    void enforcesOidcSecurityChecksIncludingIssuerDiscoveryAzpEmailVerifiedAndUrlScheme() {
        SsoSecurityProperties props = enabledOidcProps();
        OidcDiscoveryClient discovery = new OidcDiscoveryClient(props, objectMapper);
        OidcJwtVerifier verifier = new OidcJwtVerifier(discovery, objectMapper);
        OidcAuthProvider oidcProvider = new OidcAuthProvider(props, discovery, verifier, objectMapper);

        // Blank issuer-uri keeps OIDC disabled even if explicit endpoints exist
        SsoSecurityProperties noIssuerProps = enabledOidcProps();
        noIssuerProps.getOidc().setIssuerUri("");
        noIssuerProps.getOidc().setAuthorizationUri(issuerUrl + "/authorize");
        noIssuerProps.getOidc().setTokenUri(issuerUrl + "/token");
        noIssuerProps.getOidc().setJwksUri(issuerUrl + "/jwks");
        assertThat(new OidcAuthProvider(noIssuerProps, new OidcDiscoveryClient(noIssuerProps, objectMapper), verifier, objectMapper)
                .isEnabled()).isFalse();

        // Non-http(s) scheme rejected
        assertThatThrownBy(() -> OidcHttpSupport.requireHttpUrl("javascript:alert(1)", "授权地址"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("仅支持 http/https");

        // alg=none rejected
        String noneHeader = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"iss\":\"" + issuerUrl + "\",\"aud\":\"wb-client\",\"sub\":\"u1\",\"exp\":9999999999}").getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> verifier.verifyIdToken(noneHeader + "." + payload + ".", issuerUrl + "/jwks",
                new OidcJwtVerifier.IdTokenExpectations(issuerUrl, "wb-client", null, 60)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("不支持的 id_token 签名算法");

        // Discovery issuer mismatch rejected (OIDC Discovery §4.3)
        discoveryIssuerOverride.set("https://evil-idp.example.com");
        OidcDiscoveryClient freshDiscovery = new OidcDiscoveryClient(props, objectMapper);
        assertThatThrownBy(freshDiscovery::resolveMetadata)
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("issuer 与配置不匹配");
        discoveryIssuerOverride.set(null);

        // Wrong nonce rejected
        lastCodeChallenge.set(null);
        lastNonce.set("expected-nonce");
        idTokenNonceOverride.set("wrong-nonce");
        assertThatThrownBy(() -> oidcProvider.exchangeAuthorizationCode("c1", "expected-nonce", "verifier"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("nonce");
        idTokenNonceOverride.set(null);

        // Wrong issuer rejected
        idTokenIssOverride.set("https://evil-idp.example.com");
        assertThatThrownBy(() -> oidcProvider.exchangeAuthorizationCode("c1", "expected-nonce", "verifier"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("issuer");
        idTokenIssOverride.set(null);

        // Wrong azp rejected even with single aud
        idTokenAzpOverride.set("other-client");
        assertThatThrownBy(() -> oidcProvider.exchangeAuthorizationCode("c1", "expected-nonce", "verifier"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("azp");
        idTokenAzpOverride.set(null);

        // Expired token rejected
        idTokenExpOverride.set(Instant.now().minusSeconds(300).getEpochSecond());
        assertThatThrownBy(() -> oidcProvider.exchangeAuthorizationCode("c1", "expected-nonce", "verifier"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("已过期");
        idTokenExpOverride.set(null);

        // UserInfo missing sub rejected (OIDC Core §5.3.2)
        omitUserInfoSub.set(true);
        assertThatThrownBy(() -> oidcProvider.exchangeAuthorizationCode("c1", "expected-nonce", "verifier"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("UserInfo sub");
        omitUserInfoSub.set(false);

        // UserInfo sub mismatch rejected
        userInfoSubOverride.set("different-subject");
        assertThatThrownBy(() -> oidcProvider.exchangeAuthorizationCode("c1", "expected-nonce", "verifier"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("UserInfo sub");
        userInfoSubOverride.set(null);

        // Unverified email must NOT fall back to username; verified email does
        omitPreferredUsername.set(true);
        emailVerifiedFlag.set(false);
        ExternalIdentity unverified = oidcProvider.exchangeAuthorizationCode("c1", "expected-nonce", "verifier");
        assertThat(unverified.username()).isNull();
        assertThat(unverified.emailVerified()).isFalse();

        emailVerifiedFlag.set(true);
        ExternalIdentity verified = oidcProvider.exchangeAuthorizationCode("c1", "expected-nonce", "verifier");
        assertThat(verified.username()).isEqualTo("alice@corp.example.com");
        assertThat(verified.emailVerified()).isTrue();
    }

    @Test
    void allowLocalLoginFalseBlocksPasswordLoginOnlyWhenExternalProviderEnabled() {
        SsoSecurityProperties props = enabledOidcProps();
        props.setAllowLocalLogin(false);
        OidcDiscoveryClient discovery = new OidcDiscoveryClient(props, objectMapper);
        OidcAuthProvider oidcProvider = new OidcAuthProvider(props, discovery, new OidcJwtVerifier(discovery, objectMapper), objectMapper);
        SsoAuthService ssoAuthService = new SsoAuthService(
                List.of(oidcProvider), props, new InMemorySsoStateStore(props),
                mock(UserExternalIdentityPort.class), mock(AuthTokenService.class),
                new LoginRateLimiter(new LoginSecurityProperties()));

        assertThat(ssoAuthService.listProviders().localLoginEnabled()).isFalse();
        assertThat(ssoAuthService.listProviders().providers()).hasSize(1);

        AuthService authService = new AuthService(
                mock(AuthUserAccountPort.class), mock(PasswordEncoder.class),
                mock(AuthTokenService.class), new LoginRateLimiter(new LoginSecurityProperties()), ssoAuthService);

        assertThatThrownBy(() -> authService.login(new LoginRequest("admin", "secret"), "10.0.0.1"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // Safety fallback: if OIDC is disabled, local login remains effective even when allowLocalLogin=false
        props.getOidc().setEnabled(false);
        assertThat(ssoAuthService.isLocalLoginEffective()).isTrue();
        assertThat(ssoAuthService.listProviders().localLoginEnabled()).isTrue();
    }

    private SsoSecurityProperties enabledOidcProps() {
        SsoSecurityProperties props = new SsoSecurityProperties();
        props.getOidc().setEnabled(true);
        props.getOidc().setProviderId("oidc");
        props.getOidc().setDisplayName("企业 SSO");
        props.getOidc().setIssuerUri(issuerUrl);
        props.getOidc().setClientId("wb-client");
        props.getOidc().setClientSecret("wb-secret");
        props.getOidc().setRedirectUri("http://127.0.0.1:5173/login/sso/callback");
        return props;
    }

    private String createSignedIdToken() throws Exception {
        String alg = signingAlg.get();
        String kid = "ES256".equals(alg) ? "ec-1" : "rsa-1";
        Map<String, Object> header = Map.of("alg", alg, "typ", "JWT", "kid", kid);
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", idTokenIssOverride.get() != null ? idTokenIssOverride.get() : issuerUrl);
        claims.put("aud", "wb-client");
        if (idTokenAzpOverride.get() != null) {
            claims.put("azp", idTokenAzpOverride.get());
        }
        claims.put("sub", "oidc-sub-42");
        if (!omitPreferredUsername.get()) {
            claims.put("preferred_username", "alice");
        }
        claims.put("exp", idTokenExpOverride.get() != null
                ? idTokenExpOverride.get()
                : Instant.now().plusSeconds(300).getEpochSecond());
        claims.put("iat", Instant.now().getEpochSecond());
        String nonce = idTokenNonceOverride.get() != null ? idTokenNonceOverride.get() : lastNonce.get();
        if (nonce != null) {
            claims.put("nonce", nonce);
        }

        String h = Base64.getUrlEncoder().withoutPadding().encodeToString(objectMapper.writeValueAsBytes(header));
        String p = Base64.getUrlEncoder().withoutPadding().encodeToString(objectMapper.writeValueAsBytes(claims));
        String signingInput = h + "." + p;
        Signature signer = Signature.getInstance("ES256".equals(alg) ? "SHA256withECDSAinP1363Format" : "SHA256withRSA");
        signer.initSign("ES256".equals(alg) ? ecKeyPair.getPrivate() : rsaKeyPair.getPrivate());
        signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        String sig = Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign());
        return signingInput + "." + sig;
    }

    private void respondJson(com.sun.net.httpserver.HttpExchange exchange, int status, Object body) throws java.io.IOException {
        byte[] bytes = objectMapper.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static Map<String, String> parseForm(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return map;
        }
        for (String pair : raw.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                map.put(
                        URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8)
                );
            }
        }
        return map;
    }

    private static Map<String, String> parseQuery(String url) {
        int q = url.indexOf('?');
        return q >= 0 ? parseForm(url.substring(q + 1)) : Map.of();
    }

    private static String base64UrlUnsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String base64UrlFixed(BigInteger value, int size) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        byte[] fixed = new byte[size];
        System.arraycopy(bytes, 0, fixed, size - bytes.length, bytes.length);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(fixed);
    }
}
