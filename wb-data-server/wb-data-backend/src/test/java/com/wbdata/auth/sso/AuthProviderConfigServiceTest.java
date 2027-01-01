package com.wbdata.auth.sso;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.auth.config.SsoSecurityProperties;
import com.wbdata.auth.dto.AuthProviderConfigRequest;
import com.wbdata.auth.dto.AuthProviderConfigResponse;
import com.wbdata.auth.entity.WbAuthProviderConfig;
import com.wbdata.auth.entity.WbAuthSettings;
import com.wbdata.auth.mapper.WbAuthProviderConfigMapper;
import com.wbdata.auth.mapper.WbAuthSettingsMapper;
import com.wbdata.common.crypto.SecretCryptoService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthProviderConfigServiceTest {

    @Mock
    private WbAuthProviderConfigMapper providerMapper;
    @Mock
    private WbAuthSettingsMapper settingsMapper;
    @Mock
    private OidcAuthProvider oidcAuthProvider;

    private SecretCryptoService cryptoService;
    private SsoSecurityProperties properties;
    private AuthProviderConfigService service;

    @BeforeEach
    void setUp() {
        cryptoService = new SecretCryptoService("unit-test-secret-key-32-bytes-ok!", null);
        properties = new SsoSecurityProperties();
        service = new AuthProviderConfigService(
                providerMapper,
                settingsMapper,
                cryptoService,
                properties,
                oidcAuthProvider,
                List.of(),
                new ObjectMapper(),
                HttpClient.newHttpClient());
    }

    @Test
    void createFeishuProvider_encryptsSecretAndReturnsMaskedFlag() {
        when(providerMapper.selectOne(any())).thenReturn(null);
        when(providerMapper.insert(any(WbAuthProviderConfig.class))).thenAnswer(inv -> {
            WbAuthProviderConfig entity = inv.getArgument(0);
            entity.setId(10L);
            return 1;
        });

        AuthProviderConfigResponse res = service.createProvider(new AuthProviderConfigRequest(
                "feishu", "FEISHU", "使用飞书登录", true, 10,
                "cli_123", "raw-secret-abc", "https://data.example.com/login/sso/callback/feishu",
                Map.of("domain", "feishu"), true, false), 1L);

        assertThat(res.id()).isEqualTo(10L);
        assertThat(res.hasClientSecret()).isTrue();
        assertThat(res.enabled()).isTrue();

        ArgumentCaptor<WbAuthProviderConfig> captor = ArgumentCaptor.forClass(WbAuthProviderConfig.class);
        verify(providerMapper).insert(captor.capture());
        assertThat(captor.getValue().getClientSecretEnc()).startsWith(SecretCryptoService.PREFIX_V1);
        assertThat(cryptoService.decrypt(captor.getValue().getClientSecretEnc())).isEqualTo("raw-secret-abc");
    }

    @Test
    void createWeComEnabledWithoutAgentId_rejectedWithBadRequest() {
        assertThatThrownBy(() -> service.createProvider(new AuthProviderConfigRequest(
                "wecom", "WECOM", "使用企业微信登录", true, 30,
                "ww_corp", "sec", "https://data.example.com/login/sso/callback/wecom",
                Map.of(), true, false), 1L))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST))
                .hasMessageContaining("AgentId");
    }

    @Test
    void updateSettingsDisableLocalLogin_blockedWhenNoEnabledProviders() {
        when(providerMapper.selectList(any())).thenReturn(List.of());

        assertThatThrownBy(() -> service.updateSettings(false, 1L))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST))
                .hasMessageContaining("至少一个外部登录方式");
    }

    @Test
    void updateProviderDisableLastProvider_blockedWhenLocalLoginDisabled() {
        WbAuthProviderConfig row = enabledFeishuRow(1L);
        WbAuthSettings settings = new WbAuthSettings();
        settings.setSettingKey(WbAuthSettings.GLOBAL_KEY);
        settings.setAllowLocalLogin(false);

        when(providerMapper.selectById(1L)).thenReturn(row);
        when(settingsMapper.selectById(WbAuthSettings.GLOBAL_KEY)).thenReturn(settings);
        when(providerMapper.selectList(any())).thenReturn(List.of(row));

        assertThatThrownBy(() -> service.updateProvider(1L, new AuthProviderConfigRequest(
                "feishu", "FEISHU", "使用飞书登录", false, 10,
                "cli_123", null, "https://data.example.com/login/sso/callback/feishu",
                Map.of("domain", "feishu"), true, false), 1L))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("至少需保留一个已启用的外部登录方式");
    }

    @Test
    void updateProviderBlankSecret_preservesExistingEncryptedSecret() {
        WbAuthProviderConfig row = enabledFeishuRow(2L);
        String originalCipher = row.getClientSecretEnc();
        when(providerMapper.selectById(2L)).thenReturn(row);

        AuthProviderConfigResponse res = service.updateProvider(2L, new AuthProviderConfigRequest(
                "feishu", "FEISHU", "公司飞书登录", true, 15,
                "cli_123", "", "https://data.example.com/login/sso/callback/feishu",
                Map.of("domain", "lark"), true, true), 1L);

        assertThat(res.displayName()).isEqualTo("公司飞书登录");
        assertThat(res.hasClientSecret()).isTrue();
        assertThat(row.getClientSecretEnc()).isEqualTo(originalCipher);
        assertThat(row.getAutoCreateUser()).isTrue();
    }

    @Test
    void forceLocalLoginEnvOverride_keepsLocalLoginEffectiveEvenWhenDbDisabled() {
        WbAuthSettings settings = new WbAuthSettings();
        settings.setSettingKey(WbAuthSettings.GLOBAL_KEY);
        settings.setAllowLocalLogin(false);
        when(settingsMapper.selectById(WbAuthSettings.GLOBAL_KEY)).thenReturn(settings);
        when(providerMapper.selectList(any())).thenReturn(List.of(enabledFeishuRow(1L)));

        assertThat(service.isLocalLoginEffective()).isFalse();

        properties.setForceLocalLogin(true);
        assertThat(service.isLocalLoginEffective()).isTrue();
    }

    @Test
    void resolveEnabledProviders_instantiatesAllDynamicProtocols() {
        WbAuthProviderConfig feishu = enabledFeishuRow(1L);

        WbAuthProviderConfig ding = new WbAuthProviderConfig();
        ding.setId(2L);
        ding.setProviderKey("dingtalk");
        ding.setProtocol("DINGTALK");
        ding.setDisplayName("使用钉钉登录");
        ding.setEnabled(true);
        ding.setClientId("dd_id");
        ding.setClientSecretEnc(cryptoService.encrypt("dd_sec"));
        ding.setRedirectUri("https://data.example.com/login/sso/callback/dingtalk");

        WbAuthProviderConfig wecom = new WbAuthProviderConfig();
        wecom.setId(3L);
        wecom.setProviderKey("wecom");
        wecom.setProtocol("WECOM");
        wecom.setDisplayName("使用企业微信登录");
        wecom.setEnabled(true);
        wecom.setClientId("ww_corp");
        wecom.setClientSecretEnc(cryptoService.encrypt("wc_sec"));
        wecom.setRedirectUri("https://data.example.com/login/sso/callback/wecom");
        wecom.setConfigJson("{\"agentId\":\"1000002\"}");

        when(providerMapper.selectList(any())).thenReturn(List.of(feishu, ding, wecom));

        List<ExternalAuthProvider> resolved = service.resolveEnabledProviders();
        assertThat(resolved).extracting(ExternalAuthProvider::providerId, ExternalAuthProvider::protocol)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("feishu", "FEISHU"),
                        org.assertj.core.groups.Tuple.tuple("dingtalk", "DINGTALK"),
                        org.assertj.core.groups.Tuple.tuple("wecom", "WECOM"));
    }

    @Test
    void createDisabledProviderShadowingLastEnvFallback_blockedWhenLocalLoginDisabled() {
        ExternalAuthProvider envOidc = org.mockito.Mockito.mock(ExternalAuthProvider.class);
        when(envOidc.isEnabled()).thenReturn(true);
        when(envOidc.providerId()).thenReturn("oidc");

        AuthProviderConfigService serviceWithEnv = new AuthProviderConfigService(
                providerMapper, settingsMapper, cryptoService, properties, oidcAuthProvider,
                List.of(envOidc), new ObjectMapper(), HttpClient.newHttpClient());

        WbAuthSettings settings = new WbAuthSettings();
        settings.setSettingKey(WbAuthSettings.GLOBAL_KEY);
        settings.setAllowLocalLogin(false);
        when(settingsMapper.selectById(WbAuthSettings.GLOBAL_KEY)).thenReturn(settings);
        when(providerMapper.selectList(any())).thenReturn(List.of());

        assertThatThrownBy(() -> serviceWithEnv.createProvider(new AuthProviderConfigRequest(
                "oidc", "OIDC", "OIDC", false, 40,
                null, null, null, Map.of(), true, false), 1L))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("至少需保留一个已启用的外部登录方式");
    }

    @Test
    void ssoAuthService_usesDynamicProviderConfigServiceAndDynamicOidcRuntimeConfig() {
        OidcDiscoveryClient discovery = org.mockito.Mockito.mock(OidcDiscoveryClient.class);
        OidcJwtVerifier verifier = org.mockito.Mockito.mock(OidcJwtVerifier.class);
        OidcAuthProvider realOidc = new OidcAuthProvider(properties, discovery, verifier, new ObjectMapper(), HttpClient.newHttpClient());
        when(discovery.resolveMetadata(any())).thenReturn(new OidcDiscoveryClient.OidcProviderMetadata(
                "https://idp.example.com",
                "https://idp.example.com/authorize",
                "https://idp.example.com/token",
                "https://idp.example.com/userinfo",
                "https://idp.example.com/jwks"));

        AuthProviderConfigService dynamicService = new AuthProviderConfigService(
                providerMapper, settingsMapper, cryptoService, properties, realOidc,
                List.of(), new ObjectMapper(), HttpClient.newHttpClient());

        WbAuthProviderConfig oidcRow = new WbAuthProviderConfig();
        oidcRow.setId(9L);
        oidcRow.setProviderKey("corp-sso");
        oidcRow.setProtocol("OIDC");
        oidcRow.setDisplayName("企业统一登录");
        oidcRow.setEnabled(true);
        oidcRow.setClientId("client-9");
        oidcRow.setRedirectUri("https://data.example.com/login/sso/callback/corp-sso");
        oidcRow.setConfigJson("{\"issuerUri\":\"https://idp.example.com\"}");
        when(providerMapper.selectList(any())).thenReturn(List.of(oidcRow));

        SsoAuthService ssoAuthService = new SsoAuthService(
                List.of(),
                properties,
                new InMemorySsoStateStore(properties),
                org.mockito.Mockito.mock(UserExternalIdentityPort.class),
                org.mockito.Mockito.mock(com.wbdata.auth.service.AuthTokenService.class),
                new com.wbdata.auth.service.LoginRateLimiter(new com.wbdata.auth.config.LoginSecurityProperties()),
                dynamicService);

        assertThat(ssoAuthService.listProviders().providers())
                .extracting(com.wbdata.auth.dto.ExternalAuthProviderResponse::id)
                .containsExactly("corp-sso");
        var outcome = ssoAuthService.startAuthorize("corp-sso", "/query", "10.0.0.1");
        assertThat(outcome.startResult().authorizationUrl())
                .startsWith("https://idp.example.com/authorize?")
                .contains("client_id=client-9")
                .contains("code_challenge_method=S256");
    }

    private WbAuthProviderConfig enabledFeishuRow(Long id) {
        WbAuthProviderConfig row = new WbAuthProviderConfig();
        row.setId(id);
        row.setProviderKey("feishu");
        row.setProtocol("FEISHU");
        row.setDisplayName("使用飞书登录");
        row.setEnabled(true);
        row.setSortOrder(10);
        row.setClientId("cli_123");
        row.setClientSecretEnc(cryptoService.encrypt("fs_secret"));
        row.setRedirectUri("https://data.example.com/login/sso/callback/feishu");
        row.setConfigJson("{\"domain\":\"feishu\"}");
        row.setAutoLinkByUsername(true);
        row.setAutoCreateUser(false);
        return row;
    }
}
