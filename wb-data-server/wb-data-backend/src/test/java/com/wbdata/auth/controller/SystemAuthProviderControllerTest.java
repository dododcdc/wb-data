package com.wbdata.auth.controller;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.dto.AuthProviderConfigRequest;
import com.wbdata.auth.dto.AuthProviderConfigResponse;
import com.wbdata.auth.dto.AuthSettingsRequest;
import com.wbdata.auth.dto.SystemAuthProvidersResponse;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.auth.sso.AuthProviderConfigService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SystemAuthProviderControllerTest {

    @AfterEach
    void tearDown() {
        AuthContext.clear();
    }

    @Test
    void nonSystemAdmin_rejectedWithForbiddenAcrossAllEndpoints() {
        AuthProviderConfigService service = mock(AuthProviderConfigService.class);
        SystemAuthProviderController controller = new SystemAuthProviderController(service);
        AuthContext.set(new AuthSession(2L, "dev", "Dev", "USER", Instant.now().plusSeconds(3600), false));

        AuthProviderConfigRequest req = new AuthProviderConfigRequest(
                "feishu", "FEISHU", "使用飞书登录", true, 10, "cli_1", "sec_1",
                "https://data.example.com/login/sso/callback/feishu", Map.of(), true, false);

        assertForbidden(controller::overview);
        assertForbidden(() -> controller.create(req));
        assertForbidden(() -> controller.update(1L, req));
        assertForbidden(() -> controller.delete(1L));
        assertForbidden(() -> controller.updateSettings(new AuthSettingsRequest(false)));
        verifyNoInteractions(service);
    }

    @Test
    void systemAdmin_allowedAcrossAllEndpoints() {
        AuthProviderConfigService service = mock(AuthProviderConfigService.class);
        SystemAuthProviderController controller = new SystemAuthProviderController(service);
        AuthContext.set(new AuthSession(1L, "admin", "Admin", "SYSTEM_ADMIN", Instant.now().plusSeconds(3600), false));

        SystemAuthProvidersResponse overview = new SystemAuthProvidersResponse(true, false, true, List.of(), List.of());
        AuthProviderConfigRequest req = new AuthProviderConfigRequest(
                "feishu", "FEISHU", "使用飞书登录", true, 10, "cli_1", "sec_1",
                "https://data.example.com/login/sso/callback/feishu", Map.of(), true, false);
        AuthProviderConfigResponse item = new AuthProviderConfigResponse(
                5L, "feishu", "FEISHU", "使用飞书登录", true, 10, "cli_1", true,
                "https://data.example.com/login/sso/callback/feishu", Map.of("domain", "feishu"), true, false, null);

        when(service.getAdminOverview()).thenReturn(overview);
        when(service.createProvider(req, 1L)).thenReturn(item);
        when(service.updateProvider(5L, req, 1L)).thenReturn(item);
        when(service.updateSettings(false, 1L)).thenReturn(overview);

        assertThat(controller.overview().getData()).isEqualTo(overview);
        assertThat(controller.create(req).getData().id()).isEqualTo(5L);
        assertThat(controller.update(5L, req).getData().id()).isEqualTo(5L);
        assertThat(controller.delete(5L).getCode()).isEqualTo(200);
        assertThat(controller.updateSettings(new AuthSettingsRequest(false)).getData()).isEqualTo(overview);
        verify(service).deleteProvider(5L, 1L);
    }

    private static void assertForbidden(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
    }
}
